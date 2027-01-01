package main

import "testing"

func TestSharedFilesInScripts(t *testing.T) {
	f := &browserFixture{state: "idle", fail: map[string]string{}}
	a, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action != "shared_files" {
			return f.reply(t, req)
		}
		switch req.Params["op"] {
		case "list", "search":
			return map[string]any{"ok": true, "result": map[string]any{"entries": []any{}, "next_offset": nil, "incomplete": false}}
		case "roots":
			return map[string]any{"ok": true, "result": []string{"/sdcard"}}
		case "read":
			return map[string]any{"ok": true, "result": map[string]any{"data": "text", "eof": true, "next_offset": 4}}
		case "stat":
			return map[string]any{"ok": true, "result": map[string]any{"size_bytes": 4}}
		}
		return map[string]any{"ok": true, "outcome": "sent"}
	})
	run := func(code string) map[string]any { return checkedRun(t, a, webCaller, "phone", "", code) }
	for _, code := range []string{
		`files.read("/sdcard/../x")`, `files.list("/data")`, `files.list("/sdcard/Android/data")`, `files.read("/storage/emulated/0/Android/obb/p")`, `files.delete("/sdcard//test")`, `files.move("/sdcard/x","/tmp/a")`,
		`files.list("/sdcard",{limit:0})`, `files.read("/sdcard/file",{max_bytes:131073})`,
		`files.write("/sdcard/test","?",{encoding:"base64"})`, `files.search(" ")`, `(files as any).search("x",{extra:1})`,
		`(files as any).delete("/sdcard/a",true)`, `(files as any).roots({})`,
	} {
		if got := run(code); got["error_code"] != "invalid_args" {
			t.Errorf("%s: %v", code, got)
		}
	}
	if b.count("shared_files") != 0 {
		t.Fatal("invalid file call reached Android")
	}
	got := run(`const p=files.roots()[0]+"/a"
 files.mkdir(p)
 files.write(p+"/b","text")
 files.copy(p+"/b",p+"/c")
 files.move(p+"/c",p+"/d")
 files.delete(p+"/d")
 return [files.list(p).entries.length,files.search("b",{path:p}).incomplete,files.stat(p+"/b").size_bytes,files.read(p+"/b").data]`)
	if got["ok"] != true || testJSONV1(got["result"]) != `[0,false,4,"text"]` || got["mutating_calls"] != float64(5) || b.count("shared_files") != 10 {
		t.Fatal(got)
	}
	task := startWeb(t, a, webCaller)
	got = checkedRun(t, a, webCaller, "browser", task, `const dest=files.roots()[0]+"/export.csv"
 browser.saveDownload(browser.downloads()[0]!.file_id,dest)
 return browser.page("p1").upload({css:"#file"},{path:dest})`)
	if got["ok"] != true || b.count("browser_save_download") != 1 || b.count("browser_upload") != 1 {
		t.Fatal(got)
	}
}

func TestSharedFileMutationNeedsReceipt(t *testing.T) {
	a, b := newScriptApp(t, func(req bridgeRequest) any { return map[string]any{"ok": true} })
	got := checkedRun(t, a, fullCaller, "phone", "", `try{files.delete("/sdcard/file")}catch{} files.roots()`)
	if got["outcome"] != "unknown" || b.count("shared_files") != 1 {
		t.Fatal(got)
	}
}

func TestSharedFilesDoNotReadScreenOnFailure(t *testing.T) {
	a, b := newScriptApp(t, func(req bridgeRequest) any {
		if req.Action == "shared_files" {
			return map[string]any{"error_code": "storage_permission_required", "outcome": "not_sent", "error": "Shared file access is off."}
		}
		return nil
	})
	got := checkedRun(t, a, fullCaller, "phone", "", `phone.read(); return files.list("/sdcard")`)
	if got["error_code"] != "storage_permission_required" || got["screen_summary"] != nil || b.count("get_tree") != 1 || b.count("shared_files") != 1 {
		t.Fatal(got, b.list())
	}
}
