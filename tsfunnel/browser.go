package main

import (
	"context"
	"encoding/json"
	"maps"
	"net/http"
	"regexp"
	"slices"
	"sync"
	"time"

	"github.com/dop251/goja"
)

var pageLabel = regexp.MustCompile(pagePattern)
var webRef = regexp.MustCompile("^@[1-9][0-9]{0,15}$")

type browserTab struct {
	Label    string `json:"label"`
	OpenedBy string `json:"openedBy"`
	Opener   string `json:"opener,omitempty"`
}

// Android also enforces the durable profile binding. The Go reservation
// serializes runs without holding a mutex over compilation, JS or RPC.
type browserCoordinator struct {
	mu                   sync.Mutex
	profileMu, cleanupMu sync.Mutex
	cleanup              bool
	revision             uint64
	active               *browserRun
	task                 browserTask
}
type browserTask struct {
	client, id, page string
	tabs             []browserTab
	pending          time.Time
	fresh            bool
	started          bool
}
type browserRun struct {
	browserTask
	b        *browserCoordinator
	newPages []string
	blocked  float64
	opening  bool
}

func (b *browserCoordinator) interrupt(client string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.revision++
	if client == "" || b.active != nil && b.active.client == client {
		b.active = nil
	}
	if client == "" || b.task.client == client {
		b.task = browserTask{}
	}
}
func (a *App) reserveBrowser(c rpcCaller, id string) (*browserRun, *phoneError) {
	b := &a.browser
	b.mu.Lock()
	defer b.mu.Unlock()
	a.mu.Lock()
	profile := a.state.BrowserProfile
	a.mu.Unlock()
	if profile != "" && profile != c.ClientID {
		return nil, browserError("profile_in_use")
	}
	if b.active != nil || b.cleanup {
		return nil, &phoneError{outcomeNotSent, "busy", "Browser task in use."}
	}
	if !b.task.pending.IsZero() || b.task.id != "" && (b.task.client != c.ClientID || id == "") {
		return nil, &phoneError{outcomeNotSent, "busy", "Browser task in use or waiting for the owner. Check status."}
	}
	if c.ClientID == "" || id != b.task.id {
		return nil, &phoneError{outcomeNotSent, "task_lost", "Check status. No such live browser task."}
	}
	r := &browserRun{b: b, browserTask: b.task}
	r.tabs = slices.Clone(r.tabs)
	if id == "" {
		r.client = c.ClientID
	}
	b.revision++
	b.active = r
	return r, nil
}
func (r *browserRun) valid() bool { r.b.mu.Lock(); defer r.b.mu.Unlock(); return r.b.active == r }
func (r *browserRun) finish() {
	r.b.mu.Lock()
	defer r.b.mu.Unlock()
	if r.b.active != r {
		return
	}
	r.b.active = nil
	if r.started {
		r.b.task = r.browserTask
	} else {
		r.b.task = browserTask{}
	}
}
func (t browserTask) tab(label string) (browserTab, bool) {
	for _, v := range t.tabs {
		if v.Label == label {
			return v, true
		}
	}
	return browserTab{}, false
}
func (t browserTask) summary() map[string]any {
	state := "ready"
	if !t.pending.IsZero() {
		state = "pending"
	}
	m := map[string]any{"task_id": t.id, "state": state, "tabs": t.tabs}
	if t.page != "" {
		m["page"] = t.page
	}
	if t.fresh {
		m["snapshot_required"] = true
		m["returnedPage"] = t.page
	}
	return m
}
func (r *browserRun) addSummary(out map[string]any) {
	if !r.started {
		return
	}
	m := r.summary()
	if r.newPages == nil {
		r.newPages = []string{}
	}
	m["newPages"] = r.newPages
	if r.blocked > 0 {
		m["blockedPopups"] = r.blocked
	}
	out["task"] = m
	out["task_id"] = r.id
}
func (t browserTask) params(page string) map[string]any {
	p := map[string]any{}
	if t.id != "" {
		p["task_id"] = t.id
	}
	if page != "" {
		p["page"] = page
	}
	return p
}

func (s *scriptRun) browserObject(label string) (*goja.Object, error) {
	obj := s.vm.CreateObject(nil)
	receiver := "browser"
	if label != "" {
		receiver = "page"
		if err := obj.DefineDataProperty("label", s.vm.ToValue(label), goja.FLAG_FALSE, goja.FLAG_FALSE, goja.FLAG_TRUE); err != nil {
			return nil, err
		}
	}
	g := storedGrants(s.opts.Caller.Scope)
	for _, o := range operations {
		if o.receiver != receiver || !o.allowed(g) {
			continue
		}
		fn := func(c goja.FunctionCall) goja.Value { return s.webCall(o, label, c) }
		if err := obj.DefineDataProperty(o.name, s.vm.ToValue(fn), goja.FLAG_FALSE, goja.FLAG_FALSE, goja.FLAG_FALSE); err != nil {
			return nil, err
		}
	}
	return obj, nil
}
func validWebTarget(v any) bool {
	switch v := v.(type) {
	case string:
		return webRef.MatchString(v)
	case map[string]any:
		if len(v) == 1 {
			return optString(v, "css") != ""
		}
		return len(v) == 2 && optString(v, "role") != "" && optString(v, "name") != ""
	}
	return false
}
func (s *scriptRun) webCall(o operation, label string, c goja.FunctionCall) goja.Value {
	name := o.receiver + "." + o.name
	if !s.preflight(name, o.control) {
		return goja.Undefined()
	}
	r := s.opts.Task
	fail := func(code, msg string) { s.throw(name, code, outcomeNotSent, msg, nil) }
	invalid := func() { fail("invalid_args", "Expected "+o.method()) }
	p := r.params(label)
	minArgs, maxArgs := 0, 0
	if o.key != "" {
		minArgs, maxArgs = 1, 1
	}
	switch o.name {
	case "open", "wait", "scroll":
		maxArgs = 2
	case "type":
		minArgs, maxArgs = 2, 2
	}
	if len(c.Arguments) < minArgs || len(c.Arguments) > maxArgs {
		invalid()
	}
	if o.key != "" {
		v := c.Argument(0)
		if o.key == "target" && !goja.IsString(v) {
			p[o.key] = s.objArg(name, o.control, v)
		} else {
			if !goja.IsString(v) {
				invalid()
			}
			p[o.key] = v.String()
		}
	}
	if maxArgs == 2 {
		opts := s.objArg(name, o.control, c.Argument(1))
		for k, v := range opts {
			switch {
			case o.name == "open" && k == "mode" && (v == "desktop" || v == "mobile"):
			case (o.name == "scroll" || o.name == "type") && k == "target" && validWebTarget(v):
			case o.name == "wait" && k == "state" && (v == "visible" || v == "hidden"):
			case o.name == "wait" && k == "timeout_ms":
				if n, ok := wholeNumber(v); !ok || n < 0 || n > 30000 {
					invalid()
				}
			default:
				invalid()
			}
			p[k] = v
		}
	}
	if o.key == "target" || o.name == "type" {
		if !validWebTarget(p["target"]) {
			invalid()
		}
	}
	if o.name == "page" && !pageLabel.MatchString(optString(p, "page")) {
		invalid()
	}
	if o.name == "scroll" && p["direction"] != "up" && p["direction"] != "down" {
		invalid()
	}
	if o.name == "open" && p["mode"] == nil {
		p["mode"] = "desktop"
	}
	if o.name == "wait" {
		if p["state"] == nil {
			p["state"] = "visible"
		}
		if p["timeout_ms"] == nil {
			p["timeout_ms"] = 10000
		}
	}
	if o.name == "resize" && p["mode"] != "desktop" && p["mode"] != "mobile" {
		invalid()
	}
	if o.key == "url" {
		if pe := s.a.checkDestination(p["url"].(string), true); pe != nil {
			if pe.Code == "protected_ui" {
				s.stop(pe.Code, pe.Msg, name)
				return goja.Undefined()
			}
			fail(pe.Code, pe.Msg)
		}
	}
	if !r.started && o.name != "open" {
		fail("task_lost", "Supply task_id or start a new task with browser.open.")
	}
	if r.fresh && o.control {
		fail("snapshot_required", "Snapshot the returned page before input.")
	}
	if o.name == "open" && len(r.tabs) >= 3 {
		fail("tab_limit", "At most three tabs per task.")
	}
	if label != "" {
		tab, ok := r.tab(label)
		if !ok {
			fail("page_closed", "Resolve a surviving page using browser.tabs().")
		}
		if o.name == "close" && tab.OpenedBy == "owner" {
			fail("owner_tab", "Only the owner may close this tab.")
		}
	}
	if o.name == "open" && !r.started {
		if !s.a.bindProfile(r.client) {
			fail("browser_unavailable", "Cannot bind the browser profile.")
		}
	}
	r.opening = o.name == "open" && !r.started
	selected := optString(p, "page")
	if o.action == "browser_tabs" {
		delete(p, "page")
	}
	m := s.call(name, o.action, o.control, p)
	if m == nil {
		return goja.Undefined()
	}
	bad := func() goja.Value {
		if o.control {
			s.uncertain = true
		}
		s.stop("bridge_bad_response", "Invalid browser receipt. Check status.", name)
		return goja.Undefined()
	}
	if m["ok"] != true {
		return bad()
	}
	if m["task"] != nil {
		if !r.observe(m["task"]) {
			return bad()
		}
	} else if m["outcome"] != outcomeSent || o.name == "open" {
		return bad()
	}
	if page, ok := m["page"]; ok && label != "" && page != label {
		return bad()
	}
	if tabs, ok := m["tabs"]; ok {
		if !r.updateTabs(tabs, true) {
			return bad()
		}
	}
	if popups, ok := m["popups"]; ok {
		if !r.updateTabs(popups, false) {
			return bad()
		}
	}
	if o.name == "snapshot" || o.name == "find" {
		nodes, ok := m["nodes"].([]any)
		if !ok {
			return bad()
		}
		for i, v := range nodes {
			n, ok := v.(map[string]any)
			if !ok {
				return bad()
			}
			role, hasRole := n["role"].(string)
			text, hasName := n["name"].(string)
			if !hasRole || !hasName {
				return bad()
			}
			clean := map[string]any{"role": role, "name": text}
			if ref, present := n["ref"]; present {
				value, ok := ref.(string)
				if !ok || !webRef.MatchString(value) {
					return bad()
				}
				clean["ref"] = value
			}
			nodes[i] = clean
		}
	}
	if o.name == "page" && m["tabs"] == nil {
		return bad()
	}
	switch o.name {
	case "open", "page":
		page := selected
		if o.name == "open" {
			page = optString(m, "page")
			if _, ok := r.tab(page); !ok {
				return bad()
			}
			r.page = page
		}
		if _, ok := r.tab(page); !ok {
			fail("page_closed", "Use browser.tabs() to find surviving labels.")
		}
		obj, err := s.browserObject(page)
		if err != nil {
			return bad()
		}
		return obj
	case "tabs":
		if m["tabs"] == nil {
			return bad()
		}
		return s.vm.ToValue(m["tabs"])
	case "close":
		r.tabs = slices.DeleteFunc(r.tabs, func(t browserTab) bool { return t.Label == label })
		if r.page == label {
			r.page = ""
		}
	case "snapshot":
		if _, alive := r.tab(r.page); label == r.page || !alive {
			r.page = label
			r.fresh = false
		}
		return s.vm.ToValue(map[string]any{"nodes": m["nodes"], "page": label, "truncated": m["truncated"] == true})
	case "find":
		return s.vm.ToValue(m["nodes"])
	case "readField":
		value, ok := m["value"].(string)
		if !ok {
			return bad()
		}
		return s.vm.ToValue(value)
	case "click", "type":
		if m["popups"] == nil {
			m["popups"] = []any{}
		}
		receipt := map[string]any{"popups": m["popups"]}
		if n, ok := wholeNumber(m["blockedPopups"]); ok && n > 0 {
			receipt["blockedPopups"] = n
		}
		return s.vm.ToValue(receipt)
	}
	return goja.Undefined()
}

func (r *browserRun) updateTabs(raw any, replace bool) bool {
	rows, ok := raw.([]any)
	if !ok || len(rows) > 3 {
		return false
	}
	var tabs []browserTab
	data, err := json.Marshal(raw)
	if err != nil || json.Unmarshal(data, &tabs) != nil || tabs == nil || len(tabs) > 3 {
		return false
	}
	next := slices.Clone(r.tabs)
	if replace {
		next = []browserTab{}
	}
	for _, t := range tabs {
		if !pageLabel.MatchString(t.Label) || t.Opener != "" && !pageLabel.MatchString(t.Opener) || t.OpenedBy != "site" && t.OpenedBy != "agent" && t.OpenedBy != "owner" {
			return false
		}
		if prev, ok := r.tab(t.Label); ok && prev.OpenedBy != t.OpenedBy {
			return false
		}
		if !slices.ContainsFunc(next, func(other browserTab) bool { return other.Label == t.Label }) {
			next = append(next, t)
		}
	}
	if len(next) > 3 {
		return false
	}
	// Expose only documented tab fields to the VM.
	for i, t := range tabs {
		entry := map[string]any{"label": t.Label, "openedBy": t.OpenedBy}
		if t.Opener != "" {
			entry["opener"] = t.Opener
		}
		rows[i] = entry
	}
	r.tabs = next
	if _, ok := r.tab(r.page); !ok && !r.fresh {
		r.page = ""
	}
	return true
}

func (a *App) browserTool(ctx context.Context, id any, name string, args map[string]any, c rpcCaller) map[string]any {
	a.expireInvitations()
	r, pe := a.reserveBrowser(c, optString(args, "task_id"))
	if pe != nil {
		return errorResult(id, true, pe)
	}
	defer r.finish()
	page := optString(args, "page")
	if name != "release" {
		if _, ok := r.tab(page); !ok && !(r.fresh && page == r.page) {
			return refused(id, "page_closed", "Choose a live page from browser.tabs().")
		}
	}
	if name == "request_control" {
		if pe := a.browserReady(ctx, c, r); pe != nil {
			return errorResult(id, true, pe)
		}
		return a.inviteBrowser(ctx, id, c, r, page)
	}
	result, pe := a.browserCall(ctx, c, "browser_"+name, r.params(page))
	if !r.valid() {
		return ownerBusy(id, true)
	}
	if pe != nil {
		if lostTask(pe.Code) {
			r.forget()
		}
		return errorResult(id, true, pe)
	}
	if name == "release" {
		r.forget()
		return scriptToolResult(id, map[string]any{"released": true, "owner_tabs": result["owner_tabs"]})
	}
	if !r.observe(result["task"]) {
		return refused(id, "bridge_bad_response", "Invalid browser task.")
	}
	raw, _ := json.Marshal(result)
	image, meta := screenshotContent(raw)
	width, wOK := wholeNumber(meta["image_width"])
	height, hOK := wholeNumber(meta["image_height"])
	if image == nil || !wOK || width < 1 || !hOK || height < 1 || result["error_code"] != nil {
		return refused(id, "screenshot_failed", "No browser image available.")
	}
	maps.DeleteFunc(meta, func(k string, v any) bool { return k != "image_width" && k != "image_height" })
	meta["task_id"], meta["page"], meta["target"] = r.id, page, "browser"
	// A viewport reference is display-only. Never export a phone screenshot_id
	// or a transferable file handle for the browser profile.
	ref := optString(result, "screenshot_id")
	if ref == "" {
		ref = randomB64(16)
	}
	meta["reference"] = "browser_" + ref
	meta["expires_in"] = 60
	meta["note"] = "Browser viewport only. Use page.snapshot() refs for input."
	return imageResult(id, image, marshalResult(meta))
}

func (a *App) bindProfile(client string) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.state.BrowserProfile != "" {
		return a.state.BrowserProfile == client
	}
	a.state.BrowserProfile = client
	if a.saveStateLocked() != nil {
		a.state.BrowserProfile = ""
		return false
	}
	return true
}

// Only the sealed owner API can discard a profile. Never relinquish the
// binding based on a timeout, renderer failure or unconfirmed clear.
func (a *App) clearBrowserProfile(w http.ResponseWriter, r *http.Request) {
	if !readControlBody(w, r, &struct{}{}) {
		return
	}
	b := &a.browser
	b.profileMu.Lock()
	defer b.profileMu.Unlock()
	b.mu.Lock()
	if b.active != nil || b.cleanup || a.take.blocked() || !b.task.pending.IsZero() {
		b.mu.Unlock()
		writeControlJSON(w, 409, map[string]any{"ok": false, "error": "busy"})
		return
	}
	marker := &browserRun{b: b}
	b.revision++
	b.active = marker
	b.mu.Unlock()
	defer func() {
		b.mu.Lock()
		if b.active == marker {
			b.active = nil
		}
		b.mu.Unlock()
	}()
	a.mu.Lock()
	client := a.state.BrowserProfile
	a.mu.Unlock()
	out, pe := a.browserCall(r.Context(), rpcCaller{}, "browser_clear_profile", nil)
	if pe != nil || out["locked"] != false || out["used"] != false {
		writeControlJSON(w, 502, map[string]bool{"ok": false})
		return
	}
	b.mu.Lock()
	if b.active != marker {
		b.mu.Unlock()
		writeControlJSON(w, 409, map[string]bool{"ok": false})
		return
	}
	b.task = browserTask{}
	a.mu.Lock()
	a.state.BrowserProfile = ""
	err := a.saveStateLocked()
	if err != nil {
		a.state.BrowserProfile = client
	}
	a.mu.Unlock()
	b.mu.Unlock()
	writeControlJSON(w, 200, map[string]bool{"ok": err == nil})
}
