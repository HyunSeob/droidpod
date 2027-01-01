package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// newUpdateApp is an App whose phone adds notice() to every answer.
func newUpdateApp(t *testing.T, notice func() any, handle func(req bridgeRequest) any) (*App, *fakeClock) {
	t.Helper()
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		body, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(body, &req)
		out := map[string]any{"ok": true, "result": handle(req)}
		if n := notice(); n != nil {
			out["update_notice"] = n
		}
		_ = json.NewEncoder(w).Encode(out)
	})
	t.Cleanup(bridge.Close)
	app := newApp(t.TempDir(), bridge.URL, "secret")
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	app.now = clock.now
	return app, clock
}

func clientContext(id string) context.Context {
	return withCaller(context.Background(), rpcCaller{ClientID: id, ClientName: id})
}

func TestClientsHearAboutANewVersionOnceADay(t *testing.T) {
	var notice any
	fail := false
	app, clock := newUpdateApp(t, func() any { return notice }, func(req bridgeRequest) any {
		if fail {
			return map[string]any{"outcome": "not_sent", "error_code": "no_match"}
		}
		return map[string]any{"apps": []any{}}
	})
	a, b := clientContext("a"), clientContext("b")
	noted := func(ctx context.Context, tool string) bool {
		t.Helper()
		text, _ := callTool(t, app, ctx, tool, func() map[string]any {
			if tool == "screenshot" {
				return phoneTarget()
			}
			return nil
		}())
		first := strings.SplitN(text, "\n", 2)[0]
		decode(t, first) // the result itself stays as it was
		return strings.Contains(text, "0.8.0")
	}

	if noted(a, "screenshot") {
		t.Fatal("a notice without a new version")
	}
	notice = map[string]any{"current": "0.7.19", "latest": "0.8.0", "blocked_by": ""}
	fail = true
	if noted(a, "screenshot") {
		t.Error("a failed call carried the notice")
	}
	fail = false
	if noted(a, "status") {
		t.Error("status carried the notice next to its update field")
	}
	if !noted(a, "screenshot") {
		t.Fatal("the client was not told")
	}
	if noted(a, "screenshot") {
		t.Error("the client was told twice in a row")
	}
	app.lease.clear()
	if !noted(b, "screenshot") {
		t.Error("another client was not told")
	}
	clock.t = clock.t.Add(updateNoticeEvery + time.Second)
	if !noted(a, "screenshot") {
		t.Error("the client was not told again a day later")
	}
	notice = map[string]any{"current": "0.7.19", "latest": "0.9.0", "blocked_by": ""}
	if text, _ := callTool(t, app, a, "screenshot", phoneTarget()); !strings.Contains(text, "0.9.0") {
		t.Error("a still newer version was not announced")
	}
	// The app stops sending it once the update is in or the owner switches agent updates off.
	notice = nil
	clock.t = clock.t.Add(updateNoticeEvery + time.Second)
	if text, _ := callTool(t, app, a, "screenshot", phoneTarget()); strings.Contains(text, "0.9.0") {
		t.Error("the notice outlived its cause")
	}
}

func TestUpdateNoticeSaysWhatTheClientCanDo(t *testing.T) {
	blocked := ""
	latest := "0.8.0"
	app, _ := newUpdateApp(t, func() any {
		return map[string]any{"current": "0.7.19", "latest": latest, "blocked_by": blocked}
	}, func(bridgeRequest) any { return map[string]any{} })

	driver, _ := callTool(t, app, clientContext("driver"), "screenshot", phoneTarget())
	for _, want := range []string{
		"https://github.com/HyunSeob/droidpod/releases/tag/v0.8.0",
		"Check status.update first",
		"recommend updating",
		"once they approve",
		"Do not call update without user approval",
	} {
		if !strings.Contains(driver, want) {
			t.Errorf("unblocked notice missing %q: %s", want, driver)
		}
	}
	app.lease.clear()

	blocked = "update_permission_missing"
	waiting, _ := callTool(t, app, clientContext("waiting"), "screenshot", phoneTarget())
	for _, want := range []string{
		"https://github.com/HyunSeob/droidpod/releases/tag/v0.8.0",
		"Check status.update first",
		"recommend updating",
		errorHints[blocked],
		"Wait for the user's approval",
	} {
		if !strings.Contains(waiting, want) {
			t.Errorf("permission_missing notice missing %q: %s", want, waiting)
		}
	}
	app.lease.clear()

	blocked = "update_agents_off"
	agentsOff, _ := callTool(t, app, clientContext("agents-off"), "screenshot", phoneTarget())
	if !strings.Contains(agentsOff, errorHints[blocked]) || !strings.Contains(agentsOff, "Do not call update.") {
		t.Errorf("agents_off notice unexpected: %s", agentsOff)
	}
	app.lease.clear()

	blocked = ""
	latest = "0.8.0/../../evil"
	malformed, _ := callTool(t, app, clientContext("malformed"), "screenshot", phoneTarget())
	if strings.Contains(malformed, "github.com") || strings.Contains(malformed, "evil") {
		t.Errorf("malformed version leaked into notice or URL: %s", malformed)
	}
	if !strings.Contains(malformed, "a newer DroidPod version is out") {
		t.Errorf("malformed version notice missing safe fallback prose: %s", malformed)
	}
	app.lease.clear()

	// update tool itself never gets an update notice appended.
	latest = "0.8.0"
	upd, _ := callTool(t, app, clientContext("updater"), "update", map[string]any{})
	if strings.Contains(upd, "DroidPod update available") {
		t.Errorf("update tool carried the update notice: %s", upd)
	}
}

func TestReleaseURLStrictSemver(t *testing.T) {
	for _, valid := range []string{"0.0.0", "0.8.0", "1.3.1", "12.345.6789"} {
		want := "https://github.com/HyunSeob/droidpod/releases/tag/v" + valid
		if got := releaseURL(valid); got != want {
			t.Errorf("releaseURL(%q) = %q, want %q", valid, got, want)
		}
	}
	for _, bad := range []string{
		"",
		"v1.3.1",
		"01.2.3",
		"1.02.3",
		"1.2.03",
		"1.2",
		"1.2.3.4",
		"1.2.3-rc1",
		"1.2.3+build",
		"1.2.3?foo=bar",
		"1.2.3#frag",
		"1.2.3/../../evil",
		" 1.2.3",
		"1.2.3\n",
		"1234567.0.0",
	} {
		if got := releaseURL(bad); got != "" {
			t.Errorf("releaseURL(%q) = %q, want empty", bad, got)
		}
	}
}

func TestStatusUpdateEnrichment(t *testing.T) {
	runStatus := func(t *testing.T, update map[string]any) map[string]any {
		t.Helper()
		app := newBridgeApp(t, func(req bridgeRequest) any {
			return map[string]any{"update": update}
		})
		text, isError := callTool(t, app, clientContext("a"), "status", nil)
		if isError {
			t.Fatalf("status failed: %s", text)
		}
		m := decode(t, text)
		u, _ := m["update"].(map[string]any)
		if u == nil {
			t.Fatalf("status missing update object: %s", text)
		}
		return u
	}

	t.Run("up to date idle adds no release_url or hint", func(t *testing.T) {
		u := runStatus(t, map[string]any{"current": "1.3.1", "available": false, "state": "idle"})
		if _, ok := u["release_url"]; ok {
			t.Errorf("unexpected release_url: %v", u)
		}
		if _, ok := u["hint"]; ok {
			t.Errorf("unexpected hint: %v", u)
		}
	})

	t.Run("available update adds canonical release_url and approval-gated hint", func(t *testing.T) {
		u := runStatus(t, map[string]any{"current": "1.3.1", "available": true, "latest": "1.4.0", "state": "idle"})
		if u["release_url"] != "https://github.com/HyunSeob/droidpod/releases/tag/v1.4.0" {
			t.Errorf("release_url = %v", u["release_url"])
		}
		hint, _ := u["hint"].(string)
		for _, want := range []string{"Recommend updating", "release_url", "Do not call update without user approval", "status.update.current", "skill"} {
			if !strings.Contains(hint, want) {
				t.Errorf("hint missing %q: %s", want, hint)
			}
		}
	})

	t.Run("invalid semver latest omits release_url, strips stale URL, and avoids release_url wording", func(t *testing.T) {
		u := runStatus(t, map[string]any{
			"current":     "1.3.1",
			"available":   true,
			"latest":      "1.4.0-rc1",
			"release_url": "https://evil.example/fake",
			"state":       "idle",
		})
		if _, ok := u["release_url"]; ok {
			t.Errorf("expected no release_url for non-semver latest, got %v", u["release_url"])
		}
		hint, _ := u["hint"].(string)
		if hint == "" {
			t.Error("expected hint even without release_url")
		}
		if strings.Contains(hint, "release_url") {
			t.Errorf("hint should not refer to absent release_url: %s", hint)
		}
	})

	t.Run("stale release_url is stripped when up to date", func(t *testing.T) {
		u := runStatus(t, map[string]any{
			"current":     "1.3.1",
			"available":   false,
			"release_url": "https://evil.example/stale",
			"state":       "idle",
		})
		if _, ok := u["release_url"]; ok {
			t.Errorf("expected stale release_url to be stripped, got %v", u["release_url"])
		}
	})

	t.Run("blockers", func(t *testing.T) {
		cases := []struct {
			blocked string
			wants   []string
		}{
			{"update_permission_missing", []string{"Settings > Updates", "Allow", "approval"}},
			{"update_agents_off", []string{"turned off", "do not call update"}},
			{"update_not_official", []string{"official release key", "do not call update"}},
		}
		for _, tc := range cases {
			u := runStatus(t, map[string]any{
				"current": "1.3.1", "available": true, "latest": "1.4.0",
				"state": "idle", "blocked_by": tc.blocked,
			})
			if u["release_url"] != "https://github.com/HyunSeob/droidpod/releases/tag/v1.4.0" {
				t.Errorf("%s: release_url = %v", tc.blocked, u["release_url"])
			}
			hint, _ := u["hint"].(string)
			for _, want := range tc.wants {
				if !strings.Contains(hint, want) {
					t.Errorf("%s: hint missing %q: %s", tc.blocked, want, hint)
				}
			}
		}
	})

	t.Run("active states", func(t *testing.T) {
		cases := []struct {
			state string
			want  string
		}{
			{"downloading", "downloading"},
			{"installing", "installing"},
			{"waiting_for_confirmation", "confirm"},
		}
		for _, tc := range cases {
			u := runStatus(t, map[string]any{
				"current": "1.3.1", "available": true, "latest": "1.4.0", "state": tc.state,
			})
			if u["release_url"] != "https://github.com/HyunSeob/droidpod/releases/tag/v1.4.0" {
				t.Errorf("%s: release_url = %v", tc.state, u["release_url"])
			}
			hint, _ := u["hint"].(string)
			if !strings.Contains(hint, tc.want) {
				t.Errorf("%s: hint missing %q: %s", tc.state, tc.want, hint)
			}
		}

		// Owner-started update waiting for confirmation while agent updates are off must not suggest calling update.
		u := runStatus(t, map[string]any{
			"current": "1.3.1", "available": true, "latest": "1.4.0",
			"state": "waiting_for_confirmation", "blocked_by": "update_agents_off",
		})
		hint, _ := u["hint"].(string)
		if !strings.Contains(hint, "Ask the user to confirm on the phone") || !strings.Contains(hint, "do not call update") || strings.Contains(hint, "Calling update again") {
			t.Errorf("waiting_for_confirmation + update_agents_off hint = %q", hint)
		}
	})

	t.Run("error codes", func(t *testing.T) {
		for _, code := range []string{
			"update_download_failed",
			"update_no_apk",
			"update_verify_failed",
			"update_storage_full",
			"update_declined",
			"update_cancelled",
			"update_install_failed",
			"update_unknown_custom",
		} {
			u := runStatus(t, map[string]any{
				"current": "1.3.1", "available": true, "latest": "1.4.0",
				"state": "idle", "error_code": code,
			})
			hint, _ := u["hint"].(string)
			if hint == "" {
				t.Errorf("%s: missing hint", code)
			}
		}

		// error_code combined with blocked_by surfaces both for owner-only blockers.
		u := runStatus(t, map[string]any{
			"current": "1.3.1", "available": true, "latest": "1.4.0",
			"state": "idle", "error_code": "update_cancelled", "blocked_by": "update_agents_off",
		})
		hint, _ := u["hint"].(string)
		if !strings.Contains(hint, "cancelled") || !strings.Contains(hint, "turned off") {
			t.Errorf("combined error_code + blocked_by hint = %q", hint)
		}

		// Declined or cancelled attempts take precedence over permission_missing recommendations.
		for _, tc := range []struct {
			code string
			want string
		}{
			{"update_declined", "Do not retry"},
			{"update_cancelled", "Do not start"},
		} {
			u := runStatus(t, map[string]any{
				"current": "1.3.1", "available": true, "latest": "1.4.0",
				"state": "idle", "error_code": tc.code, "blocked_by": "update_permission_missing",
			})
			hint, _ := u["hint"].(string)
			if !strings.Contains(hint, tc.want) || strings.Contains(hint, "Recommend updating") {
				t.Errorf("%s + update_permission_missing hint = %q", tc.code, hint)
			}
		}
	})
}

// TestUpdateRecommendationOverHTTPMCP exercises the real OAuth-authenticated
// HTTPS /mcp endpoint end-to-end: initialize, tools/list, resources/read,
// status.update enrichment, and once-per-day proactive update_notice delivery.
func TestUpdateRecommendationOverHTTPMCP(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		body, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(body, &req)
		var res any
		switch req.Action {
		case "status":
			res = map[string]any{
				"update": map[string]any{
					"current":   "1.3.1",
					"available": true,
					"latest":    "1.4.0",
					"state":     "idle",
				},
			}
		case "screenshot":
			res = map[string]any{
				"mime_type": "image/jpeg", "base64": "QUJD",
				"screen_width": 1080, "screen_height": 2400,
				"image_width": 540, "image_height": 1200,
			}
		default:
			res = map[string]any{}
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":     true,
			"result": res,
			"update_notice": map[string]any{
				"current":    "1.3.1",
				"latest":     "1.4.0",
				"blocked_by": "",
			},
		})
	})
	defer bridge.Close()

	app := newApp(t.TempDir(), bridge.URL, "secret")
	app.pairingCode = func() (string, error) { return testCode, nil }
	auth := httptest.NewServer(app)
	defer auth.Close()
	token, _ := issueToken(t, auth, registerClient(t, auth, testRedirect))
	client, base, _ := testTransport(t, app, true)

	rpc := func(payload string) map[string]any {
		t.Helper()
		req, err := http.NewRequest(http.MethodPost, base+"/mcp", strings.NewReader(payload))
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Accept", "application/json, text/event-stream")
		resp, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			raw, _ := io.ReadAll(resp.Body)
			t.Fatalf("HTTP %d: %s", resp.StatusCode, raw)
		}
		var out map[string]any
		if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
			t.Fatal(err)
		}
		return out
	}

	// 1. initialize carries approval-gated update recommendation instructions.
	initResp := rpc(`{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}`)
	instr, _ := initResp["result"].(map[string]any)["instructions"].(string)
	if !strings.Contains(instr, "release_url") || !strings.Contains(instr, "approval") {
		t.Fatalf("initialize instructions missing update flow: %s", instr)
	}

	// 2. tools/list exposes the approval-gated argument-free update tool.
	toolsResp := rpc(`{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}`)
	tools := toolsResp["result"].(map[string]any)["tools"].([]any)
	foundUpdate := false
	for _, rawTool := range tools {
		toolObj := rawTool.(map[string]any)
		if toolObj["name"] != "update" {
			continue
		}
		foundUpdate = true
		desc, _ := toolObj["description"].(string)
		if !strings.Contains(desc, "user approval") {
			t.Fatalf("update tool description missing approval wording: %s", desc)
		}
		inSchema := toolObj["inputSchema"].(map[string]any)
		props := inSchema["properties"].(map[string]any)
		if len(props) != 0 || inSchema["additionalProperties"] != false {
			t.Fatalf("update tool inputSchema is not argument-free: %v", inSchema)
		}
	}
	if !foundUpdate {
		t.Fatal("tools/list missing update tool")
	}

	// 3. resources/read droidpod://guide/ops exposes the recommend -> approve -> refresh flow.
	opsResp := rpc(`{"jsonrpc":"2.0","id":3,"method":"resources/read","params":{"uri":"droidpod://guide/ops"}}`)
	contents := opsResp["result"].(map[string]any)["contents"].([]any)
	opsText, _ := contents[0].(map[string]any)["text"].(string)
	if !strings.Contains(opsText, "metadata.version") || !strings.Contains(opsText, "Never call `update` without user approval") {
		t.Fatalf("droidpod://guide/ops missing expected guidance: %s", opsText)
	}

	// 4. status returns enriched status.update with release_url and hint, without appending extra notice block.
	statusResp := rpc(`{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"status","arguments":{}}}`)
	statusContent := statusResp["result"].(map[string]any)["content"].([]any)
	if len(statusContent) != 1 {
		t.Fatalf("status returned %d content blocks, want 1", len(statusContent))
	}
	statusBody := decode(t, statusContent[0].(map[string]any)["text"].(string))
	upd := statusBody["update"].(map[string]any)
	if upd["release_url"] != "https://github.com/HyunSeob/droidpod/releases/tag/v1.4.0" {
		t.Fatalf("status.update.release_url = %v", upd["release_url"])
	}
	if hint, _ := upd["hint"].(string); !strings.Contains(hint, "Recommend updating") {
		t.Fatalf("status.update.hint = %q", hint)
	}

	// 5. First non-status tool call receives proactive update_notice with release URL and approval gate.
	shot1 := rpc(`{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"screenshot","arguments":{"target":"phone"}}}`)
	c1 := shot1["result"].(map[string]any)["content"].([]any)
	if len(c1) != 3 {
		t.Fatalf("first screenshot returned %d content blocks, want 3 (image + meta + update notice)", len(c1))
	}
	noticeText, _ := c1[2].(map[string]any)["text"].(string)
	for _, want := range []string{
		"https://github.com/HyunSeob/droidpod/releases/tag/v1.4.0",
		"Check status.update first",
		"recommend updating",
		"Do not call update without user approval",
	} {
		if !strings.Contains(noticeText, want) {
			t.Errorf("HTTP MCP update notice missing %q: %s", want, noticeText)
		}
	}

	// 6. Second call on the same day does not repeat the notice.
	shot2 := rpc(`{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"screenshot","arguments":{"target":"phone"}}}`)
	c2 := shot2["result"].(map[string]any)["content"].([]any)
	if len(c2) != 2 {
		t.Fatalf("second screenshot returned %d content blocks, want 2 (no duplicate notice)", len(c2))
	}
}

func TestUpdateToolTakesNoArguments(t *testing.T) {
	calls := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		calls++
		if req.Action != "update" {
			t.Errorf("action %q, want update", req.Action)
		}
		return map[string]any{"outcome": "sent", "from": "0.7.19", "to": "0.8.0", "state": "downloading"}
	})
	ctx := clientContext("a")
	for _, args := range []map[string]any{{"url": "https://example.com/x.apk"}, {"version": "0.1.0"}, {"force": true}} {
		text, isError := callTool(t, app, ctx, "update", args)
		if !isError || decode(t, text)["error_code"] != "invalid_args" {
			t.Errorf("update(%v) = %s, want invalid_args", args, text)
		}
	}
	if calls != 0 {
		t.Fatalf("a refused call reached the phone %d times", calls)
	}
	text, isError := callTool(t, app, ctx, "update", map[string]any{})
	if isError || decode(t, text)["to"] != "0.8.0" || calls != 1 {
		t.Errorf("update = %s (isError=%v, calls=%d)", text, isError, calls)
	}
}

func TestUpdateWaitsForTheClientThatUsesThePhone(t *testing.T) {
	app := newBridgeApp(t, func(bridgeRequest) any { return map[string]any{"outcome": "sent"} })
	if text, isError := callTool(t, app, clientContext("busy"), "run", phoneRun(`phone.click("OK")`)); isError {
		t.Fatal(text)
	}
	text, _ := callTool(t, app, clientContext("other"), "update", map[string]any{})
	if decode(t, text)["error_code"] != "busy" {
		t.Errorf("an update may start while another client uses the phone: %s", text)
	}
}

func TestUpdateCodesReachTheActivityLog(t *testing.T) {
	for _, code := range []string{"update_running", "update_check_failed", "update_permission_missing", "update_agents_off", "update_not_official"} {
		if errorHints[code] == "" || !activityCodes[code] {
			t.Errorf("%s: hint=%q, in the activity log: %v", code, errorHints[code], activityCodes[code])
		}
	}
}
