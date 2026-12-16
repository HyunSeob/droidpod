package main

import (
	"context"
	"errors"
	"log"
	"net"
	"os"
	"regexp"
	"slices"
	"strings"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/dnscache"
	"tailscale.com/tsnet"
)

// Keep this in sync with NetworkProfile.validOrigin. A custom coordination server
// is an HTTPS DNS origin, never a credential, subpath or redirect target.
var controlOrigin = regexp.MustCompile(`^https://(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$`)

func validOrigin(origin string) bool {
	return len(origin) <= len("https://")+253 && controlOrigin.MatchString(origin)
}

func configureHeadscale(srv *tsnet.Server, control string) error {
	if !validOrigin(control) {
		return errors.New("expected an HTTPS control server without ports or paths")
	}
	// tsnet also looks up environment credentials independently of AuthKey.
	if srv.AuthKey != "" || srv.ClientSecret != "" || srv.ClientID != "" || srv.IDToken != "" || srv.Audience != "" ||
		os.Getenv("TS_AUTHKEY") != "" || os.Getenv("TS_AUTH_KEY") != "" ||
		os.Getenv("TS_CLIENT_SECRET") != "" || os.Getenv("TS_CLIENT_ID") != "" ||
		os.Getenv("TS_ID_TOKEN") != "" || os.Getenv("TS_AUDIENCE") != "" {
		return errors.New("Headscale requires interactive registration")
	}
	// On CGO-free Android the stock tsnet resolver cannot use LinkProperties
	// DNS. Both controlclient and controlhttp copy this forwarder before
	// dialing. Set it once at startup, after setupAndroidNetworkEnv.
	dnscache.Get().Forward = net.DefaultResolver
	srv.ControlURL = control
	srv.UserLogf = headscaleLogger(control)
	return nil
}

var registrationID = regexp.MustCompile(`^[A-Za-z0-9_-]+$`)

// Pin both initial registration and key-expiry prompts to this profile.
func headscaleLogin(control, link string) bool {
	id, ok := strings.CutPrefix(link, control+"/register/")
	return ok && len(link) <= eventMaxLen-len("TS_NEEDS_LOGIN=") && registrationID.MatchString(id)
}

func headscaleLogger(control string) func(string, ...any) {
	return func(format string, args ...any) {
		// tsnet.printAuthURLLoop passes Status.AuthURL as a single argument.
		// Never extract a substring from arbitrary logs or log a registration ID.
		if len(args) != 1 || format != "To start this tsnet server, restart with TS_AUTHKEY set, or go to: %s" {
			return
		}
		link, _ := args[0].(string)
		if headscaleLogin(control, link) {
			emit("TS_LOGIN_URL=%s", link)
		}
	}
}

// DroidPod uses the node's MagicDNS name as its OAuth issuer. ListenFunnel
// publishes the first certificate domain, so that one must match exactly.
func headscaleNodeReady(st *ipnstate.Status, mode string) bool {
	if st == nil || st.Self == nil || st.CurrentTailnet == nil || !st.CurrentTailnet.MagicDNSEnabled {
		return false
	}
	name := strings.TrimSuffix(st.Self.DNSName, ".")
	if !validOrigin("https://"+name) || len(st.CertDomains) == 0 {
		return false
	}
	if mode == modeFunnel {
		return st.CertDomains[0] == name
	}
	return slices.Contains(st.CertDomains, name)
}

// A server may enroll the node before it enables DNS or certificate
// issuance. Keep the session open and wait for the operator's policy update.
func waitHeadscaleNode(srv *tsnet.Server, st *ipnstate.Status, mode string) *ipnstate.Status {
	if !headscaleNodeReady(st, mode) {
		emit("TS_START_ERROR=start_failed")
		log.Print("Headscale: waiting for MagicDNS and a matching node certificate domain")
		for !headscaleNodeReady(st, mode) {
			time.Sleep(5 * time.Second)
			ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
			st, _ = srv.Up(ctx)
			cancel()
		}
	}
	return st
}
