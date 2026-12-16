package main

import (
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"regexp"
	"strings"

	"tailscale.com/net/tsaddr"
	"tailscale.com/tsnet"
)

// An origin build runs the same MCP and OAuth server on the phone. The
// connector terminates public HTTPS and reaches only this private tsnet
// listener over WireGuard. No socket is bound on Android's LAN interfaces.
type originConfig struct {
	controlURL string
	publicBase string
	proxyIP    netip.Addr
}

// Accept only canonical HTTPS origins with DNS names. Paths, ports, IP
// literals and user info would make link generation or issuer matching
// ambiguous. The Android build checks the same inputs before packaging.
var originName = regexp.MustCompile(`^https://(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

func parseOrigin(mode, control, public, peer string) (*originConfig, error) {
	if mode != modeOrigin {
		if control != "" || public != "" || peer != "" {
			return nil, errors.New("origin settings require TS_MODE=origin")
		}
		return nil, nil
	}
	for _, raw := range []string{control, public} {
		if len(raw) > len("https://")+253 || !originName.MatchString(raw) {
			return nil, errors.New("expected HTTPS control and public origins without ports or paths")
		}
	}
	if control == public {
		return nil, errors.New("control and public origins must be distinct")
	}
	ip, err := netip.ParseAddr(peer)
	if err != nil || !tsaddr.CGNATRange().Contains(ip) || ip == tsaddr.TailscaleServiceIP() {
		return nil, errors.New("TS_PROXY_IP must be the connector's tailnet IPv4 address")
	}
	return &originConfig{controlURL: control, publicBase: public, proxyIP: ip}, nil
}

var registrationID = regexp.MustCompile(`^[A-Za-z0-9_-]+$`)

// tsnet prints the login link as a separate word. Do not copy control
// server log text, registration URLs or query strings into ordinary logs.
func (o *originConfig) userLogf(format string, args ...any) {
	for word := range strings.FieldsSeq(fmt.Sprintf(format, args...)) {
		id, ok := strings.CutPrefix(word, o.controlURL+"/register/")
		if ok && len(word) <= eventMaxLen-len("TS_LOGIN_URL=") && registrationID.MatchString(id) {
			emit("TS_LOGIN_URL=%s", word)
			return
		}
	}
}

func (o *originConfig) listen(srv *tsnet.Server) (net.Listener, error) {
	ln, err := srv.Listen("tcp", ":8080")
	if err != nil {
		return nil, err
	}
	return &proxyListener{Listener: ln, peer: o.proxyIP}, nil
}

// Check the actual tailnet peer before parsing HTTP, even on a permissive
// tailnet. An ACL limiting access to this node and port is still recommended.
type proxyListener struct {
	net.Listener
	peer netip.Addr
}

func (l *proxyListener) Accept() (net.Conn, error) {
	for {
		conn, err := l.Listener.Accept()
		if err != nil {
			return nil, err
		}
		addr, err := netip.ParseAddrPort(conn.RemoteAddr().String())
		if err == nil && addr.Addr().Unmap() == l.peer {
			return conn, nil
		}
		conn.Close()
	}
}

func (o *originConfig) handler(next http.Handler) http.Handler {
	host := strings.TrimPrefix(o.publicBase, "https://")
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// Never derive the issuer, consent links or resource URLs from
		// forwarded headers. The connector must preserve the public Host.
		if !strings.EqualFold(r.Host, host) && !strings.EqualFold(r.Host, host+":443") {
			http.Error(w, "wrong origin", http.StatusMisdirectedRequest)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		next.ServeHTTP(w, r)
	})
}
