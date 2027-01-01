package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPageUploadContract(t *testing.T) {
	for _, guide := range []string{apiDeclarations("browser"), apiDeclarations("both"), scriptGuide("page.upload"), scriptGuide("browser")} {
		if !strings.Contains(guide, "upload(target: WebTarget, options: {file_id: string, name?: never, path?: never} | {name: string, file_id?: never, path?: never} | {path: string, file_id?: never, name?: never}): BrowserReceipt") {
			t.Fatal("missing page.upload declaration")
		}
	}
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	run := func(src string) map[string]any {
		return checkedRun(t, a, webCaller, "browser", task, `const p = browser.page("p1"); `+src)
	}
	for _, arg := range []string{`"#file"`, `{css:"#file"},{url:"/tmp/x"}`, `{css:"#file"},{file_id:1}`, `"@1",{name:1}`, `"@1",{name:"ok",file_id:"file_x"}`} {
		if m := run("p.upload(" + arg + ")"); m["error_code"] != "type_error" {
			t.Error("preflight", arg, m["error_code"])
		}
	}
	for _, arg := range []string{
		`"@1",{path:"/tmp/x"}`, `"@1",{path:"/sdcard/../x"}`, `"@0",{file_id:"file_x"}`, `"@1",{}`, `"@1",{file_id:"file_../x"}`, `"@1",{file_id:"other_x"}`,
		`"@1",{name:""}`, `"@1",{name:null}`, `"@1",{name:1}`, `"@1",{name:"../x"}`, `"@1",{name:"x/y"}`,
		`"@1",{name:"x..y"}`, `"@1",{name:"x",file_id:null}`, `"@1",{name:"x",file_id:undefined}`,
		`"@1",{name:"x",file_id:"file_x"}`, `"@1",{name:"x",extra:true}`, `"@1",{file_id:"file_x",path:"x"}`,
	} {
		if m := run("(p as any).upload(" + arg + ")"); m["error_code"] != "invalid_args" {
			t.Error("runtime", arg, m["error_code"])
		}
	}
	if b.count("browser_upload") != 0 {
		t.Fatal("invalid selection reached Android")
	}
	f.hook = func(req bridgeRequest) any {
		if req.Action != "browser_upload" {
			return nil
		}
		if req.Params["page"] != "p1" || req.Params["space_id"] != task || req.Params["file_id"] != "upload_x" ||
			testJSONV1(req.Params["target"]) != `{"css":"#file"}` {
			t.Error("wrong target or handle")
		}
		return map[string]any{"ok": true, "outcome": outcomeSent, "path": "private"}
	}
	out := run(`const r: DroidPod.BrowserReceipt = p.upload({css:"#file"},{file_id:"upload_x"}); return r`)
	if out["ok"] != true || out["mutating_calls"] != float64(1) || testJSONV1(out["result"]) != `{"popups":[]}` || b.count("browser_upload") != 1 {
		t.Error(out)
	}
	for _, tc := range []struct{ code, receipt, want string }{
		{"file_id_not_found", outcomeNotSent, outcomeNotSent},
		{"file_too_large", outcomeNotSent, outcomeNotSent},
		{"storage_error", outcomeNotSent, outcomeNotSent},
		{"storage_error", "", outcomeUnknown},
		{"file_id_not_found", outcomeUnknown, outcomeUnknown},
	} {
		f.hook = func(req bridgeRequest) any {
			if req.Action == "browser_upload" {
				return map[string]any{"error_code": tc.code, "outcome": tc.receipt}
			}
			return nil
		}
		result := run(`p.upload({css:"#file"},{file_id:"upload_x"})`)
		if result["error_code"] != tc.code || result["outcome"] != tc.want ||
			tc.want == outcomeNotSent && result["mutating_calls"] != float64(0) {
			t.Errorf("upload %s with receipt %q: %v", tc.code, tc.receipt, result)
		}
	}
}

func TestBrowserFileStream(t *testing.T) {
	a, b, f := browserApp(t)
	token := seedToken(a, webCaller.ClientID, "Test")
	task := startWeb(t, a, webCaller)
	data := bytes.Repeat([]byte("PK\x03\x04"), (8<<20)/4+1)
	send := func(name, sha string, size int64) *httptest.ResponseRecorder {
		r := httptest.NewRequest(http.MethodPost, "/files?purpose=browser&space_id="+task, bytes.NewReader(data))
		r.Header.Set("Authorization", "Bearer "+token)
		r.Header.Set("X-Filename", name)
		r.Header.Set("X-Sha256", sha)
		r.ContentLength = size
		w := httptest.NewRecorder()
		a.handleFileUpload(w, r)
		return w
	}
	for _, bad := range []struct {
		name   string
		size   int64
		status int
	}{{"../x", 1, 400}, {"x", -1, 400}, {"x", maxBrowserUpload + 1, 413}} {
		if w := send(bad.name, "", bad.size); w.Code != bad.status {
			t.Error(w.Code)
		}
	}
	ownerToken := token
	token = seedToken(a, "different", "Other")
	if w := send("x.apk", "", 1); w.Code != http.StatusConflict {
		t.Fatal("accepted unrelated client")
	}
	token = ownerToken
	if b.count("browser_stage") != 0 {
		t.Fatal("bad headers reached Android")
	}
	f.hook = func(req bridgeRequest) any {
		if req.Action != "browser_stage" {
			return nil
		}
		if req.CallerID != webCaller.ClientID || req.Params["space_id"] != task {
			t.Error("wrong caller or task")
		}
		return map[string]bool{"ok": true}
	}
	w := send("release.apk", sha256HexBytes(data), int64(len(data)))
	var result map[string]any
	if w.Code != 201 || json.Unmarshal(w.Body.Bytes(), &result) != nil || !strings.HasPrefix(optString(result, "file_id"), "upload_") || result["sha256"] != sha256HexBytes(data) {
		t.Fatal(w.Code, w.Body.String())
	}
	var got []byte
	for i, action := range b.list() {
		if action != "browser_stage" {
			continue
		}
		p := b.params[i]
		block, err := base64.RawURLEncoding.DecodeString(optString(p, "data"))
		if err != nil || len(block) > browserChunk || p["offset"] != float64(len(got)) || p["file_id"] != result["file_id"] || p["size"] != float64(len(data)) || p["name"] != "release.apk" {
			t.Fatal("bad chunk")
		}
		got = append(got, block...)
	}
	if !bytes.Equal(data, got) {
		t.Fatal("corrupt file")
	}
	if w = send("x.apk", strings.Repeat("0", 64), browserChunk+1); w.Code != 400 || !strings.Contains(w.Body.String(), "checksum_mismatch") || b.params[len(b.params)-1]["cancel"] != true {
		t.Fatal("incomplete transfer not cancelled")
	}
	data = data[:browserChunk+1]
	if w = send("truncated.apk", "", int64(len(data)+1)); w.Code != 400 || b.params[len(b.params)-1]["cancel"] != true {
		t.Fatal("truncated file not cancelled")
	}
	before := b.count("browser_stage")
	f.hook = func(req bridgeRequest) any {
		a.take.epoch.Add(2) // claim and return while the next chunk is arriving
		return map[string]bool{"ok": true}
	}
	if w = send("x.apk", "", browserChunk+1); w.Code != 409 || b.count("browser_stage") != before+1 {
		t.Fatal("transfer crossed handoff", w.Code)
	}
}

func TestBrowserDownloadNames(t *testing.T) {
	for _, name := range []string{"a", "월간 보고서.csv", strings.Repeat("a", 128), strings.Repeat("가", 80)} {
		if !validDownloadName(name) {
			t.Errorf("rejected %q", name)
		}
	}
	for _, name := range []string{".", "..", ".hidden", "a..b", "a/b", `a\b`, "a\n", "a\u202eb", " a", "a ", strings.Repeat("a", 129), strings.Repeat("가", 81)} {
		if validDownloadName(name) {
			t.Errorf("accepted %q", name)
		}
	}
}

func TestBrowserDownloads(t *testing.T) {
	for _, guide := range []string{apiDeclarations("browser"), apiDeclarations("both"), scriptGuide("browser.downloads"), scriptGuide("browser")} {
		if !strings.Contains(guide, "downloads(): readonly BrowserDownload[]") {
			t.Fatal("missing browser.downloads declaration")
		}
	}
	a, b, f := browserApp(t)
	task := startWeb(t, a, webCaller)
	run := func(src string) map[string]any { return checkedRun(t, a, webCaller, "browser", task, src) }
	if run("browser.downloads(null)")["error_code"] != "type_error" || run("(browser as any).downloads(false)")["error_code"] != "invalid_args" || b.count("browser_downloads") != 0 {
		t.Fatal("downloads accepts no options")
	}
	got := run(`const files: readonly DroidPod.BrowserDownload[] = browser.downloads(); return files`)
	if got["ok"] != true || testJSONV1(got["result"]) != `[{"file_id":"download_x","name":"export.csv","size_bytes":512,"status":"completed"}]` {
		t.Fatal(got)
	}
	for _, option := range []string{`{file_id:d.file_id}`, `{name:d.name}`, `{file_id:"inbox_x"}`, `{file_id:"file_x"}`} {
		out := run(`const d=browser.downloads()[0]; if(d && d.status==="completed") return browser.page("p1").upload({css:"#file"},` + option + `)`)
		if out["ok"] != true || out["mutating_calls"] != float64(1) {
			t.Error(option, out)
		}
	}
	if b.count("browser_upload") != 4 {
		t.Fatal("missing upload")
	}
	f.hook = func(req bridgeRequest) any {
		if req.Action == "browser_downloads" {
			return map[string]any{"ok": true, "space": map[string]any{"space_id": task, "state": "ready", "tabs": f.tabs}, "downloads": []any{map[string]any{"name": "../x", "file_id": "download_x", "size_bytes": 0, "status": "completed"}}}
		}
		return nil
	}
	if got := run("return browser.downloads()"); got["error_code"] != "bridge_bad_response" {
		t.Error(got)
	}
}
