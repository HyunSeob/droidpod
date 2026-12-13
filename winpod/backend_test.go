package main

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

// Every advertised tool must have a spec, and vice versa; the read-only
// list must contain exactly the non-mutating tools.
func TestToolListMatchesSpecs(t *testing.T) {
	if len(mcpTools) != len(toolActions) {
		t.Fatalf("mcpTools has %d entries, toolActions %d", len(mcpTools), len(toolActions))
	}
	for _, tool := range mcpTools {
		name, _ := tool["name"].(string)
		if _, ok := toolActions[name]; !ok {
			t.Errorf("tool %q has no spec", name)
		}
		if !strings.HasPrefix(name, "pc_") {
			t.Errorf("tool %q is not pc_-prefixed", name)
		}
	}
	for _, tool := range readOnlyTools() {
		name, _ := tool["name"].(string)
		if toolActions[name].mutating {
			t.Errorf("read-only list contains mutating tool %q", name)
		}
	}
}

// A read-only token must never reach a mutating tool, even by calling it
// directly without listing it first.
func TestReadOnlyTokenCannotControl(t *testing.T) {
	app := newApp(t.TempDir())
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", Scope: scopeRead})
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": "pc_click", "arguments": map[string]any{"x": 1.0, "y": 2.0}},
	})
	text := resp["result"].(map[string]any)["content"].([]map[string]any)[0]["text"].(string)
	if !strings.Contains(text, "insufficient_scope") || !strings.Contains(text, outcomeNotSent) {
		t.Fatalf("read-only pc_click was not refused as not_sent/insufficient_scope: %s", text)
	}
}

// Invalid arguments are rejected before delivery, on any platform.
func TestBackendRejectsBadArgs(t *testing.T) {
	app := newApp(t.TempDir())
	cases := []struct {
		action string
		args   map[string]any
	}{
		{"click", map[string]any{}},
		{"type", map[string]any{}},
		{"key", map[string]any{}},
		{"open_app", map[string]any{}},
		{"open_url", map[string]any{"url": "file:///etc/passwd"}},
		{"nonsense", nil},
	}
	for _, c := range cases {
		_, err := app.callBackend(context.Background(), c.action, c.args, rpcCaller{})
		be, ok := err.(*backendError)
		if !ok || be.Outcome != outcomeNotSent {
			t.Errorf("%s %v: want not_sent backendError, got %v", c.action, c.args, err)
		}
	}
}

// pc_status answers on any platform and carries the fields agents rely on.
func TestBackendStatusShape(t *testing.T) {
	app := newApp(t.TempDir())
	raw, err := app.callBackend(context.Background(), "status", nil, rpcCaller{})
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatal(err)
	}
	for _, key := range []string{"hostname", "os", "screen_size", "is_locked", "last_actions", "network_mode"} {
		if _, ok := m[key]; !ok {
			t.Errorf("pc_status missing %q: %s", key, raw)
		}
	}
}

// pc_wait times out honestly when nothing matches.
func TestBackendWaitTimeout(t *testing.T) {
	app := newApp(t.TempDir())
	start := time.Now()
	raw, err := app.callBackend(context.Background(), "wait",
		map[string]any{"text": "no-such-window-title-xyz", "timeout_ms": 300.0}, rpcCaller{})
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	_ = json.Unmarshal(raw, &m)
	if m["matched"] != false || m["budget_exhausted"] != true {
		t.Fatalf("wait should report unmatched timeout: %s", raw)
	}
	if time.Since(start) < 300*time.Millisecond {
		t.Fatalf("wait returned before its timeout")
	}
}

// The pairing code rotates: the old code stops working immediately.
func TestPairingCodeRotation(t *testing.T) {
	app := newApp(t.TempDir())
	app.rotatePairingCode("test")
	first, err := app.currentPairingCode()
	if err != nil || !isSixDigits(first) {
		t.Fatalf("bad first code %q err %v", first, err)
	}
	if res, _ := app.checkPairingCode(first); res != pairingOK {
		t.Fatalf("current code rejected: %v", res)
	}
	app.rotatePairingCode("test")
	second, _ := app.currentPairingCode()
	if second == first {
		t.Skip("rotation produced the same code by chance")
	}
	if res, _ := app.checkPairingCode(first); res == pairingOK {
		t.Fatal("old pairing code still works after rotation")
	}
}

// Revoke-all and pause keep their DroidPod meaning without the app.
func TestRevokeAllAndPause(t *testing.T) {
	app := newApp(t.TempDir())
	app.mu.Lock()
	app.state.Clients["c1"] = OAuthClient{ClientID: "c1", ClientName: "Agent"}
	app.state.Tokens[tokenHash("secret-token")] = TokenRecord{ClientID: "c1", Scope: scopeFull}
	_ = app.saveStateLocked()
	app.mu.Unlock()

	clients, tokens, err := app.revokeAll()
	if err != nil || clients != 1 || tokens != 1 {
		t.Fatalf("revokeAll = %d clients %d tokens err %v", clients, tokens, err)
	}
	if len(app.state.Tokens) != 0 || len(app.state.Clients) != 0 {
		t.Fatal("revokeAll left state behind")
	}

	app.setPaused(true)
	if !app.isPaused() {
		t.Fatal("pause did not stick")
	}
	app.setPaused(false)
	if app.isPaused() {
		t.Fatal("resume did not stick")
	}
}

// callTool runs one MCP tools/call in-process and returns its text and
// isError flag.
func callTool(t *testing.T, app *App, ctx context.Context, name string, args map[string]any) (string, bool) {
	t.Helper()
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": name, "arguments": args},
	})
	result, _ := resp["result"].(map[string]any)
	if result == nil {
		t.Fatalf("%s: no result in %v", name, resp)
	}
	content, _ := result["content"].([]map[string]any)
	if len(content) == 0 {
		t.Fatalf("%s: empty content in %v", name, resp)
	}
	text, _ := content[0]["text"].(string)
	isError, _ := result["isError"].(bool)
	return text, isError
}

func decode(t *testing.T, text string) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal([]byte(text), &m); err != nil {
		t.Fatalf("decode %q: %v", text, err)
	}
	return m
}
