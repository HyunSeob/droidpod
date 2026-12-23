package main

import (
	"context"
	"encoding/json"
	"maps"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strings"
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
	mu     sync.Mutex
	active *browserRun
	task   browserTask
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
}

func (b *browserCoordinator) interrupt(client string) {
	b.mu.Lock()
	defer b.mu.Unlock()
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
		return nil, &phoneError{outcomeNotSent, "busy", "The browser profile belongs to another client."}
	}
	if b.active != nil {
		return nil, &phoneError{outcomeNotSent, "busy", "Browser task in use."}
	}
	if !b.task.pending.IsZero() && !a.now().Before(b.task.pending) {
		b.task = browserTask{}
	}
	if b.task.id != "" && (b.task.client != c.ClientID || id == "" || !b.task.pending.IsZero()) {
		return nil, &phoneError{outcomeNotSent, "busy", "Browser task in use or waiting for the owner. Check status."}
	}
	if c.ClientID == "" || id != b.task.id {
		return nil, &phoneError{outcomeNotSent, "task_lost", "Check status. No such live browser task."}
	}
	r := &browserRun{b: b, browserTask: b.task}
	r.tabs = slices.Clone(r.tabs)
	if id == "" {
		r.client = c.ClientID
		r.id = "t_" + randomB64(18)
	}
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
	out["task"] = m
	out["task_id"] = r.id
}
func (t browserTask) params(page string) map[string]any {
	return map[string]any{"client_id": t.client, "task_id": t.id, "page": page}
}

func (a *App) browserReady(ctx context.Context, c rpcCaller, r *browserRun, handoff bool) *phoneError {
	params := r.params("")
	if !r.started {
		params["task_id"] = ""
	}
	raw, err := a.callPhoneRPCWithMeta(ctx, "browser_status", params, c, 0)
	var status struct {
		Available bool   `json:"available"`
		ErrorCode string `json:"error_code"`
		Take      bool   `json:"take_control"`
	}
	if err == nil && json.Unmarshal(raw, &status) == nil && r.valid() {
		switch status.ErrorCode {
		case "busy":
			return &phoneError{outcomeNotSent, "busy", "Browser profile in use."}
		case "task_lost":
			r.started = false
			return &phoneError{outcomeNotSent, "task_lost", "Browser task unavailable. Check status."}
		case "":
			if status.Available && (!handoff || status.Take) {
				return nil
			}
		}
	}
	return &phoneError{outcomeNotSent, "browser_unavailable", "Managed browser unavailable."}
}

func (a *App) browserStatus(ctx context.Context, c rpcCaller) map[string]any {
	raw, err := a.callPhoneRPCWithMeta(ctx, "browser_status", map[string]any{"client_id": c.ClientID}, c, 0)
	var st struct {
		Available bool `json:"available"`
		Take      bool `json:"take_control"`
	}
	if err != nil || json.Unmarshal(raw, &st) != nil || !st.Available {
		return map[string]any{"available": false, "error_code": "browser_unavailable"}
	}
	result := map[string]any{"available": true, "take_control": st.Take}
	b := &a.browser
	b.mu.Lock()
	defer b.mu.Unlock()
	if t := b.task; t.started && t.client == c.ClientID && (t.pending.IsZero() || a.now().Before(t.pending)) {
		result["task"] = t.summary()
	}
	return result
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
	case "open", "wait":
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
			case o.name == "type" && k == "target":
			case o.name == "wait" && k == "state" && (v == "visible" || v == "hidden"):
			case o.name == "wait" && k == "timeout_ms":
				if n, ok := wholeNumber(v); !ok || n < 0 || n > 10000 {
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
			p["timeout_ms"] = 5000
		}
	}
	if o.key == "url" {
		raw := p["url"].(string)
		if s.a.isSelfHostURL(raw) {
			s.stop("protected_ui", "DroidPod's own pages are protected.", name)
			return goja.Undefined()
		}
		u, err := url.Parse(raw)
		if err != nil || u.Hostname() == "" || u.User != nil || u.Scheme != "http" && u.Scheme != "https" || strings.Contains(raw, "\\") {
			invalid()
		}
		host := strings.TrimSuffix(strings.ToLower(u.Hostname()), ".")
		if ip := net.ParseIP(host); host == "localhost" || strings.HasSuffix(host, ".localhost") || ip != nil && (ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast()) {
			fail("invalid_url", "Local destinations are unavailable.")
		}
	}
	if !r.started && o.name != "open" {
		fail("task_lost", "Supply task_id or start a new task with browser.open.")
	}
	if r.fresh && o.control {
		fail("stale_ref", "Snapshot the returned page before input.")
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
		// Mixed runs already probed both targets during admission. Refuse an
		// unavailable engine before pinning a new persistent profile.
		if s.opts.Checked.target == "browser" {
			if pe := s.a.browserReady(s.ctx, s.opts.Caller, r, false); pe != nil {
				s.stop(pe.Code, pe.Msg, name)
				return goja.Undefined()
			}
			if !s.preflight(name, o.control) {
				return goja.Undefined()
			}
		}
		if !s.a.bindProfile(r.client) {
			fail("browser_unavailable", "Cannot bind the browser profile.")
		}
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
	if id, ok := m["task_id"]; ok && id != r.id {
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
		page := optString(p, "page")
		if o.name == "open" {
			page = optString(m, "page")
			if page == "" {
				page = optString(m, "label")
			}
			if !pageLabel.MatchString(page) {
				return bad()
			}
			if _, ok := r.tab(page); !ok {
				if len(r.tabs) >= 3 {
					return bad()
				}
				r.tabs = append(r.tabs, browserTab{Label: page, OpenedBy: "agent"})
				r.newPages = append(r.newPages, page)
			}
			r.started = true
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
		if label == r.page {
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
		return s.vm.ToValue(map[string]any{"popups": m["popups"]})
	case "wait":
		if m["matched"] == nil {
			return bad()
		}
		if m["matched"] == false {
			fail("wait_timeout", "Condition not met before timeout.")
		}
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
		if prev, ok := r.tab(t.Label); !ok {
			r.newPages = append(r.newPages, t.Label)
		} else if prev.OpenedBy != t.OpenedBy {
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
		if pe := a.browserReady(ctx, c, r, true); pe != nil {
			return errorResult(id, true, pe)
		}
		return a.requestTakeFor(id, c, r, page)
	}
	raw, err := a.callPhoneRPCWithMeta(ctx, "browser_"+name, r.params(page), c, 0)
	if err != nil {
		return errorResult(id, name == "release", err)
	}
	var result map[string]any
	if json.Unmarshal(raw, &result) != nil || result == nil {
		return refused(id, "bridge_bad_response", "Invalid browser response.")
	}
	if result["target"] != nil && result["target"] != "browser" {
		return refused(id, "bridge_bad_response", "Wrong target.")
	}
	if !r.valid() || result["owner_control"] == true || result["error_code"] == "owner_control" {
		return ownerBusy(id, true)
	}
	if result["task_id"] != nil && result["task_id"] != r.id || result["page"] != nil && page != "" && result["page"] != page {
		return refused(id, "bridge_bad_response", "Mismatched browser receipt.")
	}
	if code := optString(result, "error_code"); code != "" {
		if code == "task_lost" {
			r.started = false
		}
		if code == "unknown_action" {
			code = "browser_unavailable"
		}
		outcome := outcomeNotSent
		if result["outcome"] == outcomeUnknown {
			outcome = outcomeUnknown
		}
		return errorResult(id, true, &phoneError{outcome, code, "Browser request failed. Inspect status."})
	}
	if name == "release" {
		if result["released"] != true {
			return refused(id, "busy", "Browser release was not confirmed. Inspect status.")
		}
		r.started = false
		return scriptToolResult(id, map[string]any{"released": true})
	}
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
	b.mu.Lock()
	if b.active != nil || a.take.blocked() || a.now().Before(b.task.pending) {
		b.mu.Unlock()
		writeControlJSON(w, 409, map[string]any{"ok": false, "error": "busy"})
		return
	}
	marker := &browserRun{b: b}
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
	raw, err := a.callPhoneRPC(r.Context(), "browser_clear_profile", map[string]any{"client_id": client})
	var out struct {
		Cleared bool `json:"cleared"`
	}
	if err != nil || json.Unmarshal(raw, &out) != nil || !out.Cleared {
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
	err = a.saveStateLocked()
	if err != nil {
		a.state.BrowserProfile = client
	}
	a.mu.Unlock()
	b.mu.Unlock()
	writeControlJSON(w, 200, map[string]bool{"ok": err == nil})
}
