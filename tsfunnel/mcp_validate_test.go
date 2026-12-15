package main

import (
	"context"
	"strings"
	"testing"
)

// TestSchemaMatchesValidator guarantees that every MCP tool's declared
// inputSchema.properties and the runtime validator's allowed keys stay in sync.
func TestSchemaMatchesValidator(t *testing.T) {
	for _, tool := range mcpTools {
		name := tool["name"].(string)
		spec := toolActions[name]
		var allowed map[string]bool
		if spec.local {
			allowed = localToolAllowedKeys[name]
		} else {
			allowed = actionAllowedKeys[spec.action]
		}
		if allowed == nil {
			t.Fatalf("validator missing allowed keys for tool %s", name)
		}
		props := tool["inputSchema"].(map[string]any)["properties"].(map[string]any)
		for k := range props {
			if !allowed[k] {
				t.Errorf("tool %s schema declares %q, but validator does not allow it", name, k)
			}
		}
		for k := range allowed {
			if _, ok := props[k]; !ok {
				t.Errorf("tool %s validator allows %q, but schema does not declare it", name, k)
			}
		}
	}
}

func TestPhoneTypeRejectsTopLevelSelectorsAndConflicts(t *testing.T) {
	called := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called++
		return map[string]any{"outcome": outcomeSent}
	})

	cases := []struct {
		name     string
		args     map[string]any
		wantSub  string
	}{
		{"top-level res_id", map[string]any{"text": "Hello", "res_id": "second"}, "target"},
		{"top-level hint", map[string]any{"text": "Hello", "hint": "Email"}, "target"},
		{"top-level within", map[string]any{"text": "Hello", "within": "#form"}, "target"},
		{"unknown key", map[string]any{"text": "Hello", "bogus": true}, "bogus"},
		{"node_id and target", map[string]any{"text": "Hello", "node_id": 1001, "target": map[string]any{"res_id": "q"}}, "not both"},
		{"unknown key inside target", map[string]any{"text": "Hello", "target": map[string]any{"text": "Email", "resId": "email"}}, "resId"},
		{"empty target", map[string]any{"text": "Hello", "target": map[string]any{}}, "target needs a key"},
		{"non-int node_id", map[string]any{"text": "Hello", "node_id": "1001"}, "node_id must be an integer"},
		{"non-string text", map[string]any{"text": 1234}, "text must be a string"},
		{"neither text nor submit", map[string]any{"node_id": 1001}, "text is required"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			text, isErr := callTool(t, app, context.Background(), "phone_type", tc.args)
			m := decode(t, text)
			if !isErr || m["outcome"] != outcomeNotSent || m["error_code"] != "invalid_args" {
				t.Fatalf("got isErr=%v %s", isErr, text)
			}
			if !strings.Contains(m["error"].(string), tc.wantSub) {
				t.Errorf("error = %q, want substring %q", m["error"], tc.wantSub)
			}
		})
	}
	if called != 0 {
		t.Fatalf("%d invalid phone_type calls reached bridge", called)
	}
}

func TestPhoneClickAndScrollRejectConflictsAndUnknownArgs(t *testing.T) {
	called := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called++
		return map[string]any{"outcome": outcomeSent}
	})

	clickBad := []map[string]any{
		{},
		{"unknown_key": 1},
		{"node_id": 1001, "text": "OK"},
		{"node_id": 1001, "x": 10, "y": 20},
		{"text": "OK", "x": 10, "y": 20},
		{"x": 10},
		{"within": "#list"},
		{"index": 0},
		{"text": "OK", "coord_space": "screenshot"},
		{"text": "OK", "screenshot_id": "abc"},
		{"x": 10, "y": 20, "screenshot_id": "abc"},
		{"text": "OK", "within": map[string]any{"text": "Row", "bogus": 1}},
		{"node_id": 1001.5},
	}
	for i, args := range clickBad {
		text, isErr := callTool(t, app, context.Background(), "phone_click", args)
		m := decode(t, text)
		if !isErr || m["outcome"] != outcomeNotSent || m["error_code"] != "invalid_args" {
			t.Errorf("click case %d (%v): got isErr=%v %s", i, args, isErr, text)
		}
	}

	scrollBad := []map[string]any{
		{"unknown": true},
		{"direction": "sideways"},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "direction": "down"},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "node_id": 1001},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "until_text": "End"},
		{"x1": 10, "y1": 20, "x2": 30},
		{"direction": "down", "duration_ms": 500},
		{"direction": "down", "coord_space": "screenshot"},
		{"x1": 10, "y1": 20, "x2": 30, "y2": 40, "screenshot_id": "s1"},
	}
	for i, args := range scrollBad {
		text, isErr := callTool(t, app, context.Background(), "phone_scroll", args)
		m := decode(t, text)
		if !isErr || m["outcome"] != outcomeNotSent || m["error_code"] != "invalid_args" {
			t.Errorf("scroll case %d (%v): got isErr=%v %s", i, args, isErr, text)
		}
	}

	// Non-object arguments in tools/call are rejected cleanly.
	resp := app.handleRPC(context.Background(), map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_click", "arguments": "not-an-object"},
	})
	res := resp["result"].(map[string]any)
	if res["isError"] != true {
		t.Fatalf("non-object arguments should error: %v", resp)
	}

	if called != 0 {
		t.Fatalf("%d invalid calls reached bridge", called)
	}
}

func TestOtherToolsRejectUnknownArgs(t *testing.T) {
	called := 0
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called++
		return map[string]any{"outcome": outcomeSent}
	})

	cases := []struct {
		tool string
		args map[string]any
	}{
		{"phone_status", map[string]any{"extra": 1}},
		{"phone_get_tree", map[string]any{"format": "xml"}},
		{"phone_get_tree", map[string]any{"extra": 1}},
		{"phone_screenshot", map[string]any{"extra": 1}},
		{"phone_screenshot", map[string]any{"crop": map[string]any{"x": 0, "y": 0, "width": 10, "height": 10, "extra": 1}}},
		{"phone_screenshot", map[string]any{"center_x": 10, "center_y": 10, "zoom": 2, "crop": map[string]any{"x": 0, "y": 0, "width": 10, "height": 10}}},
		{"phone_wait", map[string]any{"within": "#box"}},
		{"phone_wait", map[string]any{"text": "OK", "extra": 1}},
		{"phone_global_action", map[string]any{"action": "reboot"}},
		{"phone_open_app", map[string]any{"package": "com.android.chrome"}},
		{"phone_open_url", map[string]any{"url": "https://example.com", "extra": true}},
		{"phone_notifications", map[string]any{"package": "com.whatsapp"}},
		{"phone_reply_notification", map[string]any{"key": "k", "message": "hi"}},
		{"phone_read_list", map[string]any{"direction": "left"}},
		{"phone_read_list", map[string]any{"group_selector": map[string]any{"text": "Today", "extra": 1}}},
		{"phone_script", map[string]any{"code": "return 1;", "extra": 1}},
		{"phone_run_script", map[string]any{"name": "job", "extra": 1}},
		{"phone_scripts", map[string]any{"action": "list", "code": "return 1;"}},
	}
	for _, tc := range cases {
		text, isErr := callTool(t, app, context.Background(), tc.tool, tc.args)
		m := decode(t, text)
		if !isErr || m["error_code"] != "invalid_args" {
			t.Errorf("%s %v: got isErr=%v %s", tc.tool, tc.args, isErr, text)
		}
	}
	if called != 0 {
		t.Fatalf("%d invalid calls reached bridge", called)
	}
}

func TestScriptErgonomicsAndValidationParity(t *testing.T) {
	app, b := newScriptApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "get_tree":
			return map[string]any{"screen": map[string]any{
				"format": "json", "package": "com.example", "node_count": 1, "truncated": false,
				"nodes": []any{map[string]any{"node_id": 2001, "class": "Button", "text": "Go"}},
			}}
		case "find":
			if req.Params["text"] == "Missing" {
				return map[string]any{"package": "com.example", "count": 0, "matches": []any{}}
			}
		case "wait":
			if req.Params["text"] == "Never" {
				return map[string]any{"matched": false, "budget_exhausted": true, "waited_ms": 10}
			}
		}
		return nil
	})

	// 1. Object-form type() works instead of stringifying "[object Object]".
	out := runTestScript(t, app, fullCaller, `
		type({text: "hello", target: {res_id: "search"}, submit: true});
		type({node_id: 2001, submit: true});
		globalAction("back", {return_tree: false});
		var f = find("Total", {within: "#summary", max: 10});
		var sc = read();
		var st = status();
		return {node_id: sc.nodes[0].node_id, has_format: ("format" in sc), has_scripts: !!st.scripts, found: f.count};
	`, nil)
	if out["ok"] != true {
		t.Fatalf("ergonomic script failed: %v", out)
	}
	res := out["result"].(map[string]any)
	if res["node_id"] != float64(2001) || res["has_format"] != false || res["has_scripts"] != true || res["found"] != float64(1) {
		t.Fatalf("unexpected result: %v", res)
	}
	b.mu.Lock()
	params := append([]map[string]any(nil), b.params...)
	actions := append([]string(nil), b.actions...)
	b.mu.Unlock()
	if strings.Join(actions, ",") != "type,type,global_action,find,get_tree,status" {
		t.Fatalf("actions = %v", actions)
	}
	if params[0]["text"] != "hello" || params[0]["submit"] != true {
		t.Errorf("type(opts) sent %v", params[0])
	}
	if params[1]["node_id"] != float64(2001) || params[1]["text"] != nil {
		t.Errorf("type({node_id, submit}) sent %v", params[1])
	}
	if params[2]["action"] != "back" || params[2]["return_tree"] != false {
		t.Errorf("globalAction(name, opts) sent %v", params[2])
	}
	if params[3]["text"] != "Total" || params[3]["within"] != "#summary" || params[3]["max"] != float64(10) {
		t.Errorf("find(sel, opts) sent %v", params[3])
	}

	// 2. Misplaced selector keys in script type() and non-object opts are caught as invalid_args.
	beforeCalls := len(b.list())
	out = runTestScript(t, app, fullCaller, `
		var errs = {};
		function cap(k, fn) { try { fn(); errs[k] = "ok"; } catch (e) { errs[k] = e.code + ":" + e.message; } }
		cap("type_res_id", function() { type("Hello", {res_id: "second"}); });
		cap("type_both_text", function() { type("a", {text: "b"}); });
		cap("click_conflict", function() { click(2001, {text: "Go"}); });
		cap("find_number", function() { find(2001); });
		cap("read_non_obj", function() { read("json"); });
		cap("notif_non_obj", function() { notifications("com.whatsapp"); });
		cap("readfield_unknown_opt", function() { readField("Total", {field: "text"}); });
		return errs;
	`, nil)
	if out["ok"] != true {
		t.Fatalf("validation script failed: %v", out)
	}
	errs := out["result"].(map[string]any)
	for k, v := range errs {
		s, _ := v.(string)
		if !strings.HasPrefix(s, "invalid_args:") {
			t.Errorf("%s = %q, want invalid_args", k, s)
		}
	}
	if !strings.Contains(errs["type_res_id"].(string), "target") {
		t.Errorf("type_res_id should hint target: %q", errs["type_res_id"])
	}
	if len(b.list()) != beforeCalls {
		t.Errorf("invalid script calls reached phone bridge: %v", b.list()[beforeCalls:])
	}

	// 3. readField throws no_match (unified with other tools), and wait_timeout carries a hint.
	out = runTestScript(t, app, fullCaller, `
		var codes = {};
		try { readField("Missing"); } catch (e) { codes.rf = e.code; }
		try { wait("Never", {timeout_ms: 10}); } catch (e) { codes.wait = e.code; codes.waitHint = !!e.hint; }
		return codes;
	`, nil)
	if out["ok"] != true {
		t.Fatalf("codes script failed: %v", out)
	}
	codes := out["result"].(map[string]any)
	if codes["rf"] != "no_match" || codes["wait"] != "wait_timeout" || codes["waitHint"] != true {
		t.Errorf("unexpected error conventions: %v", codes)
	}
}

func TestMCPResourcesListReadAndErrors(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")

	// initialize advertises resources capability and routes to skill + resources.
	initResp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "initialize"})
	initRes := initResp["result"].(map[string]any)
	caps := initRes["capabilities"].(map[string]any)
	if _, ok := caps["resources"].(map[string]any); !ok {
		t.Fatalf("initialize missing resources capability: %v", caps)
	}
	inst := initRes["instructions"].(string)
	for _, want := range []string{"droidpod` skill", "droidpod://guide", "droidpod://script-api"} {
		if !strings.Contains(inst, want) {
			t.Errorf("instructions missing %q: %s", want, inst)
		}
	}

	// resources/list returns guide and script-api for both read-only and full callers.
	for _, caller := range []rpcCaller{readCaller, fullCaller} {
		ctx := withCaller(context.Background(), caller)
		listResp := app.handleRPC(ctx, map[string]any{"jsonrpc": "2.0", "id": 2, "method": "resources/list"})
		list := listResp["result"].(map[string]any)["resources"].([]map[string]any)
		if len(list) != 2 {
			t.Fatalf("caller %s: got %d resources, want 2", caller.Scope, len(list))
		}
		for _, r := range list {
			uri := r["uri"].(string)
			readResp := app.handleRPC(ctx, map[string]any{
				"jsonrpc": "2.0", "id": 3, "method": "resources/read",
				"params": map[string]any{"uri": uri},
			})
			contents := readResp["result"].(map[string]any)["contents"].([]map[string]any)
			if len(contents) != 1 || contents[0]["uri"] != uri || contents[0]["mimeType"] != "text/markdown" {
				t.Fatalf("read %s unexpected contents: %v", uri, readResp)
			}
			if text, _ := contents[0]["text"].(string); len(text) < 200 {
				t.Errorf("read %s text too short: %d bytes", uri, len(text))
			}
		}
	}

	// resources/templates/list returns empty list cleanly.
	tmplResp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 4, "method": "resources/templates/list"})
	if tmpls, ok := tmplResp["result"].(map[string]any)["resourceTemplates"].([]map[string]any); !ok || len(tmpls) != 0 {
		t.Fatalf("unexpected resourceTemplates: %v", tmplResp)
	}

	// Invalid / unknown URIs return proper JSON-RPC errors.
	missingURI := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 5, "method": "resources/read", "params": map[string]any{}})
	if missingURI["error"].(map[string]any)["code"] != -32602 {
		t.Errorf("missing uri = %v, want -32602", missingURI)
	}
	unknownURI := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 6, "method": "resources/read", "params": map[string]any{"uri": "droidpod://nope"}})
	if unknownURI["error"].(map[string]any)["code"] != -32002 {
		t.Errorf("unknown uri = %v, want -32002", unknownURI)
	}

	// phone_status, script status(), and key error hints also surface resource URIs for API-only callers.
	bridgeApp, _ := newScriptApp(t, nil)
	stText, stErr := callTool(t, bridgeApp, withCaller(context.Background(), fullCaller), "phone_status", nil)
	if stErr {
		t.Fatalf("phone_status failed: %s", stText)
	}
	stRes, _ := decode(t, stText)["resources"].([]any)
	if len(stRes) != 2 || stRes[0] != "droidpod://guide" || stRes[1] != "droidpod://script-api" {
		t.Errorf("phone_status resources = %v", stRes)
	}
	scriptSt := runTestScript(t, bridgeApp, fullCaller, `return status().resources;`, nil)
	if r, _ := scriptSt["result"].([]any); len(r) != 2 || r[0] != "droidpod://guide" || r[1] != "droidpod://script-api" {
		t.Errorf("script status().resources = %v", scriptSt)
	}
	for code, want := range map[string]string{
		"invalid_args":        "droidpod://guide",
		"script_error":        "droidpod://script-api",
		"script_syntax_error": "droidpod://script-api",
	} {
		if h := errorHints[code]; !strings.Contains(h, want) {
			t.Errorf("errorHints[%s] = %q, want %q", code, h, want)
		}
	}
}
