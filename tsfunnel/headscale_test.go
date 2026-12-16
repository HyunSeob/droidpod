package main

import (
	"encoding/json"
	"net"
	"net/http/httptest"
	"strings"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/dnscache"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
)

func TestHeadscaleMode(t *testing.T) {
	for input, want := range map[string]string{
		"": modeTailnet, "   ": modeTailnet, "tailnet": modeTailnet, "funnel": modeFunnel,
	} {
		if got, err := parseMode(input, true); err != nil || got != want {
			t.Errorf("parseMode(%q) = %q, %v; want %q", input, got, err, want)
		}
	}
	if _, err := parseMode("public", true); err == nil {
		t.Error("accepted unknown mode")
	}
}

var headscaleCredentialEnv = []string{"TS_AUTHKEY", "TS_AUTH_KEY", "TS_CLIENT_ID", "TS_CLIENT_SECRET", "TS_ID_TOKEN", "TS_AUDIENCE"}

func TestHeadscaleControl(t *testing.T) {
	prev := dnscache.Get().Forward
	t.Cleanup(func() { dnscache.Get().Forward = prev })
	for _, name := range headscaleCredentialEnv {
		t.Setenv(name, "")
	}
	const control = "https://control.example.org"
	for _, raw := range []string{"", "http://a.b", "https://a.b/", "https://a.b:443",
		"https://user@a.b", "https://a.b/path", "https://a.b?q", "https://a.b#frag",
		"https://A.b", "https://a..b", "https://127.0.0.1", "https://a.b\n",
		"https://" + strings.Repeat("a", 64) + ".test", "https://" + strings.Repeat("a.", 126) + "test"} {
		if configureHeadscale(&tsnet.Server{}, raw) == nil {
			t.Errorf("accepted %q", raw)
		}
	}
	for _, name := range headscaleCredentialEnv {
		t.Setenv(name, "unused")
		if configureHeadscale(&tsnet.Server{}, control) == nil {
			t.Errorf("accepted %s", name)
		}
		t.Setenv(name, "")
	}
	if configureHeadscale(&tsnet.Server{AuthKey: "unused"}, control) == nil {
		t.Error("accepted explicit auth key")
	}
	srv := &tsnet.Server{}
	if err := configureHeadscale(srv, control); err != nil || srv.ControlURL != control {
		t.Fatalf("server not pinned: %v", err)
	}

	const format = "To start this tsnet server, restart with TS_AUTHKEY set, or go to: %s"
	done := captureOutput(t, "secret")
	login := control + "/register/hskey-authreq-" + strings.Repeat("a", 24)
	srv.UserLogf(format, login)
	for _, link := range []string{control + "/register/", "https://login.tailscale.com/a/abc",
		control + ".other.example/register/x", control + "@other.example/register/x",
		login + "?q", login + "#x", login + "/x", login + "%2f", login + "\n", login + strings.Repeat("a", eventMaxLen)} {
		srv.UserLogf(format, link)
	}
	srv.UserLogf("other message: %s", login)
	srv.UserLogf("other message, go to: %s", login)
	lines := done()
	if len(lines) != 1 || lines[0] != "@"+eventTagFor("secret")+" TS_LOGIN_URL="+login {
		t.Fatal("expected only the tagged, pinned login event")
	}
}

func TestHeadscaleWatchdogPinsRegistration(t *testing.T) {
	const control = "https://control.example.org"
	done := captureOutput(t, "secret")
	wd := newTSWatchdog(nil, nil, nil, nil, nil)
	wd.controlURL = control
	other := "https://another.example.org/register/other"
	wd.observeNotify(ipn.Notify{BrowseToURL: &other})
	wd.observeStatus(t.Context(), &ipnstate.Status{BackendState: "NeedsLogin", AuthURL: other}, nil)
	if wd.snapshot().AuthURL != "" {
		t.Error("unexpected reauthentication URL")
	}
	login := control + "/register/valid"
	wd.observeNotify(ipn.Notify{BrowseToURL: &login})
	if wd.snapshot().AuthURL != login {
		t.Error("lost valid URL")
	}
	lines := strings.Join(done(), "\n")
	if strings.Contains(lines, other) || !strings.Contains(lines, "TS_NEEDS_LOGIN="+login) {
		t.Error("unexpected reauthentication event")
	}
}

func TestHeadscaleNodeReady(t *testing.T) {
	const name = "phone.nodes.example.org"
	st := &ipnstate.Status{
		CurrentTailnet: &ipnstate.TailnetStatus{MagicDNSEnabled: true},
		Self:           &ipnstate.PeerStatus{DNSName: name + "."},
	}
	if headscaleNodeReady(st, modeTailnet) || headscaleNodeReady(nil, modeFunnel) {
		t.Error("missing node or certificate domains accepted")
	}
	st.CertDomains = []string{"other.nodes.example.org", name}
	if headscaleNodeReady(st, modeFunnel) || !headscaleNodeReady(st, modeTailnet) {
		t.Error("Funnel must match the first certificate domain, Tailnet Only can use either")
	}
	st.CertDomains = []string{name}
	if !headscaleNodeReady(st, modeFunnel) || !headscaleNodeReady(st, modeTailnet) {
		t.Error("matching certificate rejected")
	}
	st.CurrentTailnet.MagicDNSEnabled = false
	if headscaleNodeReady(st, modeFunnel) {
		t.Error("MagicDNS must be enabled")
	}
	st.CurrentTailnet.MagicDNSEnabled = true
	st.Self.DNSName = name + "/path"
	st.CertDomains = []string{st.Self.DNSName}
	if headscaleNodeReady(st, modeFunnel) {
		t.Error("invalid issuer accepted")
	}
}

// Exercise the capability shape sent by the experimental Headscale Funnel
// implementation against the exact checker used by tsnet.ListenFunnel.
func TestHeadscaleFunnelCapabilities(t *testing.T) {
	self := &ipnstate.PeerStatus{CapMap: tailcfg.NodeCapMap{
		"https":  {},
		"funnel": nil,
		"https://tailscale.com/cap/funnel-ports?ports=443,8443": nil,
	}}
	if err := ipn.CheckFunnelAccess(443, self); err != nil {
		t.Fatal(err)
	}
	if ipn.CheckFunnelAccess(10000, self) == nil {
		t.Error("unadvertised port allowed")
	}
	delete(self.CapMap, "https")
	if ipn.CheckFunnelAccess(443, self) == nil {
		t.Error("allowed Funnel without HTTPS")
	}
}

func TestHeadscaleDiscovery(t *testing.T) {
	const base = "https://phone.nodes.example.org"
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	app.publicBase = base
	for _, tc := range []struct{ path, field, want string }{
		{"/.well-known/oauth-authorization-server", "issuer", base},
		{"/.well-known/oauth-protected-resource/mcp", "resource", base + "/mcp"},
	} {
		w := httptest.NewRecorder()
		app.ServeHTTP(w, httptest.NewRequest("GET", "https://proxy.example.org"+tc.path, nil))
		var doc map[string]any
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &doc) != nil || doc[tc.field] != tc.want {
			t.Errorf("%s did not advertise the phone hostname", tc.path)
		}
	}
}

// Headscale may only resolve on the phone's local network. Both the initial
// control client and the Noise upgrade copy the forwarder from dnscache.Get.
func TestHeadscaleAndroidDNS(t *testing.T) {
	for _, name := range headscaleCredentialEnv {
		t.Setenv(name, "")
	}
	server, hits := startMockUDPDNS(t, func(query []byte) ([]byte, bool) {
		resp, err := buildTestDNSAnswer(query, dnsmessage.RCodeSuccess, false, []byte{192, 0, 2, 9}, nil)
		return resp, err == nil
	})
	android := newAndroidDNSResolver()
	android.systemDNS = []string{server}
	android.publicDNS, android.dohEndpoints = nil, nil

	oldNet, oldTS := net.DefaultResolver, dnscache.Get().Forward
	t.Cleanup(func() { net.DefaultResolver, dnscache.Get().Forward = oldNet, oldTS })
	net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: android.Dial}
	if err := configureHeadscale(&tsnet.Server{}, "https://control.example.org"); err != nil {
		t.Fatal(err)
	}
	cache := &dnscache.Resolver{Forward: dnscache.Get().Forward}
	if cache.Forward != net.DefaultResolver {
		t.Fatal("tsnet bypasses the Android resolver")
	}
	ip, _, _, err := cache.LookupIP(t.Context(), "control.example.org")
	if err != nil || ip.String() != "192.0.2.9" || hits.Load() == 0 {
		t.Fatalf("control lookup got %v, err=%v, Android DNS hits=%d", ip, err, hits.Load())
	}
}
