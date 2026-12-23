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
		"invite": "task_id page", "owner_status": "", "owner_invite": "page", "invite_end": "", "owner_begin": "session page task_id prepare_token",
		"owner_frame": "session after wait_ms", "owner_input": "session page document seq kind phase pointer x y dx dy key text",
		"owner_tab": "session page op mode url", "owner_disconnect": "session takeover", "owner_return": "session page takeover",
		"owner_end": "session allow_reuse takeover", "revoke": "client_id", "clear_profile": "", "authorize": "client_id",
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
				if action == "browser_owner_end" && (b.params[i]["session"] != nil || b.params[i]["takeover"] != nil) {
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
		{"goto", `browser.page("p1").goto("https://example.org")`, "navigation_failed", outcomeUnknown},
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
	for _, source := range []string{"invite", "tab", "begin"} {
		t.Run(source, func(t *testing.T) {
			a, b, f := browserApp(t)
			f.state, f.profile = "owner_tabs", webCaller.ClientID
			f.tabs = []browserTab{{Label: "p2", OpenedBy: "owner"}, {Label: "p3", OpenedBy: "owner"}}
			f.hook = func(req bridgeRequest) any {
				switch req.Action {
				case "browser_owner_status":
					if source == "begin" && f.state == "owner_disconnected" {
						return map[string]any{"ok": true, "state": f.state, "available": true, "client_id": f.profile, "tabs": f.tabs}
					}
					if source == "tab" && f.state == "owner_tabs" {
						return map[string]any{"ok": true, "state": f.state, "available": true, "client_id": f.profile,
							"tabs": []map[string]string{{"label": "p2", "openedBy": "owner", "origin": testOrigin}, {"label": "p3", "openedBy": "owner", "origin": "https://different.example.org"}}}
					}
				case "browser_owner_invite":
					if source == "begin" {
						return map[string]string{"error_code": "task_not_found"}
					}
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
			key := takeDo(t, a, "browser", takeMessage{}, "").(map[string]string)["request"]
			if b.count("browser_owner_begin") != 0 || a.take.blocked() {
				t.Fatal("took control before consent")
			}
			if source == "begin" {
				takeDo(t, a, "claim", takeMessage{Request: key, Target: "browser"}, "confirm_origin")
				if a.take.viewer != "" || !a.take.blocked() || b.count("browser_owner_disconnect") != 1 {
					t.Fatal(b.list())
				}
			}
			view := browserClaim(t, a, key)
			if view.Page != "p2" || view.Session == "" || b.count("browser_owner_frame") != 0 || a.take.client.ClientID != "" {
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
	for _, code := range []string{"bridge_timeout", "internal_error", "browser_failed", "task_not_found", ""} {
		f.fail["owner_status"] = code
		info := takeDo(t, a, "status", takeMessage{Request: key}, "").(map[string]any)
		if info["state"] != "disconnected" || info["lost"] != (code == "task_not_found") || (info["retry"] == true) != (code != "" && code != "task_not_found") {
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
		if a.take.version != uint64(i+1) || a.take.viewer != view.Session || !a.take.blocked() {
			t.Fatal("lost viewer or stale version")
		}
	}
	a.httpClient.Timeout = phoneRPCTimeout
	if frame := takeDo(t, a, "frame", view, "").(*takeFrame); frame.Version != 3 || frame.Page != "p1" || b.count("browser_owner_tab") != 3 {
		t.Fatal(frame, b.list())
	}
	takeDo(t, a, "end", view, "")
}

func TestSaveCannotProbeHiddenScriptNames(t *testing.T) {
	for _, policy := range []string{scriptPolicyFull, scriptPolicyRunApproveSave} {
		a, _ := webApp(t)
		if _, err := a.setScriptPolicy(policy, false); err != nil {
			t.Fatal(err)
		}
		private, err := a.scripts.put("private", "old", "return 1", "old", true, true)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = a.scripts.saveIfHash("visible", "", "return 2", "owner", true, true, false, "", scriptDefinition{scriptAPIVersion, "browser", tsContract{}}); err != nil {
			t.Fatal(err)
		}
		save := func(c rpcCaller, target, name string) map[string]any {
			out, _ := callScriptTool(t, a, c, "scripts", map[string]any{"action": "save", "target": target, "name": name, "code": "return 3"})
			return out
		}
		for _, tc := range []struct {
			caller         rpcCaller
			target, hidden string
		}{{webCaller, "browser", "private"}, {fullCaller, "phone", "visible"}} {
			hidden, free := save(tc.caller, tc.target, tc.hidden), save(tc.caller, tc.target, "free")
			if hidden["error_code"] != "insufficient_scope" || testJSONV1(hidden) != testJSONV1(free) {
				t.Fatal(hidden, free)
			}
		}
		if s, _ := a.scripts.get("private"); s.version() != private.version() || a.scripts.count() != 2 {
			t.Fatal("changed hidden scripts")
		}
		for _, out := range []map[string]any{save(webCaller, "browser", "visible"), save(bothCaller, "browser", "fresh")} {
			if policy == scriptPolicyFull && out["saved"] != true || policy != scriptPolicyFull && out["approval_id"] == nil {
				t.Fatal(out)
			}
		}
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
					out := map[string]any{"ok": true, "available": true, "client_id": f.profile, "task_id": task,
						"state": f.state, "page": f.page, "origin": testOrigin, "tabs": f.tabs, "prepare_token": token}
					if req.Action == "browser_owner_begin" {
						if req.Params["task_id"] != task || req.Params["prepare_token"] != token {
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
				key = takeDo(t, a, "browser", takeMessage{}, "").(map[string]string)["request"]
			} else {
				key = browserLink(t, a, task)
				info := takeDo(t, a, "status", takeMessage{Request: key}, "").(map[string]any)
				if info["prepare_token"] != nil {
					t.Error("confirmation token exposed")
				}
			}
			claim := takeDo(t, a, "claim", takeMessage{Request: key, Origin: testOrigin}, "").(map[string]string)
			if a.take.bound.takeover != turn || claim["takeover"] != "" {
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
			if b.count("browser_owner_begin") != 2 || b.count("browser_owner_disconnect") != 1 || a.take.blocked() {
				t.Fatal(b.list())
			}
		})
	}
}

func TestBrowserStaleConfirmation(t *testing.T) {
	for _, code := range []string{"task_not_found", "stale_input"} {
		for _, reconnect := range []bool{false, true} {
			a, b, f := browserApp(t)
			key := browserLink(t, a, startWeb(t, a, webCaller))
			if reconnect {
				takeDo(t, a, "disconnect", browserClaim(t, a, key), "")
			}
			f.fail["owner_begin"] = code
			takeDo(t, a, "claim", takeMessage{Request: key, Origin: testOrigin}, code)
			if a.take.blocked() != reconnect || a.take.viewer != "" || b.count("browser_owner_end")+b.count("browser_invite_end") != 0 {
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

func TestBrowserRecoveryConfirmsTaskWithoutRestoringClient(t *testing.T) {
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	key := browserLink(t, a, task)
	takeDo(t, a, "disconnect", browserClaim(t, a, key), "")
	a = newApp(filepath.Dir(a.statePath), a.localRPCURL, "secret")
	a.publicBase = "https://phone.example.com"
	f.hook = func(req bridgeRequest) any {
		switch req.Action {
		case "browser_owner_status":
			return map[string]any{"ok": true, "client_id": f.profile, "task_id": task, "state": f.state,
				"page": f.page, "origin": testOrigin, "prepare_token": "recovery"}
		case "browser_owner_begin":
			if req.Params["task_id"] != task || req.Params["prepare_token"] != "recovery" {
				t.Error("recovery lost the displayed task or confirmation")
			}
		}
		return nil
	}
	view := browserClaim(t, a, "")
	takeDo(t, a, "release", view, "no_agent")
	takeDo(t, a, "end", view, "")
	if b.count("browser_owner_return") != 0 || a.take.blocked() {
		t.Fatal(b.list())
	}
}
