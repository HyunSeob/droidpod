package main

import (
	"encoding/json"
	"net/http"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

const testOrigin = "https://shop.example.org"

type browserFixture struct {
	mu                                 sync.Mutex
	state, id, page, profile, returned string
	locked                             bool
	tabs                               []browserTab
	fail                               map[string]string
	hook                               func(bridgeRequest) any
}

func (f *browserFixture) reply(t *testing.T, req bridgeRequest) any {
	f.mu.Lock()
	defer f.mu.Unlock()
	action := strings.TrimPrefix(req.Action, "browser_")
	p := req.Params
	allowed, ok := map[string]string{
		"status": "", "open": "url mode task_id", "tabs": "task_id", "goto": "task_id page url",
		"back": "task_id page", "reload": "task_id page", "close": "task_id page", "resize": "task_id page mode",
		"snapshot": "task_id page", "find": "task_id page target", "read_field": "task_id page target",
		"click": "task_id page target", "type": "task_id page target text", "scroll": "task_id page direction target",
		"wait": "task_id page target state timeout_ms", "screenshot": "task_id page format", "release": "task_id",
		"invite": "task_id page", "owner_status": "", "owner_invite": "page", "invite_end": "", "owner_begin": "session page",
		"owner_frame": "session after wait_ms", "owner_input": "session page document seq kind phase pointer x y dx dy key text",
		"owner_tab": "session page op mode url", "owner_disconnect": "session", "owner_return": "session page",
		"owner_end": "session allow_reuse", "revoke": "client_id", "clear_profile": "", "authorize": "client_id",
	}[action]
	if !ok {
		t.Errorf("unknown browser action %s", action)
	}
	if action == "owner_input" {
		allowed = "session page document seq kind " + map[string]string{
			"compose": "text", "commit": "text", "key": "key", "touch": "x y phase pointer",
			"mouse": "x y phase", "wheel": "x y dx dy",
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
	for k := range p {
		if !slices.Contains(strings.Fields(allowed), k) {
			t.Errorf("%s sent unexpected %s", action, k)
		}
	}
	owner := strings.HasPrefix(action, "owner_") || slices.Contains([]string{"invite_end", "clear_profile", "authorize", "revoke"}, action)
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
	if !owner && action != "status" && (f.id == "" && (action != "open" || p["task_id"] != nil) || f.id != "" && p["task_id"] != f.id) {
		t.Errorf("wrong task on %s", action)
	}
	m := map[string]any{"ok": true}
	p1 := browserTab{Label: "p1", OpenedBy: "agent"}
	p2 := browserTab{Label: "p2", OpenedBy: "site", Opener: "p1"}
	switch action {
	case "open":
		f.profile = req.CallerID
		f.state, f.page = "ready", "p1"
		if f.id == "" {
			f.id = "t" + randomB64(9)
		}
		f.tabs = []browserTab{p1}
		m["page"] = "p1"
	case "status":
		m["available"], m["authorized"], m["locked"], m["state"] = true, !f.locked, f.locked, f.state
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
	case "click", "type", "scroll":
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
	case "owner_frame":
		m["tabs"] = f.tabs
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
		if p["allow_reuse"] != false {
			t.Error("unsafe reuse")
		}
		f.id, f.page, f.state, f.locked, f.tabs = "", "", "idle", true, []browserTab{}
	case "clear_profile":
		f.locked, f.profile = false, ""
	case "authorize":
		f.locked, f.profile = false, optString(p, "client_id")
	}
	if owner {
		m["state"], m["available"], m["client_id"], m["locked"], m["used"], m["tabs"] = f.state, true, f.profile, f.locked, false, f.tabs
		if f.page != "" {
			m["page"], m["origin"] = f.page, testOrigin
		}
		if f.id != "" {
			m["task_id"] = f.id
		}
	} else if f.id != "" && f.state == "ready" {
		task := map[string]any{"task_id": f.id, "state": "ready", "tabs": f.tabs}
		if f.returned != "" {
			task["returnedPage"] = f.returned
		}
		m["task"] = task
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
	out, failed := callScriptTool(t, a, webCaller, "request_control", map[string]any{"target": "browser", "task_id": task, "page": "p1"})
	if failed {
		t.Fatal(out)
	}
	return strings.TrimPrefix(out["url"].(string), a.publicBase+"/take#")
}

func TestBrowserStreamAndExplicitReturn(t *testing.T) {
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	key := browserLink(t, a, task)
	view, post := takeBrowserWithClaim(t, a, takeMessage{Request: key, Origin: testOrigin})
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
	if b.count("browser_owner_input") != 8 {
		t.Fatal(b.list())
	}
	post("disconnect", view, 200)
	stream.Body.Close()
	if !a.take.blocked() || b.count("browser_owner_disconnect") != 1 || b.count("browser_owner_return") != 0 {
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
	summary := status["task"].(map[string]any)
	if a.take.blocked() || summary["task_id"] != task || summary["returnedPage"] != "p2" || summary["snapshot_required"] != true {
		t.Fatal(status)
	}
	// A popup may close before the owner can ask the agent to continue.
	f.mu.Lock()
	f.returned = ""
	f.tabs = []browserTab{{Label: "p1", OpenedBy: "agent"}}
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_tabs" {
			return map[string]any{"ok": true, "tabs": f.tabs, "task": map[string]any{"task_id": f.id, "state": "ready", "tabs": f.tabs}}
		}
		return nil
	}
	f.mu.Unlock()
	out := checkedRun(t, a, webCaller, "browser", task, `const p=browser.page("p1"); p.snapshot();p.resize("mobile");p.scroll("down",{target:"@1"}); p.wait("@1",{timeout_ms:30000})`)
	if out["ok"] != true || a.browser.task.fresh || b.count("browser_resize") != 1 {
		t.Fatal(out, b.list())
	}
	if strings.Contains(testJSONV1(a.activity.list()), "한") {
		t.Fatal("owner input in activity log")
	}
}

func TestBrowserDirectEndLocksAcrossRestart(t *testing.T) {
	a, b, _ := browserApp(t)
	startWeb(t, a, webCaller)
	data := takeDo(t, a, "browser", takeMessage{}, "").(map[string]string)
	if b.count("browser_owner_invite") != 1 || b.count("browser_owner_frame") != 0 {
		t.Fatal(b.list())
	}
	view := browserClaim(t, a, data["request"])
	takeDo(t, a, "tab", takeMessage{Session: view.Session, Op: "open", URL: testOrigin}, "")
	takeDo(t, a, "tab", takeMessage{Session: view.Session, Op: "select", Page: "p1"}, "")
	takeDo(t, a, "end", view, "")
	if a.take.blocked() || a.browser.task.started || b.count("browser_owner_end") != 1 || b.count("browser_owner_return") != 0 {
		t.Fatal(b.list())
	}
	next := newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
	if out := checkedRun(t, next, webCaller, "browser", "", `browser.open("https://example.org")`); out["error_code"] != "profile_locked" || b.count("browser_authorize") != 0 {
		t.Fatal(out)
	}
	if !next.grantBrowser(t.Context(), next.authGen.Load(), webCaller.ClientID, browserFull) {
		t.Fatal("explicit reuse failed")
	}
	startWeb(t, next, webCaller)
	if b.count("browser_authorize") != 1 {
		t.Fatal(b.list())
	}
}

func TestBrowserHoldRecovery(t *testing.T) {
	for _, mode := range []string{"restart", "pause"} {
		t.Run(mode, func(t *testing.T) {
			a, b, f := browserApp(t)
			key := browserLink(t, a, startWeb(t, a, webCaller))
			browserClaim(t, a, key)
			if mode == "pause" {
				a.setPaused(true)
				a.setPaused(false)
			} else {
				a = newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
			}
			f.mu.Lock()
			f.id, f.page, f.tabs, f.state = "", "", []browserTab{}, "idle"
			f.mu.Unlock()
			info := takeDo(t, a, "status", takeMessage{}, "").(map[string]any)
			if info["state"] != "disconnected" || info["target"] != "browser" || !a.take.blocked() {
				t.Fatal(info)
			}
			if _, code := a.takeOperation(t.Context(), "end", "unknown", takeMessage{}); code != "unauthorized" {
				t.Fatal(code)
			}
			takeDo(t, a, "end", takeMessage{}, "")
			if a.take.blocked() || b.count("browser_owner_begin") != 1 || b.count("browser_owner_end") != 1 || b.count("take_end") != 0 {
				t.Fatal(b.list())
			}
			b.mu.Lock()
			defer b.mu.Unlock()
			for i, action := range b.actions {
				if action == "browser_owner_end" && b.params[i]["session"] != nil {
					t.Fatal("unexpected viewer")
				}
			}
		})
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
				if !a.browser.cleanup || b.count("browser_invite_end") != 1 {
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
			if b.count("browser_invite_end") == 0 || a.browser.cleanup || !a.browser.task.pending.IsZero() || a.browser.task.started {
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
			f.state, f.profile, f.id = "ready", webCaller.ClientID, "tRecovered"
			f.tabs = []browserTab{{Label: "p1", OpenedBy: "agent"}}
			return map[string]any{"outcome": "unknown", "error_code": "bridge_interrupted"}
		}
		return nil
	}
	out := checkedRun(t, a, webCaller, "browser", "", `browser.open("https://example.org")`)
	if out["outcome"] != "unknown" || out["task_id"] != "tRecovered" {
		t.Fatal(out)
	}
	status, _ := callScriptTool(t, a, webCaller, "status", map[string]any{})
	if status["task_id"] != "tRecovered" || b.count("browser_open") != 1 {
		t.Fatal(status)
	}
	for _, action := range []string{"tabs", "screenshot", "release", "status", "invite"} {
		for _, code := range []string{"task_not_found", "task_lost"} {
			f.fail[action] = code
			switch action {
			case "tabs":
				out = checkedRun(t, a, webCaller, "browser", "tRecovered", "return browser.tabs()")
			case "screenshot", "release", "invite":
				args := map[string]any{"target": "browser", "task_id": "tRecovered"}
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
			if out["error_code"] != code || a.browser.task.started {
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

func TestBrowserUnavailableBeforeApproval(t *testing.T) {
	for _, target := range []string{"browser", "both"} {
		a, b, f := browserApp(t)
		a.setScriptPolicy(scriptPolicySavedOnly, false)
		in := map[string]any{"target": target, "code": `browser.open("https://example.org")`}
		out, _ := callScriptTool(t, a, bothCaller, "run", in)
		id := out["approval_id"].(string)
		a.decideApproval(id, approvalApprovedOnce)
		in["approval_id"] = id
		for _, code := range []string{"browser_unavailable", "profile_locked", "browser_not_authorized", "profile_in_use"} {
			f.fail["status"] = code
			out, _ = callScriptTool(t, a, bothCaller, "run", in)
			approval, _ := a.approval(id)
			if out["error_code"] != code || approval.Used || b.count("browser_open") != 0 || a.lease.snapshot("") != nil {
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

func TestBrowserScriptPrivacyAndLegacyActivity(t *testing.T) {
	a, _ := webApp(t)
	if _, err := a.scripts.put("private", "old", "return 1", "old", true, true); err != nil {
		t.Fatal(err)
	}
	for _, action := range []string{"get", "delete", "run"} {
		for _, name := range []string{"private", "absent"} {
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
			state["task"] = map[string]any{"task_id": "tFromAndroid", "state": "ready", "tabs": []browserTab{{Label: "p1", OpenedBy: "agent"}}}
		}
		json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": state})
	})
	defer bridge.Close()
	a := newApp(t.TempDir(), bridge.URL, "secret")
	out := checkedRun(t, a, webCaller, "browser", "", `browser.open("https://example.org")`)
	mu.Lock()
	defer mu.Unlock()
	if out["outcome"] != "unknown" || out["task_id"] != "tFromAndroid" || opens != 1 {
		t.Fatal(out, opens)
	}
}

func TestBrowserOriginAndTargetAreBound(t *testing.T) {
	a, b, _ := browserApp(t)
	key := browserLink(t, a, startWeb(t, a, webCaller))
	takeDo(t, a, "claim", takeMessage{Request: key, Target: "phone"}, "request_expired")
	takeDo(t, a, "claim", takeMessage{Request: key, Target: "browser", Origin: "https://other.example.org"}, "page_changed")
	if b.count("browser_owner_frame") != 0 || !a.take.blocked() || b.count("browser_owner_disconnect") != 1 {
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
	for _, code := range strings.Fields(`invalid_args invalid_url blocked_scheme blocked_address protected_ui paused browser_unavailable browser_not_authorized
 profile_locked profile_in_use busy tab_limit task_not_found task_lost page_not_found owner_tab stale_ref ambiguous_selector no_match snapshot_required
 page_crashed page_closed waiting_for_owner owner_control stale_input no_agent node_disabled not_editable not_visible obscured sensitive_field no_history
 unsupported update_running navigation_failed navigation_timeout page_changed page_too_large wait_timeout screenshot_failed browser_failed deadline_exceeded
 request_cancelled storage_error internal_error`) {
		if !activityCodes[code] {
			t.Error(code)
		}
	}
}
