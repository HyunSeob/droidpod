package main

import (
	"context"
	"encoding/json"
	"maps"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/dop251/goja"
)

var pageLabel = regexp.MustCompile(pagePattern)
var webRef = regexp.MustCompile("^@[1-9][0-9]{0,15}$")
var webKeys = []string{"Enter", "Tab", "Escape", "Backspace", "Delete", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "Home", "End", "PageUp", "PageDown", "Space"}
var cdpMethod = regexp.MustCompile(`^[A-Z][A-Za-z]{0,49}\.[a-z][A-Za-z]{0,79}$`)

// Android measures the script, its argument and DevTools parameters too.
const maxPageScriptBytes = 64 << 10

// Match BrowserSessionManager. Only an explicit inventory or owner view
// carries all labels. Repeated Space receipts stay small.
const maxBrowserTabs = 10_000
const maxSummaryTabs = 50

type browserTab struct {
	Label    string `json:"label"`
	OpenedBy string `json:"openedBy"`
	Title    string `json:"title,omitempty"`
	Opener   string `json:"opener,omitempty"`
}

// Android owns live spaces. Reservations never hold mu during JS or RPC.
type clientSpaceKey struct{ client, name string }
type browserCoordinator struct {
	mu       sync.Mutex
	revision uint64
	spaces   map[string]browserTask
	runs     map[string]*browserRun
	unbound  map[*browserRun]string
	byName   map[clientSpaceKey]string
	naming   map[clientSpaceKey]*browserRun
	viewers  map[string]*takeControl
	cleanup  map[string]bool
	uploads  map[string]bool // One streaming HTTP body per space.
}
type browserTask struct {
	client, id, page, name, state string
	tabs                          []browserTab
	recent                        []browserTab
	tabCount                      int
	pending                       time.Time
	fresh, started                bool
}
type browserRun struct {
	browserTask
	b        *browserCoordinator
	newPages []string
	blocked  float64
	opening  bool
	// The reservation key is read under b.mu even while the VM updates its private summary.
	key string
}

func (b *browserCoordinator) initLocked() {
	if b.spaces != nil {
		return
	}
	b.spaces = make(map[string]browserTask)
	b.runs = make(map[string]*browserRun)
	b.unbound = make(map[*browserRun]string)
	b.byName = make(map[clientSpaceKey]string)
	b.naming = make(map[clientSpaceKey]*browserRun)
	b.viewers = make(map[string]*takeControl)
	b.cleanup = make(map[string]bool)
}
func (b *browserCoordinator) removeLocked(id string) {
	t := b.spaces[id]
	if k := (clientSpaceKey{t.client, t.name}); b.byName[k] == id {
		delete(b.byName, k)
	}
	delete(b.spaces, id)
	delete(b.runs, id)
	b.revision++
}
func (b *browserCoordinator) storeLocked(t browserTask) {
	b.initLocked()
	old := b.spaces[t.id]
	if k := (clientSpaceKey{old.client, old.name}); b.byName[k] == t.id {
		delete(b.byName, k)
	}
	if t.name != "" {
		b.byName[clientSpaceKey{t.client, t.name}] = t.id
	}
	t.tabs = slices.Clone(t.tabs)
	b.spaces[t.id] = t
	b.revision++
}
func (b *browserCoordinator) interrupt(client string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	for r, c := range b.unbound {
		if client == "" || client == c {
			delete(b.unbound, r)
		}
	}
	for id, r := range b.runs {
		if client == "" || client == r.client {
			delete(b.runs, id)
		}
	}
	for id, t := range b.spaces {
		if client == "" || client == t.client {
			b.removeLocked(id)
		}
	}
	for k := range b.naming {
		if client == "" || client == k.client {
			delete(b.naming, k)
		}
	}
	b.revision++
}
func (a *App) reserveBrowser(c rpcCaller, id string) (*browserRun, *phoneError) {
	if c.ClientID == "" {
		return nil, browserError("space_lost")
	}
	b := &a.browser
	b.mu.Lock()
	defer b.mu.Unlock()
	b.initLocked()
	r := &browserRun{b: b, browserTask: browserTask{client: c.ClientID}}
	if id == "" {
		b.unbound[r] = c.ClientID
		return r, nil
	}
	if err := r.bindLocked(id); err != nil {
		return nil, err
	}
	return r, nil
}
func (r *browserRun) bindLocked(id string) *phoneError {
	b := r.b
	t, known := b.spaces[id]
	if !browserID.MatchString(id) || known && t.client != r.client {
		return browserError("space_lost")
	}
	if other := b.runs[id]; other != nil && other != r {
		if other.client != r.client {
			return browserError("space_lost")
		}
		return browserError("busy")
	}
	if !t.pending.IsZero() || t.state != "" && t.state != "ready" {
		return browserError("owner_control")
	}
	if known {
		r.browserTask = t
		r.tabs = slices.Clone(t.tabs)
	} else {
		r.id = id
	}
	r.key = id
	delete(b.unbound, r)
	b.runs[id] = r
	b.revision++
	return nil
}
func (r *browserRun) validLocked() bool {
	if r.key != "" {
		return r.b.runs[r.key] == r
	}
	_, ok := r.b.unbound[r]
	return ok
}
func (r *browserRun) valid() bool { r.b.mu.Lock(); defer r.b.mu.Unlock(); return r.validLocked() }
func (r *browserRun) finish() {
	b := r.b
	b.mu.Lock()
	defer b.mu.Unlock()
	if !r.validLocked() {
		return
	}
	delete(b.unbound, r)
	if r.key != "" {
		if r.started {
			b.storeLocked(r.browserTask)
			delete(b.runs, r.key)
		} else {
			b.removeLocked(r.key)
		}
	}
}

var schemeInName = regexp.MustCompile(`(?i)[a-z][a-z0-9+.\-]*://|(?:data|javascript|file|mailto|tel|about):`)

func validSpaceName(name string) bool {
	if strings.TrimSpace(name) == "" || utf8.RuneCountInString(name) > 64 || schemeInName.MatchString(name) {
		return false
	}
	for _, c := range name {
		if !unicode.IsPrint(c) {
			return false
		}
	}
	return true
}
func (r *browserRun) reserveName(name string) (func(), *phoneError) {
	b := r.b
	b.mu.Lock()
	defer b.mu.Unlock()
	k := clientSpaceKey{r.client, name}
	if !r.validLocked() {
		return nil, browserError("space_lost")
	}
	if b.naming[k] != nil {
		return nil, browserError("busy")
	}
	if id := b.byName[k]; id != "" && b.runs[id] != nil && b.runs[id] != r {
		if r.key != "" {
			return nil, browserError("space_name_taken")
		}
		return nil, browserError("busy")
	}
	b.naming[k] = r
	return func() {
		b.mu.Lock()
		defer b.mu.Unlock()
		if b.naming[k] == r {
			delete(b.naming, k)
		}
	}, nil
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
	state := t.state
	if state == "" {
		state = "ready"
	}
	if !t.pending.IsZero() {
		state = "waiting_for_owner"
	}
	// Owner receipts include titles, even for a pending direct takeover.
	rows := t.tabs
	if t.tabCount > 0 {
		rows = t.recent
	}
	count := max(t.tabCount, len(rows))
	if len(rows) > maxSummaryTabs {
		rows = rows[len(rows)-maxSummaryTabs:]
	}
	tabs := slices.Clone(rows)
	if active, ok := t.tab(t.page); ok && count > maxSummaryTabs && len(tabs) > 0 {
		index := slices.IndexFunc(tabs, func(tab browserTab) bool { return tab.Label == active.Label })
		if index < 0 {
			index = len(tabs) - 1
		}
		copy(tabs[1:], tabs[:index])
		tabs[0] = active
	}
	for i := range tabs {
		tabs[i].Title = ""
	}
	if tabs == nil {
		tabs = []browserTab{}
	}
	m := map[string]any{"space_id": t.id, "busy": false, "state": state, "tabs": tabs}
	if t.name != "" {
		m["name"] = t.name
	}
	if count > len(tabs) {
		m["tab_count"] = count
	}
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
	out["space"] = m
	out["space_id"] = r.id
}
func (t browserTask) params(page string) map[string]any {
	p := map[string]any{}
	if t.id != "" {
		p["space_id"] = t.id
	}
	if page != "" {
		p["page"] = page
	}
	return p
}

// While phone work or local JS runs, Android sees no browser operations.
// Bind the timer to this run and this immutable space_id. Passive status
// queries must neither extend idle expiry nor consume popup receipts here.
func (s *scriptRun) keepBrowserAlive(id string) {
	go func() {
		tick := time.NewTicker(3 * time.Minute)
		defer tick.Stop()
		for {
			select {
			case <-s.ctx.Done():
				return
			case <-tick.C:
				if !s.preflight("browser") {
					return
				}
				_, pe := s.a.browserCall(s.ctx, s.opts.Caller, "browser_touch", map[string]any{"space_id": id})
				if pe != nil && lostTask(pe.Code) {
					s.stop(pe.Code, pe.Msg, "browser")
					return
				}
			}
		}
	}()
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
	for _, o := range operations {
		if o.receiver != receiver {
			continue
		}
		fn := func(c goja.FunctionCall) goja.Value { return s.webCall(o, label, c) }
		if err := obj.DefineDataProperty(o.name, s.vm.ToValue(fn), goja.FLAG_FALSE, goja.FLAG_FALSE, goja.FLAG_FALSE); err != nil {
			return nil, err
		}
	}
	return obj, nil
}

func validDownloadName(name string) bool {
	return len(name) <= 240 && validateFilename(name) == "" && strings.IndexFunc(name, func(r rune) bool {
		return unicode.IsControl(r) || unicode.Is(unicode.Cf, r)
	}) < 0
}

func validUploadID(id string) bool {
	prefix, suffix, _ := strings.Cut(id, "_")
	return suffix != "" && isValidFileID(id) && (prefix == "file" || prefix == "upload" || prefix == "inbox" || prefix == "download")
}

func validUploadSource(p map[string]any) bool {
	_, hasID := p["file_id"]
	_, hasName := p["name"]
	_, hasPath := p["path"]
	switch {
	case hasID && !hasName && !hasPath:
		return validUploadID(optString(p, "file_id"))
	case hasName && !hasID && !hasPath:
		return validDownloadName(optString(p, "name"))
	case hasPath && !hasID && !hasName:
		return validSharedPath(optString(p, "path"))
	}
	return false
}

func validWebTarget(v any) bool {
	switch v := v.(type) {
	case string:
		return webRef.MatchString(v)
	case map[string]any:
		if len(v) == 1 {
			if ref, ok := v["ref"].(string); ok {
				return webRef.MatchString(ref)
			}
			return optString(v, "css") != ""
		}
		return len(v) == 2 && optString(v, "role") != "" && optString(v, "name") != ""
	}
	return false
}
func (s *scriptRun) webCall(o operation, label string, c goja.FunctionCall) goja.Value {
	name := o.receiver + "." + o.name
	if !s.preflight(name) {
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
	case "open", "wait", "scroll", "evaluate", "cdp":
		maxArgs = 2
	case "type", "upload", "saveDownload":
		minArgs, maxArgs = 2, 2
	case "paste":
		minArgs = 0
	}
	if len(c.Arguments) < minArgs || len(c.Arguments) > maxArgs {
		invalid()
	}
	if o.key != "" && len(c.Arguments) > 0 {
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
	if o.name == "evaluate" || o.name == "cdp" {
		if msg := s.pageCode(name, p, c.Argument(1)); msg != "" {
			fail("invalid_args", msg)
		}
	} else if o.name == "saveDownload" {
		if !validUploadID(optString(p, "file_id")) || !strings.HasPrefix(optString(p, "file_id"), "download_") || !goja.IsString(c.Argument(1)) || !validSharedPath(c.Argument(1).String()) {
			invalid()
		}
		p["path"] = c.Argument(1).String()
	} else if maxArgs == 2 {
		opts := s.objArg(name, o.control, c.Argument(1))
		for k, v := range opts {
			switch {
			case o.name == "open" && k == "mode" && (v == "desktop" || v == "mobile"):
			case (o.name == "scroll" || o.name == "type") && k == "target":
			case o.name == "upload" && (k == "file_id" || k == "name" || k == "path"):
			case o.name == "type" && k == "submit":
				if _, ok := v.(bool); !ok {
					invalid()
				}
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
	if target, supplied := p["target"]; (supplied || o.name == "type") && !validWebTarget(target) {
		fail("invalid_args", webTargetGuide)
	}
	if o.name == "upload" && !validUploadSource(p) {
		fail("invalid_args", "Provide exactly one file_id, download name or shared storage path.")
	}
	if o.name == "press" && !slices.Contains(webKeys, optString(p, "key")) {
		invalid()
	}
	if o.name == "page" && !pageLabel.MatchString(optString(p, "page")) {
		invalid()
	}
	if o.name == "scroll" && p["direction"] != "up" && p["direction"] != "down" {
		invalid()
	}
	if o.name == "open" && p["mode"] == nil {
		p["mode"] = "mobile"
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
	switch o.name {
	case "listSpaces", "useSpace", "useOrCreateSpace", "renameSpace":
		return s.spaceCall(o, p)
	}
	if !r.started && o.name != "open" {
		fail("space_lost", "Supply space_id or start a new space with browser.open.")
	}
	// Only Android knows whether the returned tab is asleep. Let it check
	// whether the client can replace or discard it without a snapshot.
	recoverTab := label == r.page && (o.name == "goto" || o.name == "close")
	if r.fresh && o.control && !recoverTab {
		fail("snapshot_required", "Snapshot the returned page before input.")
	}
	if label != "" {
		tab, ok := r.tab(label)
		// An older handle can fall out of the recent list. Android still
		// checks the exact task, label and owner-only close restriction.
		if !ok && r.tabCount == 0 {
			fail("page_closed", "Resolve a surviving page using browser.tabs().")
		}
		if o.name == "close" && tab.OpenedBy == "owner" {
			fail("owner_tab", "Only the owner may close this tab.")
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
	if m["space"] != nil {
		if !r.observe(m["space"]) {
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
			for _, k := range []string{"checked", "disabled", "href", "value"} {
				if x, has := n[k]; has {
					_, flag := x.(bool)
					_, str := x.(string)
					if (k == "checked" || k == "disabled") && !flag || (k == "value" || k == "href") && !str {
						return bad()
					}
					clean[k] = x
				}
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
			if r.opening {
				s.keepBrowserAlive(r.id)
			}
		}
		if _, ok := r.tab(page); !ok {
			fail("page_closed", "Use browser.tabs() to find surviving labels.")
		}
		obj, err := s.browserObject(page)
		if err != nil {
			return bad()
		}
		return obj
	case "saveDownload":
		return s.vm.ToValue(map[string]any{"outcome": outcomeSent})
	case "downloads":
		rows, ok := m["downloads"].([]any)
		if !ok || len(rows) > 32 {
			return bad()
		}
		for i, row := range rows {
			d, ok := row.(map[string]any)
			id, name, status := optString(d, "file_id"), optString(d, "name"), optString(d, "status")
			size, number := wholeNumber(d["size_bytes"])
			if !ok || !strings.HasPrefix(id, "download_") || !validUploadID(id) || !validDownloadName(name) ||
				!number || size < 0 || size > maxBrowserUpload ||
				(status != "completed" && status != "in_progress" && status != "failed") {
				return bad()
			}
			rows[i] = map[string]any{"file_id": id, "name": name, "status": status, "size_bytes": size}
		}
		return s.vm.ToValue(rows)
	case "tabs":
		if m["tabs"] == nil {
			return bad()
		}
		return s.vm.ToValue(m["tabs"])
	case "close":
		r.tabs = slices.DeleteFunc(r.tabs, func(t browserTab) bool { return t.Label == label })
		if r.page == label {
			r.page = ""
			r.fresh = false
		}
	case "goto", "snapshot":
		url, hasURL := m["url"].(string)
		title, hasTitle := m["title"].(string)
		if !hasURL || !hasTitle {
			return bad()
		}
		if o.name == "goto" {
			return s.vm.ToValue(map[string]any{"url": url, "title": title})
		}
		if _, alive := r.tab(r.page); label == r.page || !alive {
			r.page = label
			r.fresh = false
		}
		return s.vm.ToValue(map[string]any{"url": url, "title": title, "nodes": m["nodes"], "page": label, "truncated": m["truncated"] == true})
	case "find":
		return s.vm.ToValue(m["nodes"])
	case "readField":
		value, ok := m["value"].(string)
		if !ok {
			return bad()
		}
		return s.vm.ToValue(value)
	case "evaluate", "cdp":
		raw, present := m["json"]
		if m["outcome"] != outcomeSent || o.name == "cdp" && !present {
			return bad()
		}
		if !present {
			return goja.Undefined()
		}
		text, ok := raw.(string)
		if !ok || len(text) > 256<<10 || o.name == "evaluate" && len(text) > maxPageScriptBytes {
			return bad()
		}
		// Parsed in the VM: plain objects with their keys in the page's order.
		value, err := s.jsonParse(goja.Undefined(), s.vm.ToValue(text))
		if err != nil {
			return bad()
		}
		return value
	case "click", "type", "press", "paste", "upload":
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

// pageCode checks what evaluate and cdp hand to the page as it is, and adds
// the second argument to p. It returns what is wrong, never quoting any of it.
func (s *scriptRun) pageCode(name string, p map[string]any, v goja.Value) string {
	key := "arg"
	if method, ok := p["method"].(string); ok {
		key = "params"
		if !cdpMethod.MatchString(method) {
			return "method is the name of a DevTools method, like DOM.getDocument."
		}
	} else if script := optString(p, "script"); strings.TrimSpace(script) == "" || len(script) > maxPageScriptBytes {
		return "script is required, up to 64 KiB."
	}
	if goja.IsUndefined(v) {
		return ""
	}
	if key == "params" {
		e := s.newExporter(maxPageScriptBytes + maxExportEntries*24) // exact encoded size checked below
		e.jsonParams = true
		e.rejectUndefinedKeys = map[string]bool{}
		x, err := e.export(v)
		obj, ok := x.(map[string]any)
		if err != nil || !ok {
			return "params must be a plain object containing JSON data, up to 64 KiB, 4096 entries and 16 levels."
		}
		p[key] = obj
	} else {
		arg, err := s.exportJSON(v, maxPageScriptBytes)
		if err != nil || arg == nil && !goja.IsNull(v) {
			return "arg must be JSON data, up to 64 KiB, 4096 entries and 16 levels."
		}
		p[key] = arg
	}
	if len(compactJSON(p[key])) > maxPageScriptBytes {
		return key + " is up to 64 KiB."
	}
	return ""
}

func (r *browserRun) updateTabs(raw any, replace bool) bool {
	rows, ok := raw.([]any)
	if !ok || len(rows) > maxBrowserTabs {
		return false
	}
	var tabs []browserTab
	data, err := json.Marshal(raw)
	if err != nil || json.Unmarshal(data, &tabs) != nil || tabs == nil {
		return false
	}
	// Validate and merge in linear time even for the full inventory.
	previous := make(map[string]string, len(r.tabs))
	for _, t := range r.tabs {
		previous[t.Label] = t.OpenedBy
	}
	next := make([]browserTab, 0, len(tabs))
	seen := make(map[string]bool, len(tabs))
	if !replace {
		next = append(next, r.tabs...)
		for _, t := range next {
			seen[t.Label] = true
		}
	}
	for _, t := range tabs {
		if !pageLabel.MatchString(t.Label) || t.Opener != "" && !pageLabel.MatchString(t.Opener) || t.OpenedBy != "site" && t.OpenedBy != "agent" && t.OpenedBy != "owner" {
			return false
		}
		if prev, ok := previous[t.Label]; ok && prev != t.OpenedBy {
			return false
		}
		if seen[t.Label] {
			if replace {
				return false
			}
			continue
		}
		seen[t.Label] = true
		next = append(next, t)
	}
	if len(next) > maxBrowserTabs {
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
	if name == "release" && a.cancelInvitation(c.ClientID, optString(args, "space_id")) {
		a.flushInviteEnd()
		a.browser.mu.Lock()
		_, pending := a.browser.cleanup[optString(args, "space_id")]
		a.browser.mu.Unlock()
		if pending {
			return refused(id, "busy", "The invitation was cancelled. Check status while the browser closes.")
		}
		return scriptToolResult(id, map[string]any{"released": true, "invitation_cancelled": true})
	}
	r, pe := a.reserveBrowser(c, optString(args, "space_id"))
	if pe != nil {
		return errorResult(id, true, pe)
	}
	defer r.finish()
	page := optString(args, "page")
	if !r.started {
		if pe := a.browserReady(ctx, c, r); pe != nil {
			return errorResult(id, true, pe)
		}
	}
	if name != "release" {
		if _, ok := r.tab(page); !ok && r.tabCount == 0 && !(r.fresh && page == r.page) {
			return refused(id, "page_closed", "Choose a live page from browser.tabs().")
		}
	}
	if name == "request_control" {
		if pe := a.browserReady(ctx, c, r); pe != nil {
			return errorResult(id, true, pe)
		}
		// The pending invitation must carry a confirmed label, including
		// when it points outside the latest Android summary.
		if _, ok := r.tab(page); !ok && r.tabCount > 0 {
			all, err := a.browserCall(ctx, c, "browser_tabs", r.params(""))
			if err != nil {
				return errorResult(id, true, err)
			}
			if !r.valid() || !r.updateTabs(all["tabs"], true) {
				return refused(id, "bridge_bad_response", "Invalid tab inventory.")
			}
			if _, ok := r.tab(page); !ok {
				return refused(id, "page_closed", "Choose a live page from browser.tabs().")
			}
		}
		return a.inviteBrowser(ctx, id, c, r, page)
	}
	result, pe := a.browserCall(ctx, c, "browser_"+name, r.params(page))
	if !r.valid() {
		return ownerBusy(id, true)
	}
	if pe != nil {
		if lostTask(pe.Code) {
			spaceID := r.id
			r.forget()
			r.finish()
			a.retireViewer(spaceID)
		}
		return errorResult(id, true, pe)
	}
	if name == "release" {
		spaceID := r.id
		r.forget()
		r.finish()
		if n, _ := wholeNumber(result["owner_tabs"]); n == 0 {
			a.retireViewer(spaceID)
		}
		return scriptToolResult(id, map[string]any{"released": true, "owner_tabs": result["owner_tabs"]})
	}
	if !r.observe(result["space"]) {
		return refused(id, "bridge_bad_response", "Invalid browser space.")
	}
	raw, _ := json.Marshal(result)
	image, meta := screenshotContent(raw)
	width, wOK := wholeNumber(meta["image_width"])
	height, hOK := wholeNumber(meta["image_height"])
	if image == nil || !wOK || width < 1 || !hOK || height < 1 || result["error_code"] != nil {
		return refused(id, "screenshot_failed", "No browser image available.")
	}
	maps.DeleteFunc(meta, func(k string, v any) bool { return k != "image_width" && k != "image_height" })
	meta["space_id"], meta["page"], meta["target"] = r.id, page, "browser"
	// A viewport reference is display-only. Never export a phone screenshot_id
	// or a transferable file handle for the browser profile.
	ref := optString(result, "screenshot_id")
	if ref == "" {
		ref = randomB64(16)
	}
	meta["reference"] = "browser_" + ref
	meta["expires_in"] = 60
	meta["note"] = `Browser viewport only. Use a page.snapshot() ref like "@5" or {ref:"@5"} for input.`
	return imageResult(id, image, marshalResult(meta))
}

func (s *scriptRun) spaceCall(o operation, p map[string]any) goja.Value {
	r := s.opts.Task
	method := "browser." + o.name
	fail := func(code, msg string) goja.Value {
		if scriptFatalCodes[code] {
			s.stop(code, msg, method)
			return goja.Undefined()
		}
		s.throw(method, code, outcomeNotSent, msg, nil)
		return goja.Undefined()
	}
	id, name := optString(p, "space_id"), optString(p, "name")
	if o.key == "name" && !validSpaceName(name) {
		return fail("invalid_args", "Choose 1–64 printable characters without a URL.")
	}
	if o.name == "useSpace" && !browserID.MatchString(id) {
		return fail("invalid_args", "Use a space_id from listSpaces().")
	}
	if r.started && (o.name == "useSpace" || o.name == "useOrCreateSpace") {
		if o.name == "useSpace" && id != r.id || o.name == "useOrCreateSpace" && name != r.name {
			return fail("invalid_state", "Run is already bound to another space.")
		}
		return s.spaceValue(r.summary())
	}
	if o.name == "renameSpace" && !r.started {
		return fail("invalid_state", "Bind a space first.")
	}
	if o.key == "name" {
		release, err := r.reserveName(name)
		if err != nil {
			return fail(err.Code, err.Msg)
		}
		defer release()
	} else {
		p = map[string]any{}
	}
	out := s.call(method, o.action, o.control, p)
	if out == nil {
		return goja.Undefined()
	}
	if o.action == "browser_space_list" {
		rows, err := s.a.spaceRows(out, r.client)
		if err != nil {
			return fail(err.Code, err.Msg)
		}
		if o.name == "listSpaces" {
			return s.spaceValue(rows)
		}
		for _, row := range rows {
			if row["space_id"] != id {
				continue
			}
			if row["state"] != "ready" {
				return fail("owner_control", "Wait for the owner to return this space.")
			}
			if row["busy"] == true {
				return fail("busy", "Space in use.")
			}
			r.b.mu.Lock()
			if !r.validLocked() {
				r.b.mu.Unlock()
				return fail("space_lost", "Space unavailable.")
			}
			issue := r.bindLocked(id)
			r.b.mu.Unlock()
			if issue != nil {
				return fail(issue.Code, issue.Msg)
			}
			for _, raw := range out["spaces"].([]any) {
				item := raw.(map[string]any)
				if item["space_id"] == id {
					out["space"] = item
					break
				}
			}
			break
		}
		if out["space"] == nil {
			return fail("space_lost", "No such space.")
		}
	}
	if !r.started && o.name == "useOrCreateSpace" {
		raw, _ := out["space"].(map[string]any)
		id = optString(raw, "space_id")
		r.b.mu.Lock()
		if !r.validLocked() {
			r.b.mu.Unlock()
			return fail("space_lost", "Space unavailable.")
		}
		issue := r.bindLocked(id)
		r.b.mu.Unlock()
		if issue != nil {
			return fail(issue.Code, issue.Msg)
		}
	}
	if !r.observe(out["space"]) || o.key == "name" && r.name != name {
		return fail("bridge_bad_response", "Invalid space receipt.")
	}
	// Publish the name before releasing its reservation. A competing run can
	// then fail locally while this one is doing work away from the browser.
	r.b.mu.Lock()
	if r.validLocked() {
		r.b.storeLocked(r.browserTask)
	}
	r.b.mu.Unlock()
	if o.name == "renameSpace" {
		return goja.Undefined()
	}
	if o.name == "useSpace" {
		s.call(method, "browser_touch", false, r.params(""))
	}
	s.keepBrowserAlive(r.id)
	return s.spaceValue(r.summary())
}

// Return plain JS data, never a Go slice or a handle into the coordinator.
func (s *scriptRun) spaceValue(v any) goja.Value {
	raw, _ := json.Marshal(v)
	value, err := s.jsonParse(goja.Undefined(), s.vm.ToValue(string(raw)))
	if err != nil {
		panic(err)
	}
	return value
}
