package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"log"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

func TestBrowserLargeInventoryAndSummary(t *testing.T) {
	rows := make([]any, maxBrowserTabs)
	for i := range rows {
		rows[i] = map[string]any{"label": "p" + strconv.Itoa(i+1), "openedBy": "agent", "title": "private"}
	}
	task := map[string]any{"space_id": "s1234567890", "state": "ready", "tabs": rows[:maxSummaryTabs], "tab_count": float64(len(rows))}
	var run browserRun
	if !run.observe(task) || !run.updateTabs(rows, true) {
		t.Fatal("large inventory rejected")
	}
	if _, ok := run.tab("p9876"); !ok || rows[9875].(map[string]any)["title"] != nil {
		t.Fatal("all labels, no owner titles")
	}
	out := run.summary()
	tabs := out["tabs"].([]browserTab)
	if len(tabs) != maxSummaryTabs || out["tab_count"] != maxBrowserTabs || tabs[0].Label != "p1" || tabs[0].Title != "" {
		t.Fatal("explicit inventory leaked into summary")
	}
	if run.updateTabs(append(rows, rows[0]), true) {
		t.Fatal("over limit inventory accepted")
	}
	task["tab_count"] = float64(maxBrowserTabs + 1)
	if run.observe(task) {
		t.Fatal("over limit count accepted")
	}
	task["tab_count"] = 500.0
	task["tabs"] = rows[:maxSummaryTabs+1]
	if run.observe(task) {
		t.Fatal("unbounded summary accepted")
	}
}

const testOrigin = "https://shop.example.org"

type browserFixture struct {
	mu                                    sync.Mutex
	state, id, page, taskClient, returned string
	locked                                bool
	tabs                                  []browserTab
	fail                                  map[string]string
	hook                                  func(bridgeRequest) any
}

func (f *browserFixture) reply(t *testing.T, req bridgeRequest) any {
	f.mu.Lock()
	defer f.mu.Unlock()
	if req.AuthGen == 0 {
		t.Error("missing auth_gen on sealed browser RPC")
	}
	action := strings.TrimPrefix(req.Action, "browser_")
	p := req.Params
	allowed, ok := map[string]string{
		"status": "", "touch": "space_id", "open": "url mode space_id", "tabs": "space_id", "save_download": "space_id file_id path", "downloads": "space_id", "goto": "space_id page url",
		"back": "space_id page", "reload": "space_id page", "close": "space_id page", "resize": "space_id page mode",
		"snapshot": "space_id page", "find": "space_id page target", "read_field": "space_id page target",
		"click": "space_id page target", "paste": "space_id page target", "upload": "space_id page target file_id name path", "press": "space_id page key", "type": "space_id page target text submit", "scroll": "space_id page direction target",
		"wait": "space_id page target state timeout_ms", "screenshot": "space_id page format", "release": "space_id",
		"evaluate": "space_id page script arg", "cdp": "space_id page method params",
		"invite": "space_id page", "owner_status": "", "owner_invite": "page", "invite_end": "", "owner_begin": "session page space_id prepare_token",
		"owner_frame": "session after wait_ms", "owner_tabs": "session offset", "owner_input": "session page document seq kind phase pointer x y dx dy key text",
		"stage":        "space_id file_id name size offset data cancel",
		"owner_dialog": "session takeover page document dialog op text",
		"owner_file":   "session takeover page document chooser op index offset size name data count",
		"owner_tab":    "session page op mode url", "owner_disconnect": "session takeover", "owner_return": "session page takeover",
		"owner_end": "session takeover", "revoke": "client_id",
	}[action]
	if !ok {
		t.Errorf("unknown browser action %s", action)
	}
	if action == "owner_input" {
		allowed = "session page document seq kind " + map[string]string{
			"compose": "text", "commit": "text", "key": "key", "touch": "x y phase pointer",
			"context": "x y", "mouse": "x y phase", "wheel": "x y dx dy",
		}[optString(p, "kind")]
		if (p["kind"] == "compose" || p["kind"] == "commit") && p["text"] != "한" {
			t.Error("wrong composition text")
		}
	}
	if action == "owner_tab" {
		allowed = "session op page"
		switch p["op"] {
		case "open":
			allowed = "session op url mode"
		case "goto":
			allowed += " url"
		case "resize":
			allowed += " mode"
		}
	}
	if strings.HasPrefix(action, "owner_") || action == "invite_end" {
		allowed += " space_id"
	}
	for k := range p {
		if !slices.Contains(strings.Fields(allowed), k) {
			t.Errorf("%s sent unexpected %s", action, k)
		}
	}
	owner := strings.HasPrefix(action, "owner_") || slices.Contains([]string{"invite_end", "revoke"}, action)
	if (req.CallerID == "") != owner || req.LeaseTTLMs != 0 {
		t.Errorf("bad caller or lease on %s", action)
	}
	if f.hook != nil {
		if out := f.hook(req); out != nil {
			return out
		}
	}
	if code := f.fail[action]; code != "" {
		return map[string]any{"error_code": code}
	}
	if !owner && action != "status" && (f.id == "" && (action != "open" || p["space_id"] != nil) || f.id != "" && p["space_id"] != f.id) {
		t.Errorf("wrong task on %s", action)
	}
	m := map[string]any{"ok": true}
	if action == "goto" || action == "snapshot" {
		m["url"], m["title"] = testOrigin, "Shop"
	}
	p1 := browserTab{Label: "p1", OpenedBy: "agent"}
	p2 := browserTab{Label: "p2", OpenedBy: "site", Opener: "p1"}
	switch action {
	case "open":
		f.taskClient = req.CallerID
		f.state, f.page = "ready", "p1"
		if f.id == "" {
			f.id = "s" + strconv.FormatUint(uint64(time.Now().UnixNano()), 36)
		}
		f.tabs = []browserTab{p1}
		m["page"] = "p1"
	case "status":
		m["available"], m["spaces"], m["max_spaces"], m["active_spaces_count"] = true, []any{}, 16, 0
		if f.id != "" {
			m["active_spaces_count"] = 1
			if f.taskClient == req.CallerID {
				m["spaces"] = []any{map[string]any{"space_id": f.id, "state": f.state, "tabs": f.tabs, "returnedPage": f.returned, "page": f.page}}
			}
		}
		return m
	case "downloads":
		m["downloads"] = []any{map[string]any{"name": "export.csv", "file_id": "download_x", "status": "completed", "size_bytes": 512, "path": "private"}}
	case "tabs":
		if len(f.tabs) == 1 && f.tabs[0].Label == "p1" && f.returned == "" {
			f.tabs = []browserTab{p1, p2, {Label: "p3", OpenedBy: "owner"}}
		}
		m["tabs"] = f.tabs
	case "snapshot", "find":
		if action == "snapshot" {
			f.returned = ""
		}
		m["page"] = p["page"]
		m["nodes"] = []any{map[string]string{"ref": "@1", "role": "button", "name": "View"}}
	case "read_field":
		m["value"] = "test"
	case "save_download", "click", "type", "press", "paste", "upload", "scroll":
		if p["target"] == "@999" {
			return map[string]any{"outcome": "not_sent", "error_code": "stale_ref"}
		}
		if p["target"] == "@998" {
			return map[string]any{"outcome": "not_sent", "error_code": "ambiguous_selector"}
		}
		m["outcome"], m["popups"] = "sent", []browserTab{}
		if p["page"] == "p1" {
			m["popups"] = []browserTab{p2}
		}
	case "evaluate":
		m["outcome"], m["json"] = "sent", `"done"`
	case "cdp":
		m["outcome"], m["json"] = "sent", `{"nodeId":7}`
	case "screenshot":
		m["base64"], m["image_width"], m["image_height"], m["file_id"] = "jpeg", 1440, 900, "private"
	case "release":
		f.id, f.state = "", "idle"
		m["owner_tabs"] = 0
	case "invite", "owner_invite":
		f.state, f.page = "waiting_for_owner", optString(p, "page")
		m["state"] = f.state
	case "invite_end":
		f.state, f.id = "idle", ""
	case "owner_begin":
		m["takeover"] = 17
		f.locked, f.state = true, "owner_active"
	case "owner_disconnect":
		f.state = "owner_disconnected"
	case "owner_tab":
		if p["op"] == "select" {
			f.page = optString(p, "page")
		}
		if p["op"] == "open" {
			f.tabs = append(f.tabs, browserTab{Label: "p2", OpenedBy: "owner"})
			f.page = "p2"
		}
	case "owner_tabs":
		offset := int(p["offset"].(float64))
		if offset < 0 || offset >= len(f.tabs) {
			offset = max(0, slices.IndexFunc(f.tabs, func(t browserTab) bool { return t.Label == f.page })) / 200 * 200
		}
		m["tabs_version"], m["offset"], m["tab_count"] = 1, offset, len(f.tabs)
		m["tabs"] = f.tabs[offset:min(offset+200, len(f.tabs))]
		return m
	case "owner_frame":
		m["tabs_version"], m["tab_count"], m["page"] = 1, len(f.tabs), f.page
		if p["after"] == float64(1) {
			m["unchanged"] = true
			return m
		}
		m["id"], m["page"], m["document"], m["origin"] = 1, f.page, 42, testOrigin
		m["base64"], m["mime_type"], m["image_width"], m["image_height"] = "anBlZw==", "image/jpeg", 1440, 900
		return m
	case "owner_input":
		return map[string]any{"ok": true, "outcome": "sent"}
	case "owner_return":
		f.returned, f.state, f.locked, f.page = optString(p, "page"), "ready", false, ""
	case "owner_end":
		f.id, f.page, f.state, f.locked, f.tabs, f.taskClient = "", "", "idle", false, []browserTab{}, ""
	}
	if owner {
		m["state"], m["available"], m["client_id"], m["locked"], m["used"], m["tabs"] = f.state, true, f.taskClient, f.locked, false, f.tabs
		if f.page != "" {
			m["page"], m["origin"] = f.page, testOrigin
		}
		if f.id != "" {
			m["space_id"] = f.id
		}
	} else if f.id != "" && f.state == "ready" {
		task := map[string]any{"space_id": f.id, "state": "ready", "tabs": f.tabs}
		if f.returned != "" {
			task["returnedPage"] = f.returned
		}
		m["space"] = task
	}
	return m
}

func browserApp(t *testing.T) (*App, *scriptBridge, *browserFixture) {
	t.Helper()
	f := &browserFixture{state: "idle", fail: map[string]string{}, tabs: []browserTab{}}
	a, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "take_begin" || req.Action == "take_end" {
			return map[string]bool{"ok": true}
		}
		if strings.HasPrefix(req.Action, "browser_") {
			return f.reply(t, req)
		}
		return nil
	})
	a.publicBase = "https://phone.example.com"
	a.state.OwnerSessions["owner"] = OwnerSessionRecord{ExpiresAt: a.now().Add(time.Hour).UnixMilli()}
	a.state.Clients[webCaller.ClientID] = OAuthClient{ClientName: "Pickle", ClientID: webCaller.ClientID}
	return a, b, f
}

func webApp(t *testing.T) (*App, *scriptBridge) { a, b, _ := browserApp(t); return a, b }

func browserClaim(t *testing.T, a *App, key string) takeMessage {
	t.Helper()
	info := takeDo(t, a, "status", takeMessage{Request: key}, "").(map[string]any)
	if info["origin"] != testOrigin || info["target"] != "browser" {
		t.Fatal(info)
	}
	claim := takeDo(t, a, "claim", takeMessage{Request: key, Origin: testOrigin}, "").(map[string]string)
	return takeMessage{Session: claim["session"], Page: info["page"].(string)}
}

func browserLink(t *testing.T, a *App, task string) string {
	t.Helper()
	out, failed := callScriptTool(t, a, webCaller, "request_control", map[string]any{"target": "browser", "space_id": task, "page": "p1"})
	if failed {
		t.Fatal(out)
	}
	return strings.TrimPrefix(out["url"].(string), a.publicBase+"/take?req=")
}

func TestBrowserRecoverReturnedSleeper(t *testing.T) {
	for _, op := range []string{"goto", "close"} {
		t.Run(op, func(t *testing.T) {
			a, b, f := browserApp(t)
			task := startWeb(t, a, webCaller)
			view := browserClaim(t, a, browserLink(t, a, task))
			takeDo(t, a, "release", view, "")
			run := func(src string) map[string]any {
				return checkedRun(t, a, webCaller, "browser", task, `const p = browser.page("p1"); `+src)
			}
			f.fail["snapshot"] = "navigation_failed"
			if out := run("p.snapshot()"); out["error_code"] != "navigation_failed" {
				t.Fatal(out)
			}
			if out := run("p.reload()"); out["error_code"] != "snapshot_required" || b.count("browser_reload") != 0 {
				t.Fatal(out)
			}
			src := map[string]string{"goto": `p.goto("https://example.org/new")`, "close": "p.close()"}[op]
			if out := run(src); out["ok"] != true || b.count("browser_"+op) != 1 || onlySpace(a).fresh != (op == "goto") {
				t.Fatal(out, b.list())
			}
		})
	}
}

func TestRemoteDialogBoundToViewerFrameAndTurn(t *testing.T) {
	a, b, f := browserApp(t)
	key := browserLink(t, a, startWeb(t, a, webCaller))
	f.mu.Lock()
	f.hook = func(req bridgeRequest) any {
		switch req.Action {
		case "browser_owner_frame":
			if req.Params["after"] == float64(1) {
				return map[string]any{"ok": true, "page": "p1", "origin": testOrigin, "unchanged": true,
					"dialog": "one", "dialog_document": 42, "sound": true, "audio": "AAAA"}
			}
		case "browser_owner_dialog":
			if req.Params["space_id"] != f.id || req.Params["takeover"] != float64(17) || req.Params["page"] != "p1" || req.Params["document"] != float64(42) {
				t.Error("missing turn or document")
			}
			if req.Params["op"] == "accept" && req.Params["text"] != "answer" {
				t.Error("missing response")
			}
			return map[string]any{"ok": true, "outcome": "sent", "detail": map[string]any{"kind": "prompt", "message": "page text"}}
		}
		return nil
	}
	f.mu.Unlock()
	view, post := takeBrowserWithClaim(t, a, takeMessage{Request: key, Origin: testOrigin})
	post("frame", view, 200)
	msg := takeMessage{Session: view.Session, Page: "p1", Document: 42, Dialog: "one", Op: "show"}
	post("dialog", msg, 409)
	view.After = 1
	var frame takeFrame
	if json.NewDecoder(post("frame", view, 200).Body).Decode(&frame) != nil || !frame.Unchanged || frame.Dialog != "one" || !frame.Sound || frame.Audio != "AAAA" {
		t.Fatal("idle frame lost dialog or audio")
	}
	invalid := msg
	invalid.Session = "other"
	post("dialog", invalid, 409)
	invalid.Session, invalid.Document = view.Session, 41
	post("dialog", invalid, 409)
	invalid.Document, invalid.Dialog = 42, "previous"
	post("dialog", invalid, 409)
	var detail struct{ Message string }
	if json.NewDecoder(post("dialog", msg, 200).Body).Decode(&detail) != nil || detail.Message != "page text" {
		t.Fatal("owner could not fetch prompt")
	}
	msg.Op, msg.Text = "accept", "answer"
	detail.Message = ""
	if json.NewDecoder(post("dialog", msg, 200).Body).Decode(&detail) != nil || detail.Message != "" {
		t.Fatal("accept leaked the prompt")
	}
	post("dialog", msg, 409)
	msg.Op, msg.Text, msg.Dialog = "mute", "", ""
	post("dialog", msg, 200)
	post("disconnect", view, 200)
	post("dialog", msg, 409)
	if b.count("browser_owner_dialog") != 3 || !onlyViewer(a).blocked() || a.take.blocked() {
		t.Fatal("stale or replayed response delivered, or owner hold lifted")
	}
}

func TestRemoteFileBoundToViewerFrameAndTurn(t *testing.T) {
	a, b, f := browserApp(t)
	key := browserLink(t, a, startWeb(t, a, webCaller))
	encoded := base64.RawURLEncoding.EncodedLen(512 << 10)
	f.mu.Lock()
	f.hook = func(req bridgeRequest) any {
		switch req.Action {
		case "browser_owner_frame":
			if req.Params["after"] == float64(1) {
				return map[string]any{"ok": true, "page": "p1", "origin": testOrigin, "unchanged": true,
					"chooser": filePrompt{ID: "one", Document: 42, Accept: ".apk", MaxFiles: 1, MaxBytes: 512 << 20}}
			}
		case "browser_owner_file":
			if req.Params["space_id"] != f.id || req.Params["takeover"] != float64(17) || req.Params["chooser"] != "one" || req.Params["document"] != float64(42) {
				t.Error("missing chooser binding")
			}
			if req.Params["op"] == "chunk" && (len(optString(req.Params, "data")) != encoded || req.Params["name"] != "app.apk") {
				t.Error("missing or short chunk")
			}
			return map[string]any{"ok": true, "outcome": "sent"}
		}
		return nil
	}
	f.mu.Unlock()
	view, post := takeBrowserWithClaim(t, a, takeMessage{Request: key, Origin: testOrigin})
	post("frame", view, 200)
	msg := takeMessage{Session: view.Session, Page: "p1", Document: 42, Chooser: "one", Op: "chunk", Name: "app.apk", Size: 180 << 20, Data: strings.Repeat("A", encoded)}
	post("file", msg, 409) // No chooser yet.
	view.After = 1
	var frame takeFrame
	if json.NewDecoder(post("frame", view, 200).Body).Decode(&frame) != nil || !frame.Unchanged || frame.Chooser == nil || frame.Chooser.Accept != ".apk" {
		t.Fatal("idle frames must carry file requests")
	}
	invalid := msg
	invalid.Data = ""
	invalid.Session = "other"
	post("file", invalid, 409)
	invalid.Session, invalid.Document = view.Session, 41
	post("file", invalid, 409)
	invalid.Document, invalid.Chooser = 42, "previous"
	post("file", invalid, 409)
	invalid.Chooser, invalid.Size = "one", (512<<20)+1
	post("file", invalid, 409)
	post("input", msg, 400) // Only the owner file endpoint accepts chunk-sized bodies.
	post("file", msg, 200)
	msg.Op, msg.Data, msg.Count = "select", "", 1
	post("file", msg, 200)
	post("file", msg, 409)
	post("disconnect", view, 200)
	post("file", msg, 409)
	if b.count("browser_owner_file") != 2 || !onlyViewer(a).blocked() || a.take.blocked() {
		t.Fatal("stale or replayed selection delivered, or owner hold lifted")
	}
	req := httptest.NewRequest(http.MethodPost, a.publicBase+"/take/api/file", strings.NewReader("{}"))
	req.Header.Set("Origin", a.publicBase)
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	a.ServeHTTP(rec, req)
	if rec.Code != 401 {
		t.Fatal(rec.Code)
	}
}

func TestBrowserStreamAndExplicitReturn(t *testing.T) {
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	key := browserLink(t, a, task)
	watch := &takeWatch{done: make(chan struct{})}
	a.take.watch = watch
	view, post := takeBrowserWithClaim(t, a, takeMessage{Request: key, Origin: testOrigin})
	select {
	case <-watch.done:
		t.Fatal("taking control of a Space ended the phone watch")
	default:
	}
	view.SpaceID = task
	if onlyViewer(a).idle != nil {
		t.Fatal("browser claim armed the phone idle timer")
	}
	stream := post("stream", view, 200)
	decoder := json.NewDecoder(stream.Body)
	var frame, unchanged takeFrame
	if decoder.Decode(&frame) != nil || frame.Page != "p1" || frame.Document != 42 || frame.Origin != testOrigin || frame.Mime != "image/jpeg" || frame.Image == "" {
		t.Fatal(frame)
	}
	if decoder.Decode(&unchanged) != nil || !unchanged.Unchanged || unchanged.Image != "" {
		t.Fatal(unchanged)
	}
	msg := takeMessage{Session: view.Session, Page: "p1", Document: 42}
	for i, kind := range []string{"compose", "commit", "finish_composing", "cancel_composing", "key", "mouse", "touch", "wheel"} {
		msg.Seq = uint64(i + 1)
		msg.Kind, msg.Text, msg.Phase, msg.Key = kind, "한", "down", "enter"
		post("input", msg, 200)
	}
	msg.Seq++
	msg.Document--
	post("input", msg, 409)
	msg.Document++
	post("input", msg, 409)
	if onlyViewer(a).idle != nil || b.count("browser_owner_input") != 8 {
		t.Fatal(b.list())
	}
	post("disconnect", view, 200)
	stream.Body.Close()
	if !onlyViewer(a).blocked() || b.count("browser_owner_disconnect") != 1 || b.count("browser_owner_return") != 0 {
		t.Fatal(b.list())
	}
	post("input", msg, 409)
	view2 := browserClaim(t, a, key)
	if view2.Session == view.Session {
		t.Fatal("reused viewer")
	}
	takeDo(t, a, "frame", view2, "")
	takeDo(t, a, "tab", takeMessage{Session: view2.Session, Op: "open", URL: testOrigin}, "")
	view2.Page = "p2"
	takeDo(t, a, "release", view2, "")
	status := a.browserStatus(t.Context(), webCaller)
	summary := status["spaces"].([]map[string]any)[0]
	if onlyViewer(a).blocked() || summary["space_id"] != task || summary["returnedPage"] != "p2" || summary["snapshot_required"] != true {
		t.Fatal(status)
	}
	// A popup may close before the owner can ask the agent to continue.
	f.mu.Lock()
	f.returned = ""
	f.tabs = []browserTab{{Label: "p1", OpenedBy: "agent"}}
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_tabs" {
			return map[string]any{"ok": true, "tabs": f.tabs, "space": map[string]any{"space_id": f.id, "state": "ready", "tabs": f.tabs}}
		}
		return nil
	}
	f.mu.Unlock()
	out := checkedRun(t, a, webCaller, "browser", task, `const p=browser.page("p1"); p.snapshot();p.resize("mobile");p.scroll("down",{target:"@1"}); p.wait("@1",{timeout_ms:30000})`)
	if out["ok"] != true || onlySpace(a).fresh || b.count("browser_resize") != 1 {
		t.Fatal(out, b.list())
	}
	if strings.Contains(testJSONV1(a.activity.list()), "한") {
		t.Fatal("owner input in activity log")
	}
}

func TestBrowserDirectEndAllowsNewTaskAfterRestart(t *testing.T) {
	a, b, _ := browserApp(t)
	startWeb(t, a, webCaller)
	data := takeDo(t, a, "browser", takeMessage{SpaceID: onlySpace(a).id}, "").(map[string]string)
	if b.count("browser_owner_invite") != 1 || b.count("browser_owner_frame") != 0 {
		t.Fatal(b.list())
	}
	view := browserClaim(t, a, data["request"])
	takeDo(t, a, "tab", takeMessage{Session: view.Session, Op: "open", URL: testOrigin}, "")
	takeDo(t, a, "tab", takeMessage{Session: view.Session, Op: "select", Page: "p1"}, "")
	takeDo(t, a, "end", view, "")
	if onlyViewer(a).blocked() || onlySpace(a).started || b.count("browser_owner_end") != 1 || b.count("browser_owner_return") != 0 {
		t.Fatal(b.list())
	}
	next := newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
	startWeb(t, next, bothCaller)
}

func TestBrowserHoldRecovery(t *testing.T) {
	a, _, f := browserApp(t)
	id := startWeb(t, a, webCaller)
	view := browserClaim(t, a, browserLink(t, a, id))
	takeDo(t, a, "disconnect", view, "")
	a.setPaused(true)
	a.setPaused(false)
	if a.take.blocked() {
		t.Fatal("browser hold blocked phone")
	}
	key := takeDo(t, a, "browser", takeMessage{SpaceID: id}, "").(map[string]string)["request"]
	if info := takeDo(t, a, "status", takeMessage{Request: key}, "").(map[string]any); info["state"] != "disconnected" {
		t.Fatal(info)
	}
	takeDo(t, a, "end", takeMessage{Request: key}, "")
	if f.state != "idle" {
		t.Fatal(f.state)
	}
}

func TestBrowserInvitationCleanup(t *testing.T) {
	for _, mode := range []string{"expired", "decline", "local", "phone"} {
		t.Run(mode, func(t *testing.T) {
			a, b, f := browserApp(t)
			key := browserLink(t, a, startWeb(t, a, webCaller))
			switch mode {
			case "expired":
				later := a.now().Add(takeRequestTTL + time.Second)
				a.now = func() time.Time { return later }
				f.fail["invite_end"] = "bridge_unreachable"
				a.expireInvitations()
				if len(a.browser.cleanup) == 0 || b.count("browser_invite_end") != 1 {
					t.Fatal("cleanup not queued")
				}
				delete(f.fail, "invite_end")
				a.flushInviteEnd()
			case "decline":
				takeDo(t, a, "decline", takeMessage{Request: key}, "")
			case "local":
				if code, _ := control(t, newControlServer(t, a), "secret", "POST", "/control/take-end", "{}"); code != 200 {
					t.Fatal(code)
				}
			case "phone":

				// The fixture also handles the real phone's begin and end.
				view := takeClaim(t, a, "")
				takeDo(t, a, "release", view, "")
			}
			if mode == "phone" || mode == "local" {
				if b.count("browser_invite_end") != 0 {
					t.Fatal("phone ended a browser invitation")
				}
				takeDo(t, a, "decline", takeMessage{Request: key}, "")
			}
			if b.count("browser_invite_end") == 0 || len(a.browser.cleanup) > 0 || !onlySpace(a).pending.IsZero() || onlySpace(a).started {
				t.Fatal(b.list())
			}
			startWeb(t, a, webCaller)
		})
	}
}

func TestBrowserUnknownOpenAndLostTask(t *testing.T) {
	a, b, f := browserApp(t)
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_open" {
			f.state, f.taskClient, f.id = "ready", webCaller.ClientID, "srecovered"
			f.tabs = []browserTab{{Label: "p1", OpenedBy: "agent"}}
			return map[string]any{"outcome": "unknown", "error_code": "bridge_interrupted"}
		}
		return nil
	}
	out := checkedRun(t, a, webCaller, "browser", "", `browser.open("https://example.org")`)
	if out["outcome"] != "unknown" || out["space_id"] != nil {
		t.Fatal(out)
	}
	status, _ := callScriptTool(t, a, webCaller, "status", map[string]any{})
	if !strings.Contains(testJSONV1(status["browser"]), "srecovered") || b.count("browser_open") != 1 {
		t.Fatal(status)
	}
	for _, action := range []string{"tabs", "screenshot", "release", "status", "invite"} {
		for _, code := range []string{"space_lost"} {
			f.fail[action] = code
			switch action {
			case "tabs":
				out = checkedRun(t, a, webCaller, "browser", "srecovered", "return browser.tabs()")
			case "screenshot", "release", "invite":
				args := map[string]any{"target": "browser", "space_id": "srecovered"}
				if action != "release" {
					args["page"] = "p1"
				}
				tool := action
				if tool == "invite" {
					tool = "request_control"
				}
				out, _ = callScriptTool(t, a, webCaller, tool, args)
			case "status":
				out = a.browserStatus(t.Context(), webCaller)
			}
			if out["error_code"] != code || onlySpace(a).started {
				t.Fatal(action, code, out)
			}
			delete(f.fail, action)
			a.browserStatus(t.Context(), webCaller)
		}
	}
}

func TestBrowserDestinationNormalization(t *testing.T) {
	a, b := webApp(t)
	for code, urls := range map[string][]string{
		"protected_ui":    {"https://phone。example。com", "https://ｐhone.example.com", "https://phone%E3%80%82example.com", "https://ph\u00adone.example.com", "https://%70hone.example.com..."},
		"blocked_address": {"http://127.1:18787/", "http://2130706433:18787/", "http://0x7f000001/", "http://0177.0.0.1/", "http://0/", "http://[::]/", "http://[::ffff:127.0.0.1]/", "http://[fe80::1]/", "http://169.254.0.1", "http://0.0.0.0", "http://127%2e1"},
		"invalid_url":     {"http://127.09/", "https://[bad]/", "http://0x100000000/", "https://%GG"},
	} {
		for _, address := range urls {
			for _, action := range []string{"open_url", "browser_open", "browser_goto", "browser_owner_tab"} {
				_, err := a.callPhoneRPC(t.Context(), action, map[string]any{"url": address})
				if pe, ok := err.(*phoneError); !ok || pe.Code != code {
					t.Errorf("%s %s got %v", action, address, err)
				}
			}
			out := checkedRun(t, a, webCaller, "browser", "", `browser.open(`+testJSONV1(address)+`)`)
			if out["error_code"] != code {
				t.Error(address, out)
			}
		}
	}
	if b.count("browser_open")+b.count("open_url") != 0 {
		t.Fatal(b.list())
	}
	for _, raw := range []string{"http://192.168.1.2/", "http://10.0.0.1", "https://example.org"} {
		if pe := a.checkDestination(raw, true); pe != nil {
			t.Error(pe)
		}
	}
}

func TestBrowserUnavailableBeforeInput(t *testing.T) {
	for _, target := range []string{"browser", "both"} {
		a, b, f := browserApp(t)
		in := map[string]any{"target": target, "code": `browser.open("https://example.org")`}
		for _, code := range []string{"browser_unavailable", "busy", "owner_control"} {
			f.fail["status"] = code
			out, _ := callScriptTool(t, a, bothCaller, "run", in)
			if out["error_code"] != code || b.count("browser_open") != 0 || a.lease.snapshot("") != nil {
				t.Fatal(out)
			}
		}
	}
}

func TestOverlappingFailedReservations(t *testing.T) {
	for _, reverse := range []bool{false, true} {
		for _, existing := range []bool{false, true} {
			l := newScreenLease(time.Now)
			if existing {
				finish, _, _ := l.acquire(fullCaller, "read", screenRead)
				finish()
			}
			expires := l.expiresAt
			first, _, _ := l.reserve(fullCaller, "run", screenControl, nil)
			second, _, _ := l.reserve(fullCaller, "run", screenControl, nil)
			if reverse {
				first, second = second, first
			}
			first(false)
			second(false)
			if l.inFlight != 0 || l.hasControl || l.expiresAt != expires || (l.snapshot("") != nil) != existing {
				t.Fatal("failed admission changed lease")
			}
		}
	}
}

func TestMissingScriptAndLegacyActivity(t *testing.T) {
	a, _ := webApp(t)
	for _, action := range []string{"get", "delete", "run"} {
		name := "absent"
		tool, args := "scripts", map[string]any{"action": action, "name": name}
		if action == "run" {
			tool = "run"
			delete(args, "action")
		}
		out, _ := callScriptTool(t, a, webCaller, tool, args)
		if out["error_code"] != "script_not_found" {
			t.Fatal(out)
		}
	}
	for name := range legacyActivityTools {
		entry, _ := sanitizeActivity(activityEntry{At: 1, Tool: name, Kind: activityCall})
		if entry.Tool != name {
			t.Fatal(name)
		}
	}
}

func TestBrowserFirstOpenLostTransport(t *testing.T) {
	var mu sync.Mutex
	opens := 0
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		var req bridgeRequest
		if json.NewDecoder(r.Body).Decode(&req) != nil {
			t.Error("bad request")
			return
		}
		if req.Action == "browser_open" {
			opens++
			// Lose the receipt after dispatch. Never retry the navigation.
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		if req.Action != "browser_status" {
			t.Errorf("unexpected action %s", req.Action)
		}
		state := map[string]any{"ok": true, "authorized": true, "available": true, "state": "idle"}
		if opens > 0 {
			state["state"] = "ready"
			state["space"] = map[string]any{"space_id": "sfromandroid", "state": "ready", "tabs": []browserTab{{Label: "p1", OpenedBy: "agent"}}}
		}
		json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": state})
	})
	defer bridge.Close()
	a := newApp(t.TempDir(), bridge.URL, "secret")
	out := checkedRun(t, a, webCaller, "browser", "", `browser.open("https://example.org")`)
	mu.Lock()
	defer mu.Unlock()
	if out["outcome"] != "unknown" || out["space_id"] != nil || opens != 1 {
		t.Fatal(out, opens)
	}
}

func TestBrowserOriginAndTargetAreBound(t *testing.T) {
	a, b, _ := browserApp(t)
	key := browserLink(t, a, startWeb(t, a, webCaller))
	takeDo(t, a, "claim", takeMessage{Request: key, Target: "phone"}, "request_expired")
	takeDo(t, a, "claim", takeMessage{Request: key, Target: "browser", Origin: "https://other.example.org"}, "confirm_origin")
	if b.count("browser_owner_frame") != 0 || !onlyViewer(a).blocked() || b.count("browser_owner_end") != 0 || b.count("browser_owner_disconnect") != 1 {
		t.Fatal(b.list())
	}
	view := browserClaim(t, a, key)
	takeDo(t, a, "end", takeMessage{}, "disconnected")
	takeDo(t, a, "tab", takeMessage{Session: view.Session, Op: "open", URL: "http://127.1/"}, "blocked_address")
	if b.count("browser_owner_tab") != 0 {
		t.Fatal("forwarded loopback URL")
	}
	takeDo(t, a, "end", view, "")
}

func TestBrowserActivityCodes(t *testing.T) {
	for _, code := range strings.Fields(`invalid_args invalid_url blocked_scheme blocked_address protected_ui paused browser_unavailable busy tab_limit space_lost space_lost page_not_found owner_tab stale_ref ambiguous_selector no_match snapshot_required
 page_crashed page_closed waiting_for_owner owner_control stale_input no_agent node_disabled not_editable not_visible obscured sensitive_field no_history
 clipboard_empty clipboard_protected clipboard_unavailable invalid_state accessibility_disabled screen_off device_locked blocked_app
 unsupported update_running navigation_failed navigation_timeout page_changed page_too_large evaluate_failed cdp_failed output_too_large wait_timeout screenshot_failed browser_failed deadline_exceeded
 request_cancelled storage_error internal_error disabled_by_owner android_version engine_failed`) {
		if !activityCodes[code] {
			t.Error(code)
		}
	}
}

func TestBrowserWebHostsAndPhoneAppLinks(t *testing.T) {
	a, b := newScriptApp(t, nil)
	a.publicBase = "https://phone.example.com"
	for _, url := range []string{"https://my_site.example.org", "https://r3---sn-abc.googlevideo.com", "https://한글.example.org"} {
		for _, managed := range []bool{false, true} {
			if err := a.checkDestination(url, managed); err != nil {
				t.Errorf("rejected %s: %v", url, err)
			}
		}
	}
	for _, url := range []string{"kakaotalk://open_page/1", "sample.app://command+detail/2", "app://section.123/view"} {
		if _, err := a.callPhoneRPC(t.Context(), "open_url", map[string]any{"url": url}); err != nil {
			t.Error(url, err)
		}
		if pe := a.checkDestination(url, true); pe == nil || pe.Code != "blocked_scheme" {
			t.Error(url, pe)
		}
	}
	for _, url := range []string{"kakaotalk://PHONE.example.com:443/take", "sample.app://user@ph\u00adone。example.com./take", "app://%70hone.example.com/approve", "app://phone.example.com:99999/take"} {
		if pe := a.checkDestination(url, false); pe == nil || pe.Code != "protected_ui" {
			t.Error(url, pe)
		}
	}
	for _, url := range []string{"app://localhost", "app://127.1/action", "app://[64:ff9b::7f00:1]/"} {
		if pe := a.checkDestination(url, false); pe == nil || pe.Code != "blocked_address" {
			t.Error(url, pe)
		}
	}
	if b.count("open_url") != 3 {
		t.Fatal(b.list())
	}
}

func TestBrowserEmbeddedLocalAddresses(t *testing.T) {
	a, b := webApp(t)
	for _, host := range []string{
		"[::127.0.0.1]", "[::7f00:1]", "[64:ff9b::7f00:1]", "[64:ff9b::127.0.0.1]", "[64:ff9b::a9fe:1]",
		"[::ffff:0.0.0.1]", "[::]", "[::1]", "0.0.0.1", "0.255.255.255", "0x00ffffff", "ip6-localhost", "LOCALHOST.localdomain.",
	} {
		for _, action := range []string{"open_url", "browser_open", "browser_goto", "browser_owner_tab"} {
			_, err := a.callPhoneRPC(t.Context(), action, map[string]any{"url": "https://" + host + "/path"})
			if pe, ok := err.(*phoneError); !ok || pe.Code != "blocked_address" {
				t.Error(action, host, err)
			}
		}
	}
	if len(b.list()) != 0 {
		t.Fatal(b.list())
	}
	for _, host := range []string{"[64:ff9b::c000:201]", "[2001:db8::7f00:1]", "1.0.0.1", "192.168.0.1"} {
		if pe := a.checkDestination("https://"+host, true); pe != nil {
			t.Error(host, pe)
		}
	}
}

func TestBrowserMutationWithoutReceipt(t *testing.T) {
	for _, tc := range []struct{ action, src, code, want string }{
		{"open", `browser.open("https://example.org")`, "navigation_timeout", outcomeUnknown},
		{"goto", `browser.page("p1").goto("https://example.org")`, "navigation_failed", outcomeSent},
		{"reload", `browser.page("p1").reload()`, "deadline_exceeded", outcomeUnknown},
		{"back", `browser.page("p1").back()`, "internal_error", outcomeUnknown},
		{"click", `browser.page("p1").click("@1")`, "browser_failed", outcomeUnknown},
		{"reload", `browser.page("p1").reload()`, "unrecognized", outcomeUnknown},
		{"open", `browser.open("https://example.org")`, "invalid_url", outcomeNotSent},
		{"goto", `browser.page("p1").goto("https://example.org")`, "blocked_address", outcomeNotSent},
		{"back", `browser.page("p1").back()`, "no_history", outcomeNotSent},
		{"click", `browser.page("p1").click("@1")`, "stale_ref", outcomeNotSent},
		{"reload", `browser.page("p1").reload()`, "owner_control", outcomeNotSent},
	} {
		t.Run(tc.code, func(t *testing.T) {
			a, b, f := browserApp(t)
			var task string
			if tc.action != "open" {
				task = startWeb(t, a, webCaller)
			}
			f.fail[tc.action] = tc.code
			src, count := tc.src, float64(0)
			if tc.want == outcomeSent {
				count = 1
			}
			if tc.want == outcomeUnknown {
				src, count = "try { "+src+" } catch {} browser.tabs()", 1
			}
			out := checkedRun(t, a, webCaller, "browser", task, src)
			if out["error_code"] != tc.code || out["outcome"] != tc.want || out["mutating_calls"] != count || b.count("browser_"+tc.action) != 1 {
				t.Fatal(out, b.list())
			}
		})
	}
}

func TestOwnerTabsConfirmSelectedOrigin(t *testing.T) {
	for _, source := range []string{"invite", "tab"} {
		t.Run(source, func(t *testing.T) {
			a, b, f := browserApp(t)
			f.state, f.id, f.taskClient, f.page = "owner_tabs", "sretained", "", "p2"
			f.tabs = []browserTab{{Label: "p2", OpenedBy: "owner"}, {Label: "p3", OpenedBy: "owner"}}
			f.hook = func(req bridgeRequest) any {
				switch req.Action {
				case "browser_owner_status":
					if source == "tab" && f.state == "owner_tabs" {
						return map[string]any{"ok": true, "space_id": f.id, "state": f.state, "available": true, "client_id": f.taskClient, "page": f.page,
							"tabs": []map[string]string{{"label": "p2", "openedBy": "owner", "origin": testOrigin}, {"label": "p3", "openedBy": "owner", "origin": "https://different.example.org"}}}
					}
				case "browser_owner_invite":
					if req.Params["page"] != "p2" {
						t.Error(req.Params)
					}
				case "browser_owner_begin":
					if req.Params["page"] != "p2" {
						t.Error(req.Params)
					}
					f.page = "p2"
				}
				return nil
			}
			key := takeDo(t, a, "browser", takeMessage{SpaceID: f.id}, "").(map[string]string)["request"]
			if b.count("browser_owner_begin") != 0 || onlyViewer(a).blocked() {
				t.Fatal("took control before consent")
			}
			view := browserClaim(t, a, key)
			if view.Page != "p2" || view.Session == "" || b.count("browser_owner_frame") != 0 || onlyViewer(a).client.ClientID != "" {
				t.Fatal(view, b.list())
			}
			takeDo(t, a, "end", view, "")
		})
	}
}

func TestBrowserDisconnectedStatusOnlyLosesMissingTask(t *testing.T) {
	a, _, f := browserApp(t)
	key := browserLink(t, a, startWeb(t, a, webCaller))
	view := browserClaim(t, a, key)
	takeDo(t, a, "disconnect", view, "")
	for _, code := range []string{"bridge_timeout", "internal_error", "browser_failed", "space_lost", ""} {
		f.fail["owner_status"] = code
		info := takeDo(t, a, "status", takeMessage{Request: key}, "").(map[string]any)
		if info["state"] != "disconnected" || info["lost"] != (code == "space_lost") || (info["retry"] == true) != (code != "" && code != "space_lost") {
			t.Fatal(code, info)
		}
	}
	view = browserClaim(t, a, key)
	takeDo(t, a, "disconnect", view, "")
	f.state = "idle"
	if info := takeDo(t, a, "status", takeMessage{Request: key}, "").(map[string]any); info["lost"] != true {
		t.Fatal(info)
	}
}

func TestPageEvaluate(t *testing.T) {
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	var sent map[string]any
	var answer any
	f.hook = func(req bridgeRequest) any {
		if req.Action != "browser_evaluate" && req.Action != "browser_cdp" {
			return nil
		}
		if req.DeadlineMs <= 0 || req.DeadlineMs > phoneBudgetMs {
			t.Errorf("budget %d", req.DeadlineMs)
		}
		sent = req.Params
		m := map[string]any{"ok": true, "outcome": "sent", "space": map[string]any{"space_id": f.id, "state": "ready", "tabs": f.tabs}}
		if answer != nil {
			m["json"] = answer
		}
		return m
	}
	for _, tc := range []struct {
		src    string
		answer any
		want   any
		sent   string
	}{
		{`return page.evaluate("document.title")`, `"Shop"`, "Shop", `{"script":"document.title"}`},
		{`const title = page.evaluate<string>("document.title"); return title.toUpperCase()`, `"Shop"`, "SHOP", `{"script":"document.title"}`},
		{`return page.evaluate("(sel) => document.querySelector(sel)?.textContent", "#total")`, `"3"`, "3",
			`{"arg":"#total","script":"(sel) => document.querySelector(sel)?.textContent"}`},
		{`return page.evaluate("function(x) { return x + 1 }", {a:[1,null,true], b:undefined, c:new Date(0)})`, `2`, float64(2),
			`{"arg":{"a":[1,null,true],"c":"1970-01-01T00:00:00.000Z"},"script":"function(x) { return x + 1 }"}`},
		{`return page.evaluate("async () => { await new Promise(r => setTimeout(r, 9)); return 1 }", undefined)`, `1`, float64(1),
			`{"script":"async () => { await new Promise(r => setTimeout(r, 9)); return 1 }"}`},
		{`return page.evaluate("x => x", null) === null`, `null`, true, `{"arg":null,"script":"x => x"}`},
		{`return page.evaluate("x => x", 0) === undefined`, nil, true, `{"arg":0,"script":"x => x"}`},
		{`return page.evaluate("x => x", "")`, `false`, false, `{"arg":"","script":"x => x"}`},
		// What comes back is plain data of the script's own, in the page's order.
		{`const rows = page.evaluate<{z: number, a: number}[]>("rows"); rows.push({z: 0, a: 0})
			return Array.isArray(rows) + Object.keys(rows[0]!).join() + rows.map(r => r.z).join() + JSON.stringify(rows[1])`,
			`[{"z":1,"a":2},{"z":3,"a":4}]`, `truez,a1,3,0{"z":3,"a":4}`, `{"script":"rows"}`},
		{`return Object.keys(page.evaluate<object>("x")).join()`, `{"__proto__":1,"error_code":"paused"}`, "__proto__,error_code", `{"script":"x"}`},
		{`return page.cdp("DOM.enable")`, `{}`, map[string]any{}, `{"method":"DOM.enable"}`},
		{`const {root} = page.cdp("DOM.getDocument", {depth: 1}) as {root: {nodeId: number}}; return root.nodeId`,
			`{"root":{"nodeId":7}}`, float64(7), `{"method":"DOM.getDocument","params":{"depth":1}}`},
		{`return page.cdp("Page.navigate", {url: "https://example.org/a"})`, `{"frameId":"F"}`, map[string]any{"frameId": "F"},
			`{"method":"Page.navigate","params":{"url":"https://example.org/a"}}`},
	} {
		answer = tc.answer
		out := checkedRun(t, a, webCaller, "browser", task, `const page = browser.page("p1"); `+tc.src)
		if out["ok"] != true || testJSONV1(out["result"]) != testJSONV1(tc.want) || out["outcome"] != "sent" || out["mutating_calls"] != float64(1) {
			t.Errorf("%s: %v", tc.src, out)
		}
		if sent["space_id"] != task || sent["page"] != "p1" {
			t.Error("wrong page", sent)
		}
		delete(sent, "space_id")
		delete(sent, "page")
		var want map[string]any
		if json.Unmarshal([]byte(tc.sent), &want) != nil || !reflect.DeepEqual(sent, want) {
			t.Errorf("%s sent %v", tc.src, sent)
		}
	}
	for _, wrong := range []any{7, map[string]any{}, "{", ""} {
		answer = wrong
		out := checkedRun(t, a, webCaller, "browser", task, `try { browser.page("p1").evaluate("1") } catch {} return 1`)
		if out["error_code"] != "bridge_bad_response" || out["outcome"] != "unknown" {
			t.Error(wrong, out)
		}
	}
	if b.count("browser_evaluate") != 14 || b.count("browser_cdp") != 3 {
		t.Fatal(b.list())
	}
}

func TestPageCodeArguments(t *testing.T) {
	a, b, _ := browserApp(t)
	task := startWeb(t, a, webCaller)
	for _, src := range []string{
		`p.evaluate("")`, `p.evaluate(" \n")`, `p.evaluate("x".repeat(65537))`, `p.evaluate("한".repeat(21846))`,
		`p.evaluate("x => x", "x".repeat(65535))`, `p.evaluate("x => x", "x".repeat(70000))`, `p.evaluate("x => x", () => 1)`,
		`p.evaluate("x => x", 0/0)`, `p.evaluate("x => x", Array.from({length: 5000}, () => 0))`,
		`const loop: Record<string, unknown> = {}; loop.me = loop; p.evaluate("x => x", loop)`,
		`(p as any).evaluate(1)`, `(p as any).evaluate()`, `(p as any).evaluate("1", 1, 1)`,
		`p.cdp("")`, `p.cdp("enable")`, `p.cdp("DOM.enable ")`, `p.cdp("dom.enable")`, `p.cdp("DOM.enable\n")`, `p.cdp("a/b.c")`,
		`p.cdp("DOM.enable", {x: "x".repeat(65536)})`, `(p as any).cdp("DOM.enable", [])`, `(p as any).cdp("DOM.enable", "{}")`,
		`(p as any).cdp("DOM.enable", null)`, `(p as any).cdp()`, `(p as any).cdp("DOM.enable", {}, 1)`,
	} {
		out := checkedRun(t, a, webCaller, "browser", task, `const p = browser.page("p1"); `+src)
		if out["error_code"] != "invalid_args" || out["outcome"] != "not_sent" {
			t.Error(src, out)
		}
		if strings.Contains(testJSONV1(out), "xxx") {
			t.Error("argument repeated", src)
		}
	}
	if b.count("browser_evaluate")+b.count("browser_cdp") != 0 {
		t.Fatal(b.list())
	}
	out := checkedRun(t, a, webCaller, "browser", task, `const p = browser.page("p1")
		p.evaluate("<".repeat(65536), "<".repeat(65534)); p.cdp("DOM.enable", {x: "&".repeat(65528)}); return 1`)
	if out["ok"] != true {
		t.Fatal(out)
	}
}

func TestPageCodeFailures(t *testing.T) {
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	reply := map[string]any{}
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_evaluate" || req.Action == "browser_cdp" {
			return reply
		}
		return nil
	}
	for _, src := range []string{`evaluate("x")`, `cdp("DOM.enable")`} {
		run := func(code string) map[string]any {
			return checkedRun(t, a, webCaller, "browser", task, `const p = browser.page("p1"); `+code)
		}
		// The page's own error ends the script only if nobody catches it.
		for _, code := range []string{"evaluate_failed", "cdp_failed", "output_too_large"} {
			reply = map[string]any{"error_code": code, "error": "Error: no such order", "outcome": "sent"}
			out := run(`try { p.` + src + ` } catch (e: any) { return [e.code, e.outcome, e.message.split(": ").slice(1).join(": ")].join("|") }`)
			if out["ok"] != true || out["result"] != code+"|sent|Error: no such order" || out["outcome"] != "sent" {
				t.Error(out)
			}
			out = run(`p.` + src)
			if out["error_code"] != code || out["outcome"] != "sent" || !strings.Contains(optString(out, "error"), "no such order") {
				t.Error(out)
			}
		}
		// Whether it ran is unknown: nothing else may.
		before := b.count("browser_tabs")
		for _, m := range []map[string]any{
			{"error_code": "deadline_exceeded", "outcome": "unknown"}, {"error_code": "evaluate_failed"}, {"error_code": "deadline_exceeded"},
			{"ok": true}, {"ok": true, "json": "1"},
		} {
			reply = m
			out := run(`try { p.` + src + ` } catch {} browser.tabs(); browser.tabs(); return 1`)
			if out["ok"] != false || out["outcome"] != "unknown" || out["result"] != nil {
				t.Error(m, out)
			}
		}
		if n := b.count("browser_tabs") - before; n != 5 {
			t.Error("went on after an unknown outcome", n)
		}
		for _, code := range []string{"page_crashed", "page_not_found", "snapshot_required", "unsupported", "busy"} {
			reply = map[string]any{"error_code": code, "outcome": "not_sent"}
			if out := run(`p.` + src); out["error_code"] != code || out["outcome"] != "not_sent" || out["mutating_calls"] != float64(0) {
				t.Error(out)
			}
		}
		for _, code := range []string{"paused", "owner_control", "protected_ui"} {
			reply = map[string]any{"error_code": code, "outcome": "not_sent"}
			if out := run(`try { p.` + src + ` } catch {} return 1`); out["ok"] != false || out["error_code"] != code {
				t.Error(out)
			}
		}
	}
}

func TestPageCodeStopsForTheOwner(t *testing.T) {
	for _, src := range []string{`evaluate("x")`, `cdp("DOM.enable")`} {
		action := "browser_" + src[:strings.Index(src, "(")]
		code := `const p = browser.page("p1"); try { return p.` + src + ` } catch { return "caught" }`
		a, b, f := browserApp(t)
		task := startWeb(t, a, webCaller)
		key := browserLink(t, a, task)
		if out := checkedRun(t, a, webCaller, "browser", task, code); out["ok"] == true {
			t.Fatal("ran while the owner was asked", out)
		}
		view := browserClaim(t, a, key)
		if out := checkedRun(t, a, webCaller, "browser", task, code); out["error_code"] != "owner_control" {
			t.Fatal(out)
		}
		takeDo(t, a, "release", view, "")
		if out := checkedRun(t, a, webCaller, "browser", task, code+``); out["result"] != "caught" {
			t.Fatal("ran before a new snapshot", out)
		}
		a.setPaused(true)
		if out := checkedRun(t, a, webCaller, "browser", task, code); out["ok"] == true {
			t.Fatal("ran while paused", out)
		}
		a.setPaused(false)
		if b.count(action) != 0 {
			t.Fatal(b.list())
		}

		// Taken away while the page was at it: no result, and no second try.
		for _, stop := range []string{"pause", "revoke"} {
			a, b, f = browserApp(t)
			task = startWeb(t, a, webCaller)
			f.hook = func(req bridgeRequest) any {
				if req.Action == action {
					if stop == "pause" {
						a.setPaused(true)
					} else if _, _, err := a.revokeAll(); err != nil {
						t.Error(err)
					}
				}
				return nil
			}
			out := checkedRun(t, a, webCaller, "browser", task, code+` finally { p.`+src+` }`)
			if out["ok"] == true || out["result"] != nil || b.count(action) != 1 || strings.Contains(testJSONV1(out), "done") {
				t.Fatal(stop, out, b.list())
			}
		}
	}
}

func TestPageCDPDestinations(t *testing.T) {
	a, b, _ := browserApp(t)
	task := startWeb(t, a, webCaller)
	for _, method := range []string{"Page.navigate", "Target.createTarget"} {
		for address, code := range map[string]string{
			`"https://phone.example.com/take"`: "protected_ui", `"https://PHONE.example.com.:443/approve/1"`: "protected_ui",
			`"https://%70hone.example.com"`: "protected_ui", `"http://127.0.0.1:18787/"`: "blocked_address",
			`"http://2130706433:18788/"`: "blocked_address", `"http://localhost"`: "blocked_address", `"http://[::1]/"`: "blocked_address",
			`"file:///data/data/x"`: "blocked_scheme", `"chrome://crash"`: "blocked_scheme", `7`: "blocked_scheme", `null`: "blocked_scheme",
		} {
			out := checkedRun(t, a, webCaller, "browser", task, `browser.page("p1").cdp("`+method+`", {url: `+address+`})`)
			if out["error_code"] != code || out["outcome"] != "not_sent" {
				t.Error(method, address, out)
			}
			var params map[string]any
			if json.Unmarshal([]byte(`{"url":`+address+`}`), &params) != nil {
				t.Fatal(address)
			}
			_, err := a.callPhoneRPC(t.Context(), "browser_cdp", map[string]any{"method": method, "params": params})
			if pe, ok := err.(*phoneError); !ok || pe.Code != code {
				t.Error(method, address, err)
			}
		}
		if out := checkedRun(t, a, webCaller, "browser", task, `browser.page("p1").cdp("`+method+`")`); out["outcome"] != "not_sent" {
			t.Error(out)
		}
	}
	if b.count("browser_cdp") != 0 {
		t.Fatal(b.list())
	}
}

// The script, its argument, DevTools parameters, what comes back and what a
// page throws are the client's: neither log nor activity may hold any of it.
func TestPageCodeIsNotLogged(t *testing.T) {
	var logs strings.Builder
	var logMu sync.Mutex
	prev := log.Writer()
	log.SetOutput(writerFunc(func(p []byte) (int, error) {
		logMu.Lock()
		defer logMu.Unlock()
		return logs.Write(p)
	}))
	t.Cleanup(func() { log.SetOutput(prev) })
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	failing, dropped := false, false
	f.hook = func(req bridgeRequest) any {
		if req.Action != "browser_evaluate" && req.Action != "browser_cdp" {
			return nil
		}
		if dropped {
			return map[string]any{"error_code": "deadline_exceeded", "error": "zz-text", "outcome": "unknown"}
		}
		if failing {
			return map[string]any{"error_code": "evaluate_failed", "error": "zz-thrown", "outcome": "sent"}
		}
		return map[string]any{"ok": true, "outcome": "sent", "json": `"zz-result"`}
	}
	calls := []string{`evaluate("zz-script", {"zz-arg": "zz-value"})`, `cdp("DOM.zzMethod", {"zz-param": "zz-value"})`}
	for _, src := range calls {
		for _, mode := range []string{"", "failing", "dropped"} {
			failing, dropped = mode == "failing", mode == "dropped"
			checkedRun(t, a, webCaller, "browser", task, `return browser.page("p1").`+src)
		}
	}
	checkedRun(t, a, webCaller, "browser", task, `browser.page("p1").cdp("zz-method", {"zz-param": 1})`)
	checkedRun(t, a, webCaller, "browser", task, `browser.page("p1").cdp("Page.navigate", {url: "http://127.0.0.1/zz-path"})`)
	if b.count("browser_evaluate") != 3 || b.count("browser_cdp") != 3 {
		t.Fatal(b.list())
	}
	entries := testJSONV1(a.activity.list())
	logMu.Lock()
	defer logMu.Unlock()
	if strings.Contains(strings.ToLower(logs.String()+entries), "zz") {
		t.Fatalf("logged: %s\n%s", logs.String(), entries)
	}
	if !strings.Contains(entries, "evaluate_failed") {
		t.Fatal("the code is missing", entries)
	}
}

type checkTabDeadline struct{ t *testing.T }

func (c checkTabDeadline) RoundTrip(r *http.Request) (*http.Response, error) {
	deadline, ok := r.Context().Deadline()
	if !ok || time.Until(deadline) < 24*time.Second {
		c.t.Errorf("short tab RPC deadline %v", deadline)
	}
	return http.DefaultTransport.RoundTrip(r)
}

func TestBrowserTabNavigationFailureKeepsViewer(t *testing.T) {
	a, b, f := browserApp(t)
	view := browserClaim(t, a, browserLink(t, a, startWeb(t, a, webCaller)))
	a.longHTTPClient.Transport = checkTabDeadline{t}
	a.httpClient.Timeout = time.Nanosecond // Ensure tab navigation uses the longer transport.
	f.hook = func(req bridgeRequest) any {
		if req.Action != "browser_owner_tab" {
			return nil
		}
		if req.DeadlineMs != 15000 {
			t.Errorf("Android budget changed to %d", req.DeadlineMs)
		}
		if req.Params["op"] == "reload" {
			return map[string]string{"error_code": "navigation_timeout", "outcome": "unknown"}
		}
		return map[string]string{"error_code": "navigation_failed"}
	}
	for i, op := range []string{"reload", "open", "goto"} {
		m := takeMessage{Session: view.Session, Op: op, Page: "p1", URL: testOrigin}
		code := "navigation_failed"
		if op == "reload" {
			code = "navigation_timeout"
		}
		takeDo(t, a, "tab", m, code)
		if onlyViewer(a).version != uint64(i+1) || onlyViewer(a).viewer != view.Session || !onlyViewer(a).blocked() {
			t.Fatal("lost viewer or stale version")
		}
	}
	a.httpClient.Timeout = phoneRPCTimeout
	if frame := takeDo(t, a, "frame", view, "").(*takeFrame); frame.Version != 3 || frame.Page != "p1" || b.count("browser_owner_tab") != 3 {
		t.Fatal(frame, b.list())
	}
	takeDo(t, a, "end", view, "")
}

func TestScriptsSharedAcrossPairedClients(t *testing.T) {
	a, _ := webApp(t)
	for _, target := range []string{"phone", "browser", "both"} {
		if m, failed := callScriptTool(t, a, webCaller, "scripts", map[string]any{"action": "save", "name": "shared", "target": target, "code": "return 123"}); failed || m["saved"] != true {
			t.Fatal(m)
		}
		if m, failed := callScriptTool(t, a, fullCaller, "run", map[string]any{"name": "shared"}); failed || m["result"] != float64(123) {
			t.Fatal(m)
		}
	}
	if m, failed := callScriptTool(t, a, bothCaller, "scripts", map[string]any{"action": "delete", "name": "shared"}); failed || m["deleted"] != true {
		t.Fatal(m)
	}
}

func TestBrowserConfirmationAndTurn(t *testing.T) {
	for _, source := range []string{"agent", "owner"} {
		t.Run(source, func(t *testing.T) {
			a, b, f := browserApp(t)
			task := startWeb(t, a, webCaller)
			token := "first"
			turn := uint64(1<<53 + 1) // Do not round-trip a Java long through float64.
			f.hook = func(req bridgeRequest) any {
				switch req.Action {
				case "browser_owner_status", "browser_owner_invite", "browser_owner_begin":
					out := map[string]any{"ok": true, "available": true, "client_id": f.taskClient, "space_id": task,
						"state": f.state, "page": f.page, "origin": testOrigin, "tabs": f.tabs, "prepare_token": token}
					if req.Action == "browser_owner_begin" {
						if req.Params["space_id"] != task || req.Params["prepare_token"] != token {
							t.Error("begin did not name the confirmed task and token")
						}
						out["state"], out["locked"], out["takeover"] = "owner_active", true, turn
					}
					return out
				case "browser_owner_disconnect", "browser_owner_return", "browser_owner_end":
					if req.Params["takeover"] != float64(turn) || req.Params["session"] == nil {
						t.Error("missing or stale turn")
					}
				}
				return nil
			}
			var key string
			if source == "owner" {
				key = takeDo(t, a, "browser", takeMessage{SpaceID: onlySpace(a).id}, "").(map[string]string)["request"]
			} else {
				key = browserLink(t, a, task)
				info := takeDo(t, a, "status", takeMessage{Request: key}, "").(map[string]any)
				if info["prepare_token"] != nil {
					t.Error("confirmation token exposed")
				}
			}
			claim := takeDo(t, a, "claim", takeMessage{Request: key, Origin: testOrigin}, "").(map[string]string)
			if onlyViewer(a).bound.takeover != turn || claim["takeover"] != "" {
				t.Fatal("turn was rounded or exposed")
			}
			takeDo(t, a, "disconnect", takeMessage{Session: claim["session"]}, "")
			token, turn = "second", turn+1
			view := browserClaim(t, a, key)
			if source == "owner" {
				takeDo(t, a, "end", view, "")
			} else {
				takeDo(t, a, "release", view, "")
			}
			if b.count("browser_owner_begin") != 2 || b.count("browser_owner_disconnect") != 1 || onlyViewer(a).blocked() {
				t.Fatal(b.list())
			}
		})
	}
}

func TestBrowserReconnectFailureDisconnectsNewViewer(t *testing.T) {
	for _, tc := range []struct {
		code    string
		restart bool
	}{
		{"page_changed", false}, {"bridge_bad_response", true}, {"unknown", false},
	} {
		t.Run(tc.code, func(t *testing.T) {
			a, b, f := browserApp(t)
			key := browserLink(t, a, startWeb(t, a, webCaller))
			takeDo(t, a, "disconnect", browserClaim(t, a, key), "")
			if tc.restart {
				a = newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
				a.state.OwnerSessions["owner"] = OwnerSessionRecord{ExpiresAt: a.now().Add(time.Hour).UnixMilli()}
				key = takeDo(t, a, "browser", takeMessage{SpaceID: f.id}, "").(map[string]string)["request"]
			}
			var session string
			f.hook = func(req bridgeRequest) any {
				switch req.Action {
				case "browser_owner_begin":
					if f.state == "owner_active" {
						return map[string]any{"error_code": "owner_control"}
					}
					if session == "" {
						session = optString(req.Params, "session")
						f.state, f.locked = "owner_active", true
						switch tc.code {
						case "bridge_bad_response":
							return map[string]any{"ok": true, "tabs": f.tabs}
						case "unknown":
							return map[string]any{"outcome": "unknown"}
						}
					}
				case "browser_owner_disconnect":
					if req.Params["session"] != session || req.Params["takeover"] != nil {
						t.Error("disconnect must name only the failed session")
					}
				}
				return nil
			}
			takeDo(t, a, "claim", takeMessage{Request: key, Origin: "https://old.example.org"}, tc.code)
			if !onlyViewer(a).blocked() || b.count("browser_owner_disconnect") != 2 || b.count("browser_owner_end") != 0 {
				t.Fatal(b.list())
			}
			takeDo(t, a, "end", browserClaim(t, a, key), "")
		})
	}
}

func TestBrowserClaimFinishesDuringAbort(t *testing.T) {
	a, b, f := browserApp(t)
	key := browserLink(t, a, startWeb(t, a, webCaller))
	var session string
	f.hook = func(req bridgeRequest) any {
		switch req.Action {
		case "browser_owner_begin":
			session = optString(req.Params, "session")
			return map[string]any{"outcome": "unknown"}
		case "browser_invite_end":
			f.state, f.locked = "owner_active", true
			return map[string]any{"error_code": "space_lost"}
		case "browser_owner_end":
			if req.Params["session"] != session || !onlyViewer(a).blocked() {
				t.Error("must end this session before releasing the hold")
			}
		}
		return nil
	}
	takeDo(t, a, "claim", takeMessage{Request: key, Origin: testOrigin}, "unknown")
	if b.count("browser_owner_status") != 2 || b.count("browser_owner_end") != 1 || onlyViewer(a).blocked() {
		t.Fatal(b.list())
	}
}

// Virtual time cannot advance across real sockets. Keep the sealed RPC
// exchange in the test clock so ten minutes of phone work take no wall time.
type browserTestTransport struct{ http.Handler }

func (tr browserTestTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	w := httptest.NewRecorder()
	tr.ServeHTTP(w, r)
	return w.Result(), nil
}

func TestMixedRunKeepsBrowserTaskAlive(t *testing.T) {
	checked, fail := newTSChecker().check(t.Context(), tsRequest{Target: "both", Code: `for (let i=0; i<125; i++) phone.sleep(5000); return true`})
	if fail != nil {
		t.Fatal(fail)
	}
	a := newApp(t.TempDir(), "http://phone.invalid/rpc", "secret")
	synctest.Test(t, func(t *testing.T) {
		touches := 0
		a.httpClient = &http.Client{Transport: browserTestTransport{newLocalLink("secret").handler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			var req bridgeRequest
			if json.NewDecoder(r.Body).Decode(&req) != nil || req.Action != "browser_touch" || req.Params["space_id"] != "slive" || req.CallerID != bothCaller.ClientID || req.LeaseTTLMs != 0 {
				t.Errorf("unexpected request %+v", req)
			}
			touches++
			w.Write([]byte(`{"ok":true,"result":{"ok":true}}`))
		}))}}
		a.browser.storeLocked(browserTask{id: "slive", client: bothCaller.ClientID, started: true})
		run, pe := a.reserveBrowser(bothCaller, "slive")
		if pe != nil {
			t.Fatal(pe)
		}
		defer run.finish()
		out := a.runScript(t.Context(), scriptOptions{Checked: &checked, Task: run, Caller: bothCaller})
		synctest.Wait()
		if out["result"] != true || touches != 4 {
			t.Fatal(out, touches)
		}
		time.Sleep(4 * time.Minute)
		synctest.Wait()
		if touches != 4 {
			t.Fatal("kept touching after the run")
		}
	})
}

func TestBrowserTimeoutShowsOnlySurvivingTabs(t *testing.T) {
	for _, method := range []string{`evaluate("new Promise(() => {})")`, `cdp("DOM.enable")`} {
		a, b, f := browserApp(t)
		task := startWeb(t, a, webCaller)
		f.hook = func(req bridgeRequest) any {
			if req.Action == "browser_evaluate" || req.Action == "browser_cdp" {
				f.tabs = f.tabs[1:]
				return map[string]any{"error_code": "deadline_exceeded", "outcome": "unknown"}
			}
			return nil
		}
		out := checkedRun(t, a, webCaller, "browser", task, `browser.page("p1").`+method)
		if out["error_code"] != "deadline_exceeded" || out["outcome"] != "unknown" || out["space_id"] != task {
			t.Fatal(out)
		}
		summary := out["space"].(map[string]any)
		if tabs := testJSONV1(summary["tabs"]); strings.Contains(tabs, `"label":"p1"`) || !strings.Contains(tabs, `"label":"p2"`) || summary["page"] == "p1" {
			t.Fatal(summary, b.list())
		}
	}
}

func TestAgentStatusOmitsOwnerTabTitles(t *testing.T) {
	a, _, f := browserApp(t)
	startWeb(t, a, webCaller)
	f.mu.Lock()
	f.tabs[0].Title = "Private title"
	f.mu.Unlock()
	check := func() {
		st := testJSONV1(a.browserStatus(t.Context(), webCaller))
		if !strings.Contains(st, "p1") || strings.Contains(st, "title") {
			t.Fatal(st)
		}
	}
	check()
	key := takeDo(t, a, "browser", takeMessage{SpaceID: onlySpace(a).id}, "").(map[string]string)["request"]
	check()
	view := browserClaim(t, a, key)
	frame := takeDo(t, a, "frame", view, "").(*takeFrame)
	if frame.Tabs != nil || frame.TabsVersion == 0 {
		t.Fatal("frame contained inventory or lacked a revision")
	}
	rows := takeDo(t, a, "tabs", view, "").(map[string]any)["tabs"].(*[]browserTab)
	if (*rows)[0].Title != "Private title" {
		t.Fatal("owner lost the title")
	}
	takeDo(t, a, "end", view, "")
}

func TestBrowserStaleConfirmation(t *testing.T) {
	for _, code := range []string{"space_lost", "stale_input"} {
		for _, reconnect := range []bool{false, true} {
			a, b, f := browserApp(t)
			key := browserLink(t, a, startWeb(t, a, webCaller))
			if reconnect {
				takeDo(t, a, "disconnect", browserClaim(t, a, key), "")
			}
			f.fail["owner_begin"] = code
			takeDo(t, a, "claim", takeMessage{Request: key, Origin: testOrigin}, code)
			if onlyViewer(a).blocked() != reconnect || onlyViewer(a).viewer != "" || b.count("browser_owner_end") != 0 || (b.count("browser_invite_end") == 1) == reconnect {
				t.Fatal(code, reconnect, b.list())
			}
		}
	}
}

func TestBrowserDisabledByOwner(t *testing.T) {
	a, b, f := browserApp(t)
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_status" {
			return map[string]any{"ok": true, "available": false, "reason": "disabled_by_owner", "state": "idle"}
		}
		return nil
	}
	st := a.browserStatus(t.Context(), webCaller)
	if st["available"] != false || st["reason"] != "disabled_by_owner" || st["error_code"] != "browser_unavailable" || !strings.Contains(optString(st, "hint"), "owner") {
		t.Fatal(st)
	}
	out := checkedRun(t, a, webCaller, "browser", "", `browser.open("https://example.org")`)
	if out["error_code"] != "browser_unavailable" || b.count("browser_open") != 0 {
		t.Fatal(out, b.list())
	}
}

func TestBrowserRecoveryConfirmsSpaceAfterGoRestart(t *testing.T) {
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	key := browserLink(t, a, task)
	takeDo(t, a, "disconnect", browserClaim(t, a, key), "")
	a = newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
	a.publicBase = "https://phone.example.com"
	f.hook = func(req bridgeRequest) any {
		switch req.Action {
		case "browser_owner_status":
			return map[string]any{"ok": true, "available": true, "client_id": f.taskClient, "space_id": task, "state": f.state,
				"page": f.page, "origin": testOrigin, "prepare_token": "recovery"}
		case "browser_owner_begin":
			if req.Params["space_id"] != task || req.Params["prepare_token"] != "recovery" {
				t.Error("recovery lost the displayed task or confirmation")
			}
		}
		return nil
	}
	a.state.OwnerSessions["owner"] = OwnerSessionRecord{ExpiresAt: a.now().Add(time.Hour).UnixMilli()}
	key = takeDo(t, a, "browser", takeMessage{SpaceID: task}, "").(map[string]string)["request"]
	view := browserClaim(t, a, key)
	takeDo(t, a, "end", view, "")
	if b.count("browser_owner_return") != 0 || onlyViewer(a).blocked() {
		t.Fatal(b.list())
	}
}

func TestBrowserLocalEnd(t *testing.T) {
	for _, tc := range []string{"stop", "clear during takeover", "missed notification"} {
		t.Run(tc, func(t *testing.T) {
			a, _, f := browserApp(t)
			ctl := newControlServer(t, a)
			task := startWeb(t, a, webCaller)
			ended := func() int {
				status, _ := control(t, ctl, "secret", "POST", "/control/browser-ended", testJSONV1(map[string]string{"space_id": task}))
				return status
			}
			held := tc == "clear during takeover"
			if held {
				browserClaim(t, a, browserLink(t, a, task))
			}
			if status := ended(); status != 409 || onlyViewer(a).blocked() != held {
				t.Fatalf("stale end notification: status %d, hold %v", status, onlyViewer(a).blocked())
			}
			f.mu.Lock()
			f.id, f.state, f.page, f.taskClient, f.tabs, f.locked = "", "idle", "", "", []browserTab{}, false
			f.mu.Unlock()
			if tc != "missed notification" {
				if status := ended(); status != 200 || onlyViewer(a).blocked() {
					t.Fatalf("local stop: status %d, hold %v", status, onlyViewer(a).blocked())
				}
			}
			if next := startWeb(t, a, bothCaller); next == task {
				t.Fatal("old task survived local end")
			}
		})
	}
}

func TestBrowserPhoneViewer(t *testing.T) {
	for _, mode := range []string{"watch", "waiting", "end"} {
		t.Run(mode, func(t *testing.T) {
			a, bridge, f := browserApp(t)
			ctl := newControlServer(t, a)
			task := startWeb(t, a, webCaller)
			request := ""
			if mode == "waiting" {
				request = browserLink(t, a, task)
			}
			f.mu.Lock()
			f.state, f.locked = "owner_active", true
			f.hook = func(req bridgeRequest) any {
				if req.Action == "browser_owner_status" {
					return map[string]any{"ok": true, "state": f.state, "locked": f.locked, "local": f.locked,
						"client_id": f.taskClient, "space_id": f.id, "prepare_token": "proof-" + f.state,
						"tabs": f.tabs}
				}
				return nil
			}
			f.mu.Unlock()
			change := func(op, token string, want int) {
				t.Helper()
				body := map[string]string{"op": op, "space_id": task, "prepare_token": token, "page": "p1"}
				if status, _ := control(t, ctl, "secret", "POST", "/control/browser-local", testJSONV1(body)); status != want {
					t.Fatalf("%s: status %d, want %d", op, status, want)
				}
			}
			change("claim", "old", 409)
			change("claim", "proof-owner_active", 200)
			if !onlyViewer(a).blocked() || !onlyViewer(a).localBrowser || len(onlyViewer(a).pending) > 0 || len(a.browser.runs) != 0 {
				t.Fatal("local hold was not exclusive")
			}
			m := takeMessage{Request: request, SpaceID: task}
			if info := takeDo(t, a, "status", m, "").(map[string]any); info["state"] != "active" || info["target"] != "browser" {
				t.Fatal(info)
			}
			takeDo(t, a, "claim", m, "busy")
			takeDo(t, a, "end", m, "disconnected")
			if bridge.count("browser_owner_begin")+bridge.count("browser_owner_end") != 0 {
				t.Fatal("remote took over")
			}
			change("return", "proof-ready", 409)
			if mode == "end" {
				f.mu.Lock()
				f.id, f.taskClient, f.state, f.locked, f.tabs = "", "", "idle", false, []browserTab{}
				f.mu.Unlock()
				if status, _ := control(t, ctl, "secret", "POST", "/control/browser-ended", testJSONV1(map[string]string{"space_id": task})); status != 200 || onlyViewer(a).blocked() || onlySpace(a).id != "" {
					t.Fatal("owner end did not release the hold")
				}
				return
			}
			f.mu.Lock()
			f.state, f.locked = "ready", false
			f.tabs[0].Title = "Private"
			f.mu.Unlock()
			change("return", "proof-ready", 200)
			change("claim", "proof-owner_active", 409)
			if onlyViewer(a).blocked() || !onlySpace(a).fresh || onlySpace(a).id != task || onlySpace(a).page != "p1" ||
				onlySpace(a).tabs[0].Title != "" || !onlySpace(a).pending.IsZero() {
				t.Fatal(onlySpace(a))
			}
			r, pe := a.reserveBrowser(webCaller, task)
			if pe != nil {
				t.Fatal(pe)
			}
			change("return", "proof-ready", 200)
			if !r.valid() {
				t.Fatal("a delayed receipt evicted a later run")
			}
			r.finish()
		})
	}
}

func TestBrowserFirstDoesNotAcquirePhoneLease(t *testing.T) {
	for _, target := range []string{"both", "browser"} {
		a, _, _ := browserApp(t)
		out := checkedRun(t, a, bothCaller, target, "", `return browser.open("https://example.org").label`)
		if out["ok"] != true || a.lease.snapshot("") != nil {
			t.Fatal(target, out)
		}
	}
}

func TestWebTargetRefObject(t *testing.T) {
	a, b := webApp(t)
	task := startWeb(t, a, webCaller)
	run := func(src string) map[string]any {
		return checkedRun(t, a, webCaller, "browser", task, `const page = browser.page("p1"); `+src)
	}
	for _, target := range []string{`{ref:"bad"}`, `{ref:"5"}`, `{ref:"@5",css:"a"}`, `{ref:"@5",role:"link",name:"Go"}`} {
		if m := run(`page.click(` + target + `)`); m["error_code"] != "type_error" || m["executed"] != false {
			t.Errorf("preflight accepted %s", target)
		}
	}
	for _, target := range []string{
		`{ref:"bad"}`, `{ref:"5"}`, `{ref:"@0"}`, `{ref:"@05"}`, `{ref:" @5"}`, `{ref:"@12345678901234567"}`,
		`{ref:null}`, `{ref:5}`, `{ref:"@5",css:"a"}`, `{ref:"@5",role:"link",name:"Go"}`,
		`{ref:"@5",extra:true}`, `{ref:undefined,css:"a"}`, `{ref:"@5",css:undefined}`,
	} {
		if m := run(`page.click(` + target + ` as any)`); m["error_code"] != "invalid_args" {
			t.Errorf("runtime accepted %s", target)
		}
	}
	for _, src := range []string{`page.type("x",{target:{ref:"bad"} as any})`, `page.scroll("down",{target:{ref:"@5",css:"a"} as any})`} {
		if m := run(src); m["error_code"] != "invalid_args" {
			t.Errorf("runtime accepted %s", src)
		}
	}
	if b.count("browser_click")+b.count("browser_type")+b.count("browser_scroll") != 0 {
		t.Fatal("invalid target reached Android")
	}
	out := run(`
		page.click({ref:"@5"})
		page.type("x", {target:{ref:"@5"}})
		page.scroll("down", {target:{ref:"@5"}})
		page.find({ref:"@5"})
		page.wait({ref:"@5"})
		page.paste({ref:"@5"})
		return page.readField({ref:"@5"})`)
	if out["ok"] != true || out["result"] != "test" {
		t.Fatal(out["stage"], out["error_code"])
	}
	for _, op := range []string{"click", "type", "scroll", "find", "wait", "paste", "read_field"} {
		i := slices.Index(b.list(), "browser_"+op)
		if i < 0 || !reflect.DeepEqual(b.params[i]["target"], map[string]any{"ref": "@5"}) {
			t.Errorf("incorrect target for %s", op)
		}
	}
}

func TestPagePasteContract(t *testing.T) {
	const signature = "paste(target?: WebTarget): BrowserReceipt"
	for _, guide := range []string{apiDeclarations("browser"), apiDeclarations("both"), scriptGuide("page.paste"), scriptGuide("browser")} {
		if !strings.Contains(guide, signature) {
			t.Fatal("missing page.paste declaration")
		}
	}
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	run := func(src string) map[string]any {
		return checkedRun(t, a, webCaller, "browser", task, `const p = browser.page("p1"); `+src)
	}
	for _, src := range []string{`p.paste(null)`, `p.paste("bad")`, `p.paste({css:"#a",text:"x"})`, `p.paste("@2", true)`} {
		if m := run(src); m["error_code"] != "type_error" {
			t.Error("preflight should refuse", src)
		}
	}
	for _, arg := range []string{`null`, `false`, `""`, `"@0"`, `{}`, `{css:""}`, `{css:"#x",name:"x"}`, `{role:"textbox"}`, `{text:"x"}`, `"@2", true`} {
		if m := run(`(p as any).paste(` + arg + `)`); m["error_code"] != "invalid_args" {
			t.Error("runtime should refuse", arg, m["error_code"])
		}
	}
	if b.count("browser_paste") != 0 {
		t.Fatal("invalid input reached Android")
	}
	for _, tc := range []struct {
		arg    string
		target any
	}{
		{"", nil}, {`"@2"`, "@2"}, {`{css:"#note"}`, map[string]any{"css": "#note"}},
		{`{role:"textbox",name:"Text"}`, map[string]any{"role": "textbox", "name": "Text"}},
	} {
		f.hook = func(req bridgeRequest) any {
			if req.Action != "browser_paste" {
				return nil
			}
			want := map[string]any{"space_id": task, "page": "p1"}
			if tc.target != nil {
				want["target"] = tc.target
			}
			if !reflect.DeepEqual(req.Params, want) {
				t.Error("incorrect paste parameters")
			}
			return map[string]any{"ok": true, "outcome": "sent", "popups": []any{map[string]any{
				"label": "p2", "openedBy": "site", "opener": "p1", "title": "private",
			}}, "blockedPopups": 1, "text": "private", "length": 7}
		}
		out := run(`const r: DroidPod.BrowserReceipt = p.paste(` + tc.arg + `); return r`)
		if out["ok"] != true || out["mutating_calls"] != float64(1) || out["outcome"] != outcomeSent ||
			testJSONV1(out["result"]) != `{"blockedPopups":1,"popups":[{"label":"p2","openedBy":"site","opener":"p1"}]}` ||
			strings.Contains(testJSONV1(out), "private") {
			t.Error("paste must return only popup metadata", out["error_code"])
		}
	}
	if b.count("browser_paste") != 4 || b.count("clipboard") != 0 || b.count("browser_type") != 0 {
		t.Fatal("expected one sealed paste per call")
	}
	for _, code := range []string{"clipboard_empty", "clipboard_unavailable", "clipboard_protected", "invalid_state", "sensitive_field", "not_editable"} {
		f.hook = func(req bridgeRequest) any {
			if req.Action == "browser_paste" {
				return map[string]any{"outcome": "not_sent", "error_code": code}
			}
			return nil
		}
		m := run("p.paste()")
		if m["error_code"] != code || m["outcome"] != outcomeNotSent || m["mutating_calls"] != float64(0) || !activityCodes[code] {
			t.Error("incorrect refusal", code, m["error_code"], m["outcome"])
		}
	}
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_paste" {
			return map[string]any{"ok": true}
		}
		return nil
	}
	if m := run("try { p.paste() } catch {} p.press('Enter')"); m["outcome"] != outcomeUnknown || b.count("browser_press") != 0 {
		t.Error("missing delivery status must stop the script")
	}
}

func TestBrowserClaimKeepsSleepingTabs(t *testing.T) {
	for _, direct := range []bool{false, true} {
		t.Run(strconv.FormatBool(direct), func(t *testing.T) {
			a, b, f := browserApp(t)
			task := startWeb(t, a, webCaller)
			for i := 2; i <= 6; i++ {
				f.tabs = append(f.tabs, browserTab{Label: "p" + strconv.Itoa(i), OpenedBy: "agent"})
			}
			f.page = "p6"
			var key string
			want := "p1"
			if direct {
				want = "p6"
				key = takeDo(t, a, "browser", takeMessage{SpaceID: onlySpace(a).id}, "").(map[string]string)["request"]
			} else {
				key = browserLink(t, a, task)
			}
			f.hook = func(req bridgeRequest) any {
				if req.Action == "browser_owner_begin" && req.Params["page"] != want {
					t.Error("wrong claim target")
				}
				if req.Action == "browser_owner_frame" {
					return map[string]any{"ok": true, "tabs_version": 1, "tab_count": 6, "unchanged": true, "page": want, "wake_failed": !direct}
				}
				return nil
			}
			view := browserClaim(t, a, key)
			frame := takeDo(t, a, "frame", view, "").(*takeFrame)
			if view.Page != want || !frame.Unchanged || frame.WakeFailed == direct || !onlyViewer(a).blocked() {
				t.Fatal("lost claim before first paint")
			}
			takeDo(t, a, "release", view, "")
			if len(onlySpace(a).tabs) != 6 || b.count("browser_invite_end")+b.count("browser_owner_end") != 0 {
				t.Fatal("aborted a valid claim")
			}
		})
	}
}

func TestBrowserReturnSummaryStartsWithActiveTab(t *testing.T) {
	for _, page := range []string{"p1", "p92", "p100"} {
		a, _, f := browserApp(t)
		task := startWeb(t, a, webCaller)
		key := browserLink(t, a, task)
		view := browserClaim(t, a, key)
		for i := 2; i <= 100; i++ {
			f.tabs = append(f.tabs, browserTab{Label: "p" + strconv.Itoa(i), OpenedBy: "owner", Title: "private"})
		}
		view.Page, view.Op = page, "select"
		takeDo(t, a, "tab", view, "")
		takeDo(t, a, "release", view, "")
		rows := onlySpace(a).summary()["tabs"].([]browserTab)
		if len(rows) != 50 || rows[0].Label != page {
			t.Fatal("active tab must lead summary")
		}
		seen := map[string]bool{}
		for _, row := range rows {
			if seen[row.Label] || row.Title != "" {
				t.Fatal("duplicates or owner data")
			}
			seen[row.Label] = true
		}
	}
}

func onlySpace(a *App) browserTask {
	a.browser.mu.Lock()
	defer a.browser.mu.Unlock()
	for _, v := range a.browser.spaces {
		return v
	}
	return browserTask{}
}
func onlyViewer(a *App) *takeControl {
	for _, v := range a.browser.viewerList() {
		if v.blocked() {
			return v
		}
	}
	for _, v := range a.browser.viewerList() {
		return v
	}
	return &takeControl{}
}

func TestConcurrentSpaceRuns(t *testing.T) {
	entered := make(chan string, 2)
	release := make(chan struct{})
	a, _ := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "browser_status":
			return map[string]any{"ok": true, "available": true, "spaces": []any{}}
		case "browser_space_use_or_create":
			name := optString(req.Params, "name")
			entered <- name
			select {
			case <-release:
			case <-time.After(10 * time.Second):
				t.Error("parallel binding timed out")
			}
			return map[string]any{"ok": true, "created": true, "space": map[string]any{"space_id": "s" + name, "name": name, "state": "ready", "tabs": []any{}}}
		}
		return nil
	})
	var wg sync.WaitGroup
	results := make(chan map[string]any, 2)
	for _, name := range []string{"alpha", "beta"} {
		wg.Go(func() {
			results <- checkedRun(t, a, webCaller, "browser", "", `return browser.useOrCreateSpace("`+name+`").space_id`)
		})
	}
	defer wg.Wait()
	defer close(release)
	for range 2 {
		select {
		case <-entered:
		case out := <-results:
			t.Fatal(out)
		case <-time.After(5 * time.Second):
			t.Fatal("different spaces blocked each other")
		}
	}
	if out := checkedRun(t, a, webCaller, "browser", "", `return browser.useOrCreateSpace("alpha")`); out["error_code"] != "busy" {
		t.Fatal(out)
	}
	release <- struct{}{}
	release <- struct{}{}
	for range 2 {
		out := <-results
		if out["ok"] != true || out["space_id"] != out["result"] {
			t.Fatal(out)
		}
	}
	r, e := a.reserveBrowser(webCaller, "salpha")
	if e != nil {
		t.Fatal(e)
	}
	defer r.finish()
	if _, e := a.reserveBrowser(webCaller, "salpha"); e == nil || e.Code != "busy" {
		t.Fatal(e)
	}
	if _, e := a.reserveBrowser(bothCaller, "salpha"); e == nil || e.Code != "space_lost" {
		t.Fatal(e)
	}
	other, e := a.reserveBrowser(webCaller, "sbeta")
	if e != nil {
		t.Fatal(e)
	}
	defer other.finish()
	a.browser.interrupt(bothCaller.ClientID)
	if !r.valid() || !other.valid() {
		t.Fatal("unrelated revoke")
	}
	a.browser.interrupt(webCaller.ClientID)
	if r.valid() || other.valid() {
		t.Fatal("revoked reservations survived")
	}
}

func TestBrowserReviewRegressions(t *testing.T) {
	// H2: browserReady refuses a Space Android marks busy.
	t.Run("busy_space_rejected_on_ready", func(t *testing.T) {
		a, _ := newScriptApp(t, func(req bridgeRequest) any {
			if req.Action == "browser_status" {
				return map[string]any{
					"ok": true, "available": true,
					"spaces": []any{map[string]any{
						"space_id": "sbusy", "state": "ready", "busy": true,
						"tabs": []any{map[string]any{"label": "p1", "openedBy": "agent"}},
					}},
				}
			}
			return nil
		})
		r, pe := a.reserveBrowser(webCaller, "sbusy")
		if pe != nil {
			t.Fatal(pe)
		}
		defer r.finish()
		if pe := a.browserReady(context.Background(), webCaller, r); pe == nil || pe.Code != "busy" {
			t.Fatalf("expected busy, got %#v", pe)
		}
	})

	// M4: fatal useSpace errors (owner_control / space_lost) cannot be swallowed by try/catch.
	t.Run("use_space_fatal_errors_stop_script", func(t *testing.T) {
		phoneCalled := false
		a, _ := newScriptApp(t, func(req bridgeRequest) any {
			switch req.Action {
			case "browser_space_list", "browser_status":
				return map[string]any{
					"ok": true, "available": true,
					"spaces": []any{map[string]any{
						"space_id": "sheld", "state": "owner_active",
						"tabs": []any{map[string]any{"label": "p1", "openedBy": "agent"}},
					}},
				}
			case "get_tree":
				phoneCalled = true
				return map[string]any{"ok": true, "nodes": []any{}}
			}
			return nil
		})
		for _, code := range []struct {
			id, want string
		}{{"sheld", "owner_control"}, {"smissing", "space_lost"}} {
			phoneCalled = false
			out := checkedRun(t, a, bothCaller, "both", "", `try { browser.useSpace("`+code.id+`") } catch (e) {} phone.read(); return "survived"`)
			if out["error_code"] != code.want {
				t.Fatalf("id=%s: expected %s, got %#v", code.id, code.want, out)
			}
			if phoneCalled {
				t.Fatalf("id=%s: subsequent host call executed after fatal error", code.id)
			}
		}
	})

	// M3: staged browser upload recovers after Pause/Resume clears Go's Space cache.
	t.Run("upload_recovers_after_cache_clear", func(t *testing.T) {
		staged := 0
		a, _ := newScriptApp(t, func(req bridgeRequest) any {
			switch req.Action {
			case "browser_status":
				return map[string]any{
					"ok": true, "available": true,
					"spaces": []any{map[string]any{
						"space_id": "sready", "state": "ready",
						"tabs": []any{map[string]any{"label": "p1", "openedBy": "agent"}},
					}},
				}
			case "browser_stage":
				staged++
				return map[string]any{"ok": true}
			}
			return nil
		})
		// Simulate Pause clearing Go's cache while Android keeps the ready Space.
		a.browser.interrupt("")
		req := httptest.NewRequest(http.MethodPost, "/files?purpose=browser&space_id=sready&filename=hello.txt", strings.NewReader("hello"))
		req.Header.Set("Content-Type", "text/plain")
		rec := httptest.NewRecorder()
		a.stageBrowserFile(context.Background(), rec, req, webCaller, a.take.epoch.Load(), time.Now().UnixMilli(), "hello.txt", "")
		if rec.Code != http.StatusCreated || staged == 0 {
			t.Fatalf("expected 201 after cache clear, got %d (%s), staged=%d", rec.Code, rec.Body.String(), staged)
		}
	})

	// M5: viewer registry does not grow across repeated create/invite/release cycles.
	t.Run("viewer_registry_retired_on_release", func(t *testing.T) {
		liveSpaces := map[string]bool{}
		a, _ := newScriptApp(t, func(req bridgeRequest) any {
			switch req.Action {
			case "browser_status":
				rows := []any{}
				for id := range liveSpaces {
					rows = append(rows, map[string]any{"space_id": id, "state": "ready", "tabs": []any{map[string]any{"label": "p1", "openedBy": "agent"}}})
				}
				return map[string]any{"ok": true, "available": true, "spaces": rows}
			case "browser_invite", "browser_invite_end":
				return map[string]any{"ok": true}
			case "browser_release":
				delete(liveSpaces, optString(req.Params, "space_id"))
				return map[string]any{"ok": true, "owner_tabs": 0}
			}
			return nil
		})
		for i := range 20 {
			sid := "scyc" + strconv.Itoa(i)
			liveSpaces[sid] = true
			a.browser.mu.Lock()
			a.browser.storeLocked(browserTask{id: sid, client: webCaller.ClientID, state: "ready", started: true, tabs: []browserTab{{Label: "p1", OpenedBy: "agent"}}})
			a.browser.mu.Unlock()
			a.browser.viewer(sid, true)
			out := a.browserTool(context.Background(), 1, "release", map[string]any{"space_id": sid}, webCaller)
			if out["isError"] == true {
				t.Fatalf("release %s failed: %#v", sid, out)
			}
		}
		a.browser.mu.Lock()
		n := len(a.browser.viewers)
		a.browser.mu.Unlock()
		if n != 0 {
			t.Fatalf("expected 0 leaked viewers, got %d", n)
		}
	})
}
