package main

import (
	"context"
	"fmt"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/HyunSeob/droidpod/tsfunnel/internal/tsgo"
	"github.com/dop251/goja"
)

func TestTSPhoneWorkflow(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	run := func(code string) (map[string]any, bool) {
		t.Helper()
		req := approvalRequest{Kind: approvalRunScript, ClientID: fullCaller.ClientID, Code: code, CodeHash: codeHash(code)}
		id := app.requestApproval(req).ID
		if _, ok := app.decideApproval(id, approvalApprovedOnce); !ok || !app.approvalUsable(id, req) {
			t.Fatal("missing approval")
		}
		result := app.preflightTS(t.Context(), tsRequest{Target: "phone", Code: code}, func(script checkedScript) map[string]any {
			release, ttl, busy := app.lease.acquire(fullCaller, "run", screenControl)
			if busy != nil {
				t.Fatal(busy)
			}
			defer release()
			if !app.consumeApproval(id, req) {
				t.Fatal("approval unavailable")
			}
			return app.runScript(t.Context(), scriptOptions{
				Checked: &script, Caller: fullCaller, Control: true,
				LeaseTTLMs: ttl.Milliseconds(), Timeout: 5 * time.Second,
			})
		})
		approval, ok := app.approval(id)
		if !ok {
			t.Fatal("approval lost")
		}
		return result, approval.Used
	}
	const first = "phone.click({text: \"Send\"})\n"
	bad, used := run(first + `phone.clik({text: "Done"})`)
	if bad["stage"] != "typecheck" || bad["executed"] != false || bad["ok"] != false || bad["outcome"] != outcomeNotSent ||
		bad["error_code"] != "type_error" || bad["calls"] != 0 || bad["mutating_calls"] != 0 ||
		used || app.lease.acquired != 0 || len(bridge.list()) != 0 {
		t.Fatalf("bad=%v, used=%v, leases=%d, actions=%v", bad, used, app.lease.acquired, bridge.list())
	}
	d := bad["diagnostics"].([]tsDiagnostic)[0]
	if d.Line != 2 || d.Column != 7 || !strings.Contains(d.Message, "click") {
		t.Fatalf("diagnostic=%+v", d)
	}
	t.Logf("typo: %+v", d)
	good, used := run(first + `phone.click({text: "Done"})`)
	if good["ok"] != true || good["outcome"] != outcomeSent || good["calls"] != 2 || good["mutating_calls"] != 2 ||
		!used || app.lease.acquired != 1 || bridge.count("click") != 2 ||
		bridge.params[0]["text"] != "Send" || bridge.params[1]["text"] != "Done" {
		t.Fatalf("good=%v, used=%v, leases=%d, actions=%v", good, used, app.lease.acquired, bridge.list())
	}
}

func TestTSCancel(t *testing.T) {
	c := newTSChecker()
	if _, err := c.check(t.Context(), tsRequest{Code: "return 1", Target: "phone"}); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer cancel()
	start := time.Now()
	_, err := c.check(ctx, tsRequest{Target: "phone", Code: `
type Deep<T, N extends unknown[] = []> = N["length"] extends 999 ? T : Deep<{ a: T; b: T }, [...N, 1]>;
const x: Deep<string> = {} as any;
return x;`})
	elapsed := time.Since(start)
	t.Logf("20ms timeout returned in %s", elapsed)
	if err["error_code"] != "script_timeout" || elapsed >= 100*time.Millisecond {
		t.Fatalf("elapsed=%s, failure=%v", elapsed, err)
	}
	if _, err := c.check(t.Context(), tsRequest{Code: "return 2", Target: "phone"}); err != nil {
		t.Fatal(err)
	}
}

// Stand in for the managed engine only. The VM and phone dispatch path are real.
func tsTestBrowser(vm *goja.Runtime) (*goja.Object, error) {
	v, err := vm.RunString(`({
		tabs(){return [{label:"p1",openedBy:"agent"}, {label:"p2",openedBy:"site",opener:"p1"}]},
		page(label){return {label,readField(){return "delivered"}}},
		open(url){return this.page("p1")}
	})`)
	if err != nil {
		return nil, err
	}
	return v.ToObject(vm), nil
}

func runTS(t *testing.T, app *App, req tsRequest) map[string]any {
	t.Helper()
	return app.preflightTS(t.Context(), req, func(script checkedScript) map[string]any {
		return app.runScript(t.Context(), scriptOptions{
			Checked: &script, Caller: fullCaller, Control: true, Timeout: 5 * time.Second, Browser: tsTestBrowser,
		})
	})
}

func TestTSGoja(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	tests := []struct {
		target, code string
		args         map[string]any
		want         any
	}{
		{"phone", `phone.openApp("Notes")
			phone.wait({hint:"Note"})
			phone.type(args.message,{target:{hint:"Note"}})
			return args.message`, map[string]any{"message": "안녕"}, "안녕"},
		{"browser", `const tabs: readonly DroidPod.Tab[] = browser.tabs()
			const lines: string[] = []
			for (const {label, opener} of tabs) {
				const parent = opener?.toUpperCase() ?? "root"
				lines.push(` + "`${label}:${parent}`" + `)
			}
			return lines.join(",")`, nil, "p1:root,p2:P1"},
		{"browser", `const label: DroidPod.PageLabel = "p1"
			return browser.page(label).label`, nil, "p1"},
		{"both", `const page = browser.open(args.url,{mode:"desktop"})
			const delivery: string = page.readField({css:"[data-delivery]"})
			phone.click({text:delivery})
			return delivery`, map[string]any{"url": "https://shop.example"}, "delivered"},
		{"phone", `const {items} = args
			return items[0]?.name ?? "none"`, map[string]any{"items": []any{map[string]any{"name": "book"}}}, "book"},
		{"phone", `return "// @ts-ignore"`, nil, "// @ts-ignore"},
		{"phone", `return Object.entries({a:1}).length`, nil, int64(1)},
	}
	for _, test := range tests {
		out := runTS(t, app, tsRequest{Target: test.target, Code: test.code, Args: test.args})
		if out["ok"] != true || out["result"] != test.want {
			t.Errorf("%s: %s => %v (want %v)", test.target, test.code, out, test.want)
		}
	}
	if actions := strings.Join(bridge.list(), ","); actions != "open_app,wait,type,click" || bridge.params[3]["text"] != "delivered" {
		t.Fatalf("phone calls=%v", actions)
	}
}

func TestTSRejections(t *testing.T) {
	c := newTSChecker()
	for _, test := range []struct{ name, target, code, want string }{
		{"absent browser", "phone", `return browser.tabs()`, "browser"},
		{"absent phone", "browser", `phone.click({text:"x"})`, "phone"},
		{"index", "browser", `const tabs=browser.tabs(); return tabs[0].label`, "undefined"},
		{"null", "phone", `const x:string=null`, "null"},
		{"implicit any", "phone", `function f(x){return x}`, "implicitly"},
		{"args", "phone", `return args.url`, "url"},
		{"immutable", "phone", `args.count=2`, "read-only"},
		{"wrong argument", "phone", `phone.click({text:args.count})`, "number"},
		{"page label", "both", `return browser.page("tab1")`, "tab1"},
		{"DOM", "browser", `return fetch("https://shop.example")`, "fetch"},
		{"window", "browser", `return window.location`, "window"},
		{"Node", "phone", `return process.env`, "process"},
		{"legacy", "phone", `click("send")`, "click"},
		{"ignore", "phone", "// @ts-ignore\nphone.clik()", "suppression"},
		{"expect", "phone", "// @ts-expect-error\nphone.clik()", "suppression"},
		{"nocheck", "both", "// @ts-nocheck\nreturn 1", "suppression"},
		{"block directive", "phone", "/* @ts-ignore */\nreturn 1", "suppression"},
		{"eval", "phone", `eval("1")`, "Dynamic"},
		{"new Function", "browser", `new Function("return 1")()`, "Dynamic"},
		{"escaped", "phone", `globalThis.\u0046unction("return 1")`, "Dynamic"},
		{"globalThis", "both", `globalThis.Function("return 1")`, "Dynamic"},
		{"bracket", "phone", `(globalThis as any)["eval"]("1")`, "Dynamic"},
		{"import", "phone", `return import("x")`, "modules"},
		{"wrapper", "phone", "}\nphone.click({text:'x'})\nfunction extra(){", "function body"},
		{"syntax", "phone", "return (", "expected"},
		{"blank", "phone", " ", "required"},
		{"too long", "phone", strings.Repeat("x", maxScriptCodeBytes+1), "larger"},
		{"bad target", "unknown", "return 1", "target"},
	} {
		t.Run(test.name, func(t *testing.T) {
			script, failure := c.check(t.Context(), tsRequest{Target: test.target, Code: test.code, Args: map[string]any{"count": 3}})
			if script.program != nil || failure["error_code"] != "type_error" || !strings.Contains(fmt.Sprint(failure["error"]), test.want) {
				t.Fatalf("got %v, want type_error containing %q", failure, test.want)
			}
		})
	}
}

func TestTSDiagnosticBounds(t *testing.T) {
	c := newTSChecker()
	_, failure := c.check(t.Context(), tsRequest{Target: "phone", Code: "// header\r\n'🧭'; phone.clik()\n" + strings.Repeat("missing();\n", 100)})
	ds := failure["diagnostics"].([]tsDiagnostic)
	if len(ds) != tsMaxDiagnostics || ds[0].Line != 2 || ds[0].Column != 13 {
		t.Fatalf("diagnostics=%+v", ds)
	}
	_, failure = c.check(t.Context(), tsRequest{Target: "phone", Code: "const a ="})
	d := failure["diagnostics"].([]tsDiagnostic)[0]
	if d.Line != 1 || d.Column != 10 {
		t.Fatalf("wrapper EOF leaked: %+v", d)
	}
}

func TestTSRuntimeIsolation(t *testing.T) {
	app, b := newScriptApp(t, nil)
	// Access indirectly through computed names to exercise the VM barrier.
	code := `const g = globalThis as any
		const fns: any[] = [g["ev"+"al"],g["Fun"+"ction"],
			(() => 1).constructor, (function*(){}).constructor,
			phone.click.constructor, Object.constructor, g.click, g.browser]
		return fns.every(f => typeof f === "undefined") && Object.isFrozen(args.nested)`
	out := runTS(t, app, tsRequest{Code: code, Target: "phone", Args: map[string]any{"nested": []any{1}}})
	if out["result"] != true {
		t.Fatal(out)
	}
	out = runTS(t, app, tsRequest{Code: `return typeof (globalThis as any).phone`, Target: "browser"})
	if out["result"] != "undefined" {
		t.Fatal(out)
	}
	out = runTS(t, app, tsRequest{Code: `throw new Error("oops")`, Target: "browser"})
	if out["ok"] != false || out["stage"] == "typecheck" || len(b.list()) != 0 {
		t.Fatalf("browser failed: %v, phone actions: %v", out, b.list())
	}
}

func TestTSContractsAndCache(t *testing.T) {
	c := newTSChecker()
	mustCheck := func(req tsRequest) checkedScript {
		t.Helper()
		s, fail := c.check(t.Context(), req)
		if fail != nil || s.program == nil {
			t.Fatalf("%v => %v", req, fail)
		}
		return s
	}
	req := tsRequest{Target: "phone", APIRev: "1", Code: `return args.a`, Args: map[string]any{"a": 1, "b": "x"}}
	first := mustCheck(req)
	req.Args = map[string]any{"b": "y", "a": 2}
	next := mustCheck(req)
	if first.program != next.program || next.argsJSON == first.argsJSON {
		t.Fatal("value change must reuse code only")
	}
	decl := c.declarations[tsAPIPath]
	req.Code = `return args.b`
	if mustCheck(req).program == next.program || c.bases.Len() != 1 {
		t.Fatal("source change must reuse the template, not the emit")
	}
	req.Code = `return args.a`
	for _, change := range []func(){
		func() { req.Args["a"] = "a" },
		func() { req.APIRev = "2" },
		func() { req.Target = "both" },
		func() { req.Contract = tsContract{"a": {Type: "string"}, "b": {Type: "string", Optional: true}} },
	} {
		change()
		got := mustCheck(req)
		if got.program == next.program {
			t.Fatal("stale cache hit")
		}
		next = got
	}
	if decl == nil || c.declarations[tsAPIPath] != decl || c.bases.Len() != 5 {
		t.Fatalf("declaration cache not shared, bases=%d", c.bases.Len())
	}
	delete(req.Args, "b")
	if mustCheck(req).program != next.program {
		t.Fatal("optional property changed signature")
	}
	for _, bad := range []map[string]any{nil, {"a": 2}, {"a": "ok", "unknown": 1}, {"a": "ok", "b": nil}} {
		req.Args = bad
		if _, fail := c.check(t.Context(), req); fail["error_code"] != "type_error" {
			t.Fatalf("saved args %v accepted on cache hit", bad)
		}
	}
	req = tsRequest{Code: `return browser.tabs()`, Target: "browser"}
	mustCheck(req)
	req.Target = "phone"
	if _, fail := c.check(t.Context(), req); fail == nil {
		t.Fatal("browser leaked from cached code")
	}
	req = tsRequest{Code: `return args.a.toUpperCase()`, Target: "phone", Args: map[string]any{"a": "ok"}}
	mustCheck(req)
	req.Args["a"] = 1
	if _, fail := c.check(t.Context(), req); fail == nil {
		t.Fatal("stale argument type")
	}
	for i := 0; i < 40; i++ {
		req.APIRev = fmt.Sprint(i)
		req.Code = "return 3"
		mustCheck(req)
	}
	if c.bases.Len() != c.bases.MaxEntries || c.results.Len() != c.results.MaxEntries {
		t.Fatal("unbounded caches")
	}
}

func TestTSSavedArgs(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	req := tsRequest{Code: `return args.items[0]?.label ?? "none"`, Target: "phone",
		Contract: tsContract{"items": {Type: "array", Items: &tsField{Type: "object", Properties: tsContract{"label": {Type: "string"}}}}},
		Args:     map[string]any{"items": []any{}}}
	if out := runTS(t, app, req); out["result"] != "none" {
		t.Fatal(out)
	}
	req.Args["items"] = []any{map[string]any{"label": "note"}}
	if out := runTS(t, app, req); out["result"] != "note" {
		t.Fatal(out)
	}
	req.Args["items"] = []any{map[string]any{"label": false}}
	if out := runTS(t, app, req); out["error_code"] != "type_error" {
		t.Fatal(out)
	}
}

func TestTSConcurrent(t *testing.T) {
	app, _ := newScriptApp(t, nil)
	var wg sync.WaitGroup
	for i := range 16 {
		wg.Go(func() {
			req := tsRequest{Code: `const g=globalThis as any; g.n=(g.n??0)+1; return args.a+":"+g.n`, Target: "phone", Args: map[string]any{"a": i}}
			out := runTS(t, app, req)
			if out["result"] != fmt.Sprintf("%d:1", i) {
				t.Errorf("wrong VM state: %v", out)
			}
		})
	}
	wg.Wait()
}

func TestTSDeclarations(t *testing.T) {
	data, err := os.ReadFile("../plans/script-api.d.ts")
	if err != nil || string(data) != tsAPI {
		t.Fatalf("embedded host fixture drifted: %v", err)
	}
	c := newTSChecker()
	if _, fail := c.check(t.Context(), tsRequest{Target: "phone", Code: "return 1"}); fail != nil {
		t.Fatal(fail)
	}
	entries, err := tsgo.Libraries.ReadDir("libs")
	if err != nil || len(entries) == 0 {
		t.Fatalf("missing ES2020 libraries: %v", err)
	}
	for _, f := range entries {
		if c.declarations["/libs/"+f.Name()] == nil {
			t.Errorf("unused library %s", f.Name())
		}
	}
}

func TestTSCacheDoesNotAdmit(t *testing.T) {
	app, bridge := newScriptApp(t, nil)
	req := tsRequest{Target: "phone", Code: `phone.click({text: "Send"})`}
	if out := runTS(t, app, req); out["ok"] != true {
		t.Fatal(out)
	}
	app.setPaused(true)
	if out := runTS(t, app, req); out["error_code"] != "paused" || bridge.count("click") != 1 {
		t.Fatalf("cached program bypassed Pause: %v, actions=%v", out, bridge.list())
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	refuse := func(checkedScript) map[string]any {
		t.Fatal("admitted a cancelled check")
		return nil
	}
	if out := app.preflightTS(ctx, req, refuse); out["error_code"] != "request_cancelled" {
		t.Fatal(out)
	}

	c := newTSChecker()
	c.gate <- struct{}{}
	ctx, stop := context.WithTimeout(t.Context(), 10*time.Millisecond)
	defer stop()
	if out := c.preflight(ctx, req, refuse); out["error_code"] != "script_timeout" {
		t.Fatal(out)
	}
	<-c.gate
}

func TestTSArgumentShapes(t *testing.T) {
	c := newTSChecker()
	const key = "x\": string }; declare const browser: DroidPod.Browser; //"
	req := tsRequest{Target: "phone", Code: `return browser.tabs()`, Args: map[string]any{key: 1}}
	if _, failure := c.check(t.Context(), req); failure == nil || !strings.Contains(fmt.Sprint(failure["error"]), "browser") {
		t.Fatalf("argument key introduced a declaration: %v", failure)
	}
	req.Code = `return args.values.map(x => typeof x)`
	req.Args = map[string]any{"values": []any{true, "s", nil, 3}}
	first, fail := c.check(t.Context(), req)
	if fail != nil {
		t.Fatal(fail)
	}
	req.Args["values"] = []any{42, nil, "b", "a", false}
	if second, fail := c.check(t.Context(), req); fail != nil || second.program != first.program {
		t.Fatalf("array order or repeated types changed the signature: %v", fail)
	}
	var nested any = 1
	for range 40 {
		nested = []any{nested}
	}
	req.Args["values"] = nested
	if _, fail := c.check(t.Context(), req); fail["error_code"] != "type_error" {
		t.Fatal("unbounded argument depth")
	}
}
