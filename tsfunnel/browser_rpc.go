package main

import (
	"context"
	"encoding/json"
	"regexp"
	"slices"
	"time"
)

var browserID = regexp.MustCompile(fileIDPattern)

func browserError(code string) *phoneError {
	if code == "unknown_action" {
		code = "browser_unavailable"
	}
	msg := map[string]string{
		"profile_locked":         "The owner ended the task. Ask the owner to authorize browser access again or clear the profile.",
		"profile_in_use":         "Another client owns this browser. The owner must clear site data before switching clients.",
		"browser_not_authorized": "Ask the owner to pair this client with browser control.",
		"browser_unavailable":    "Managed browser unavailable on this phone.",
		"snapshot_required":      "Take a new snapshot of the returned page before input.",
		"task_not_found":         "This browser task is gone. Inspect status before starting another.",
		"task_lost":              "No such live browser task. Inspect status before starting another.",
		"waiting_for_owner":      "Wait for the owner's decision.",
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

func lostTask(code string) bool { return code == "task_lost" || code == "task_not_found" }

func (r *browserRun) forget() {
	r.started = false
	r.b.mu.Lock()
	if r.b.active == r {
		r.b.task = browserTask{}
	}
	r.b.mu.Unlock()
}

// Android assigns ids, tab labels and refs. Never fabricate a continuation.
func (r *browserRun) observe(raw any) bool {
	task, ok := raw.(map[string]any)
	id := optString(task, "task_id")
	if !ok || !browserID.MatchString(id) || r.id != "" && r.id != id || task["state"] != "ready" {
		return false
	}
	if !r.updateTabs(task["tabs"], true) {
		return false
	}
	r.id, r.started = id, true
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
				r.newPages = append(r.newPages, page)
			}
		}
	}
	return true
}

func profileIssue(st map[string]any) *phoneError {
	switch {
	case st["available"] != true:
		issue := browserError("browser_unavailable")
		if st["reason"] == "disabled_by_owner" {
			issue.Msg = "The owner switched off the managed browser in DroidPod settings."
		}
		return issue
	case st["take_blocked"] == true:
		return browserError("owner_control")
	case st["locked"] == true:
		return browserError("profile_locked")
	case st["authorized"] != true:
		return browserError("browser_not_authorized")
	case st["state"] == "waiting_for_owner":
		return browserError("waiting_for_owner")
	case st["state"] == "owner_tabs":
		return browserError("busy")
	}
	return nil
}

func (a *App) browserReady(ctx context.Context, c rpcCaller, r *browserRun) *phoneError {
	st, pe := a.browserCall(ctx, c, "browser_status", nil)
	if !r.valid() {
		return browserError("owner_control")
	}
	if pe != nil {
		if lostTask(pe.Code) {
			r.forget()
		}
		if pe.Code == "bridge_bad_response" {
			return browserError("browser_unavailable")
		}
		return pe
	}
	if pe = profileIssue(st); pe != nil {
		return pe
	}
	if st["task"] != nil {
		existing := r.started
		if !r.observe(st["task"]) {
			r.forget()
			return browserError("task_lost")
		}
		if !existing {
			return browserError("busy")
		}
	} else if r.started {
		r.forget()
		return browserError("task_not_found")
	}
	return nil
}

func (a *App) browserStatus(ctx context.Context, c rpcCaller) map[string]any {
	a.expireInvitations()
	a.mu.Lock()
	profile := a.state.BrowserProfile
	a.mu.Unlock()
	if profile != "" && profile != c.ClientID {
		issue := browserError("profile_in_use")
		return map[string]any{"available": false, "authorized": false, "error_code": issue.Code, "hint": issue.Msg}
	}
	b := &a.browser
	b.mu.Lock()
	before := b.task
	idle := b.active == nil
	revision := b.revision
	b.mu.Unlock()
	st, pe := a.browserCall(ctx, c, "browser_status", nil)
	b.mu.Lock()
	defer b.mu.Unlock()
	update := idle && revision == b.revision && b.active == nil && (before.client == "" || before.client == c.ClientID) && !a.take.blocked()
	if pe != nil {
		if update && lostTask(pe.Code) {
			b.task = browserTask{}
			b.revision++
		}
		return map[string]any{"available": false, "error_code": pe.Code}
	}
	result := map[string]any{"available": st["available"] == true, "authorized": st["authorized"] == true, "locked": st["locked"] == true, "state": st["state"]}
	if reason := optString(st, "reason"); reason == "android_version" || reason == "engine_failed" || reason == "disabled_by_owner" {
		result["reason"] = reason
	}
	if issue := profileIssue(st); issue != nil {
		result["error_code"], result["hint"] = issue.Code, issue.Msg
		if issue.Code == "waiting_for_owner" && before.client == c.ClientID && !before.pending.IsZero() {
			result["task"] = before.summary()
		}
		return result
	}
	if st["task"] != nil {
		r := browserRun{browserTask: browserTask{client: c.ClientID}}
		if before.client == c.ClientID {
			r.browserTask = before
		}
		if !r.observe(st["task"]) {
			if update {
				b.task = browserTask{}
				b.revision++
			}
			result["error_code"] = "task_lost"
			return result
		}
		r.addSummary(result)
		if update {
			b.task = r.browserTask
			b.revision++
		}
	} else if update && before.started && before.pending.IsZero() {
		b.task = browserTask{}
		b.revision++
	}
	return result
}

// Only a fresh, owner-approved pairing can unlock a profile. Refreshes,
// retries and ordinary browser calls must never authorize reuse.
func (a *App) grantBrowser(ctx context.Context, gen uint64, client, scope string) bool {
	if !storedGrants(scope).browserControl {
		return true
	}
	b := &a.browser
	b.profileMu.Lock()
	defer b.profileMu.Unlock()
	a.mu.Lock()
	_, registered := a.state.Clients[client]
	current := a.state.BrowserProfile
	a.mu.Unlock()
	if !registered || gen != a.authGen.Load() || a.take.blocked() || a.isPaused() || current != "" && current != client {
		return false
	}
	m, pe := a.browserCall(ctx, rpcCaller{}, "browser_authorize", map[string]any{"client_id": client})
	return pe == nil && m["client_id"] == client && m["locked"] == false && a.bindProfile(client)
}

func (a *App) revokeBrowser(client string, consent bool) {
	b := &a.browser
	b.profileMu.Lock()
	defer b.profileMu.Unlock()
	// Re-read under profileMu so a pairing already in flight at
	// revocation cannot leave an authorization behind.
	a.mu.Lock()
	profile, hold := a.state.BrowserProfile, a.state.BrowserHold
	a.mu.Unlock()
	if !consent && !(client == "" && hold) && (profile == "" || client != "" && profile != client) {
		return
	}
	p := map[string]any{}
	if client != "" {
		p["client_id"] = client
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	// Android also revokes locally before informing this server. Keep the Go
	// binding even on failure, until the owner confirms clearing site data.
	a.browserCall(ctx, rpcCaller{}, "browser_revoke", p)
}
