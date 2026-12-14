package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
)

func TestRequestedScope(t *testing.T) {
	cases := map[string]string{
		"":                             "",
		" \t":                          "",
		"phone:read phone:control":     scopeFull,
		"phone:control":                scopeFull,
		"phone:control phone:read":     scopeFull,
		"phone:read":                   scopeRead,
		"  phone:read  ":               scopeRead,
		"phone:read offline_access":    scopeRead,
		"openid profile":               "",
		"phone:read <b>phone:root</b>": scopeRead,
	}
	for raw, want := range cases {
		if got := requestedScope(raw); got != want {
			t.Errorf("requestedScope(%q) = %q, want %q", raw, got, want)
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

// A token approved for phone:read alone lists and reaches only the reading
// tools. Nothing that changes the phone gets as far as the bridge.
func TestReadOnlyScopeCannotControl(t *testing.T) {
	var sent atomic.Int32
	app := newBridgeApp(t, func(req bridgeRequest) any {
		sent.Add(1)
		return map[string]any{"action": req.Action}
	})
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
		"phone_click":              {"node_id": "n1"},
		"phone_type":               {"text": "hello"},
		"phone_scroll":             {"direction": "down"},
		"phone_global_action":      {"action": "home"},
		"phone_open_app":           {"package": "com.example"},
		"phone_open_url":           {"url": "https://example.com"},
		"phone_reply_notification": {"key": "k", "text": "ok"},
	}
	for name, spec := range toolActions {
		if !spec.mutating {
			continue
		}
		if _, ok := args[name]; !ok {
			t.Fatalf("no arguments for mutating tool %s; add them to this test", name)
		}
		before := sent.Load()
		text, isError := callTool(t, app, reader, name, args[name])
		out := decode(t, text)
		if !isError || out["error_code"] != "insufficient_scope" || out["outcome"] != outcomeNotSent {
			t.Errorf("%s with a read-only token: isError=%v %v, want not_sent insufficient_scope", name, isError, out)
		}
		if hint, _ := out["hint"].(string); !strings.Contains(hint, scopeControl) {
			t.Errorf("%s: hint %q does not say which scope is missing", name, hint)
		}
		if sent.Load() != before {
			t.Errorf("%s with a read-only token reached the phone", name)
		}
	}

	before := sent.Load()
	if text, isError := callTool(t, app, reader, "phone_status", map[string]any{}); isError {
		t.Errorf("phone_status with a read-only token failed: %s", text)
	}
	if text, isError := callTool(t, app, driver, "phone_open_url", args["phone_open_url"]); isError {
		t.Errorf("phone_open_url with a full token failed: %s", text)
	}
	if sent.Load() == before {
		t.Error("allowed calls did not reach the phone")
	}
}

// The scope travels from the consent form to the token and survives a refresh.
func TestScopeIsGrantedShownAndKept(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)

	issue := func(scope string, control bool) (access, refresh, granted string) {
		t.Helper()
		form, choice, _ := consentForm(t, srv, clientID, scope)
		if control {
			if choice == "" {
				t.Fatalf("no control choice for %q", scope)
			}
			form.Set("allow_control", choice)
		}
		form.Set("pairing_code", testCode)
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
			`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_global_action","arguments":{"action":"home"}}}`))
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

	access, refresh, granted := issue("phone:read unknown:thing", false)
	if granted != scopeRead {
		t.Fatalf("granted scope = %q, want %q", granted, scopeRead)
	}
	if status, out := click(access); status != http.StatusOK || out["error_code"] != "insufficient_scope" {
		t.Fatalf("read-only token: status %d %v, want insufficient_scope", status, out)
	}
	status, out := exchange(t, srv, url.Values{
		"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {clientID},
		"scope": {scopeFull}, // A refresh cannot expand an existing read-only grant.
	})
	refreshed, _ := out["access_token"].(string)
	if status != http.StatusOK || refreshed == "" || out["scope"] != scopeRead {
		t.Fatalf("refresh: status %d %v, want the same read-only scope", status, out)
	}
	if _, out := click(refreshed); out["error_code"] != "insufficient_scope" {
		t.Fatalf("refreshed read-only token gained control: %v", out)
	}

	for _, scope := range []string{"", "openid profile", scopeControl, scopeFull} {
		_, _, granted := issue(scope, false)
		if granted != scopeRead {
			t.Errorf("unchecked: scope %q granted %q, want read-only", scope, granted)
		}
		access, _, granted = issue(scope, true)
		if granted != scopeFull {
			t.Errorf("checked: scope %q granted %q, want control", scope, granted)
		}
		// An allowed call fails later because this test has no phone bridge.
		if _, out := click(access); out["error_code"] == "insufficient_scope" || out["error_code"] == nil {
			t.Errorf("scope %q: %v, want the call let through to the (absent) bridge", scope, out)
		}
	}
}

// Exercise the actual GET form and its permission choice before exchanging
// the authorization code. Unknown scopes must not be reflected in the page.
func consentForm(t *testing.T, srv *httptest.Server, clientID, scope string) (url.Values, string, string) {
	t.Helper()
	form := authorizeForm(clientID, "")
	form.Del("pairing_code")
	if scope == "" {
		form.Del("scope")
	} else {
		form.Set("scope", scope)
	}
	resp, err := http.Get(srv.URL + "/oauth/authorize?" + form.Encode())
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(resp.Body)
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("get consent page: %v, status %d", err, resp.StatusCode)
	}
	page := string(b)
	_, rest, ok := strings.Cut(page, `name="scope" value="`)
	if !ok {
		t.Fatal("missing request scope")
	}
	posted, _, _ := strings.Cut(rest, `"`)
	form.Set("scope", posted)
	_, rest, _ = strings.Cut(page, `name="allow_control" value="`)
	choice, _, _ := strings.Cut(rest, `"`)
	return form, choice, page
}

func TestConsentPagePermissionChoice(t *testing.T) {
	_, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	for _, scope := range []string{scopeRead, "phone:read offline_access"} {
		_, choice, page := consentForm(t, srv, clientID, scope)
		if choice != "" || !strings.Contains(page, "cannot tap") || strings.Contains(page, scopeControl) {
			t.Errorf("explicit read-only should not offer control for %q", scope)
		}
	}
	for _, scope := range []string{"", "openid profile", scopeControl, scopeFull + " <script>"} {
		form, choice, page := consentForm(t, srv, clientID, scope)
		if choice == "" || !strings.Contains(page, "Also allow phone control") || strings.Contains(page, "script") {
			t.Fatalf("missing or unsafe choice for %q", scope)
		}
		full := strings.Contains(scope, scopeControl)
		if strings.Contains(page, " checked") != full {
			t.Errorf("incorrect default for %q", scope)
		}
		// A retry must keep the user's choice, not reset to the client's request.
		if !full {
			form.Set("allow_control", choice)
		}
		form.Set("pairing_code", "000000")
		resp, retry := postAuthorize(t, srv, form)
		if resp.StatusCode != http.StatusUnauthorized || strings.Contains(retry, " checked") == full {
			t.Errorf("wrong selection on retry for %q", scope)
		}
	}
}

func TestControlChoiceBoundToRequest(t *testing.T) {
	app, _, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	form, choice, _ := consentForm(t, srv, clientID, "")
	form.Set("allow_control", choice)
	form.Set("pairing_code", testCode)
	for _, scope := range []string{scopeRead, scopeFull} {
		form.Set("scope", scope)
		resp, _ := postAuthorize(t, srv, form)
		if resp.StatusCode != http.StatusBadRequest {
			t.Errorf("accepted a choice for a different request: %d", resp.StatusCode)
		}
	}
	app.mu.Lock()
	defer app.mu.Unlock()
	if len(app.authCodes) != 0 {
		t.Fatal("issued a code for a mismatched selection")
	}
}

func TestRefreshKeepsLegacyScope(t *testing.T) {
	app, clock, srv := newTestApp(t)
	clientID := registerClient(t, srv, testRedirect)
	for _, original := range []string{"", "openid profile", scopeRead, scopeFull} {
		app.mu.Lock()
		_, refresh := app.issueTokensLocked(clientID, original, clock.now())
		app.mu.Unlock()
		status, out := exchange(t, srv, url.Values{
			"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {clientID},
		})
		access, _ := out["access_token"].(string)
		app.mu.Lock()
		rec, ok := app.state.Tokens[tokenHash(access)]
		app.mu.Unlock()
		if status != http.StatusOK || !ok || out["scope"] != original || rec.Scope != original {
			t.Errorf("refresh did not preserve stored scope %q", original)
		}
	}
}
