package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"strconv"
	"time"
)

// The phone and each space have independent invitations, streams and turn
// counters. Never hold the registry lock while locking a viewer or doing I/O.
func (b *browserCoordinator) viewer(id string, create bool) *takeControl {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.initLocked()
	if create && b.viewers[id] == nil {
		b.viewers[id] = &takeControl{space: id}
	}
	return b.viewers[id]
}
func (b *browserCoordinator) viewerList() []*takeControl {
	b.mu.Lock()
	defer b.mu.Unlock()
	out := make([]*takeControl, 0, len(b.viewers))
	for _, t := range b.viewers {
		out = append(out, t)
	}
	return out
}
func (a *App) retireViewer(id string) {
	if id == "" || id == "personal" {
		return
	}
	b := &a.browser
	t := b.viewer(id, false)
	if t == nil {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.blocked() || len(t.pending) != 0 || t.viewer != "" || t.disconnect != nil {
		return
	}
	b.mu.Lock()
	if b.viewers[id] == t {
		if _, live := b.spaces[id]; !live && b.runs[id] == nil {
			delete(b.viewers, id)
		}
	}
	b.mu.Unlock()
}
func (a *App) viewerFor(m takeMessage) *takeControl {
	if m.SpaceID != "" {
		if t := a.browser.viewer(m.SpaceID, false); t != nil {
			return t
		}
	}
	if m.Session != "" || m.Request != "" {
		for _, t := range a.browser.viewerList() {
			t.mu.Lock()
			_, pending := t.pending[m.Request]
			match := m.Session != "" && t.viewer == m.Session || m.Request != "" && (pending || t.request == m.Request)
			t.mu.Unlock()
			if match {
				return t
			}
		}
	}
	return &a.take
}
func (a *App) queueInviteEnd(id string) {
	b := &a.browser
	b.mu.Lock()
	defer b.mu.Unlock()
	b.initLocked()
	b.removeLocked(id)
	b.cleanup[id] = false
}

func (a *App) flushInviteEnd() {
	b := &a.browser
	b.mu.Lock()
	var ids []string
	for id, running := range b.cleanup {
		if !running {
			ids = append(ids, id)
			b.cleanup[id] = true
		}
	}
	b.mu.Unlock()
	for _, id := range ids {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_, pe := a.browserCall(ctx, rpcCaller{}, "browser_invite_end", map[string]any{"space_id": id})
		cancel()
		retired := false
		b.mu.Lock()
		if pe != nil && !lostTask(pe.Code) {
			b.cleanup[id] = false
			time.AfterFunc(5*time.Second, a.flushInviteEnd)
		} else {
			delete(b.cleanup, id)
			retired = true
		}
		b.mu.Unlock()
		if retired {
			a.retireViewer(id)
		}
	}
}

// t.mu is held. Keep only the invitation that is being claimed.
func (a *App) dropInvitationsLocked(t *takeControl, keep string, expiredOnly bool) bool {
	dirty := false
	for k, p := range t.pending {
		if expiredOnly && a.now().Before(p.expiry) {
			continue
		}
		delete(t.pending, k)
		if p.browser && k != keep {
			a.queueInviteEnd(p.task)
			dirty = true
		}
	}
	return dirty
}
func (a *App) expireInvitations() {
	dirty := false
	for _, t := range append(a.browser.viewerList(), &a.take) {
		t.mu.Lock()
		if a.dropInvitationsLocked(t, "", true) {
			dirty = true
		}
		t.mu.Unlock()
	}
	if dirty {
		a.flushInviteEnd()
	}
}

func (a *App) inviteBrowser(ctx context.Context, id any, c rpcCaller, r *browserRun, page string) map[string]any {
	t := a.browser.viewer(r.id, true)
	if !t.op.TryLock() {
		return refused(id, "busy", "Owner operation in progress.")
	}
	defer t.op.Unlock()
	if t.blocked() || a.publicBase == "" || !r.valid() || a.callerRevoked(c) {
		return ownerBusy(id, true)
	}
	out, pe := a.browserCall(ctx, c, "browser_invite", r.params(page))
	if pe != nil {
		if lostTask(pe.Code) {
			r.forget()
		}
		if pe.Outcome == outcomeUnknown {
			r.forget()
			a.queueInviteEnd(r.id)
			a.flushInviteEnd()
		}
		return errorResult(id, true, pe)
	}
	if out["state"] != "waiting_for_owner" {
		r.forget()
		a.queueInviteEnd(r.id)
		a.flushInviteEnd()
		return refused(id, "bridge_bad_response", "Check browser status.")
	}
	result := a.requestTakeFor(id, c, r, page)
	if r.pending.IsZero() {
		r.forget()
		a.queueInviteEnd(r.id)
		a.flushInviteEnd()
	}
	return result
}

// Only use metadata for the selected label. Keep origins out of agent tab lists.
func ownerPageOrigin(st map[string]any, page string) string {
	if optString(st, "page") == page {
		if origin := optString(st, "origin"); origin != "" {
			return origin
		}
	}
	tabs, _ := st["tabs"].([]any)
	for _, row := range tabs {
		tab, _ := row.(map[string]any)
		if optString(tab, "label") == page {
			return optString(tab, "origin")
		}
	}
	return ""
}

// An explicit click on the owner page suspends an existing task. A bare
// status POST never suspends anything. Discover the client and the actual
// origin on Android, never from the URL fragment or agent arguments.
func (a *App) ownerSpaces(ctx context.Context, owner string) (any, string) {
	if a.asOwner(owner, func() error { return nil }) != nil {
		return nil, "unauthorized"
	}
	st, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_status", nil)
	if pe != nil {
		return nil, pe.Code
	}
	if a.asOwner(owner, func() error { return nil }) != nil {
		return nil, "unauthorized"
	}
	rows := []map[string]any{}
	raw, _ := st["spaces"].([]any)
	for _, v := range raw {
		row, _ := v.(map[string]any)
		id := optString(row, "space_id")
		if !browserID.MatchString(id) && id != "personal" {
			continue
		}
		client := optString(row, "client_id")
		a.mu.Lock()
		name := a.state.Clients[client].ClientName
		a.mu.Unlock()
		rows = append(rows, map[string]any{"space_id": id, "kind": row["kind"], "name": row["name"], "client": name,
			"state": row["state"], "tab_count": row["tab_count"], "origin": row["active_origin"], "local": row["local"] == true})
	}
	return map[string]any{"spaces": rows, "available": st["available"] == true}, ""
}

func (a *App) prepareBrowser(ctx context.Context, owner, id string) (any, string) {
	if id != "personal" && !browserID.MatchString(id) {
		return nil, "invalid_args"
	}
	if a.asOwner(owner, func() error { return nil }) != nil {
		return nil, "unauthorized"
	}
	if a.isPaused() {
		return nil, "server_paused"
	}
	args := map[string]any{"space_id": id}
	st, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_status", args)
	if pe != nil {
		return nil, pe.Code
	}
	if st["available"] != true {
		return nil, "browser_unavailable"
	}
	if st["space_id"] != id {
		return nil, "space_lost"
	}
	t := a.browser.viewer(id, true)
	if !t.op.TryLock() {
		return nil, "busy"
	}
	defer t.op.Unlock()
	t.mu.Lock()
	t.inspectLocked("", a.now())
	if t.viewer != "" || st["local"] == true {
		t.mu.Unlock()
		return nil, "busy"
	}
	if t.blocked() && t.request != "" {
		key := t.request
		t.mu.Unlock()
		return map[string]string{"request": key}, ""
	}
	for key := range t.pending {
		t.mu.Unlock()
		return map[string]string{"request": key}, ""
	}
	generation := t.generation
	t.mu.Unlock()
	state, page := optString(st, "state"), optString(st, "page")
	if state != "ready" && state != "owner_tabs" && state != "waiting_for_owner" && state != "owner_disconnected" && !(id == "personal" && state == "idle") {
		return nil, "busy"
	}
	if page != "" && !pageLabel.MatchString(page) {
		return nil, "page_closed"
	}
	if state == "ready" || state == "owner_tabs" {
		if a.asOwner(owner, func() error { return nil }) != nil {
			return nil, "unauthorized"
		}
		if page != "" {
			args["page"] = page
		}
		st, pe = a.browserCall(ctx, rpcCaller{}, "browser_owner_invite", args)
		if pe != nil {
			return nil, pe.Code
		}
	}
	client := optString(st, "client_id")
	a.mu.Lock()
	name := a.state.Clients[client].ClientName
	a.mu.Unlock()
	c := rpcCaller{ClientID: client, ClientName: name}
	req := takeRequest{direct: true, client: c, taskClient: client, task: id, prepare: optString(st, "prepare_token"), page: page, browser: true, generation: a.authGen.Load(), expiry: a.now().Add(takeRequestTTL), origin: ownerPageOrigin(st, page)}
	key := randomB64(24)
	code := ""
	if a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		if generation != t.generation || a.isPaused() {
			code = "disconnected"
			return nil
		}
		if state == "owner_disconnected" {
			t.bound, t.browser, t.client, t.request = req, true, c, key
			t.epoch.Store(1)
		} else {
			t.pending = map[string]takeRequest{key: req}
			time.AfterFunc(takeRequestTTL, a.expireInvitations)
		}
		a.browser.mu.Lock()
		delete(a.browser.runs, id)
		a.browser.mu.Unlock()
		return nil
	}) != nil {
		code = "unauthorized"
	}
	if code != "" {
		if state == "ready" || state == "owner_tabs" {
			a.queueInviteEnd(id)
			a.flushInviteEnd()
		}
		return nil, code
	}
	return map[string]string{"request": key}, ""
}

func (a *App) browserTakeStatus(ctx context.Context, t *takeControl, owner string, info map[string]any, req takeRequest, key string, generation uint64) (any, string) {
	st, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_status", map[string]any{"space_id": t.space})
	if a.asOwner(owner, func() error { return nil }) != nil {
		return nil, "unauthorized"
	}
	if pe != nil {
		if info["state"] == "disconnected" {
			// A failed status read says nothing about the lifetime of the
			// task. Refresh the confirmation before trying to reconnect.
			info["lost"] = pe.Code == "space_lost"
			info["retry"] = pe.Code != "space_lost"
			return info, ""
		}
		return nil, pe.Code
	}
	// Keep the confirmation on the server. A late status reply must
	// never overwrite the preparation for a later turn.
	if req.browser && (req.task != optString(st, "space_id") || req.taskClient != optString(st, "client_id")) {
		if info["state"] == "pending" {
			return nil, "request_expired"
		}
		info["lost"] = true
		return info, ""
	}
	if token := optString(st, "prepare_token"); token != "" {
		t.mu.Lock()
		defer t.mu.Unlock()
		if generation != t.generation || t.viewer != "" {
			return nil, "disconnected"
		}
		if info["state"] == "pending" {
			p, ok := t.pending[key]
			if !ok || t.blocked() {
				return nil, "request_expired"
			}
			p.prepare = token
			t.pending[key] = p
		} else if t.blocked() {
			// A restart preserves the barrier but no return address.
			// Bind recovery to the displayed task without restoring a client.
			if !t.bound.browser {
				t.bound.browser = true
				t.bound.task = optString(st, "space_id")
				t.bound.taskClient = optString(st, "client_id")
			}
			t.bound.prepare = token
		}
	}
	page := optString(st, "page")
	if page == "" {
		page = req.page
	}
	origin := ownerPageOrigin(st, page)
	if origin == "" && page == req.page && st["state"] != "idle" {
		origin = req.origin
	}
	info["page"], info["origin"] = page, origin
	info["space_id"], info["name"] = t.space, st["name"]
	info["lost"] = st["state"] == "idle" && t.space != "personal"
	return info, ""
}

func viewerArgs(session string, takeover uint64) map[string]any {
	p := map[string]any{}
	if session != "" {
		p["session"] = session
		if takeover != 0 {
			p["takeover"] = takeover
		}
	}
	return p
}

func (a *App) disconnectBrowser(id, session string, takeover uint64) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	args := viewerArgs(session, takeover)
	args["space_id"] = id
	a.browserCall(ctx, rpcCaller{}, "browser_owner_disconnect", args)
}

// Only a viewer frame carries this single-use request. Never copy it into
// browserTask, the invitation or an agent receipt.
type filePrompt struct {
	ID       string `json:"id"`
	Document uint64 `json:"document"`
	Accept   string `json:"accept"`
	Multiple bool   `json:"multiple"`
	MaxBytes int    `json:"max_bytes"`
	MaxFiles int    `json:"max_files"`
}

func browserInput(m takeMessage) (map[string]any, string) {
	p := map[string]any{"session": m.Session, "page": m.Page, "document": m.Document, "seq": m.Seq, "kind": m.Kind}
	switch m.Kind {
	case "touch", "mouse":
		if m.Phase != "down" && m.Phase != "move" && m.Phase != "up" && m.Phase != "cancel" {
			return nil, "invalid_args"
		}
		p["phase"], p["x"], p["y"] = m.Phase, m.X, m.Y
		if m.Kind == "touch" {
			p["pointer"] = m.Pointer
		}
	case "context":
		p["x"], p["y"] = m.X, m.Y
	case "wheel":
		p["x"], p["y"], p["dx"], p["dy"] = m.X, m.Y, m.DX, m.DY
	case "compose", "commit":
		p["text"] = m.Text
	case "finish_composing", "cancel_composing":
	case "key":
		p["key"] = m.Key
	default:
		return nil, "invalid_args"
	}
	return p, ""
}

func (a *App) browserTakeRPC(ctx context.Context, op string, m takeMessage, bound takeRequest) (*takeFrame, string) {
	args := map[string]any{"session": m.Session}
	var action string
	switch op {
	case "claim":
		action = "begin"
		if bound.task != "" {
			args["space_id"] = bound.task
		}
		if bound.prepare != "" {
			args["prepare_token"] = bound.prepare
		}
		if bound.page != "" {
			args["page"] = bound.page
		}
	case "release":
		action = "return"
		args = viewerArgs(m.Session, bound.takeover)
		if bound.task == "" || bound.client.ClientID == "" {
			return nil, "no_agent"
		}
		if m.Page != bound.page || m.Page == "" {
			return nil, "stale_input"
		}
		args["page"] = m.Page
	case "end":
		action = "end"
		args = viewerArgs(m.Session, bound.takeover)
	case "tabs":
		action = "tabs"
		args["offset"] = m.Offset
	case "frame":
		action = "frame"
		args["after"], args["wait_ms"] = m.After, 100
	case "input":
		action = "input"
		var code string
		args, code = browserInput(m)
		if code != "" {
			return nil, code
		}
	case "dialog":
		action = "dialog"
		args = viewerArgs(m.Session, bound.takeover)
		args["page"], args["document"], args["op"] = m.Page, m.Document, m.Op
		switch m.Op {
		case "show", "accept", "cancel":
			args["dialog"] = m.Dialog
			if m.Op == "accept" {
				args["text"] = m.Text
			}
		case "sound", "mute", "pdf", "exit_fullscreen":
		default:
			return nil, "invalid_args"
		}
	case "file":
		action = "file"
		args = viewerArgs(m.Session, bound.takeover)
		args["page"], args["document"], args["chooser"], args["op"] = m.Page, m.Document, m.Chooser, m.Op
		switch m.Op {
		case "chunk":
			if len(m.Data) > base64.RawURLEncoding.EncodedLen(512<<10) || len(m.Name) == 0 || len(m.Name) > 255 ||
				m.Index < 0 || m.Index >= 32 || m.Offset < 0 || m.Offset > m.Size || m.Size > 512<<20 {
				return nil, "invalid_args"
			}
			args["index"], args["offset"], args["name"], args["size"], args["data"] = m.Index, m.Offset, m.Name, m.Size, m.Data
		case "select":
			if m.Count <= 0 || m.Count > 32 {
				return nil, "invalid_args"
			}
			args["count"] = m.Count
		case "cancel":
		default:
			return nil, "invalid_args"
		}
	case "tab":
		action = "tab"
		args["op"] = m.Op
		if m.Op != "open" {
			args["page"] = m.Page
		}
		switch m.Op {
		case "select", "back", "reload", "close":
		case "goto", "open":
			args["url"] = m.URL
			if m.Op == "open" && m.Mode != "" {
				args["mode"] = m.Mode
			}
		case "resize":
			args["mode"] = m.Mode
		default:
			return nil, "invalid_args"
		}
	default:
		return nil, "invalid_args"
	}
	args["space_id"] = bound.task
	// Decode the sealed reply once. A frame can hold several MiB of pixels.
	raw, err := a.callPhoneRPC(ctx, "browser_owner_"+action, args)
	if err != nil {
		if pe, ok := err.(*phoneError); ok && pe.Outcome != outcomeUnknown {
			return nil, pe.Code
		}
		return nil, "unknown"
	}
	var result struct {
		takeFrame
		Detail   json.RawMessage `json:"detail"`
		Tabs     *[]browserTab   `json:"tabs"`
		Offset   int             `json:"offset"`
		OK       bool            `json:"ok"`
		Code     string          `json:"error_code"`
		Outcome  string          `json:"outcome"`
		Client   string          `json:"client_id"`
		Task     string          `json:"space_id"`
		State    string          `json:"state"`
		Locked   *bool           `json:"locked"`
		Takeover uint64          `json:"takeover"`
	}
	if json.Unmarshal(raw, &result) != nil {
		return nil, "unknown"
	}
	// A failed navigation may still have changed the tab. A fresh frame
	// is authoritative. Never replay the navigation or an uncertain input.
	if op == "tab" && (result.Code == "navigation_failed" || result.Code == "navigation_timeout") {
		return nil, result.Code
	}
	if result.Outcome == outcomeUnknown {
		return nil, "unknown"
	}
	if result.Code != "" {
		return nil, result.Code
	}
	if !result.OK || (op == "input" || op == "file" || op == "dialog") && result.Outcome != outcomeSent {
		return nil, "unknown"
	}
	frame := result.takeFrame
	if op == "dialog" && m.Op == "show" {
		if len(result.Detail) == 0 || result.Detail[0] != '{' || len(result.Detail) > 512<<10 {
			return nil, "bridge_bad_response"
		}
		frame.detail = &result.Detail
	}
	if frame.TabCount < 0 || frame.TabCount > maxBrowserTabs {
		return nil, "bridge_bad_response"
	}
	if op == "release" || op == "tabs" {
		if result.Tabs == nil || len(*result.Tabs) > maxBrowserTabs {
			return nil, "bridge_bad_response"
		}
		frame.Tabs, frame.Offset = result.Tabs, result.Offset
		if op == "tabs" {
			if frame.TabsVersion == 0 || frame.Offset < 0 || frame.Offset > frame.TabCount ||
				len(*frame.Tabs) != min(200, frame.TabCount-frame.Offset) {
				return nil, "bridge_bad_response"
			}
			for i, tab := range *frame.Tabs {
				if !pageLabel.MatchString(tab.Label) {
					return nil, "bridge_bad_response"
				}
				if title := []rune(tab.Title); len(title) > 32 {
					(*frame.Tabs)[i].Title = string(title[:32])
				}
			}
		}
	}
	if op == "end" && result.State != "idle" {
		return nil, "bridge_bad_response"
	}
	if op == "frame" && !frame.Unchanged {
		if frame.ID <= m.After || !pageLabel.MatchString(frame.Page) || frame.Document == 0 || frame.Image == "" || frame.Width <= 0 || frame.Height <= 0 || (frame.Mime != "image/jpeg" && frame.Mime != "image/png") {
			return nil, "screenshot_failed"
		}
		frame.ScreenshotID = strconv.FormatUint(frame.ID, 10)
	}
	if op == "claim" && (result.State != "owner_active" || result.Locked == nil || !*result.Locked) {
		return nil, "bridge_bad_response"
	}
	if op == "claim" {
		frame.takeover = result.Takeover
		mismatch := bound.task != "" && bound.task != result.Task || bound.taskClient != "" && bound.taskClient != result.Client ||
			bound.page != "" && bound.page != frame.Page
		if mismatch {
			return nil, "page_changed"
		}
		if frame.Origin != m.Origin {
			return nil, "confirm_origin"
		}
	}
	if op == "release" {
		if result.State != "ready" || result.Task != bound.task || result.Client != bound.taskClient || result.Locked == nil || *result.Locked {
			return nil, "space_lost"
		}
		frame.Page = m.Page // Android clears the viewed page on return.
	}
	return &frame, ""
}

// t.op serializes a new claim with other changes of viewer. Never undo a
// disconnected owner's existing turn. A lost end receipt stays fail-closed.
func (a *App) abortBrowserClaim(t *takeControl, generation uint64, session string) {
	t.mu.Lock()
	current := generation == t.generation && t.browser && t.blocked() && t.viewer == ""
	t.mu.Unlock()
	if !current {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	st, pe := a.browserCall(ctx, rpcCaller{}, "browser_owner_status", map[string]any{"space_id": t.space})
	if pe != nil {
		return
	}
	if st["state"] == "waiting_for_owner" {
		st, pe = a.browserCall(ctx, rpcCaller{}, "browser_invite_end", map[string]any{"space_id": t.space})
		if pe != nil && lostTask(pe.Code) {
			// A timed-out begin may have won the transition lock after
			// the status read. The invitation is gone in that case too.
			st, pe = a.browserCall(ctx, rpcCaller{}, "browser_owner_status", map[string]any{"space_id": t.space})
		}
		if pe != nil {
			return
		}
	}
	if st["state"] == "owner_active" {
		st, pe = a.browserCall(ctx, rpcCaller{}, "browser_owner_end", map[string]any{"session": session, "space_id": t.space})
		if pe != nil || st["state"] != "idle" {
			return
		}
	}
	if st["locked"] != false || (st["state"] != "idle" && st["state"] != "owner_tabs" && st["state"] != "ready") {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.generation == generation && t.viewer == "" && t.browser {
		a.finishSpaceLocked(t, nil)
	}
}

// A sealed local receipt names one immutable Space or an explicit global stop.
// A delayed receipt must never retire a new run or another Space.
func (a *App) controlBrowserEnded(w http.ResponseWriter, r *http.Request) {
	var body struct {
		ID string `json:"space_id"`
	}
	if !readControlBody(w, r, &body) {
		return
	}
	id := body.ID
	if id != "*" && id != "personal" && !browserID.MatchString(id) {
		writeControlJSON(w, 409, map[string]bool{"ok": false})
		return
	}
	b := &a.browser
	b.mu.Lock()
	before := b.revision
	b.mu.Unlock()
	args := map[string]any{}
	if id != "*" {
		args["space_id"] = id
	}
	st, pe := a.browserCall(r.Context(), rpcCaller{}, "browser_owner_status", args)
	active := st["locked"] == true || st["state"] != "idle"
	if id == "*" {
		for _, v := range asSpaceList(st) {
			row, _ := v.(map[string]any)
			if row["space_id"] != "personal" || row["state"] != "idle" {
				active = true
			}
		}
	}
	if pe != nil || active {
		writeControlJSON(w, 409, map[string]bool{"ok": false})
		return
	}
	b.mu.Lock()
	if id == "*" && before != b.revision {
		b.mu.Unlock()
		writeControlJSON(w, 409, map[string]bool{"ok": false})
		return
	}
	var ended []*takeControl
	for key, t := range b.viewers {
		if id == "*" || id == key {
			ended = append(ended, t)
			delete(b.viewers, key)
		}
	}
	if id == "*" {
		clear(b.unbound)
		clear(b.runs)
		clear(b.spaces)
		clear(b.byName)
		clear(b.naming)
		b.revision++
	} else {
		b.removeLocked(id)
	}
	b.mu.Unlock()
	for _, t := range ended {
		t.interrupt()
	}
	writeControlJSON(w, 200, map[string]bool{"ok": true})
}
func asSpaceList(st map[string]any) []any { rows, _ := st["spaces"].([]any); return rows }

func (a *App) controlBrowserLocal(w http.ResponseWriter, r *http.Request) {
	var change struct {
		Op    string `json:"op"`
		Task  string `json:"space_id"`
		Token string `json:"prepare_token"`
		Page  string `json:"page"`
	}
	if !readControlBody(w, r, &change) {
		return
	}
	conflict := func() { writeControlJSON(w, 409, map[string]bool{"ok": false}) }
	if !browserID.MatchString(change.Task) {
		conflict()
		return
	}
	t := a.browser.viewer(change.Task, true)
	t.op.Lock()
	defer t.op.Unlock()
	st, pe := a.browserCall(r.Context(), rpcCaller{}, "browser_owner_status", map[string]any{"space_id": change.Task})
	if pe != nil || change.Token == "" || change.Token != st["prepare_token"] || change.Task != st["space_id"] {
		conflict()
		return
	}
	client := optString(st, "client_id")
	current := browserRun{browserTask: browserTask{id: change.Task, client: client, started: client != "", name: optString(st, "name")}}
	if !current.updateTabs(st["tabs"], true) {
		conflict()
		return
	}
	for i := range current.tabs {
		current.tabs[i].Title = ""
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.viewer != "" || a.isPaused() {
		conflict()
		return
	}
	switch change.Op {
	case "claim":
		if st["state"] != "owner_active" || st["locked"] != true || st["local"] != true {
			conflict()
			return
		}
		for k := range t.pending {
			t.request = k
		}
		clear(t.pending)
		t.freezeLocked()
		t.browser, t.localBrowser = true, true
		t.epoch.Store(1)
		t.client = rpcCaller{ClientID: client}
		t.bound = takeRequest{browser: true, task: change.Task, taskClient: client, client: t.client}
		a.browser.mu.Lock()
		delete(a.browser.runs, change.Task)
		current.state = "owner_active"
		a.browser.storeLocked(current.browserTask)
		a.browser.mu.Unlock()
	case "return":
		if client == "" || st["state"] != "ready" || st["locked"] != false || !pageLabel.MatchString(change.Page) {
			conflict()
			return
		}
		// The local claim receipt can be lost while the owner is offline.
		// The current prepare token proves this return. Retire any earlier
		// invitation even if the claim never reached Go.
		if t.blocked() || len(t.pending) != 0 {
			clear(t.pending)
			t.client = rpcCaller{ClientID: client}
			a.finishSpaceLocked(t, &takeFrame{Page: change.Page, Tabs: &current.tabs})
		}
	default:
		conflict()
		return
	}
	writeControlJSON(w, 200, map[string]bool{"ok": true})
}

func (a *App) finishSpaceLocked(t *takeControl, returned *takeFrame) {
	b := &a.browser
	b.mu.Lock()
	id := t.space
	task := b.spaces[id]
	if returned != nil && t.client.ClientID != "" {
		task.id, task.client, task.started = id, t.client.ClientID, true
		task.pending, task.state = time.Time{}, "ready"
		task.page, task.fresh = returned.Page, true
		task.tabs = *returned.Tabs
		task.recent, task.tabCount = nil, 0
		for i := range task.tabs {
			task.tabs[i].Title = ""
		}
		b.storeLocked(task)
	} else {
		b.removeLocked(id)
		if id != "personal" && b.viewers[id] == t {
			delete(b.viewers, id)
		}
	}
	b.mu.Unlock()
	t.disconnect = nil
	t.freezeLocked()
	t.epoch.Store(0)
	t.browser, t.request, t.bound, t.client = false, "", takeRequest{}, rpcCaller{}
}
