package main

import (
	"encoding/json"
	"os"
	"slices"
	"strings"
	"testing"
	"time"
)

var webCaller = rpcCaller{ClientID: "web", Scope: browserFull}
var bothCaller = rpcCaller{ClientID: "combined", Scope: scopeFull + " " + browserFull}

func checkedRun(t *testing.T, a *App, c rpcCaller, target, task, code string) map[string]any {
	t.Helper()
	in := map[string]any{"target": target, "code": code}
	if task != "" {
		in["task_id"] = task
	}
	out, _ := callScriptTool(t, a, c, "run", in)
	return out
}

func TestV1CatalogAndPreflight(t *testing.T) {
	a, b := newScriptApp(t, nil)
	resp := a.handleRPC(t.Context(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	data, err := json.Marshal(resp)
	if err != nil || len(data) > 16000 {
		t.Fatalf("catalog %d bytes: %v", len(data), err)
	}
	t.Logf("tools/list %d bytes", len(data))
	var got []string
	for _, tool := range mcpTools {
		got = append(got, tool["name"].(string))
	}
	if !slices.Equal(got, strings.Fields("run help screenshot status scripts request_control release files update")) {
		t.Fatal(got)
	}
	for _, name := range strings.Fields(`phone_request_control phone_status phone_get_tree phone_screenshot
 phone_click phone_clipboard phone_files phone_type phone_scroll phone_drag phone_pinch
 phone_key phone_wait phone_global_action phone_list_apps phone_open_app phone_open_url
 phone_release phone_notifications phone_reply_notification phone_read_list phone_update
 phone_script phone_run_script phone_scripts`) {
		m, failed := callScriptTool(t, a, fullCaller, name, map[string]any{})
		if !failed || m["error_code"] != "legacy_tool" || !strings.Contains(m["hint"].(string), "Refresh tool definitions and call help") || m["calls"] != float64(0) {
			t.Fatal(m)
		}
	}
	out := checkedRun(t, a, fullCaller, "phone", "", "phone.click('OK')\nphone.clik('Last')")
	if out["ok"] != false || out["stage"] != "typecheck" || out["executed"] != false || out["outcome"] != "not_sent" || out["calls"] != float64(0) || out["mutating_calls"] != float64(0) || out["error_code"] != "type_error" {
		t.Fatal(out)
	}
	d := out["diagnostics"].([]any)[0].(map[string]any)
	if d["line"] != float64(2) || d["column"] != float64(7) {
		t.Fatal(d)
	}
	for _, tc := range []struct {
		c                  rpcCaller
		target, code, want string
	}{
		{fullCaller, "browser", "return 1", "insufficient_scope"},
		{webCaller, "phone", "return 1", "insufficient_scope"},
		{webCaller, "both", "return 1", "insufficient_scope"},
		{bothCaller, "phone", "return browser.tabs()", "type_error"},
		{bothCaller, "browser", "return phone.read()", "type_error"},
		{bothCaller, "phone", "let p: DroidPod.Page", "type_error"},
		{readCaller, "phone", "phone.click('OK')", "type_error"},
		{rpcCaller{ClientID: "web", Scope: browserRead}, "browser", `browser.open("https://example.org")`, "type_error"},
	} {
		if got := checkedRun(t, a, tc.c, tc.target, "", tc.code); got["error_code"] != tc.want {
			t.Fatal(tc, got)
		}
	}
	if len(b.list()) != 0 || a.lease.snapshot("") != nil || len(a.approvals) > 0 || a.browser.active != nil {
		t.Fatal("preflight left side effects", b.list())
	}
	out = checkedRun(t, a, fullCaller, "phone", "", `phone.wait("Ready"); return phone.click("OK").outcome`)
	if out["ok"] != true || out["result"] != "sent" || !slices.Equal(b.list(), []string{"wait", "click"}) {
		t.Fatal(out, b.list())
	}
}

func TestV1ScopedGuide(t *testing.T) {
	a, b := newScriptApp(t, nil)
	for _, tc := range []struct {
		c                    rpcCaller
		names, topic, hidden string
	}{
		{fullCaller, "phone", "phone.click", "browser.open"},
		{readCaller, "phone", "phone.find", "phone.click"},
		{webCaller, "browser page", "page.click", "phone.read"},
		{bothCaller, "phone browser page", "browser.open", "phone_click"},
	} {
		m, failed := callScriptTool(t, a, tc.c, "help", map[string]any{})
		if failed || testJSONV1(m["namespaces"]) != testJSONV1(strings.Fields(tc.names)) {
			t.Fatal(m)
		}
		ctx := withCaller(t.Context(), tc.c)
		help, failed := callTool(t, a, ctx, "help", map[string]any{"topic": tc.topic})
		if failed || !strings.Contains(help, "Example") {
			t.Fatal(help)
		}
		res := a.handleRPC(ctx, map[string]any{"jsonrpc": "2.0", "id": 1, "method": "resources/read", "params": map[string]any{"uri": "droidpod://script-api"}})
		ref := res["result"].(map[string]any)["contents"].([]map[string]any)[0]["text"].(string)
		if strings.Contains(ref, tc.hidden) || !strings.Contains(ref, tc.topic+"(") {
			t.Fatalf("wrong resource scope %s", tc.names)
		}
		if _, failed = callTool(t, a, ctx, "help", map[string]any{"topic": tc.hidden}); !failed {
			t.Fatal("unscoped help")
		}
	}
	if len(b.list()) != 0 || a.lease.snapshot("") != nil {
		t.Fatal(b.list())
	}
}

func webApp(t *testing.T) (*App, *scriptBridge) {
	t.Helper()
	p1 := browserTab{Label: "p1", OpenedBy: "agent"}
	p2 := browserTab{Label: "p2", OpenedBy: "site", Opener: "p1"}
	tabs := []browserTab{p1, p2, {Label: "p3", OpenedBy: "owner"}}
	a, b := newScriptApp(t, func(req bridgeRequest) any {
		p := req.Params
		if strings.HasPrefix(req.Action, "browser_") && req.Action != "browser_status" && req.Action != "browser_clear_profile" {
			if p["task_id"] == nil || p["client_id"] == nil || p["page"] == nil {
				t.Error(req.Action, p)
			}
		}
		switch req.Action {
		case "browser_open":
			return map[string]any{"outcome": "sent", "page": "p1", "tabs": []browserTab{p1}}
		case "browser_tabs":
			return map[string]any{"tabs": tabs}
		case "browser_snapshot", "browser_find":
			return map[string]any{"nodes": []any{map[string]string{"ref": "@1", "role": "button", "name": "View"}}}
		case "browser_read_field":
			return map[string]any{"value": "test"}
		case "browser_click", "browser_type":
			if p["target"] == "@999" {
				return map[string]any{"outcome": "not_sent", "error_code": "stale_ref"}
			}
			if p["target"] == "@998" {
				return map[string]any{"outcome": "not_sent", "error_code": "ambiguous_selector"}
			}
			return map[string]any{"outcome": "sent", "popups": []browserTab{p2}}
		case "browser_scroll", "browser_back", "browser_goto", "browser_reload", "browser_close":
			return map[string]any{"outcome": "sent"}
		case "browser_wait":
			return map[string]any{"matched": true}
		case "browser_status":
			return map[string]any{"available": true, "take_control": true}
		case "browser_release":
			return map[string]any{"released": true}
		case "browser_clear_profile":
			return map[string]any{"cleared": true}
		case "browser_take_begin", "browser_take_end":
			return map[string]any{"ok": true, "page": "p2"}
		case "browser_screenshot":
			return map[string]any{"base64": "jpeg", "image_width": 1440, "image_height": 900, "screenshot_id": "x", "file_id": "private"}
		}
		return nil
	})
	a.publicBase = "https://phone.example.com"
	a.state.OwnerSessions["owner"] = OwnerSessionRecord{ExpiresAt: a.now().Add(time.Hour).UnixMilli()}
	return a, b
}
func startWeb(t *testing.T, a *App, c rpcCaller) string {
	t.Helper()
	o := checkedRun(t, a, c, "browser", "", `const p = browser.open("https://example.org"); return p.label`)
	if o["ok"] != true || o["result"] != "p1" || o["task_id"] == nil {
		t.Fatal(o)
	}
	return o["task_id"].(string)
}

func TestV1BrowserPages(t *testing.T) {
	a, b := webApp(t)
	if m := checkedRun(t, a, webCaller, "browser", "", `browser.open("https://PHONE.example.com.:443/take")`); m["error_code"] != "protected_ui" || len(b.list()) != 0 {
		t.Fatal(m, b.list())
	}
	task := startWeb(t, a, webCaller)
	run := func(src string) map[string]any { return checkedRun(t, a, webCaller, "browser", task, src) }
	o := run(`const p=browser.page("p1"); p.snapshot(); const receipt=p.click("@1"); return [p.label, receipt.popups[0]?.label, browser.page("p2").readField({css:".total"})]`)
	if o["task_id"] != task || testJSONV1(o["result"]) != `["p1","p2","test"]` {
		t.Fatal(o)
	}
	if b.count("browser_open") != 1 || b.params[1]["mode"] != "desktop" || b.params[4]["page"] != "p1" || b.params[6]["page"] != "p2" {
		t.Fatal(b.list(), b.params)
	}
	o = run(`const p=browser.page("p1"); p.goto("https://example.org"); p.back(); p.reload(); p.find({css:"button"}); p.scroll("down"); p.wait({role:"button",name:"View"}); p.type("demo",{target:"@1"}); return browser.tabs().length`)
	if o["result"] != float64(3) {
		t.Fatal(o)
	}
	for src, code := range map[string]string{
		`browser.page("p1").click("@999")`:                          "stale_ref",
		`browser.page("p1").click("@998")`:                          "ambiguous_selector",
		`browser.page("p1").goto("https://phone.example.com/take")`: "protected_ui",
		`browser.page("p3").close()`:                                "owner_tab",
		`browser.page("p9")`:                                        "page_closed",
	} {
		if m := run(src); m["error_code"] != code || m["screen_summary"] != nil {
			t.Fatal(src, m)
		}
	}
	if b.count("get_tree") != 0 || b.count("browser_goto") != 1 || b.count("browser_close") != 0 || a.lease.snapshot("") != nil {
		t.Fatal(b.list())
	}
	args := map[string]any{"target": "browser", "task_id": task, "page": "p1"}
	resp := a.handleRPC(withCaller(t.Context(), webCaller), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": map[string]any{"name": "screenshot", "arguments": args}})
	blocks := resp["result"].(map[string]any)["content"].([]map[string]any)
	if len(blocks) != 2 || blocks[0]["type"] != "image" || strings.Contains(testJSONV1(resp), "private") {
		t.Fatal(resp)
	}
	meta := decode(t, blocks[1]["text"].(string))
	if meta["task_id"] != task || meta["page"] != "p1" || meta["target"] != "browser" || meta["reference"] == nil || meta["image_width"] != float64(1440) {
		t.Fatal(meta)
	}
	args["grid"] = true
	if _, failed := callScriptTool(t, a, webCaller, "screenshot", args); !failed || b.count("browser_screenshot") != 1 {
		t.Fatal("mixed coordinates")
	}
	delete(args, "grid")
	delete(args, "page")
	if o, failed := callScriptTool(t, a, webCaller, "release", args); failed || o["released"] != true {
		t.Fatal(o)
	}
	if run("return 1")["error_code"] != "task_lost" || a.state.BrowserProfile != webCaller.ClientID || b.count("browser_close") != 0 || b.count("browser_clear_profile") != 0 {
		t.Fatal("invalid release")
	}
}

func TestV1BothReservationAndApproval(t *testing.T) {
	a, b := webApp(t)
	blocker, issue := a.reserveBrowser(webCaller, "")
	if issue != nil {
		t.Fatal(issue)
	}
	defer blocker.finish()
	if _, err := a.setScriptPolicy(scriptPolicySavedOnly, false); err != nil {
		t.Fatal(err)
	}
	in := map[string]any{"target": "both", "code": `phone.click("Go"); return browser.open("https://example.org").label`}
	out, _ := callScriptTool(t, a, bothCaller, "run", in)
	id, ok := out["approval_id"].(string)
	if !ok {
		t.Fatal(out)
	}
	in["approval_id"] = id
	req, ok := a.decideApproval(id, approvalApprovedOnce)
	if !ok {
		t.Fatal("approval")
	}
	altered := *req
	altered.Target = "phone"
	if req.sameRequest(altered) {
		t.Fatal("target not bound")
	}
	altered = *req
	altered.APIVersion = "0.x"
	if req.sameRequest(altered) {
		t.Fatal("API not bound")
	}
	code := in["code"]
	in["code"] = `phone.click("Go"); phone.clik("typo")`
	if out, _ = callScriptTool(t, a, bothCaller, "run", in); out["stage"] != "typecheck" {
		t.Fatal(out)
	}
	in["code"] = code
	busy := func() {
		t.Helper()
		m, _ := callScriptTool(t, a, bothCaller, "run", in)
		current, _ := a.approval(id)
		if m["error_code"] != "busy" || current.Used || len(b.list()) != 0 {
			t.Fatal(m, b.list())
		}
	}
	busy()
	if a.lease.snapshot("") != nil {
		t.Fatal("leaked new lease")
	}
	finish, _, _ := a.lease.acquire(bothCaller, "run", screenControl)
	finish()
	busy()
	if a.lease.snapshot("") == nil {
		t.Fatal("lost pre-existing lease")
	}
	blocker.finish()
	out, _ = callScriptTool(t, a, bothCaller, "run", in)
	current, _ := a.approval(id)
	if out["ok"] != true || !current.Used || b.count("click") != 1 || b.count("browser_open") != 1 {
		t.Fatal(out, b.list())
	}
}
func testJSONV1(v any) string { b, _ := json.Marshal(v); return string(b) }

func TestV1OwnerSuspensionAndRecovery(t *testing.T) {
	a, b := webApp(t)
	task := startWeb(t, a, webCaller)
	args := map[string]any{"target": "browser", "task_id": task, "page": "p1"}
	out, failed := callScriptTool(t, a, webCaller, "request_control", args)
	if failed {
		t.Fatal(out)
	}
	key := strings.TrimPrefix(out["url"].(string), a.publicBase+"/take#")
	pending := a.take.pending[key]
	if pending.page != "p1" || pending.task != task || pending.profile != webCaller.ClientID || pending.generation != a.authGen.Load() || pending.client.ClientID != webCaller.ClientID || !pending.expiry.After(a.now()) {
		t.Fatal("unbound request")
	}
	status := func() map[string]any { m, _ := callScriptTool(t, a, webCaller, "status", map[string]any{}); return m }
	if m := status(); m["api_version"] != "1.0" || m["task_id"] != task || m["take_control"] != "pending" || m["screen_on"] != nil {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, webCaller, "browser", task, "return browser.tabs()"); m["error_code"] != "busy" {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, fullCaller, "phone", "", "return phone.click('Ready')"); m["ok"] != true {
		t.Fatal(m)
	}
	session := takeClaim(t, a, key)
	before := len(b.list())
	if m := status(); len(m) != 1 || m["owner_control"] != true {
		t.Fatal(m)
	}
	if m, _ := callScriptTool(t, a, webCaller, "screenshot", args); m["error_code"] != "owner_control" {
		t.Fatal(m)
	}
	delete(args, "page")
	if m, _ := callScriptTool(t, a, webCaller, "release", args); m["error_code"] != "owner_control" {
		t.Fatal(m)
	}
	if !a.take.blocked() || len(b.list()) != before {
		t.Fatal(b.list())
	}
	takeDo(t, a, "release", session, "")
	if m := status(); m["task_id"] != task || m["page"] != "p2" || !strings.Contains(testJSONV1(m), "snapshot_required") {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, webCaller, "browser", task, `browser.page("p2").click("@1")`); m["error_code"] != "stale_ref" {
		t.Fatal(m)
	}
	if m := checkedRun(t, a, webCaller, "browser", task, `const p=browser.page("p2"); p.snapshot(); return p.click("@1")`); m["ok"] != true {
		t.Fatal(m)
	}
	if b.count("take_begin")+b.count("take_end")+b.count("take_frame") != 0 || b.count("browser_take_begin") != 1 || b.count("browser_take_end") != 1 {
		t.Fatal(b.list())
	}
}

func TestV1ScriptsAndMigration(t *testing.T) {
	a, b := newScriptApp(t, nil)
	if _, err := a.setScriptPolicy(scriptPolicyFull, true); err != nil {
		t.Fatal(err)
	}
	const legacy = `click("legacy")`
	if _, err := a.scripts.put("legacy", "old", legacy, "old", true, true); err != nil {
		t.Fatal(err)
	}
	original, err := os.ReadFile(a.scripts.path)
	if err != nil {
		t.Fatal(err)
	}
	a.scripts = newScriptStore(a.scripts.path, a.now)
	call := func(tool string, m map[string]any) map[string]any {
		out, _ := callScriptTool(t, a, fullCaller, tool, m)
		return out
	}
	if out := call("scripts", map[string]any{"action": "get", "name": "legacy"}); out["script"].(map[string]any)["code"] != legacy {
		t.Fatal(out)
	}
	if out := call("run", map[string]any{"name": "legacy"}); out["stage"] != "typecheck" || out["error_code"] != "legacy_script" || out["calls"] != float64(0) || !strings.Contains(testJSONV1(out), "Rewrite") {
		t.Fatal(out)
	}
	after, err := os.ReadFile(a.scripts.path)
	if err != nil || string(after) != string(original) {
		t.Fatal("legacy file changed")
	}
	save := map[string]any{"action": "save", "name": "example", "target": "phone", "code": `return args.unknown`, "args_schema": map[string]any{"value": map[string]any{"type": "string"}}}
	if out := call("scripts", save); out["error_code"] != "type_error" {
		t.Fatal(out)
	}
	save["code"] = `return phone.click(args.value).outcome`
	if out := call("scripts", save); out["saved"] != true {
		t.Fatal(out)
	}
	a.scripts = newScriptStore(a.scripts.path, a.now)
	if out := call("scripts", map[string]any{"action": "list"}); len(out["scripts"].([]any)) != 2 {
		t.Fatal(out)
	}
	if out := call("scripts", map[string]any{"action": "get", "name": "example"}); out["script"].(map[string]any)["api_version"] != "1.0" {
		t.Fatal(out)
	}
	run := map[string]any{"name": "example", "args": map[string]any{"value": 42}}
	if out := call("run", run); out["stage"] != "typecheck" || len(b.list()) != 0 || a.lease.snapshot("") != nil {
		t.Fatal(out)
	}
	run["args"] = map[string]any{"value": "secret canary"}
	if out := call("run", run); out["result"] != "sent" || b.count("click") != 1 {
		t.Fatal(out, b.list())
	}
	if out := call("scripts", map[string]any{"action": "delete", "name": "example"}); out["deleted"] != true {
		t.Fatal(out)
	}
	if entries := testJSONV1(a.activity.list()); strings.Contains(entries, "secret canary") || strings.Contains(entries, "args.value") {
		t.Fatal(entries)
	}
}

func TestV1BrowserRevocation(t *testing.T) {
	for _, op := range []string{"pause", "client", "all"} {
		t.Run(op, func(t *testing.T) {
			a, b := webApp(t)
			c := webCaller
			c.TokenHash = tokenHash("test")
			c.AuthGen = a.authGen.Load()
			a.state.Tokens[c.TokenHash] = TokenRecord{Scope: browserFull, ClientID: c.ClientID, BrowserConsent: true}
			task := startWeb(t, a, c)
			if entries := testJSONV1(a.activity.list()); strings.Contains(entries, "example.org") || strings.Contains(entries, task) || strings.Contains(entries, `"p1"`) {
				t.Fatal(entries)
			}
			switch op {
			case "pause":
				a.setPaused(true)
			case "client":
				_, _, err := a.revokeClient(c.ClientID)
				if err != nil {
					t.Fatal(err)
				}
			case "all":
				_, _, err := a.revokeAll()
				if err != nil || a.authGen.Load() == c.AuthGen {
					t.Fatal("revoke all failed")
				}
			}
			out := checkedRun(t, a, c, "browser", task, "return browser.tabs()")
			if out["ok"] != false || b.count("browser_tabs") != 0 || a.browser.task.started || a.state.BrowserProfile != c.ClientID {
				t.Fatal(out, b.list())
			}
		})
	}
}

func TestV1BrowserUnavailableDoesNotStartMixedWork(t *testing.T) {
	a, b := newScriptApp(t, nil)
	for _, existing := range []bool{false, true} {
		if existing {
			f, _, _ := a.lease.acquire(bothCaller, "screenshot", screenRead)
			f()
		}
		m := checkedRun(t, a, bothCaller, "both", "", `phone.click("Ready"); browser.open("https://example.org")`)
		if m["error_code"] != "browser_unavailable" || m["outcome"] != "not_sent" || b.count("click") > 0 || b.count("browser_open") > 0 || a.browser.active != nil || a.lease.hasControl || (a.lease.snapshot("") != nil) != existing {
			t.Fatal(m, b.list(), a.lease.snapshot(""))
		}
	}
}
func TestV1HelpExamplesTypecheck(t *testing.T) {
	checker := newTSChecker()
	for _, op := range operations {
		code, target := op.example, op.receiver
		if target == "page" {
			target = "browser"
			code = `const page = browser.page("p1"); ` + code
		}
		if _, failure := checker.check(t.Context(), tsRequest{Code: code, Target: target, APIRev: scriptAPIVersion}); failure != nil {
			t.Errorf("%s.%s example: %v", op.receiver, op.name, failure)
		}
	}
}
func TestV1OwnerImageRefusedEvenInError(t *testing.T) {
	a, _ := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "browser_status":
			return map[string]any{"available": true}
		case "browser_open":
			return map[string]any{"outcome": "sent", "page": "p1"}
		case "browser_screenshot":
			return map[string]any{"owner_control": true, "base64": "private-frame", "image_width": 10, "image_height": 10, "error_code": "owner_control"}
		}
		return nil
	})
	task := startWeb(t, a, webCaller)
	m, failed := callScriptTool(t, a, webCaller, "screenshot", map[string]any{"target": "browser", "task_id": task, "page": "p1"})
	if !failed || strings.Contains(testJSONV1(m), "private-frame") || m["error_code"] != "owner_control" {
		t.Fatal(m)
	}
}

func TestV1BrowserProfileOwnershipAndClear(t *testing.T) {
	a, b := webApp(t)
	f, _, _ := a.lease.acquire(fullCaller, "screenshot", screenRead)
	f()
	expiry := a.lease.expiresAt
	task := startWeb(t, a, webCaller)
	if a.lease.ownerID != fullCaller.ClientID || a.lease.expiresAt != expiry || a.lease.acquired != 1 {
		t.Fatal("browser touched the phone lease")
	}
	ctl := newControlServer(t, a)
	clear := func(want int) {
		t.Helper()
		if code, result := control(t, ctl, "secret", "POST", "/control/browser-clear-profile", "{}"); code != want {
			t.Fatal(code, result)
		}
	}
	hold, err := a.reserveBrowser(webCaller, task)
	if err != nil {
		t.Fatal(err)
	}
	clear(409)
	hold.finish()
	if out, failed := callScriptTool(t, a, webCaller, "release", map[string]any{"target": "browser", "task_id": task}); failed {
		t.Fatal(out)
	}
	if a.state.BrowserProfile != webCaller.ClientID {
		t.Fatal("release detached site data")
	}
	if out := checkedRun(t, a, bothCaller, "browser", "", `browser.open("https://example.org")`); out["error_code"] != "busy" || b.count("browser_open") != 1 {
		t.Fatal(out)
	}
	if b.count("browser_clear_profile") != 0 {
		t.Fatal("profile was cleared by agent activity")
	}
	clear(200)
	if a.state.BrowserProfile != "" || b.count("browser_clear_profile") != 1 {
		t.Fatal("clear missing")
	}
	if next := startWeb(t, a, bothCaller); next == task || a.state.BrowserProfile != bothCaller.ClientID {
		t.Fatal("old task survived a clear")
	}
}

func TestV1PhoneNeverReturnsOwnerFrames(t *testing.T) {
	a, _ := newScriptApp(t, func(req bridgeRequest) any {
		return map[string]any{"owner_control": true, "base64": "owner-image", "image_width": 100, "image_height": 200}
	})
	text, failed := callTool(t, a, withCaller(t.Context(), fullCaller), "screenshot", phoneTarget())
	if !failed || strings.Contains(text, "owner-image") {
		t.Fatal(text)
	}
}
