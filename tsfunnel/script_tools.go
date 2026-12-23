package main

import (
	"context"
	"encoding/json"
	"errors"
	"math"
	"strings"
	"time"
)

// Each run uses a checked program, the owner policy and the caller’s grants.

const scriptApprovalHint = "Nothing ran. Share approval_url with the user: they review the script in their browser and allow it once, save it, allow full scripting for a while, or change the policy. Then retry the same call with approval_id. The request expires after expires_in_s seconds."

func init() {
	errorHints["script_policy_blocked"] = scriptApprovalHint
	errorHints["script_not_approved"] = scriptApprovalHint
	errorHints["script_disabled"] = scriptApprovalHint
	errorHints["approval_pending"] = "The user has not decided yet. Wait for them to approve at approval_url, then retry with approval_id."
	errorHints["approval_denied"] = "The user declined this request. Do not retry it unless the user asks."
	errorHints["script_not_found"] = "Use scripts with action \"list\" to see the saved scripts."
	errorHints["script_timeout"] = "The script hit its time limit. Inputs it sent may have landed: check the screen before running it again."
	errorHints["script_interrupted"] = "The script was interrupted. Check the phone before resuming and wait for the owner to ask."
	errorHints["script_syntax_error"] = "Fix the synchronous TypeScript body. See droidpod://script-api."
	errorHints["script_error"] = "The script threw an error. Check error, logs and failed_call (see droidpod://script-api)."
	errorHints["revoked"] = "The user revoked this connection's access on the phone. Stop; do not retry."
	errorHints["script_changed"] = "The saved script changed after the request was made. Read it again with scripts get, then retry."
	errorHints["output_too_large"] = "Return less data from the script, or split it into several runs."
}

const scriptsOffHint = "Nothing ran, and no approval can be requested while scripting is off. Only the user can change the script policy in the DroidPod app. Do not retry until they say they did."

// scriptsOffResult answers any run, save or delete while the policy is off.
// Off is strict: no approval is filed, and an earlier one-time approval does
// not apply.
func (a *App) scriptsOffResult(id any) map[string]any {
	return scriptToolResult(id, map[string]any{
		"outcome":             outcomeNotSent,
		"error_code":          "script_policy_blocked",
		"error":               "scripting is switched off on this phone",
		"current_policy":      scriptPolicyOff,
		"effective_policy":    scriptPolicyOff,
		"required_permission": "the user changing the script policy from off in the DroidPod app",
		"hint":                scriptsOffHint,
	})
}

func scriptToolResult(id any, m map[string]any) map[string]any {
	isError := false
	if code, _ := m["error_code"].(string); code != "" {
		isError = true
		addHint(m, code)
	}
	if ok, has := m["ok"].(bool); has && !ok {
		isError = true
	}
	return textResult(id, marshalResult(m), isError)
}

func scriptArgError(id any, msg string) map[string]any {
	return scriptToolResult(id, map[string]any{"outcome": outcomeNotSent, "error_code": "invalid_args", "error": msg})
}

func optString(args map[string]any, key string) string {
	s, _ := args[key].(string)
	return strings.TrimSpace(s)
}

const maxScriptTimeoutMS = math.MaxInt64 / int64(time.Millisecond)

// Zero means the caller omitted the deadline. Validate before converting
// milliseconds so a large number cannot wrap into an unlimited run.
func scriptTimeout(args map[string]any) (time.Duration, string) {
	if _, present := args["timeout_ms"]; !present {
		return 0, ""
	}
	ms, ok := wholeNumber(args["timeout_ms"])
	if !ok || ms < 1 || ms > float64(maxScriptTimeoutMS) {
		return 0, "timeout_ms must be a positive whole number of milliseconds within the duration range."
	}
	return time.Duration(ms) * time.Millisecond, ""
}

func scriptArgs(args map[string]any) (map[string]any, bool) {
	raw, has := args["args"]
	if !has {
		return map[string]any{}, true
	}
	m, ok := raw.(map[string]any)
	if !ok || m == nil {
		return nil, false
	}
	// Keep the same JSON number semantics for the JS global and approval
	// digest as before decodeMCP began preserving option number literals.
	data, err := json.Marshal(m)
	if err != nil {
		return nil, false
	}
	var argsObject map[string]any
	if json.Unmarshal(data, &argsObject) != nil {
		return nil, false
	}
	return argsObject, true
}

// blockedScript answers a script action the policy does not allow, and files
// an approval request for the owner when there is a client to bind it to.
func (a *App) blockedScript(id any, code, msg, required string, req approvalRequest, approvalID string) map[string]any {
	pol := a.scriptPolicy()
	m := map[string]any{
		"outcome":             outcomeNotSent,
		"error_code":          code,
		"error":               msg,
		"current_policy":      pol.Policy,
		"effective_policy":    pol.EffectivePolicy,
		"required_permission": required,
	}
	if pol.TempPolicyUntil > 0 {
		m["temp_policy_until"] = pol.TempPolicyUntil
	}
	if req.ClientID == "" {
		m["hint"] = "Nothing ran. Ask the user to change the script policy in the DroidPod app."
		return scriptToolResult(id, m)
	}
	if pol.EffectivePolicy == scriptPolicyOff {
		return a.scriptsOffResult(id)
	}
	var r *approvalRequest
	if approvalID != "" {
		if prev, ok := a.approval(approvalID); ok && prev.sameRequest(req) {
			switch prev.Status {
			case approvalPending:
				r = prev
				m["error_code"] = "approval_pending"
				m["error"] = "the user has not decided on this request yet"
			case approvalDenied:
				m["error_code"] = "approval_denied"
				m["error"] = "the user declined this request"
				return scriptToolResult(id, m)
			}
		}
	}
	if r == nil {
		r = a.requestApproval(req)
		if r == nil {
			return refused(id, "revoked", errAccessRevoked.Error())
		}
	}
	m["approval_id"] = r.ID
	m["approval_url"] = a.baseURL(nil) + "/approve/" + r.ID
	m["expires_in_s"] = int64(r.ExpiresAt.Sub(a.now()) / time.Second)
	return scriptToolResult(id, m)
}

// approvalDecided reports whether approvalID is a decision with one of the
// given statuses on exactly this request.
func (a *App) approvalDecided(approvalID string, req approvalRequest, statuses ...string) bool {
	if approvalID == "" {
		return false
	}
	r, ok := a.approval(approvalID)
	if !ok || !r.sameRequest(req) {
		return false
	}
	for _, st := range statuses {
		if r.Status == st {
			return true
		}
	}
	return false
}

// scriptsStatus is what status says about scripting.
func (a *App) scriptsStatus(g grants) map[string]any {
	count := 0
	for _, s := range a.scripts.list() {
		if s.APIVersion == "" {
			s.Target = "phone"
		}
		if g.permits(s.Target, false) {
			count++
		}
	}
	pol := a.scriptPolicy()
	m := map[string]any{
		"policy":           pol.Policy,
		"effective_policy": pol.EffectivePolicy,
		"saved_count":      count,
	}
	if pol.TempPolicyUntil > 0 {
		m["temp_policy_until"] = pol.TempPolicyUntil
	}
	return m
}

// deleteApproved reports whether approvalID is the caller's delete request
// for name that the owner approved (and carried out).
func (a *App) deleteApproved(approvalID, clientID, name string) bool {
	if approvalID == "" {
		return false
	}
	r, ok := a.approval(approvalID)
	if !ok || r.Kind != approvalDeleteScript || r.ClientID != clientID || r.ScriptName != name {
		return false
	}
	return r.Status == approvalApprovedDelete || r.Status == approvalApprovedTemp
}

func refused(id any, code, msg string) map[string]any {
	return scriptToolResult(id, map[string]any{"error_code": code, "error": msg, "ok": false, "executed": false, "calls": 0, "mutating_calls": 0, "outcome": outcomeNotSent})
}
func denied(id any) map[string]any {
	return refused(id, "insufficient_scope", "This operation needs an explicit grant for its target.")
}
func (a *App) checkAccess(ctx context.Context, id any, c rpcCaller) map[string]any {
	if a.take.blocked() {
		return ownerBusy(id, true)
	}
	if a.isPaused() {
		return refused(id, "paused", pausedMessage)
	}
	if a.callerRevoked(c) || revokedContext(ctx) {
		return refused(id, "revoked", errAccessRevoked.Error())
	}
	if ctx.Err() != nil {
		return scriptToolResult(id, tsCanceled(ctx))
	}
	if a.scriptPolicy().EffectivePolicy == scriptPolicyOff {
		return a.scriptsOffResult(id)
	}
	return nil
}

// Every public run enters this path, even a named run or a cache hit.
func (a *App) runTool(ctx context.Context, id any, args map[string]any, c rpcCaller) map[string]any {
	ctx, done := a.trackScript(ctx, c.ClientID)
	defer done()
	if failure := a.checkAccess(ctx, id, c); failure != nil {
		return failure
	}
	name, taskID, approval := optString(args, "name"), optString(args, "task_id"), optString(args, "approval_id")
	code, _ := args["code"].(string)
	d := scriptDefinition{APIVersion: scriptAPIVersion, Target: optString(args, "target")}
	var saved *SavedScript
	if name != "" {
		var ok bool
		saved, ok = a.scripts.get(name)
		if !ok || !storedGrants(c.Scope).permits(saved.target(), false) {
			return refused(id, "script_not_found", "No saved script with that name.")
		}
		noteFrom(ctx).script = saved.Name
		if saved.APIVersion != scriptAPIVersion {
			hint := "Retrieve the 0.x JavaScript with scripts get. Rewrite it using help and namespaced TypeScript, then save with target and args_schema and obtain fresh approval."
			failure := tsFailure("legacy_script", hint)
			failure["hint"] = hint
			return scriptToolResult(id, failure)
		}
		d, code = saved.scriptDefinition, saved.Code
	}
	g := storedGrants(c.Scope)
	if !g.permits(d.Target, false) {
		return denied(id)
	}
	if taskID != "" && d.Target == "phone" {
		return scriptArgError(id, "Phone scripts do not accept task_id.")
	}
	values, ok := scriptArgs(args)
	if !ok {
		return scriptArgError(id, "args must be a JSON object.")
	}
	timeout, _ := scriptTimeout(args)
	if timeout > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, timeout)
		defer cancel()
	}
	req := approvalRequest{Kind: approvalRunScript, ClientID: c.ClientID, ClientName: c.displayName(), Caller: c, ScriptName: name, Description: scriptDescription("", code), Code: code, CodeHash: codeHash(code), APIVersion: d.APIVersion, Target: d.Target, Contract: d.Contract, VersionHash: d.versionHash(code), TaskID: taskID}
	req.ArgsHash, req.ArgsJSON = argsDigest(values)
	if saved != nil {
		req.Description = saved.Description
	}
	reason := func() string {
		pol := a.scriptPolicy().EffectivePolicy
		if saved == nil {
			if pol == scriptPolicySavedOnly {
				return "script_policy_blocked"
			}
			return ""
		}
		if !saved.Enabled {
			return "script_disabled"
		}
		if !saved.Approved && pol != scriptPolicyFull {
			return "script_not_approved"
		}
		return ""
	}
	unchanged := func() bool {
		if saved == nil {
			return true
		}
		now, ok := a.scripts.get(name)
		return ok && now.version() == req.VersionHash && now.Enabled == saved.Enabled && now.Approved == saved.Approved
	}
	checked := a.preflightTS(ctx, tsRequest{Code: code, Target: d.Target, Args: values, Contract: d.Contract, APIRev: d.APIVersion, Scope: g.scope()}, func(script checkedScript) map[string]any {
		if failure := a.checkAccess(ctx, id, c); failure != nil {
			return failure
		}
		if !unchanged() {
			return refused(id, "script_changed", errScriptChanged.Error())
		}
		req.Reason = reason()
		blocked := func() map[string]any {
			return a.blockedScript(id, req.Reason, "The script needs owner approval.", "Owner approval to run this version once.", req, approval)
		}
		if req.Reason != "" && !a.approvalUsable(approval, req) {
			return blocked()
		}
		if d.Target != "phone" {
			a.expireInvitations()
		}
		var task *browserRun
		var issue *phoneError
		reserve := func() bool {
			if d.Target != "phone" {
				task, issue = a.reserveBrowser(c, taskID)
				return issue == nil
			}
			return true
		}
		var ttl time.Duration
		committed := false
		if d.Target != "browser" && c.ClientID != "" && a.lease != nil {
			use := screenRead
			if g.phoneControl {
				use = screenControl
			}
			finish, hold, conflict := a.lease.reserve(c, "run", use, reserve)
			if conflict != nil {
				return leaseBusyResult(id, true, conflict)
			}
			if finish != nil {
				defer func() { finish(committed) }()
				ttl = hold
			}
		} else {
			reserve()
		}
		if issue != nil {
			return errorResult(id, true, issue)
		}
		if task != nil {
			defer task.finish()
		}
		if failure := a.checkAccess(ctx, id, c); failure != nil {
			return failure
		}
		if task != nil {
			// Availability is a non-starting check. Do not send the first phone
			// input or spend approval if the other target cannot be reserved.
			if pe := a.browserReady(ctx, c, task); pe != nil {
				return errorResult(id, true, pe)
			}
			if failure := a.checkAccess(ctx, id, c); failure != nil {
				return failure
			}
		}
		once := req.Reason != ""
		admitted := func() bool {
			return unchanged() && a.scriptPolicy().EffectivePolicy != scriptPolicyOff && (once || reason() == "")
		}
		if !admitted() {
			return refused(id, "script_changed", "Policy or saved script changed. Inspect status before retrying.")
		}
		if once && !a.consumeApproval(approval, req) {
			return blocked()
		}
		committed = true
		if saved != nil {
			a.scripts.recordRun(name)
		}
		result := a.runScript(ctx, scriptOptions{Checked: &script, Caller: c, Control: g.phoneControl, LeaseTTLMs: ttl.Milliseconds(), Task: task, Admission: admitted, Timeout: timeout})
		if task != nil && task.valid() {
			// A lost first receipt does not mean Android failed to create a task.
			// Recover its id without repeating the navigation. If this read also
			// fails the next status call will reconcile against Android again.
			if task.opening && !task.started && result["outcome"] == outcomeUnknown && !a.take.blocked() && a.checkAccess(ctx, id, c) == nil {
				probe, cancel := context.WithTimeout(ctx, 2*time.Second)
				st, pe := a.browserCall(probe, c, "browser_status", nil)
				cancel()
				if pe == nil && profileIssue(st) == nil && task.valid() {
					task.observe(st["task"])
				}
			}
			task.addSummary(result)
		}
		if name != "" {
			result["name"] = name
		}
		if !admitted() || a.callerRevoked(c) || ctx.Err() != nil || a.isPaused() {
			for _, k := range []string{"result", "logs", "outputs", "screen_summary", "task", "task_id", "error", "failed_call", "hint"} {
				delete(result, k)
			}
			result["ok"] = false
			if ctx.Err() != nil {
				failure := tsCanceled(ctx)
				result["error_code"] = failure["error_code"]
				result["error"] = "Execution stopped. Inspect the target before continuing."
			} else if a.isPaused() {
				result["error_code"] = "paused"
			} else if a.callerRevoked(c) {
				result["error_code"] = "revoked"
			} else {
				result["error_code"] = "script_policy_blocked"
			}
		}
		return scriptToolResult(id, result)
	})
	if checked["stage"] == "typecheck" {
		return scriptToolResult(id, checked)
	}
	return checked
}

func (a *App) toolScripts(ctx context.Context, id any, args map[string]any, c rpcCaller) map[string]any {
	action, name, approval := optString(args, "action"), optString(args, "name"), optString(args, "approval_id")
	g := storedGrants(c.Scope)
	if action == "list" {
		pol := a.scriptPolicy()
		visible := []scriptSummary{}
		for _, s := range a.scripts.list() {
			target := s.Target
			if s.APIVersion == "" {
				target = "phone"
			}
			if g.permits(target, false) {
				visible = append(visible, s)
			}
		}
		return scriptToolResult(id, map[string]any{"scripts": visible, "policy": pol.Policy, "effective_policy": pol.EffectivePolicy})
	}
	var prev *SavedScript
	if action == "save" {
		if !g.permits(optString(args, "target"), true) {
			return denied(id)
		}
		var allowed bool
		if prev, allowed = a.scripts.saveCandidate(name, g); !allowed {
			return denied(id)
		}
	} else {
		prev, _ = a.scripts.get(name)
	}
	exists := prev != nil
	if exists {
		if !g.permits(prev.target(), false) {
			return refused(id, "script_not_found", "No saved script with that name.")
		}
		if !g.permits(prev.target(), action != "get") {
			return denied(id)
		}
		noteFrom(ctx).script = prev.Name
	}
	if action == "get" && exists {
		return scriptToolResult(id, map[string]any{"script": prev})
	}
	if action != "get" {
		if !g.phoneControl && !g.browserControl {
			return denied(id)
		}
		if failure := a.checkAccess(ctx, id, c); failure != nil {
			return failure
		}
	}
	if action != "save" && !exists {
		if action == "delete" && a.deleteApproved(approval, c.ClientID, name) {
			return scriptToolResult(id, map[string]any{"deleted": true, "name": name})
		}
		return refused(id, "script_not_found", "No saved script with that name.")
	}
	req := approvalRequest{ClientID: c.ClientID, Caller: c, ClientName: c.displayName(), ScriptName: name, Reason: "script_policy_blocked"}
	if exists {
		req.PrevHash = prev.version()
	}
	var d scriptDefinition
	if action == "save" {
		contract, err := parseContract(args["args_schema"])
		if err != nil {
			return scriptArgError(id, err.Error())
		}
		d = scriptDefinition{scriptAPIVersion, optString(args, "target"), contract}
		req.Kind = approvalSaveScript
		req.Code = args["code"].(string)
		req.Description = scriptDescription(optString(args, "description"), req.Code)
		var done func()
		ctx, done = a.trackScript(ctx, c.ClientID)
		defer done()
		failure := a.preflightTS(ctx, tsRequest{Code: req.Code, Target: d.Target, Contract: d.Contract, APIRev: scriptAPIVersion, Scope: g.scope(), Saving: true}, func(checkedScript) map[string]any { return a.checkAccess(ctx, id, c) })
		if failure != nil {
			if failure["stage"] == "typecheck" {
				return scriptToolResult(id, failure)
			}
			return failure
		}
	} else {
		req.Kind, req.Code, req.Description = approvalDeleteScript, prev.Code, prev.Description
		d = prev.scriptDefinition
	}
	req.APIVersion, req.Target, req.Contract = d.APIVersion, d.Target, d.Contract
	req.CodeHash, req.VersionHash = codeHash(req.Code), d.versionHash(req.Code)
	if action == "save" && exists && req.PrevHash == req.VersionHash && a.approvalDecided(approval, req, approvalApprovedSaved, approvalApprovedTemp) {
		return scriptToolResult(id, map[string]any{"saved": true, "script": prev.summary()})
	}
	if failure := a.checkAccess(ctx, id, c); failure != nil {
		return failure
	}
	if a.scriptPolicy().EffectivePolicy != scriptPolicyFull {
		return a.blockedScript(id, req.Reason, action+" requires owner approval.", "Owner approval or full policy.", req, approval)
	}
	if action == "save" {
		s, err := a.scripts.saveIfHash(name, req.Description, req.Code, c.displayName(), true, true, true, req.PrevHash, d)
		if errors.Is(err, errScriptChanged) {
			return refused(id, "script_changed", err.Error())
		}
		if err != nil {
			return refused(id, "script_save_failed", err.Error())
		}
		noteFrom(ctx).script = s.Name
		return scriptToolResult(id, map[string]any{"saved": true, "script": s.summary()})
	}
	if err := a.scripts.deleteIfHash(name, req.VersionHash); err != nil {
		if errors.Is(err, errScriptChanged) {
			return refused(id, "script_changed", err.Error())
		}
		return refused(id, "script_delete_failed", err.Error())
	}
	return scriptToolResult(id, map[string]any{"deleted": true, "name": name})
}
