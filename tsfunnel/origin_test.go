package main

import (
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func testOrigin(t *testing.T) *originConfig {
	t.Helper()
	o, err := parseOrigin(modeOrigin, "https://control.example.org", "https://mcp.example.org", "100.64.0.7")
	if err != nil {
		t.Fatal(err)
	}
	return o
}

func TestOriginRequiresExplicitCompleteConfiguration(t *testing.T) {
	o := testOrigin(t)
	if mode, err := parseMode("origin"); err != nil || mode != modeOrigin {
		t.Fatal("origin mode not recognized")
	}
	for _, mode := range []string{modeFunnel, modeTailnet} {
		if cfg, err := parseOrigin(mode, "", "", ""); cfg != nil || err != nil {
			t.Errorf("stock mode %s now requires configuration", mode)
		}
		if _, err := parseOrigin(mode, o.controlURL, "", ""); err == nil {
			t.Errorf("accepted origin settings with mode %s", mode)
		}
	}
	for _, invalid := range []string{"", "https://127.0.0.1", "http://mcp.example.org",
		"https://control.example.org", "https://host.example.org/", "https://x.example.org:443",
		"https://user@x.example.org", "https://x.example.org?q", "https://x.example.org#y",
		"https://a..example.org", "https://BAD.example", "https://" + strings.Repeat("x", 64) + ".org"} {
		if _, err := parseOrigin(modeOrigin, o.controlURL, invalid, o.proxyIP.String()); err == nil {
			t.Errorf("accepted public origin %q", invalid)
		}
	}
	for _, ip := range []string{"", "127.0.0.1", "192.168.0.2", "::1", "100.128.0.0", "100.100.100.100", "100.64.0.7:80"} {
		if _, err := parseOrigin(modeOrigin, o.controlURL, o.publicBase, ip); err == nil {
			t.Errorf("accepted proxy %q", ip)
		}
	}
}

func TestOriginLoginPinnedToControlServer(t *testing.T) {
	o := testOrigin(t)
	done := captureOutput(t, "secret")
	login := o.controlURL + "/register/A-b_09"
	for _, raw := range []string{login, login + "?redirect=other", o.controlURL + ".example/register/a",
		o.publicBase + "/register/a", o.controlURL + "/admin", "https://login.tailscale.com/a/abc"} {
		o.userLogf("go to: %s", raw)
	}
	got := done()
	if len(got) != 1 || got[0] != "@"+eventTagFor("secret")+" TS_LOGIN_URL="+login {
		t.Fatalf("unexpected events or output: %v", got)
	}
}

// Supply two peers in order so the test checks both refusal and continued service.
type originTestConn struct {
	net.Conn
	addr   *net.TCPAddr
	closed bool
}

func (c *originTestConn) Close() error         { c.closed = true; return nil }
func (c *originTestConn) RemoteAddr() net.Addr { return c.addr }

type originTestListener struct {
	net.Listener
	pending []net.Conn
}

func (l *originTestListener) Accept() (net.Conn, error) {
	if len(l.pending) == 0 {
		return nil, net.ErrClosed
	}
	conn := l.pending[0]
	l.pending = l.pending[1:]
	return conn, nil
}

func TestOriginOnlyAcceptsThePinnedPeer(t *testing.T) {
	o := testOrigin(t)
	other := &originTestConn{addr: &net.TCPAddr{IP: net.ParseIP("100.64.0.8"), Port: 1000}}
	proxy := &originTestConn{addr: &net.TCPAddr{IP: o.proxyIP.AsSlice(), Port: 1001}}
	ln := &proxyListener{Listener: &originTestListener{pending: []net.Conn{other, proxy}}, peer: o.proxyIP}
	got, err := ln.Accept()
	if err != nil || got != proxy || !other.closed || proxy.closed {
		t.Fatalf("expected only the proxy to be accepted, err=%v", err)
	}
	if _, err := ln.Accept(); err != net.ErrClosed {
		t.Fatalf("lost listener error: %v", err)
	}
}

func TestOriginPublicURLsAndAccess(t *testing.T) {
	o := testOrigin(t)
	app, _, _ := newTestApp(t)
	app.publicBase = o.publicBase
	host := strings.TrimPrefix(o.publicBase, "https://")
	h := o.handler(app)
	request := func(authority, path string) *httptest.ResponseRecorder {
		req := httptest.NewRequest("GET", path, nil)
		req.Host = authority
		req.Header.Set("X-Forwarded-Host", "other.example.org")
		req.Header.Set("X-Forwarded-Proto", "http")
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}
	if got := request("other.example.org", "/health"); got.Code != 421 {
		t.Errorf("mismatched Host returned %d", got.Code)
	}
	if got := request(host, "/control/activity"); got.Code != 404 {
		t.Errorf("control path returned %d", got.Code)
	}
	if got := request(host, "/mcp"); got.Code != 401 || !strings.Contains(got.Header().Get("WWW-Authenticate"), o.publicBase+"/.well-known/") {
		t.Errorf("bad MCP challenge: %v", got)
	}
	meta := request(host+":443", "/.well-known/oauth-authorization-server")
	var doc map[string]any
	if err := json.Unmarshal(meta.Body.Bytes(), &doc); err != nil || doc["issuer"] != o.publicBase ||
		doc["token_endpoint"] != o.publicBase+"/oauth/token" || meta.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("bad metadata: %v", meta)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		r.Host = host
		h.ServeHTTP(w, r)
	}))
	defer srv.Close()
	token, _ := issueToken(t, srv, registerClient(t, srv, testRedirect))
	if got := mcpStatus(t, srv, token); got != 200 {
		t.Fatalf("after pairing: %d", got)
	}
	app.setPaused(true)
	if got := mcpStatus(t, srv, token); got != 503 {
		t.Fatalf("paused: %d", got)
	}
	app.setPaused(false)
	if _, _, err := app.revokeAll(); err != nil {
		t.Fatal(err)
	}
	if got := mcpStatus(t, srv, token); got != 401 {
		t.Fatalf("after revoke: %d", got)
	}
}
