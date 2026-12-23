package main

import (
	"encoding/json"
	"net/http"
	"net/url"
	"strings"

	"testing"
)

func TestNormalizeScope(t *testing.T) {
	cases := map[string]string{
		"":                             scopeFull,
		"phone:read phone:control":     scopeFull,
		"phone:control":                scopeFull,
		"phone:control phone:read":     scopeFull,
		"phone:read":                   scopeRead,
		"  phone:read  ":               scopeRead,
		"phone:read offline_access":    scopeRead,
		"openid profile":               scopeFull,
		"phone:read <b>phone:root</b>": scopeRead,
	}
	for raw, want := range cases {
		if got := normalizeScope(raw); got != want {
			t.Errorf("normalizeScope(%q) = %q, want %q", raw, got, want)
		}
	}
	if scopeAllowsControl(scopeRead) {
		t.Error("a read-only scope allows control")
	}
	for _, stored := range []string{"", scopeFull, scopeControl, "something-else"} {
		if !scopeAllowsControl(stored) {
			t.Errorf("stored scope %q lost control; only an explicit read-only grant may", stored)
		}
	}
}

func TestReadOnlyScopeCannotControl(t *testing.T) {
	app, b := newScriptApp(t, nil)
	ctx := withCaller(t.Context(), readCaller)
	if got := app.handleRPC(ctx, map[string]any{"id": 1, "method": "tools/list"})["result"].(map[string]any)["tools"].([]map[string]any); len(got) != 9 {
		t.Fatal(len(got))
	}
	for _, name := range []string{"files", "request_control", "update"} {
		args := map[string]any{}
		if name == "files" {
			args["action"] = "list"
		}
		if name == "request_control" {
			args["target"] = "phone"
		}
		text, bad := callTool(t, app, ctx, name, args)
		if !bad || decode(t, text)["error_code"] != "insufficient_scope" {
			t.Fatal(text)
		}
	}
	if len(b.list()) != 0 {
		t.Fatal(b.list())
	}
}

// The scope travels from the consent form to the token and survives a refresh.
func TestScopeIsGrantedShownAndKept(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	issue := func(scope string) (access, refresh, granted string) {
		t.Helper()
		form := authorizeForm(clientID, testCode)
		if scope == "" {
			form.Del("scope")
		} else {
			form.Set("scope", scope)
		}
		resp, body := postAuthorize(t, srv, form)
		if resp.StatusCode != http.StatusFound {
			t.Fatalf("approve scope %q: status %d, body %s", scope, resp.StatusCode, body)
		}
		loc, _ := url.Parse(resp.Header.Get("Location"))
		status, out := exchange(t, srv, url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {loc.Query().Get("code")},
			"code_verifier": {testVerifier},
			"client_id":     {clientID},
			"redirect_uri":  {testRedirect},
		})
		if status != http.StatusOK {
			t.Fatalf("exchange scope %q: status %d %v", scope, status, out)
		}
		access, _ = out["access_token"].(string)
		refresh, _ = out["refresh_token"].(string)
		granted, _ = out["scope"].(string)
		return
	}
	click := func(token string) (int, map[string]any) {
		t.Helper()
		req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(
			`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"update","arguments":{}}}`))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+token)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		result, _ := out["result"].(map[string]any)
		content, _ := result["content"].([]any)
		if len(content) == 0 {
			t.Fatalf("no tool result in %v", out)
		}
		var payload map[string]any
		_ = json.Unmarshal([]byte(content[0].(map[string]any)["text"].(string)), &payload)
		return resp.StatusCode, payload
	}

	access, refresh, granted := issue("phone:read")
	if granted != scopeRead {
		t.Fatalf("granted scope = %q, want %q", granted, scopeRead)
	}
	if status, out := click(access); status != http.StatusOK || out["error_code"] != "insufficient_scope" {
		t.Fatalf("read-only token: status %d %v, want insufficient_scope", status, out)
	}
	status, out := exchange(t, srv, url.Values{
		"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {clientID},
	})
	refreshed, _ := out["access_token"].(string)
	if status != http.StatusOK || refreshed == "" || out["scope"] != scopeRead {
		t.Fatalf("refresh: status %d %v, want the same read-only scope", status, out)
	}
	if _, out := click(refreshed); out["error_code"] != "insufficient_scope" {
		t.Fatalf("refreshed read-only token gained control: %v", out)
	}

	// No scope at all, and the scope every current client sends, both keep
	// full access. The bridge is not running in this test, so a call that is
	// let through fails later, with another code.
	for _, scope := range []string{"", "phone:read phone:control"} {
		access, _, granted := issue(scope)
		if granted != scopeFull {
			t.Errorf("scope %q granted %q, want %q", scope, granted, scopeFull)
		}
		if _, out := click(access); out["error_code"] == "insufficient_scope" || out["error_code"] == nil {
			t.Errorf("scope %q: %v, want the call let through to the (absent) bridge", scope, out)
		}
	}
}

func TestConsentPageSaysWhatTheScopeAllows(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	page := func(scope string) string {
		form := authorizeForm(clientID, "")
		form.Del("pairing_code")
		form.Set("scope", scope)
		resp, err := http.Get(srv.URL + "/oauth/authorize?" + form.Encode())
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var b strings.Builder
		buf := make([]byte, 4096)
		for {
			n, err := resp.Body.Read(buf)
			b.Write(buf[:n])
			if err != nil {
				break
			}
		}
		return b.String()
	}
	readOnly := page("phone:read")
	if !strings.Contains(readOnly, "cannot tap") || strings.Contains(readOnly, "phone:control") || strings.Contains(readOnly, `name="grant_scope"`) || strings.Contains(readOnly, "autofocus") {
		t.Errorf("read-only consent page does not describe a read-only grant, offers widening, or autofocuses on initial load:\n%s", readOnly)
	}
	if !strings.Contains(page("phone:read phone:control <script>"), "invalid_scope") {
		t.Fatal("unknown scope accepted")
	}
	full := page(scopeFull)
	if !strings.Contains(full, "read and control the screen") || !strings.Contains(full, `name="grant_scope"`) || strings.Contains(full, "<script>") || strings.Contains(full, "&lt;script") || strings.Contains(full, "autofocus") {
		t.Errorf("full consent page is wrong, shows an unknown scope, or autofocuses on initial load:\n%s", full)
	}
}

func TestResolveGrantedScope(t *testing.T) {
	cases := []struct {
		req, chosen, want string
		ok                bool
	}{
		{scopeFull, "", scopeFull, true},
		{scopeFull, scopeFull, scopeFull, true},
		{scopeFull, scopeRead, scopeRead, true},
		{scopeFull, "  " + scopeRead + "  ", scopeRead, true},
		{scopeFull, "unknown", "", false},
		{scopeFull, scopeControl, "", false},
		{scopeRead, "", scopeRead, true},
		{scopeRead, scopeRead, scopeRead, true},
		{scopeRead, scopeFull, "", false},
		{scopeRead, scopeControl, "", false},
		{scopeRead, "unknown", "", false},
		{"", scopeRead, scopeRead, true},
	}
	for _, tc := range cases {
		got, ok := resolveGrantedScope(tc.req, tc.chosen)
		if got != tc.want || ok != tc.ok {
			t.Errorf("resolveGrantedScope(%q, %q) = (%q, %v), want (%q, %v)", tc.req, tc.chosen, got, ok, tc.want, tc.ok)
		}
	}
}

func TestConsentDownscopingAuthCode(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	// Narrowing a full request preserves the read-only choice and autofocuses pairing_code across a bad code retry.
	bad := authorizeForm(clientID, "111111")
	bad.Set("scope", scopeFull)
	bad.Set("grant_scope", scopeRead)
	resp, body := postAuthorize(t, srv, bad)
	if resp.StatusCode != http.StatusUnauthorized || !strings.Contains(body, `value="`+scopeRead+`" checked`) || !strings.Contains(body, "autofocus") {
		t.Fatalf("bad code retry did not keep read-only choice with autofocus: status=%d\n%s", resp.StatusCode, body)
	}

	// Duplicate or unrecognized grant_scope / duplicate scope is rejected fail-closed with 400.
	dupScope := authorizeForm(clientID, testCode)
	dupScope["scope"] = []string{scopeRead, scopeFull}
	if r, _ := postAuthorize(t, srv, dupScope); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("duplicate scope: status %d, want 400", r.StatusCode)
	}
	dupGrant := authorizeForm(clientID, testCode)
	dupGrant.Set("scope", scopeFull)
	dupGrant["grant_scope"] = []string{scopeRead, scopeFull}
	if r, _ := postAuthorize(t, srv, dupGrant); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("duplicate grant_scope: status %d, want 400", r.StatusCode)
	}
	unknownGrant := authorizeForm(clientID, testCode)
	unknownGrant.Set("scope", scopeFull)
	unknownGrant.Set("grant_scope", "phone:admin")
	if r, _ := postAuthorize(t, srv, unknownGrant); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("unknown grant_scope: status %d, want 400", r.StatusCode)
	}

	// A read-only request rejects widening attempts via grant_scope with 400.
	widen := authorizeForm(clientID, testCode)
	widen.Set("scope", scopeRead)
	widen.Set("grant_scope", scopeFull)
	if r, _ := postAuthorize(t, srv, widen); r.StatusCode != http.StatusBadRequest {
		t.Fatalf("widening read-only request: status %d, want 400", r.StatusCode)
	}

	// Approving the full request as read-only issues a read-only token that blocks control and stays read-only on refresh.
	form := authorizeForm(clientID, testCode)
	form.Set("scope", scopeFull)
	form.Set("grant_scope", scopeRead)
	resp, body = postAuthorize(t, srv, form)
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("downscoped approve: status %d, body %s", resp.StatusCode, body)
	}
	loc, _ := url.Parse(resp.Header.Get("Location"))
	status, out := exchange(t, srv, url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {loc.Query().Get("code")},
		"code_verifier": {testVerifier},
		"client_id":     {clientID},
		"redirect_uri":  {testRedirect},
	})
	if status != http.StatusOK || out["scope"] != scopeRead {
		t.Fatalf("downscoped exchange: status %d %v, want %q", status, out, scopeRead)
	}
	callHome := func(token string) map[string]any {
		t.Helper()
		req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader(
			`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"update","arguments":{}}}`))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", "Bearer "+token)
		r, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer r.Body.Close()
		var rpc map[string]any
		_ = json.NewDecoder(r.Body).Decode(&rpc)
		content := rpc["result"].(map[string]any)["content"].([]any)
		var payload map[string]any
		_ = json.Unmarshal([]byte(content[0].(map[string]any)["text"].(string)), &payload)
		return payload
	}
	if payload := callHome(out["access_token"].(string)); payload["error_code"] != "insufficient_scope" {
		t.Fatalf("downscoped token allowed control: %v", payload)
	}
	status, refreshed := exchange(t, srv, url.Values{
		"grant_type":    {"refresh_token"},
		"refresh_token": {out["refresh_token"].(string)},
		"client_id":     {clientID},
		"scope":         {scopeFull},
	})
	if status != http.StatusOK || refreshed["scope"] != scopeRead {
		t.Fatalf("downscoped refresh: status %d %v, want %q", status, refreshed, scopeRead)
	}
	if payload := callHome(refreshed["access_token"].(string)); payload["error_code"] != "insufficient_scope" {
		t.Fatalf("refreshed downscoped token allowed control: %v", payload)
	}
}

func TestV1BrowserOAuth(t *testing.T) {
	for _, raw := range []string{"", scopeFull, scopeRead, scopeRead + " " + browserFull, browserFull} {
		scope, valid := (TokenRecord{Scope: raw}).grantedScope()
		if valid && storedGrants(scope).browser || raw == browserFull && valid {
			t.Errorf("legacy grant %q produced %q", raw, scope)
		}
	}
	a, clock, s := newTestApp(t)
	bridge := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action != "browser_authorize" || req.CallerID != "" || len(req.Params) != 1 {
			t.Error(req)
		}
		return map[string]any{"ok": true, "client_id": req.Params["client_id"], "locked": false}
	})
	a.localRPCURL = bridge.localRPCURL
	client := deviceClient(t, s, "none")
	deviceRequest(t, s, url.Values{"client_id": {client.ClientID}, "scope": {browserRead + " browser:admin"}}, 400)
	deviceRequest(t, s, url.Values{"client_id": {client.ClientID}, "scope": {browserRead}}, 400)
	poll, form := deviceRequest(t, s, url.Values{"client_id": {client.ClientID}, "scope": {browserControl}}, 200)
	page := verifyDevice(t, s, form, false, 200)
	if strings.Contains(page, `value="browser:read"`) || !strings.Contains(page, "reuse signed-in website sessions") || !strings.Contains(page, browserFull) || strings.Contains(page, scopeRead) {
		t.Fatal("browser consent does not identify the requested grant")
	}
	form.Set("pairing_code", testCode)
	form.Set("grant_scope", scopeFull)
	verifyDevice(t, s, form, true, 400)
	form.Set("grant_scope", browserFull)
	verifyDevice(t, s, form, true, 200)
	clock.t = clock.t.Add(deviceInterval)
	status, out := exchange(t, s, poll)
	if status != 200 || out["scope"] != browserFull {
		t.Fatal(status, out)
	}
	status, out = exchange(t, s, url.Values{"grant_type": {"refresh_token"}, "client_id": {client.ClientID}, "refresh_token": {out["refresh_token"].(string)}, "scope": {scopeFull}})
	if status != 200 || out["scope"] != browserFull {
		t.Fatal(status, out)
	}
}
