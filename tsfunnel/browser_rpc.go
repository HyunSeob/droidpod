package main

import (
	"context"
	"encoding/json"
	"maps"
	"regexp"
	"slices"
	"time"
)

var browserID = regexp.MustCompile(spaceIDPattern)

func browserError(code string) *phoneError {
	if code == "unknown_action" {
		code = "browser_unavailable"
	}
	msg := map[string]string{
		"busy":                "This space or all renderers are in use.",
		"browser_unavailable": "Managed browser unavailable on this phone.",
		"sensitive_field":     "Call request_control and let the owner enter sensitive information.",
		"snapshot_required":   "Take a new snapshot of the returned page before input.",
		"space_lost":          "No such live browser space. Check status.",
		"space_limit":         "End an unused space first.",
		"space_name_taken":    "Choose another space name.",
		"owner_control":       "Wait for the owner to return this space.",
		"waiting_for_owner":   "Wait for the owner's decision.",
	}[code]
	if msg == "" {
		msg = "Browser request failed. Inspect status."
	}
	return &phoneError{outcomeNotSent, code, msg}
}

func (a *App) browserCall(ctx context.Context, c rpcCaller, action string, p map[string]any) (map[string]any, *phoneError) {
	raw, err := a.callPhoneRPCWithMeta(ctx, action, p, c, 0)
	if err != nil {
		if pe, ok := err.(*phoneError); ok {
			if pe.Outcome == outcomeUnknown {
				return nil, pe
			}
			return nil, browserError(pe.Code)
		}
		return nil, browserError("bridge_error")
	}
	var m map[string]any
	if json.Unmarshal(raw, &m) != nil || m == nil {
		return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "Invalid browser response."}
	}
	code := optString(m, "error_code")
	if m["owner_control"] == true {
		code = "owner_control"
	}
	if m["outcome"] == outcomeUnknown {
		if code == "" {
			code = "outcome_unknown"
		}
		return nil, &phoneError{outcomeUnknown, code, unknownHint}
	}
	if code != "" {
		return nil, browserError(code)
	}
	if m["ok"] != true {
		return nil, &phoneError{outcomeUnknown, "bridge_bad_response", "Missing browser receipt."}
	}
	return m, nil
}

func lostTask(code string) bool { return code == "space_lost" }
func (r *browserRun) forget()   { r.started = false }

// Android assigns ids, tab labels and refs. Never fabricate a continuation.
func (r *browserRun) observe(raw any) bool {
	task, ok := raw.(map[string]any)
	id := optString(task, "space_id")
	if !ok || !browserID.MatchString(id) || r.id != "" && r.id != id || task["state"] != "ready" {
		return false
	}
	rows, ok := task["tabs"].([]any)
	if !ok || len(rows) > maxSummaryTabs {
		return false
	}
	count := 0
	if rawCount, exists := task["tab_count"]; exists {
		n, valid := wholeNumber(rawCount)
		if !valid || n <= maxSummaryTabs || n > maxBrowserTabs || len(rows) != maxSummaryTabs {
			return false
		}
		count = int(n)
	}
	if !r.updateTabs(task["tabs"], true) {
		return false
	}
	r.tabCount, r.recent = count, nil
	if count != 0 {
		r.recent = slices.Clone(r.tabs)
		if !r.fresh {
			r.page = r.tabs[0].Label
		}
	}
	if r.b != nil && r.key == "" {
		r.b.mu.Lock()
		defer r.b.mu.Unlock()
		if !r.validLocked() || r.b.runs[id] != nil {
			return false
		}
		if _, known := r.b.spaces[id]; known {
			return false
		}
		delete(r.b.unbound, r)
		r.key = id
		r.b.runs[id] = r
		r.b.revision++
	}
	r.id, r.started = id, true
	r.name = optString(task, "name")
	if r.name != "" && !validSpaceName(r.name) {
		return false
	}
	if page := optString(task, "page"); page != "" && !r.fresh {
		if !pageLabel.MatchString(page) {
			return false
		}
		if _, ok := r.tab(page); ok {
			r.page = page
		}
	}
	if page := optString(task, "returnedPage"); page != "" {
		if !pageLabel.MatchString(page) {
			return false
		}
		r.fresh, r.page = true, page
	}
	if n, ok := wholeNumber(task["blockedPopups"]); ok && n > 0 {
		r.blocked += n
	}
	if pages, ok := task["newPages"].([]any); ok {
		for _, v := range pages {
			page, ok := v.(string)
			if !ok || !pageLabel.MatchString(page) {
				return false
			}
			if !slices.Contains(r.newPages, page) {
				if len(r.newPages) == maxSummaryTabs {
					r.newPages = r.newPages[1:]
				}
				r.newPages = append(r.newPages, page)
			}
		}
	}
	return true
}

func browserIssue(st map[string]any) *phoneError {
	switch {
	case st["available"] != true:
		issue := browserError("browser_unavailable")
		if st["reason"] == "disabled_by_owner" {
			issue.Msg = "The owner switched off the managed browser in DroidPod settings."
		}
		return issue
	case st["take_blocked"] == true || st["state"] == "owner_active" || st["state"] == "owner_disconnected":
		return browserError("owner_control")
	case st["busy"] == true:
		return browserError("busy")
	case st["state"] == "waiting_for_owner":
		return browserError("waiting_for_owner")
	}
	return nil
}

func (a *App) spaceRows(st map[string]any, client string) ([]map[string]any, *phoneError) {
	raw, ok := st["spaces"].([]any)
	if !ok || len(raw) > 16 {
		return nil, browserError("bridge_bad_response")
	}
	rows := make([]map[string]any, 0, len(raw))
	seen := map[string]bool{}
	for _, v := range raw {
		item, _ := v.(map[string]any)
		state := optString(item, "state")
		switch state {
		case "ready", "waiting_for_owner", "owner_active", "owner_disconnected":
		default:
			return nil, browserError("bridge_bad_response")
		}
		r := browserRun{browserTask: browserTask{client: client}}
		copy := maps.Clone(item)
		copy["state"] = "ready"
		if !r.observe(copy) || seen[r.id] {
			return nil, browserError("bridge_bad_response")
		}
		seen[r.id] = true
		r.state = state
		row := r.summary()
		b := &a.browser
		b.mu.Lock()
		known := b.spaces[r.id]
		run := b.runs[r.id]
		b.mu.Unlock()
		if known.client != "" && known.client != client || run != nil && run.client != client {
			continue
		}
		row["busy"] = run != nil || item["busy"] == true
		rows = append(rows, row)
	}
	return rows, nil
}

// Android retires idle Spaces independently. Discard expired cache entries
// only if no reservation or completion raced this inventory read.
func (a *App) browserInventory(ctx context.Context, c rpcCaller) (map[string]any, *phoneError) {
	b := &a.browser
	b.mu.Lock()
	before := b.revision
	b.mu.Unlock()
	st, pe := a.browserCall(ctx, c, "browser_status", nil)
	rows, ok := st["spaces"].([]any)
	if pe != nil || !ok || st["available"] != true || len(rows) > 16 {
		return st, pe
	}
	live := make(map[string]bool, len(rows))
	for _, v := range rows {
		row, _ := v.(map[string]any)
		id := optString(row, "space_id")
		if !browserID.MatchString(id) {
			return st, browserError("bridge_bad_response")
		}
		live[id] = true
	}
	var expired []string
	b.mu.Lock()
	if before == b.revision {
		for id, t := range b.spaces {
			if t.client == c.ClientID && !live[id] && b.runs[id] == nil && t.pending.IsZero() && (t.state == "" || t.state == "ready") {
				b.removeLocked(id)
				expired = append(expired, id)
			}
		}
	}
	b.mu.Unlock()
	for _, id := range expired {
		a.retireViewer(id)
	}
	return st, nil
}

func (a *App) browserReady(ctx context.Context, c rpcCaller, r *browserRun) *phoneError {
	st, pe := a.browserInventory(ctx, c)
	if !r.valid() {
		return browserError("space_lost")
	}
	if pe != nil {
		if pe.Code == "bridge_bad_response" {
			return browserError("browser_unavailable")
		}
		return pe
	}
	if pe = browserIssue(st); pe != nil {
		return pe
	}
	if r.id == "" {
		return nil
	}
	rows, _ := st["spaces"].([]any)
	for _, raw := range rows {
		item, _ := raw.(map[string]any)
		if item["space_id"] != r.id {
			continue
		}
		if item["state"] != "ready" {
			return browserError("owner_control")
		}
		if item["busy"] == true {
			return browserError("busy")
		}
		if !r.observe(item) {
			return browserError("bridge_bad_response")
		}
		return nil
	}
	r.forget()
	return browserError("space_lost")
}

func (a *App) browserStatus(ctx context.Context, c rpcCaller) map[string]any {
	a.expireInvitations()
	st, pe := a.browserInventory(ctx, c)
	result := map[string]any{"available": false, "spaces": []any{}, "max_spaces": 16, "active_spaces_count": 0}
	if pe != nil {
		result["error_code"] = pe.Code
		return result
	}
	if reason := optString(st, "reason"); reason == "android_version" || reason == "engine_failed" || reason == "disabled_by_owner" {
		result["reason"] = reason
	}
	if issue := browserIssue(st); issue != nil {
		result["error_code"], result["hint"] = issue.Code, issue.Msg
		return result
	}
	rows, err := a.spaceRows(st, c.ClientID)
	if err != nil {
		result["error_code"] = err.Code
		return result
	}
	result["spaces"], result["available"] = rows, true
	if n, ok := wholeNumber(st["active_spaces_count"]); ok && n >= 0 && n <= 16 {
		result["active_spaces_count"] = n
	}
	return result
}

func (a *App) revokeBrowser(client string) {
	p := map[string]any{}
	if client != "" {
		p["client_id"] = client
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	a.browserCall(ctx, rpcCaller{}, "browser_revoke", p)
}
