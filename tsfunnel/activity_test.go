package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

func newTestActivity(t *testing.T) (*activityLog, *fakeClock) {
	t.Helper()
	clock := &fakeClock{t: time.Unix(1_800_000_000, 0)}
	return newActivityLog(filepath.Join(t.TempDir(), activityFileName), clock.now), clock
}

func activityKinds(entries []activityEntry) []string {
	var out []string
	for _, e := range entries {
		out = append(out, e.Kind)
	}
	return out
}

func click(client string) activityEntry {
	return activityEntry{Kind: activityCall, ClientID: client, ClientName: client, Tool: "phone_click", Result: outcomeSent}
}

func read(tool string) activityEntry {
	return activityEntry{Kind: activityCall, ClientID: "c", ClientName: "c", Tool: tool, Result: activityOK, mergeable: true}
}

// What a client sends, what is on the phone and what a script contains must
// not be anywhere in the file, whichever way a call ends.
func TestActivityHoldsNothingSensitive(t *testing.T) {
	const secret = "s3cr3t-canary"
	app := newBridgeApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "type":
			return map[string]any{"outcome": "not_sent", "error_code": secret, "error": "typed " + secret, "package": secret}
		case "screenshot":
			return map[string]any{"base64": secret, "screen_width": 1}
		case "get_notifications":
			return map[string]any{"notifications": []any{map[string]any{"text": secret}}}
		}
		return map[string]any{"outcome": "sent", "package": secret,
			"screen": map[string]any{"package": secret, "tree": "[1] Text \"" + secret + "\""}}
	})
	if _, err := app.setScriptPolicy(scriptPolicyFull, false); err != nil {
		t.Fatal(err)
	}
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "client_0123456789abcdef", ClientName: "Claude"})
	callTool(t, app, ctx, "phone_type", map[string]any{"text": secret})
	callTool(t, app, ctx, "phone_click", map[string]any{"text": secret})
	callTool(t, app, ctx, "phone_open_url", map[string]any{"url": "https://example.com/" + secret})
	callTool(t, app, ctx, "phone_screenshot", nil)
	callTool(t, app, ctx, "phone_notifications", nil)
	callTool(t, app, ctx, "phone_script", map[string]any{"code": `const e = new Error("` + secret + `"); e.code = "` + secret + `"; throw e`, "args": map[string]any{"a": secret}})
	callTool(t, app, ctx, "phone_run_script", map[string]any{"name": secret})
	callTool(t, app, ctx, "phone_scripts", map[string]any{"action": secret})
	app.handleRPC(ctx, map[string]any{"id": 1, "method": "tools/call", "params": map[string]any{"name": secret}})

	raw, err := os.ReadFile(app.activity.path)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), secret) {
		t.Errorf("the activity log holds text of a call:\n%s", raw)
	}
	if got := len(app.activity.list()); got != 9 {
		t.Errorf("%d entries, want 9:\n%s", got, raw)
	}
	if strings.Contains(string(raw), "0123456789abcdef") {
		t.Errorf("the whole client id was stored:\n%s", raw)
	}
	fi, err := os.Stat(app.activity.path)
	if err != nil || fi.Mode().Perm() != 0o600 {
		t.Errorf("mode %v, want 0600 (err=%v)", fi.Mode(), err)
	}
}

func TestActivityRecordsHowCallsEnd(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		switch req.Action {
		case "click":
			return map[string]any{"outcome": "sent"}
		case "type":
			return map[string]any{"outcome": "unknown", "error_code": "action_timeout", "error": "x"}
		case "get_tree":
			return map[string]any{"screen": map[string]any{"package": "a", "tree": "[1] X"}}
		case "wait":
			return map[string]any{"error_code": "wait_timeout", "error": "x"}
		}
		return map[string]any{}
	})
	if _, err := app.setScriptPolicy(scriptPolicyFull, false); err != nil {
		t.Fatal(err)
	}
	ctx := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Claude"})
	readOnly := withCaller(context.Background(), rpcCaller{ClientID: "c1", ClientName: "Claude", Scope: scopeRead})
	for _, c := range []struct {
		ctx  context.Context
		tool string
		args map[string]any
		want activityEntry
	}{
		{ctx, "phone_click", nil, activityEntry{Result: "sent"}},
		{ctx, "phone_type", nil, activityEntry{Result: "unknown", ErrorCode: "action_timeout"}},
		{ctx, "phone_get_tree", nil, activityEntry{Result: "ok"}},
		{ctx, "phone_wait", nil, activityEntry{Result: "failed", ErrorCode: "wait_timeout"}},
		{readOnly, "phone_click", nil, activityEntry{Result: "not_sent", ErrorCode: "insufficient_scope"}},
		{ctx, "phone_scripts", map[string]any{"action": "save", "name": "job", "code": "click('a'); click('b')"},
			activityEntry{Result: "ok", Detail: "save", Script: "job"}},
		{ctx, "phone_run_script", map[string]any{"name": "job"}, activityEntry{Result: "sent", Script: "job", Steps: 2}},
		{ctx, "phone_script", map[string]any{"code": "return 1"}, activityEntry{Result: "ok"}},
		{ctx, "phone_scripts", map[string]any{"action": "delete", "name": "job"}, activityEntry{Result: "ok", Detail: "delete", Script: "job"}},
	} {
		text, _ := callTool(t, app, c.ctx, c.tool, c.args)
		got := app.activity.list()[0]
		want := c.want
		want.Kind, want.ClientID, want.ClientName, want.Tool = activityCall, "c1", "Claude", c.tool
		if !got.same(want) {
			t.Errorf("%s: recorded %+v, want %+v\nanswer: %s", c.tool, got, want, text)
		}
	}
}

// Repeating calls that change nothing, one or several in turn, must not push
// an input out of the log.
func TestActivityMergesRepeatedReads(t *testing.T) {
	l, clock := newTestActivity(t)
	l.add(click("c"))
	for i := range 3 * maxActivityCalls {
		clock.t = clock.t.Add(time.Second)
		l.add(read([]string{"phone_status", "phone_get_tree", "phone_wait"}[i%3]))
	}
	got := l.list()
	if len(got) != 4 || got[3].Tool != "phone_click" {
		t.Fatalf("%d entries: %+v", len(got), got)
	}
	if got[0].Count != maxActivityCalls || got[0].LastAt != clock.t.UnixMilli() || got[0].At >= got[0].LastAt {
		t.Errorf("merged entry %+v", got[0])
	}
	if s := l.summary(); s.LastAt != clock.t.UnixMilli() || s.LastClient != "c" {
		t.Errorf("summary %+v", s)
	}

	// An input in between, or a long pause, starts a new entry; inputs
	// themselves are never merged.
	l.add(click("c"))
	l.add(click("c"))
	l.add(read("phone_status"))
	clock.t = clock.t.Add(activityMergeWindow + time.Second)
	l.add(read("phone_status"))
	if got := len(l.list()); got != 8 {
		t.Errorf("%d entries, want 8", got)
	}

	// The counts survive a restart, although the file holds many lines more.
	re := newActivityLog(l.path, clock.now)
	if fmt.Sprint(stripped(re.list())) != fmt.Sprint(stripped(l.list())) {
		t.Errorf("after a restart:\n%+v\nwant\n%+v", re.list(), l.list())
	}
}

func stripped(in []activityEntry) []activityEntry {
	for i := range in {
		in[i].mergeable = false
	}
	return in
}

func TestActivityIsBoundedAndCallsDoNotEvictEvents(t *testing.T) {
	l, clock := newTestActivity(t)
	l.add(activityEntry{Kind: activityPaired, ClientID: "c", ClientName: "Claude", Detail: "read"})
	for range 5 * maxActivityCalls {
		clock.t = clock.t.Add(time.Second)
		l.add(click("c"))
	}
	for _, log := range []*activityLog{l, newActivityLog(l.path, clock.now)} {
		got := log.list()
		if len(got) != maxActivityCalls+1 || got[len(got)-1].Kind != activityPaired {
			t.Errorf("%d entries, the oldest %+v", len(got), got[len(got)-1])
		}
	}
	for range 3 * maxActivityEvents {
		l.add(activityEntry{Kind: activityPaused})
	}
	if got := len(l.events); got != maxActivityEvents {
		t.Errorf("%d events kept, want %d", got, maxActivityEvents)
	}
	raw, _ := os.ReadFile(l.path)
	if n := strings.Count(string(raw), "\n"); n > 2*(maxActivityCalls+maxActivityEvents)+1 {
		t.Errorf("the file grew to %d lines", n)
	}
}

// A file cut short or tampered with costs only the damaged lines, and the
// next entry does not end up on the same line as half of another.
func TestActivitySurvivesADamagedFile(t *testing.T) {
	l, clock := newTestActivity(t)
	l.add(click("one"))
	l.add(click("two"))
	raw, _ := os.ReadFile(l.path)
	raw = append(raw, []byte(`{"id":7,"at":1,"kind":"invented"}`+"\n"+`{"id":8,"at":1,"kind":"call","tool":"rm -rf","result":"x","error_code":"y","client_name":"a‮b\nc"}`+"\n"+`{"id":9,"at":`)...)
	if err := os.WriteFile(l.path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	re := newActivityLog(l.path, clock.now)
	if got := len(re.list()); got != 3 {
		t.Fatalf("%d entries, want 3: %+v", got, re.list())
	}
	for _, e := range re.list() {
		if e.ID == 8 && (e.Tool != activityUnknownTool || e.Result != activityFailed || e.ErrorCode != activityOtherCode || e.ClientName != "ab c") {
			t.Errorf("a line from the file was trusted: %+v", e)
		}
	}
	re.add(click("three"))
	again := newActivityLog(l.path, clock.now)
	if got := len(again.list()); got != 4 || again.rewrite {
		t.Errorf("%d entries after the repair, want 4 (rewrite=%v)", got, again.rewrite)
	}
}

func TestActivityNeverFailsACall(t *testing.T) {
	app := newBridgeApp(t, func(bridgeRequest) any { return map[string]any{"outcome": "sent"} })
	// A directory in the way: neither an append nor a rewrite can work.
	app.activity.path = filepath.Join(t.TempDir(), "missing", "x")
	if text, isErr := callTool(t, app, context.Background(), "phone_click", nil); isErr {
		t.Errorf("the call failed: %s", text)
	}
	if err := app.activity.clear(); err == nil || len(app.activity.list()) != 1 {
		t.Errorf("clear: err=%v with %d entries left; it must fail and keep them", err, len(app.activity.list()))
	}
	// Once writing works again, nothing recorded meanwhile is missing.
	app.activity.path = filepath.Join(t.TempDir(), activityFileName)
	callTool(t, app, context.Background(), "phone_click", nil)
	if got := len(newActivityLog(app.activity.path, app.now).list()); got != 2 {
		t.Errorf("%d entries on disk, want 2", got)
	}
}

// Pairing, wrong codes, pause and revoking are recorded, and revoking keeps
// what the client did. Only activity-clear empties the log.
func TestActivityRecordsAccessChanges(t *testing.T) {
	app, _, srv := newTestApp(t)
	ctl := newControlServer(t, app)
	id := registerClient(t, srv, testRedirect)
	post := func(code string) {
		resp, err := noRedirect.PostForm(srv.URL+"/oauth/authorize", authorizeForm(id, code))
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
	}
	post("000000")
	post("000001")
	post(testCode)
	app.activity.add(activityEntry{Kind: activityCall, ClientID: id, ClientName: "Test Client", Tool: "phone_status", Result: activityOK})
	for _, c := range [][2]string{
		{"pause", `{"paused":true}`}, {"pause", `{"paused":true}`}, {"pause", `{"paused":false}`},
		{"pairing_unlock", `{}`}, {"script-policy", `{"policy":"saved_only"}`},
		{"revoke", `{"client_id":"` + id + `"}`}, {"revoke_all", `{}`},
	} {
		if status, out := control(t, ctl, "secret", "POST", "/control/"+c[0], c[1]); status != http.StatusOK {
			t.Fatalf("%s: %d %v", c[0], status, out)
		}
	}

	entries := newActivityLog(app.activity.path, app.now).list()
	want := []string{"all_revoked", "client_revoked", "script_policy_changed", "pairing_unlocked", "resumed", "paused", "call", "paired", "pairing_failed"}
	if got := activityKinds(entries); strings.Join(got, " ") != strings.Join(want, " ") {
		t.Fatalf("recorded %v\nwant     %v", got, want)
	}
	if e := entries[1]; e.ClientName != "Test Client" || e.ClientID != id[:maxActivityIDLen] {
		t.Errorf("revoked client: %+v", e)
	}
	if e := entries[7]; e.Detail != "control" || e.ClientName != "Test Client" {
		t.Errorf("paired client: %+v", e)
	}
	if e := entries[8]; e.Count != 2 || e.ClientName != "" {
		t.Errorf("wrong codes: %+v", e)
	}

	status, out := control(t, ctl, "secret", "GET", "/control/activity", "")
	if list, _ := out["entries"].([]any); status != http.StatusOK || len(list) != len(want) {
		t.Errorf("GET /control/activity: %d %v", status, out)
	}
	_, st := control(t, ctl, "secret", "GET", "/control/status", "")
	if act, _ := st["activity"].(map[string]any); act["last_client"] != "Test Client" || act["last_at"] == float64(0) {
		t.Errorf("status activity: %v", st["activity"])
	}
	if s, _ := control(t, ctl, "secret", "GET", "/control/activity-clear", ""); s != http.StatusMethodNotAllowed {
		t.Errorf("GET activity-clear: %d", s)
	}
	if s, _ := control(t, ctl, "wrong", "POST", "/control/activity-clear", "{}"); s != http.StatusUnauthorized || len(app.activity.list()) == 0 {
		t.Errorf("activity-clear without the link secret: %d", s)
	}
	if s, _ := control(t, ctl, "secret", "POST", "/control/activity-clear", "{}"); s != http.StatusOK {
		t.Errorf("activity-clear: %d", s)
	}
	if n, m := len(app.activity.list()), len(newActivityLog(app.activity.path, app.now).list()); n != 0 || m != 0 {
		t.Errorf("after clearing: %d in memory, %d on disk", n, m)
	}
}

// Pausing at launch repeats the stored setting; it is not a change.
func TestActivityIgnoresThePauseAtLaunch(t *testing.T) {
	app, _, _ := newTestApp(t)
	app.setPaused(true)
	if got := app.activity.list(); len(got) != 0 {
		t.Errorf("recorded %+v", got)
	}
}

// A locked-out guesser keeps getting the same answer; only guesses that were
// counted are recorded.
func TestActivityIsNotFloodedByPairingGuesses(t *testing.T) {
	app, clock, _ := newTestApp(t)
	for range 200 {
		app.checkPairingCode("000000")
		clock.t = clock.t.Add(time.Second)
	}
	if got := len(app.activity.list()); got > 4 {
		t.Errorf("%d entries for a row of wrong codes", got)
	}
}

func TestActivityRecordsOwnerDecisions(t *testing.T) {
	app, _, _ := newTestApp(t)
	cat := defaultCatalog
	for _, c := range []struct{ action, want string }{
		{"deny", "script_denied:"},
		{"allow_once", "script_approved:"},
		{"temp_full_15m", "script_approved: script_policy_changed:temp_full"},
		{"set_policy", "script_policy_changed:saved_only"},
	} {
		if err := app.activity.clear(); err != nil {
			t.Fatal(err)
		}
		req := app.requestApproval(approvalRequest{Kind: approvalRunScript, ClientID: "c1", ClientName: "Claude",
			Code: "return 1 // " + c.action, CodeHash: codeHash(c.action)})
		if _, errMsg := app.decide(cat, req, url.Values{"action": {c.action}, "policy": {"saved_only"}}); errMsg != "" {
			t.Fatalf("%s: %s", c.action, errMsg)
		}
		var got []string
		for _, e := range app.activity.list() {
			got = append(got, e.Kind+":"+e.Detail)
			if e.ClientName != "Claude" {
				t.Errorf("%s: client %q", c.action, e.ClientName)
			}
		}
		if strings.Join(got, " ") != c.want {
			t.Errorf("%s: recorded %v, want %s", c.action, got, c.want)
		}
	}
}

// Nothing in the MCP surface reads or clears the log, and the Funnel handler
// does not serve it.
func TestActivityIsNotReachableRemotely(t *testing.T) {
	_, _, srv := newTestApp(t)
	for _, p := range []string{"/control/activity", "/control/activity-clear"} {
		resp, err := http.Post(srv.URL+p, "application/json", strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusNotFound {
			t.Errorf("%s through the Funnel: %d", p, resp.StatusCode)
		}
	}
	tools, _ := json.Marshal(mcpTools)
	if strings.Contains(string(tools), "activity log") {
		t.Error("a tool mentions the activity log")
	}
}

// Every code the app can answer with has to be in activityCodes, or the owner
// sees "other" instead of the reason.
func TestActivityKnowsTheAppsErrorCodes(t *testing.T) {
	files, _ := filepath.Glob(filepath.Join("..", "android-app", "src", "me", "hyunseob", "droidpod", "*.java"))
	if len(files) == 0 {
		t.Fatal("no app sources found")
	}
	pattern := regexp.MustCompile(`BridgeException\s*\.\s*(?:notSent|unknown|failed|guarded)\(\s*"([a-z_]+)"`)
	seen := 0
	for _, f := range files {
		src, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range pattern.FindAllSubmatch(src, -1) {
			seen++
			if !activityCodes[string(m[1])] {
				t.Errorf("%s: %s is not in activityCodes", filepath.Base(f), m[1])
			}
		}
	}
	if seen < 30 {
		t.Errorf("found only %d error codes; has BridgeException changed?", seen)
	}
	for code := range errorHints {
		if !activityCodes[code] {
			t.Errorf("%s has a hint but is not in activityCodes", code)
		}
	}
}
