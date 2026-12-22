package main

import (
	"context"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func takeTestApp(t *testing.T, phone func(bridgeRequest) any) *App {
	t.Helper()
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if strings.HasPrefix(req.Action, "take_") && req.CallerID != "" {
			t.Error("owner RPC carries agent metadata")
		}
		if phone != nil {
			if resp := phone(req); resp != nil {
				return resp
			}
		}
		switch req.Action {
		case "take_begin", "take_end":
			return map[string]bool{"ok": true}
		case "take_frame":
			return map[string]any{"base64": "ownerPixels", "screenshot_id": "current", "image_width": 360, "image_height": 720}
		case "take_input":
			return map[string]string{"outcome": "sent"}
		}
		t.Errorf("unexpected bridge action %s", req.Action)
		return nil
	})
	app.publicBase = "https://phone.example.com"
	for _, name := range []string{"owner", "second"} {
		app.state.OwnerSessions[name] = OwnerSessionRecord{ExpiresAt: app.now().Add(time.Hour).UnixMilli()}
	}
	app.state.Clients["agent"] = OAuthClient{ClientID: "agent", ClientName: "Pickle"}
	app.state.Tokens[tokenHash("example")] = TokenRecord{ClientID: "agent", Scope: scopeFull}
	return app
}

func takeDo(t *testing.T, a *App, op string, m takeMessage, want string) any {
	t.Helper()
	data, code := a.takeOperation(context.Background(), op, "owner", m)
	if code != want {
		t.Fatalf("%s: got %q want %q", op, code, want)
	}
	return data
}

func takeClaim(t *testing.T, a *App, request string) takeMessage {
	t.Helper()
	m := takeDo(t, a, "claim", takeMessage{Request: request}, "").(map[string]string)
	if m["session"] == "" {
		t.Fatal("missing session")
	}
	return takeMessage{Session: m["session"]}
}

func takeLink(t *testing.T, a *App) string {
	t.Helper()
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "agent", ClientName: "Pickle", Scope: scopeFull})
	text, failed := callTool(t, a, ctx, "phone_request_control", nil)
	if failed {
		t.Fatal(text)
	}
	url := decode(t, text)["url"].(string)
	key, ok := strings.CutPrefix(url, a.publicBase+"/take#")
	if !ok || key == "" || a.take.blocked() {
		t.Fatal("invalid invitation or premature block")
	}
	return key
}

func TestTakeInvitationAndControl(t *testing.T) {
	var inputs atomic.Int32
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_input" {
			inputs.Add(1)
			return map[string]string{"outcome": "unknown", "error_code": "gesture_timeout"}
		}
		return nil
	})
	key := takeLink(t, a)
	for _, method := range []string{"GET", "POST"} {
		r := httptest.NewRequest(method, a.publicBase+"/take/api/claim", strings.NewReader(`{"request":"`+key+`"}`))
		r.Header.Set("Origin", a.publicBase)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Authorization", "Bearer example")
		w := httptest.NewRecorder()
		a.ServeHTTP(w, r)
		if w.Code < 400 || a.take.blocked() || w.Header().Get("Access-Control-Allow-Origin") != "" {
			t.Fatal("claim without owner")
		}
	}
	takeDo(t, a, "claim", takeMessage{Request: "expired"}, "request_expired")
	view := takeClaim(t, a, key)
	takeDo(t, a, "claim", takeMessage{}, "busy")
	if _, code := a.takeOperation(context.Background(), "frame", "second", view); code != "disconnected" {
		t.Fatal("second owner could view")
	}
	if takeDo(t, a, "frame", view, "").(*takeFrame).Image != "ownerPixels" {
		t.Fatal("no frame")
	}
	view.ScreenshotID = "current"
	if next := takeDo(t, a, "frame", view, "").(*takeFrame); !next.Unchanged || next.Image != "" {
		t.Fatal("repeated identical pixels")
	}
	view.Action = "tap"
	view.Seq = 1
	takeDo(t, a, "input", view, "unknown")
	takeDo(t, a, "input", view, "stale_input")
	if inputs.Load() != 1 {
		t.Fatal("duplicate input")
	}
	takeDo(t, a, "disconnect", view, "")
	takeDo(t, a, "frame", view, "disconnected")
	next := takeClaim(t, a, key)
	takeDo(t, a, "release", view, "disconnected")
	if next.Session == view.Session || !a.controlStatus().TakeBlocked {
		t.Fatal("failed to freeze")
	}
	takeDo(t, a, "release", next, "")
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	if s := a.lease.snapshot("agent"); s == nil || !*s.Mine || a.take.blocked() {
		t.Fatal("lease not returned")
	}
}

func TestTakeBlocksEveryClientAndNotification(t *testing.T) {
	a := takeTestApp(t, nil)
	epoch := a.take.epoch.Load()
	view := takeClaim(t, a, "")
	for _, id := range []string{"agent", "other"} {
		ctx := withCaller(context.Background(), rpcCaller{ClientID: id})
		for name := range toolActions {
			text, bad := callTool(t, a, ctx, name, nil)
			if name == "phone_status" {
				if bad || decode(t, text)["owner_control"] != true {
					t.Errorf("unsafe status %s", text)
				}
			} else if !bad || !strings.Contains(text, "owner_control") {
				t.Fatalf("%s not blocked: %s", name, text)
			}
		}
	}
	for _, p := range []string{"/health", "/files", "/files/abc"} {
		method := "GET"
		if p == "/files" {
			method = "POST"
		}
		r := httptest.NewRequest(method, a.publicBase+p, nil)
		r.Header.Set("Authorization", "Bearer example")
		w := httptest.NewRecorder()
		a.ServeHTTP(w, r)
		if !strings.Contains(w.Body.String(), "owner_control") {
			t.Errorf("unexpected %s: %s", p, w.Body)
		}
	}
	ctl := newControlServer(t, a)
	status, _ := control(t, ctl, "secret", "POST", "/control/webhook", `{"event":"notification","url":"https://example.com","notification":{"text":"hidden","package":"test"}}`)
	if status != 409 {
		t.Fatal("webhook not blocked", status)
	}
	takeDo(t, a, "release", view, "")
	if a.take.enter(epoch) {
		t.Fatal("old request admitted after return")
	}
	job := webhookJob{epoch: epoch, event: eventNotification}
	if result := a.webhooks.deliver(context.Background(), job); result.Error != "owner_control" {
		t.Fatal("stale webhook")
	}
	if !a.take.enter(a.take.epoch.Load()) {
		t.Fatal("new agent request refused")
	}
	a.take.leave()
}

func TestTakeSurvivesInterruption(t *testing.T) {
	a := takeTestApp(t, nil)
	now := time.Now()
	a.now = func() time.Time { return now }
	key := takeLink(t, a)
	now = now.Add(takeRequestTTL)
	takeDo(t, a, "claim", takeMessage{Request: key}, "request_expired")
	view := takeClaim(t, a, "")
	now = now.Add(takeHeartbeat)
	takeDo(t, a, "input", view, "disconnected")
	for _, interrupt := range []func(){
		func() { a.setPaused(true); a.setPaused(false) },
		func() { a.revokeClient("agent") },
		func() { a.revokeAll() },
	} {
		view = takeClaim(t, a, "")
		interrupt()
		if _, code := a.takeOperation(context.Background(), "release", "owner", view); code == "" || !a.take.blocked() {
			t.Fatal("interruption returned access")
		}
	}
	restarted := newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
	if !restarted.take.blocked() {
		t.Fatal("restart returned access")
	}
	ctl := newControlServer(t, restarted)
	if status, _ := control(t, ctl, "secret", "POST", "/control/take-end", "{}"); status != 200 || restarted.take.blocked() {
		t.Fatal("local recovery failed", status)
	}
}

func TestTakeDrainsAndCancelsBeforeFirstFrame(t *testing.T) {
	started, done := make(chan struct{}), make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			close(started)
			<-done
			return map[string]string{"text": "old_result"}
		}
		return nil
	})
	defer close(done)
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(`[{"id":1,"method":"tools/call","params":{"name":"phone_get_tree"}},{"id":2,"method":"tools/call","params":{"name":"phone_click","arguments":{"x":1,"y":2}}}]`))
	r.Header.Set("Authorization", "Bearer example")
	sent := make(chan struct{})
	go func() { a.ServeHTTP(w, r); close(sent) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("agent never started")
	}
	takeClaim(t, a, "")
	select {
	case <-sent:
	case <-time.After(2 * time.Second):
		t.Fatal("agent response not drained")
	}
	if strings.Contains(w.Body.String(), "old_result") || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatal("late response", w.Body)
	}
}

func TestTakeRevokeDuringFrame(t *testing.T) {
	started, done := make(chan struct{}), make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "take_frame" {
			close(started)
			<-done
		}
		return nil
	})
	defer close(done)
	view := takeClaim(t, a, "")
	result := make(chan string, 1)
	go func() { _, code := a.takeOperation(context.Background(), "frame", "owner", view); result <- code }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("capture never started")
	}
	a.revokeAll()
	select {
	case code := <-result:
		if code != "unauthorized" {
			t.Fatal("frame released", code)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("revoke waited for the phone")
	}
}

func TestTakeStorageFailureStaysClosed(t *testing.T) {
	a := takeTestApp(t, nil)
	a.stateReadOnly = true
	takeDo(t, a, "claim", takeMessage{}, "save_failed")
	if a.take.blocked() {
		t.Fatal("failed initial save claimed control")
	}
	a.stateReadOnly = false
	view := takeClaim(t, a, "")
	a.stateReadOnly = true
	takeDo(t, a, "release", view, "save_failed")
	if !a.take.blocked() {
		t.Fatal("failed release let agent in")
	}
}

func TestTakeStopsScriptBeforeOwnerInput(t *testing.T) {
	started := make(chan struct{})
	a := takeTestApp(t, func(req bridgeRequest) any {
		if req.Action == "status" {
			close(started)
			return map[string]any{"screen_on": true}
		}
		return nil
	})
	w := httptest.NewRecorder()
	r := httptest.NewRequest("POST", a.publicBase+"/mcp", strings.NewReader(marshalResult(scriptCall(1, `status(); sleep(5000); click("submit");`))))
	r.Header.Set("Authorization", "Bearer example")
	sent := make(chan struct{})
	go func() { a.ServeHTTP(w, r); close(sent) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("script never started")
	}
	before := time.Now()
	view := takeClaim(t, a, "")
	<-sent
	if time.Since(before) >= 4*time.Second || !strings.Contains(w.Body.String(), "owner_control") {
		t.Fatal("script not interrupted", w.Body)
	}
	takeDo(t, a, "release", view, "")
}

func TestTakeWaitingStatusIsCallerSpecific(t *testing.T) {
	a := takeTestApp(t, func(q bridgeRequest) any {
		if q.Action == "status" {
			return map[string]bool{"screen_on": true}
		}
		return nil
	})
	key := takeLink(t, a)
	check := func(client string, want bool) {
		t.Helper()
		text, failed := callTool(t, a, withCaller(context.Background(), rpcCaller{ClientID: client}), "phone_status", nil)
		if failed || (decode(t, text)["take_control"] == "pending") != want {
			t.Fatal("unexpected invitation status", text)
		}
	}
	check("agent", true)
	check("other", false)
	takeDo(t, a, "release", takeClaim(t, a, key), "")
	check("agent", false)
}
