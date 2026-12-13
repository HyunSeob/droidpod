package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"testing"
)

func TestNormalizeScope(t *testing.T) {
	cases := map[string]string{
		"":                          scopeFull,
		"pc:read pc:control":        scopeFull,
		"pc:control":                scopeFull,
		"pc:control pc:read":        scopeFull,
		"pc:read":                   scopeRead,
		"  pc:read  ":               scopeRead,
		"pc:read offline_access":    scopeRead,
		"openid profile":            scopeFull,
		"pc:read <b>phone:root</b>": scopeRead,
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

// A token approved for pc:read alone lists and reaches only the reading
// tools. Nothing that changes the PC gets as far as the backend.
func TestReadOnlyScopeCannotControl(t *testing.T) {
	app := newApp(t.TempDir())
	reader := withCaller(context.Background(), rpcCaller{ClientID: "client_r", ClientName: "Reader", Scope: scopeRead})
	driver := withCaller(context.Background(), rpcCaller{ClientID: "client_d", ClientName: "Driver", Scope: scopeFull})

	list := func(ctx context.Context) map[string]bool {
		resp := app.handleRPC(ctx, map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
		names := map[string]bool{}
		for _, tool := range resp["result"].(map[string]any)["tools"].([]map[string]any) {
			names[tool["name"].(string)] = true
		}
		return names
	}
	readerTools, driverTools := list(reader), list(driver)
	if len(driverTools) != len(toolActions) {
		t.Fatalf("a full token lists %d tools, want %d", len(driverTools), len(toolActions))
	}
	for name, spec := range toolActions {
		if readerTools[name] == spec.mutating {
			t.Errorf("read-only tools/list: %s listed=%v, mutating=%v", name, readerTools[name], spec.mutating)
		}
	}

	args := map[string]map[string]any{
		"pc_click":    {"x": 1.0, "y": 2.0},
		"pc_type":     {"text": "hello"},
		"pc_key":      {"key": "enter"},
		"pc_scroll":   {"direction": "down"},
		"pc_open_app": {"app": "notepad"},
		"pc_open_url": {"url": "https://example.com"},
	}
	for name, spec := range toolActions {
		if !spec.mutating {
			continue
		}
		if _, ok := args[name]; !ok {
			t.Fatalf("no arguments for mutating tool %s; add them to this test", name)
		}
		text, isError := callTool(t, app, reader, name, args[name])
		out := decode(t, text)
		if !isError || out["error_code"] != "insufficient_scope" || out["outcome"] != outcomeNotSent {
			t.Errorf("%s with a read-only token: isError=%v %v, want not_sent insufficient_scope", name, isError, out)
		}
		if hint, _ := out["hint"].(string); !strings.Contains(hint, scopeControl) {
			t.Errorf("%s: hint %q does not say which scope is missing", name, hint)
		}
	}
	if len(app.lastActionsSnapshot()) != 0 {
		t.Errorf("read-only calls reached the backend: %v", app.lastActionsSnapshot())
	}

	if text, isError := callTool(t, app, reader, "pc_status", map[string]any{}); isError {
		t.Errorf("pc_status with a read-only token failed: %s", text)
	}
	if text, isError := callTool(t, app, driver, "pc_status", map[string]any{}); isError {
		t.Errorf("pc_status with a full token failed: %s", text)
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
			`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"pc_click","arguments":{"x":1,"y":2}}}`))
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

	access, refresh, granted := issue("pc:read unknown:thing")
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
	// full access. The desktop backend is a stub in this test, so a call
	// that is let through fails later, with another code.
	for _, scope := range []string{"", "pc:read pc:control"} {
		access, _, granted := issue(scope)
		if granted != scopeFull {
			t.Errorf("scope %q granted %q, want %q", scope, granted, scopeFull)
		}
		if _, out := click(access); out["error_code"] == "insufficient_scope" || out["error_code"] == nil {
			t.Errorf("scope %q: %v, want the call let through to the backend", scope, out)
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
	readOnly := page("pc:read")
	if !strings.Contains(readOnly, "cannot click") || strings.Contains(readOnly, "pc:control") {
		t.Errorf("read-only consent page does not describe a read-only grant:\n%s", readOnly)
	}
	full := page("pc:read pc:control <script>")
	if !strings.Contains(full, "see the screen and control the mouse and keyboard") || strings.Contains(full, "script") {
		t.Errorf("full consent page is wrong or shows an unknown scope:\n%s", full)
	}
}
