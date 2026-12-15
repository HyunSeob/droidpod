package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync"
	"time"
	"unicode"
)

// The activity log is what the owner sees under "Recent activity" in the app:
// which client used which tool when, and how it ended, plus the changes to who
// has access. It says nothing about what was on the screen or in a call: no
// argument, text, app name, URL, notification or script code is ever put in
// an entry, and sanitizeActivity, which every entry passes on its way in and
// when the file is loaded, keeps only values from fixed lists (and a cleaned,
// clipped client name).
//
// It lives in <stateDir>/mcp-activity.jsonl, one JSON object per line, and is
// read only over the sealed control API. There is no MCP tool for it.
const (
	activityFileName = "mcp-activity.jsonl"
	// Tool calls and access changes have separate limits, so that calls,
	// which an agent can make at will, never push out an access change.
	maxActivityCalls  = 500
	maxActivityEvents = 100
	// activityMergeWindow is how long after its last repeat an entry still
	// takes another one.
	activityMergeWindow = 10 * time.Minute

	maxActivityNameRunes = 40
	maxActivityIDLen     = 14
)

// The kinds of entries. activityCall is a tool call; the others are changes
// to who may do what.
const (
	activityCall            = "call"
	activityPaired          = "paired"
	activityPairingFailed   = "pairing_failed"
	activityPairingLocked   = "pairing_locked"
	activityPairingUnlocked = "pairing_unlocked"
	activityOwnerSignedIn   = "owner_signed_in"
	activityClientRevoked   = "client_revoked"
	activityAllRevoked      = "all_revoked"
	activityPaused          = "paused"
	activityResumed         = "resumed"
	activityScriptApproved  = "script_approved"
	activityScriptDenied    = "script_denied"
	activityScriptWithdrawn = "script_withdrawn"
	activityScriptPolicy    = "script_policy_changed"
)

// activityTempFull is the detail of a temporary elevation to full scripting.
const activityTempFull = "temp_full"

// activityDetails lists the kinds of entries and, for each, the details it
// may carry.
var activityDetails = map[string][]string{
	activityCall:            {"list", "get", "save", "delete"}, // the phone_scripts action
	activityPaired:          {"read", "control"},
	activityPairingFailed:   nil,
	activityPairingLocked:   nil,
	activityPairingUnlocked: nil,
	activityOwnerSignedIn:   nil,
	activityClientRevoked:   nil,
	activityAllRevoked:      nil,
	activityPaused:          nil,
	activityResumed:         nil,
	activityScriptApproved:  nil,
	activityScriptDenied:    nil,
	activityScriptWithdrawn: nil,
	activityScriptPolicy: {scriptPolicyOff, scriptPolicySavedOnly, scriptPolicyRunApproveSave,
		scriptPolicyFull, activityTempFull},
}

// How a call ended: the outcome of an input, or ok / failed for a call where
// delivery is not a question.
const (
	activityOK     = "ok"
	activityFailed = "failed"
)

var activityResults = map[string]bool{
	activityOK: true, activityFailed: true,
	outcomeSent: true, outcomeNotSent: true, outcomeUnknown: true,
}

const (
	activityUnknownTool = "unknown"
	activityOtherCode   = "other"
)

// activityCodes are the error codes an entry may carry: the ones the app and
// tsfunnel give themselves. Any other, such as one a script put on an error it
// threw, is recorded as "other".
var activityCodes = func() map[string]bool {
	m := map[string]bool{}
	for _, c := range []string{
		"accessibility_disabled", "action_timeout", "ambiguous_app", "ambiguous_selector", "app_not_found",
		"append_unsupported", "approval_denied", "approval_pending", "bad_request", "blocked_app",
		"blocked_notification", "blocked_scheme", "bridge_bad_response", "bridge_error", "bridge_interrupted",
		"bridge_timeout", "bridge_unreachable", "bridge_unverified", "busy", "deep_link_not_allowed",
		"device_locked", "duplicate_suspected", "gesture_cancelled", "gesture_rejected", "gesture_timeout",
		"global_action_failed", "ime_action_failed", "ime_changed", "ime_password", "ime_text_incomplete",
		"ime_text_unavailable", "ime_unsupported", "ime_unverified", "in_flight", "insufficient_scope", "internal_error",
		"invalid_args", "invalid_regex", "invalid_url", "launch_failed", "no_active_window",
		"no_focused_field", "no_handler", "no_ime_action", "no_list", "no_match", "no_screenshot",
		"no_scroll_area", "node_disabled", "not_editable", "not_replyable", "not_scrollable", "not_visible",
		"notification_changed", "notification_gone", "notification_listener_disabled", "obscured",
		"operation_id_conflict", "out_of_bounds", "paused", "protected_ui", "reached_end", "request_cancelled", "revoked",
		"screen_off", "screenshot_failed", "screenshot_timeout", "script_changed", "script_delete_failed",
		"script_disabled", "script_not_approved", "script_not_found", "script_policy_blocked",
		"script_save_failed", "set_text_failed", "stale_node", "stale_screenshot", "unknown_action", "unknown_tool",
		"unsupported", "wait_timeout", "wake_failed", activityOtherCode,
	} {
		m[c] = true
	}
	for c := range scriptLogCodes {
		m[c] = true
	}
	for c := range scriptFatalCodes {
		m[c] = true
	}
	return m
}()

// activityEntry is one line of the log. Times are Unix milliseconds.
type activityEntry struct {
	ID int64 `json:"id"`
	// At is when it happened; for an entry that stands for several identical
	// ones, At is the first and LastAt the last of Count.
	At         int64  `json:"at"`
	LastAt     int64  `json:"last_at"`
	Count      int    `json:"count"`
	Kind       string `json:"kind"`
	ClientID   string `json:"client_id,omitempty"`
	ClientName string `json:"client_name,omitempty"`
	Tool       string `json:"tool,omitempty"`
	// Script is the name of a saved script; Steps is how many phone actions
	// a script run took.
	Script     string `json:"script,omitempty"`
	Steps      int    `json:"steps,omitempty"`
	Result     string `json:"result,omitempty"`
	ErrorCode  string `json:"error_code,omitempty"`
	DurationMS int64  `json:"duration_ms,omitempty"`
	Detail     string `json:"detail,omitempty"`

	// mergeable is set on an entry of this run that changed nothing, so the
	// next identical one only raises its count.
	mergeable bool
}

// same reports whether two entries differ only in when they happened.
func (e activityEntry) same(o activityEntry) bool {
	return e.Kind == o.Kind && e.ClientID == o.ClientID && e.ClientName == o.ClientName &&
		e.Tool == o.Tool && e.Script == o.Script && e.Steps == o.Steps &&
		e.Result == o.Result && e.ErrorCode == o.ErrorCode && e.Detail == o.Detail
}

// activityName makes a client's name fit to keep and show: whoever registers
// a client chooses it, so line breaks, control and direction-changing
// characters are dropped and the rest is clipped.
func activityName(s string) string {
	s = strings.Join(strings.Fields(strings.Map(func(r rune) rune {
		switch {
		case unicode.IsSpace(r):
			return ' '
		case !unicode.IsGraphic(r) || r == unicode.ReplacementChar:
			return -1
		}
		return r
	}, s)), " ")
	return clipRunes(s, maxActivityNameRunes)
}

// activityClientID keeps the start of a client id, enough to tell two clients
// of the same name apart and to match the one on the Home tab.
func activityClientID(id string) string {
	if len(id) > maxActivityIDLen {
		id = id[:maxActivityIDLen]
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-') {
			return ""
		}
	}
	return id
}

// sanitizeActivity is the only way into the log, from a caller or from the
// file. It reports false for an entry that is not one of the known kinds.
func sanitizeActivity(e activityEntry) (activityEntry, bool) {
	details, known := activityDetails[e.Kind]
	if !known || e.At <= 0 {
		return activityEntry{}, false
	}
	e.ClientID = activityClientID(e.ClientID)
	e.ClientName = activityName(e.ClientName)
	if !scriptNamePattern.MatchString(e.Script) {
		e.Script = ""
	}
	detail := ""
	for _, d := range details {
		if e.Detail == d {
			detail = d
		}
	}
	e.Detail = detail
	if e.Kind == activityCall {
		if _, ok := toolActions[e.Tool]; !ok {
			e.Tool = activityUnknownTool
		}
		if !activityResults[e.Result] {
			e.Result = activityFailed
		}
		if e.ErrorCode != "" && !activityCodes[e.ErrorCode] {
			e.ErrorCode = activityOtherCode
		}
	} else {
		e.Tool, e.Result, e.ErrorCode, e.Steps, e.DurationMS = "", "", "", 0, 0
	}
	e.Steps = max(e.Steps, 0)
	e.DurationMS = max(e.DurationMS, 0)
	e.Count = max(e.Count, 1)
	e.LastAt = max(e.LastAt, e.At)
	return e, true
}

// activityLog holds the entries in memory and appends every change to the
// file. A later line with the same id replaces an earlier one, so raising a
// count is an append too; the file is rewritten once it has grown to twice
// what it can hold. It takes no other lock, and a failure to write never
// fails the call that is being recorded. Its methods do nothing on nil.
type activityLog struct {
	mu     sync.Mutex
	path   string
	now    func() time.Time
	calls  []activityEntry
	events []activityEntry
	nextID int64
	// lines is how many lines the file holds. rewrite asks for a clean file
	// before anything is appended: the last one could not be read in full,
	// or a write to it failed half way.
	lines   int
	rewrite bool
	failing bool
}

func newActivityLog(path string, now func() time.Time) *activityLog {
	l := &activityLog{path: path, now: now, nextID: 1}
	l.load()
	return l
}

// load reads the file. Lines that cannot be used, such as one cut short by a
// power loss, are left out; the others are kept.
func (l *activityLog) load() {
	l.mu.Lock()
	defer l.mu.Unlock()
	raw, err := os.ReadFile(l.path)
	if errors.Is(err, os.ErrNotExist) {
		return
	}
	if err != nil {
		l.rewrite = true
		log.Printf("[Activity] The activity log could not be read and starts empty")
		return
	}
	byID := map[int64]activityEntry{}
	skipped := 0
	for line := range bytes.SplitSeq(raw, []byte("\n")) {
		if len(bytes.TrimSpace(line)) == 0 {
			continue
		}
		l.lines++
		var e activityEntry
		ok := json.Unmarshal(line, &e) == nil && e.ID > 0
		if ok {
			e, ok = sanitizeActivity(e)
		}
		if !ok {
			skipped++
			continue
		}
		byID[e.ID] = e
		l.nextID = max(l.nextID, e.ID+1)
	}
	for _, e := range byID {
		ring, _ := l.ringLocked(e.Kind)
		*ring = append(*ring, e)
	}
	for _, kind := range []string{activityCall, activityPaired} {
		ring, limit := l.ringLocked(kind)
		sort.Slice(*ring, func(i, j int) bool { return (*ring)[i].ID < (*ring)[j].ID })
		trimActivity(ring, limit)
	}
	if skipped > 0 {
		log.Printf("[Activity] %d unreadable line(s) were left out of the activity log", skipped)
	}
	l.rewrite = skipped > 0 || (len(raw) > 0 && raw[len(raw)-1] != '\n')
}

func (l *activityLog) ringLocked(kind string) (*[]activityEntry, int) {
	if kind == activityCall {
		return &l.calls, maxActivityCalls
	}
	return &l.events, maxActivityEvents
}

func trimActivity(ring *[]activityEntry, limit int) {
	if excess := len(*ring) - limit; excess > 0 {
		*ring = append([]activityEntry(nil), (*ring)[excess:]...)
	}
}

// add records e. An entry that changed nothing (mergeable) raises the count
// of an identical recent one when only such entries lie between them, so an
// agent cannot push its inputs out of the log by repeating reads, not even by
// alternating a few of them.
func (l *activityLog) add(e activityEntry) {
	if l == nil {
		return
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now().UnixMilli()
	if e.At <= 0 {
		e.At = now
	}
	e.LastAt, e.Count = now, 1
	e, ok := sanitizeActivity(e)
	if !ok {
		return
	}
	ring, limit := l.ringLocked(e.Kind)
	merged := false
	if e.mergeable {
		for i := len(*ring) - 1; i >= 0; i-- {
			prev := &(*ring)[i]
			if !prev.mergeable || now-prev.LastAt > activityMergeWindow.Milliseconds() {
				break
			}
			if prev.same(e) {
				prev.Count++
				prev.LastAt = e.LastAt
				prev.DurationMS = e.DurationMS
				e, merged = *prev, true
				break
			}
		}
	}
	if !merged {
		e.ID = l.nextID
		l.nextID++
		*ring = append(*ring, e)
		trimActivity(ring, limit)
	}
	l.reportLocked(l.storeLocked(e))
}

func (l *activityLog) storeLocked(e activityEntry) error {
	if l.rewrite || l.lines >= 2*(maxActivityCalls+maxActivityEvents) {
		return l.rewriteLocked()
	}
	line, err := json.Marshal(e)
	if err != nil {
		return err
	}
	// Until the whole line is in, the file may end in half of one.
	l.rewrite = true
	f, err := os.OpenFile(l.path, os.O_WRONLY|os.O_CREATE|os.O_APPEND, 0600)
	if err != nil {
		return err
	}
	_, err = f.Write(append(line, '\n'))
	if err == nil && e.Kind != activityCall {
		// An access change is rare and worth a sync; a tool call is not.
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	l.rewrite = false
	l.lines++
	return nil
}

func (l *activityLog) rewriteLocked() error {
	var b bytes.Buffer
	enc := json.NewEncoder(&b)
	for _, ring := range [][]activityEntry{l.calls, l.events} {
		for _, e := range ring {
			if err := enc.Encode(e); err != nil {
				return err
			}
		}
	}
	if err := writeFileAtomic(l.path, b.Bytes()); err != nil {
		l.rewrite = true
		return err
	}
	l.rewrite = false
	l.lines = len(l.calls) + len(l.events)
	return nil
}

// reportLocked logs the first of a row of failed writes.
func (l *activityLog) reportLocked(err error) {
	if err != nil && !l.failing {
		log.Printf("[Activity] The activity log could not be written: %v", err)
	}
	l.failing = err != nil
}

// list returns every entry, the latest first.
func (l *activityLog) list() []activityEntry {
	out := []activityEntry{}
	if l == nil {
		return out
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	out = append(append(out, l.calls...), l.events...)
	sort.Slice(out, func(i, j int) bool {
		if out[i].LastAt != out[j].LastAt {
			return out[i].LastAt > out[j].LastAt
		}
		return out[i].ID > out[j].ID
	})
	return out
}

// activitySummary is what the control status says about the log.
type activitySummary struct {
	// LastAt and LastClient are the latest tool call; 0 and "" without one.
	LastAt     int64  `json:"last_at"`
	LastClient string `json:"last_client"`
}

func (l *activityLog) summary() activitySummary {
	var s activitySummary
	if l == nil {
		return s
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	// Merging can leave the latest call some way from the end.
	for _, e := range l.calls {
		if e.LastAt >= s.LastAt {
			s = activitySummary{LastAt: e.LastAt, LastClient: e.ClientName}
			if s.LastClient == "" {
				s.LastClient = e.ClientID
			}
		}
	}
	return s
}

// clear empties the log. The file goes first: if it cannot be emptied, the
// entries stay, so the app never says they are gone while they are on disk.
func (l *activityLog) clear() error {
	if l == nil {
		return nil
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if err := writeFileAtomic(l.path, nil); err != nil {
		return err
	}
	l.calls, l.events = nil, nil
	l.lines, l.rewrite, l.failing = 0, false, false
	return nil
}

// recordEvent adds an access change. clientID may be "" when no client is
// involved.
func (a *App) recordEvent(kind, clientID, clientName, script, detail string) {
	a.activity.add(activityEntry{Kind: kind, ClientID: clientID, ClientName: clientName, Script: script, Detail: detail,
		// Anyone who can reach the consent page can enter wrong codes.
		mergeable: kind == activityPairingFailed || kind == activityPairingLocked})
}

// recordPaired adds the approval of a client with the scope it was given.
func (a *App) recordPaired(clientID, clientName, scope string) {
	detail := "read"
	if scopeAllowsControl(scope) {
		detail = "control"
	}
	a.recordEvent(activityPaired, clientID, clientName, "", detail)
}

// recordDecision adds what the owner decided on a script request.
func (a *App) recordDecision(req *approvalRequest, status, policy string) {
	switch status {
	case approvalDenied:
		a.recordEvent(activityScriptDenied, req.ClientID, req.ClientName, req.ScriptName, "")
	case approvalApprovedPolicy:
		a.recordEvent(activityScriptPolicy, req.ClientID, req.ClientName, "", policy)
	case approvalApprovedTemp:
		a.recordEvent(activityScriptPolicy, req.ClientID, req.ClientName, "", activityTempFull)
		a.recordEvent(activityScriptApproved, req.ClientID, req.ClientName, req.ScriptName, "")
	default:
		a.recordEvent(activityScriptApproved, req.ClientID, req.ClientName, req.ScriptName, "")
	}
}

// startCall notes a tools/call and returns the function that records it, with
// its answer, once it has ended. Nothing is taken from args but the name of a
// script that is saved and the phone_scripts action.
func (a *App) startCall(ctx context.Context, name string, args map[string]any) func(answer map[string]any) {
	spec, known := toolActions[name]
	caller, _ := callerFromContext(ctx)
	started := a.now()
	script := ""
	if spec.local {
		script = optString(args, "name")
	}
	scriptWasSaved := a.scriptSaved(script)
	return func(answer map[string]any) {
		e := activityEntry{Kind: activityCall, At: started.UnixMilli(), Tool: name,
			ClientID: caller.ClientID, ClientName: caller.ClientName,
			DurationMS: a.now().Sub(started).Milliseconds()}
		e.Result, e.ErrorCode, e.Steps = callOutcome(answer)
		if !known {
			e.ErrorCode = "unknown_tool"
		}
		changes := spec.mutating
		if spec.local {
			// A name nothing is saved under is just text the agent sent.
			if scriptWasSaved || a.scriptSaved(script) {
				e.Script = script
			}
			if e.ErrorCode != "" && !activityCodes[e.ErrorCode] {
				e.ErrorCode = "script_error"
			}
			if name == "phone_scripts" {
				e.Detail = optString(args, "action")
				changes = e.Detail == "save" || e.Detail == "delete"
			}
		}
		e.mergeable = e.Result == activityFailed || e.Result == outcomeNotSent ||
			e.Result == activityOK && !changes
		a.activity.add(e)
	}
}

func (a *App) scriptSaved(name string) bool {
	if a.scripts == nil || name == "" {
		return false
	}
	_, ok := a.scripts.get(name)
	return ok
}

// callOutcome reads how a call ended from its answer. The text of a tool
// result starts with the JSON fields of the result, except when there is
// nothing but a screen to show.
func callOutcome(resp map[string]any) (result, code string, steps int) {
	res, _ := resp["result"].(map[string]any)
	if res == nil {
		return activityFailed, "", 0
	}
	var m struct {
		OK        *bool  `json:"ok"`
		Outcome   string `json:"outcome"`
		ErrorCode string `json:"error_code"`
		Calls     int    `json:"calls"`
	}
	content, _ := res["content"].([]map[string]any)
	for _, c := range content {
		if text, ok := c["text"].(string); ok {
			_ = json.NewDecoder(strings.NewReader(text)).Decode(&m)
			break
		}
	}
	isError, _ := res["isError"].(bool)
	switch {
	case m.OK != nil && *m.OK && m.Outcome == outcomeNotSent:
		// A script that finished without sending any input.
		result = activityOK
	case m.Outcome == outcomeSent, m.Outcome == outcomeNotSent, m.Outcome == outcomeUnknown:
		result = m.Outcome
	case isError || m.ErrorCode != "":
		result = activityFailed
	default:
		result = activityOK
	}
	return result, m.ErrorCode, m.Calls
}

// controlActivity is GET /control/activity: the whole log, latest first.
func (a *App) controlActivity(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	writeControlJSON(w, http.StatusOK, map[string]any{"ok": true, "entries": a.activity.list()})
}

// controlActivityClear is POST /control/activity-clear. Only the app can ask
// for it.
func (a *App) controlActivityClear(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeControlJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method_not_allowed"})
		return
	}
	if err := a.activity.clear(); err != nil {
		log.Printf("[Control] the activity log could not be cleared: %v", err)
		writeControlJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "persist_failed"})
		return
	}
	log.Printf("[Control] activity log cleared")
	writeControlJSON(w, http.StatusOK, map[string]any{"ok": true})
}
