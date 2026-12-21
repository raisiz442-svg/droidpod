package main

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"math"
	"strings"
	"time"
)

// The three script tools run in tsfunnel: a script is a sequence of phone
// RPCs, not a single one. What they may do is set by the script policy
// (script_policy.go); what each step may do is still set by the caller's
// scope, step by step.

const scriptApprovalHint = "Nothing ran. Share approval_url with the user: they review the script in their browser and allow it once, save it, allow full scripting for a while, or change the policy. Then retry the same call with approval_id. The request expires after expires_in_s seconds."

func init() {
	errorHints["script_policy_blocked"] = scriptApprovalHint
	errorHints["script_not_approved"] = scriptApprovalHint
	errorHints["script_disabled"] = scriptApprovalHint
	errorHints["approval_pending"] = "The user has not decided yet. Wait for them to approve at approval_url, then retry with approval_id."
	errorHints["approval_denied"] = "The user declined this request. Do not retry it unless the user asks."
	errorHints["script_not_found"] = "Use phone_scripts with action \"list\" to see the saved scripts."
	errorHints["script_timeout"] = "The script hit its time limit. Inputs it sent may have landed: check the screen before running it again."
	errorHints["script_interrupted"] = "The script was interrupted. Check the phone before resuming and wait for the owner to ask."
	errorHints["script_syntax_error"] = "Nothing ran. Fix the JavaScript syntax error and retry (ES5.1+, no async; see droidpod://script-api)."
	errorHints["script_error"] = "The script threw an error. Check error, logs and failed_call (see droidpod://script-api)."
	errorHints["revoked"] = "The user revoked this connection's access on the phone. Stop; do not retry."
	errorHints["script_changed"] = "The saved script changed after the request was made. Read it again with phone_scripts get, then retry."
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

// handleScriptTool answers phone_script, phone_run_script and phone_scripts.
func (a *App) handleScriptTool(ctx context.Context, id any, name string, args map[string]any, caller rpcCaller, hasCaller bool) map[string]any {
	if args == nil {
		args = map[string]any{}
	}
	control := !hasCaller || scopeAllowsControl(caller.Scope)
	if name == "phone_scripts" {
		if action := optString(args, "action"); action == "save" || action == "delete" {
			if a.isPaused() {
				return errorResult(id, true, &phoneError{outcomeNotSent, "paused", pausedMessage})
			}
			if a.callerRevoked(caller) {
				return errorResult(id, true, &phoneError{outcomeNotSent, "revoked", errAccessRevoked.Error()})
			}
			if !control {
				return errorResult(id, true, &phoneError{outcomeNotSent, "insufficient_scope",
					"this connection was approved for " + scopeRead + " only, so it cannot " + action + " scripts"})
			}
		}
	}
	if pe := validateToolArgs(name, args); pe != nil {
		return scriptArgError(id, pe.Msg)
	}
	switch name {
	case "phone_script":
		return a.toolScript(ctx, id, args, caller, hasCaller, control)
	case "phone_run_script":
		return a.toolRunScript(ctx, id, args, caller, hasCaller, control)
	case "phone_scripts":
		return a.toolScripts(ctx, id, args, caller, control)
	}
	return scriptArgError(id, "unknown script tool")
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

func (a *App) toolScript(ctx context.Context, id any, args map[string]any, caller rpcCaller, hasCaller, control bool) map[string]any {
	code, _ := args["code"].(string)
	if err := validateScriptCode(code); err != nil {
		return scriptArgError(id, err.Error())
	}
	sargs, ok := scriptArgs(args)
	if !ok {
		return scriptArgError(id, "args must be an object")
	}
	approvalID := optString(args, "approval_id")
	pol := a.scriptPolicy().EffectivePolicy
	if pol == scriptPolicyOff {
		return a.scriptsOffResult(id)
	}
	argsHash, argsJSON := argsDigest(sargs)
	req := approvalRequest{Kind: approvalRunScript, ClientID: caller.ClientID, ClientName: caller.displayName(),
		Code: code, CodeHash: codeHash(code), ArgsHash: argsHash, ArgsJSON: argsJSON,
		Description: scriptDescription("", code), Reason: "script_policy_blocked"}
	needApproval := pol != scriptPolicyRunApproveSave && pol != scriptPolicyFull
	blocked := func() map[string]any {
		return a.blockedScript(id, "script_policy_blocked",
			"the script policy ("+pol+") does not allow ad-hoc scripts", "ad-hoc scripts (policy run_approve_save or full) or a one-time approval", req, approvalID)
	}
	if needApproval && !(hasCaller && a.approvalUsable(approvalID, req)) {
		return blocked()
	}
	// The one-time approval is used only once the screen is ours: a busy
	// answer leaves it for the retry.
	timeout, _ := scriptTimeout(args) // validated before dispatch
	return a.execScript(ctx, id, "", code, sargs, timeout, caller, hasCaller, control, func() map[string]any {
		if needApproval && !a.consumeApproval(approvalID, req) {
			return blocked()
		}
		return nil
	})
}

func (a *App) toolRunScript(ctx context.Context, id any, args map[string]any, caller rpcCaller, hasCaller, control bool) map[string]any {
	name := optString(args, "name")
	if err := validateScriptName(name); err != nil {
		return scriptArgError(id, err.Error())
	}
	sargs, ok := scriptArgs(args)
	if !ok {
		return scriptArgError(id, "args must be an object")
	}
	saved, found := a.scripts.get(name)
	if !found {
		return scriptToolResult(id, map[string]any{"outcome": outcomeNotSent, "error_code": "script_not_found",
			"error": "no saved script is named " + name})
	}
	noteFrom(ctx).script = saved.Name
	approvalID := optString(args, "approval_id")
	pol := a.scriptPolicy().EffectivePolicy
	if pol == scriptPolicyOff {
		return a.scriptsOffResult(id)
	}
	argsHash, argsJSON := argsDigest(sargs)
	req := approvalRequest{Kind: approvalRunScript, ClientID: caller.ClientID, ClientName: caller.displayName(),
		ScriptName: saved.Name, Description: saved.Description, Code: saved.Code, CodeHash: codeHash(saved.Code),
		ArgsHash: argsHash, ArgsJSON: argsJSON}
	code, msg, required := "", "", ""
	switch {
	case !saved.Enabled:
		code, msg, required = "script_disabled", "the saved script "+name+" is switched off", "the owner switching the script on, or a one-time approval"
	case !saved.Approved && pol != scriptPolicyFull:
		code, msg, required = "script_not_approved", "the saved script "+name+" has not been approved by the owner", "the owner approving the script, or a one-time approval"
	}
	req.Reason = code
	if code != "" && !(hasCaller && a.approvalUsable(approvalID, req)) {
		return a.blockedScript(id, code, msg, required, req, approvalID)
	}
	timeout, _ := scriptTimeout(args) // validated before dispatch
	return a.execScript(ctx, id, name, saved.Code, sargs, timeout, caller, hasCaller, control, func() map[string]any {
		// Only once the screen is ours: a busy answer neither uses the
		// one-time approval nor counts as a run.
		if code != "" && !a.consumeApproval(approvalID, req) {
			return a.blockedScript(id, code, msg, required, req, approvalID)
		}
		a.scripts.recordRun(name)
		return nil
	})
}

// execScript runs code while holding the screen lease for the whole run, so
// no other client's input lands between two of its steps. admit runs once
// the lease is held and may still refuse (it is where a one-time approval is
// used). Revoke All, or Revoke on the caller, stops the run where it stands.
func (a *App) execScript(ctx context.Context, id any, name, code string, sargs map[string]any, timeout time.Duration, caller rpcCaller, hasCaller, control bool, admit func() map[string]any) map[string]any {
	ctx, untrack := a.trackScript(ctx, caller.ClientID)
	defer untrack()
	if a.callerRevoked(caller) {
		return scriptToolResult(id, map[string]any{"outcome": outcomeNotSent, "error_code": "revoked", "error": errAccessRevoked.Error()})
	}
	label := name
	if label == "" {
		label = "(ad-hoc)"
	}
	tool := "phone_script"
	if name != "" {
		tool = "phone_run_script"
	}
	var leaseTTLMs int64
	if a.lease != nil && hasCaller {
		use := screenRead
		if control {
			use = screenControl
		}
		release, ttl, conflict := a.lease.acquire(caller, tool, use)
		if conflict != nil {
			return leaseBusyResult(id, true, conflict)
		}
		leaseTTLMs = ttl.Milliseconds()
		defer release()
	}
	if admit != nil {
		if refused := admit(); refused != nil {
			return refused
		}
	}
	res := a.runScript(ctx, scriptOptions{
		Code: code, Args: sargs, Timeout: timeout, Caller: caller,
		Control: control, LeaseTTLMs: leaseTTLMs,
	})
	code2, _ := res["error_code"].(string)
	// The log names the script and the outcome, never its code, its
	// arguments or a code the script chose for an error it threw.
	log.Printf("[Script] %s client=%s ok=%v outcome=%v calls=%v error_code=%s",
		label, caller.ClientID, res["ok"], res["outcome"], res["calls"], scriptLogCode(code2))
	if name != "" {
		res["name"] = name
	}
	return scriptToolResult(id, res)
}

func (a *App) toolScripts(ctx context.Context, id any, args map[string]any, caller rpcCaller, control bool) map[string]any {
	action := optString(args, "action")
	switch action {
	case "list":
		pol := a.scriptPolicy()
		return scriptToolResult(id, map[string]any{
			"scripts":          a.scripts.list(),
			"policy":           pol.Policy,
			"effective_policy": pol.EffectivePolicy,
		})
	case "get":
		name := optString(args, "name")
		s, ok := a.scripts.get(name)
		if !ok {
			return scriptToolResult(id, map[string]any{"error_code": "script_not_found", "error": "no saved script is named " + name})
		}
		noteFrom(ctx).script = s.Name
		return scriptToolResult(id, map[string]any{"script": s})
	case "save", "delete":
	default:
		return scriptArgError(id, "action must be list, get, save or delete")
	}
	if a.isPaused() {
		return errorResult(id, true, &phoneError{outcomeNotSent, "paused", pausedMessage})
	}
	if a.callerRevoked(caller) {
		return errorResult(id, true, &phoneError{outcomeNotSent, "revoked", errAccessRevoked.Error()})
	}
	if !control {
		return errorResult(id, true, &phoneError{outcomeNotSent, "insufficient_scope",
			"this connection was approved for " + scopeRead + " only, so it cannot " + action + " scripts"})
	}
	name := optString(args, "name")
	if err := validateScriptName(name); err != nil {
		return scriptArgError(id, err.Error())
	}
	// For the activity log: a name nothing is saved under is just text.
	if s, ok := a.scripts.get(name); ok {
		noteFrom(ctx).script = s.Name
	}
	approvalID := optString(args, "approval_id")
	pol := a.scriptPolicy().EffectivePolicy
	if pol == scriptPolicyOff {
		return a.scriptsOffResult(id)
	}
	clientName := caller.displayName()

	if action == "save" {
		code, _ := args["code"].(string)
		if err := validateScriptCode(code); err != nil {
			return scriptArgError(id, err.Error())
		}
		desc := scriptDescription(optString(args, "description"), code)
		req := approvalRequest{Kind: approvalSaveScript, ClientID: caller.ClientID, ClientName: clientName,
			ScriptName: name, Description: desc, Code: code, CodeHash: codeHash(code)}
		if prev, ok := a.scripts.get(name); ok {
			req.PrevHash = codeHash(prev.Code)
		}
		if a.approvalDecided(approvalID, req, approvalApprovedSaved, approvalApprovedTemp) {
			if s, ok := a.scripts.get(name); ok && s.Code == code {
				return scriptToolResult(id, map[string]any{"saved": true, "script": s.summary()})
			}
		}
		if pol != scriptPolicyFull {
			req.Reason = "script_policy_blocked"
			return a.blockedScript(id, "script_policy_blocked",
				"saving a script needs the owner's approval under the "+pol+" policy", "owner approval to save, or the full policy", req, approvalID)
		}
		if a.isPaused() {
			return errorResult(id, true, &phoneError{outcomeNotSent, "paused", pausedMessage})
		}
		if a.callerRevoked(caller) {
			return errorResult(id, true, &phoneError{outcomeNotSent, "revoked", errAccessRevoked.Error()})
		}
		if a.scriptPolicy().EffectivePolicy != scriptPolicyFull {
			return a.scriptsOffResult(id)
		}
		s, err := a.scripts.put(name, desc, code, clientName, true, true)
		if err != nil {
			return scriptToolResult(id, map[string]any{"error_code": "script_save_failed", "error": err.Error()})
		}
		noteFrom(ctx).script = s.Name
		log.Printf("[Script] saved %s (client=%s)", name, caller.ClientID)
		return scriptToolResult(id, map[string]any{"saved": true, "script": s.summary()})
	}

	saved, found := a.scripts.get(name)
	if !found {
		if a.deleteApproved(approvalID, caller.ClientID, name) {
			return scriptToolResult(id, map[string]any{"deleted": true, "name": name})
		}
		return scriptToolResult(id, map[string]any{"error_code": "script_not_found", "error": "no saved script is named " + name})
	}
	// The request is bound to the code saved now: the owner deletes the
	// version they read, and nothing saved after it.
	req := approvalRequest{Kind: approvalDeleteScript, ClientID: caller.ClientID, ClientName: clientName,
		ScriptName: name, Description: saved.Description, Code: saved.Code, CodeHash: codeHash(saved.Code)}
	if pol != scriptPolicyFull {
		req.Reason = "script_policy_blocked"
		return a.blockedScript(id, "script_policy_blocked",
			"deleting a script needs the owner's approval under the "+pol+" policy", "owner approval to delete, or the full policy", req, approvalID)
	}
	if a.isPaused() {
		return errorResult(id, true, &phoneError{outcomeNotSent, "paused", pausedMessage})
	}
	if a.callerRevoked(caller) {
		return errorResult(id, true, &phoneError{outcomeNotSent, "revoked", errAccessRevoked.Error()})
	}
	if a.scriptPolicy().EffectivePolicy != scriptPolicyFull {
		return a.scriptsOffResult(id)
	}
	if err := a.scripts.deleteIfHash(name, req.CodeHash); errors.Is(err, errScriptChanged) {
		return scriptToolResult(id, map[string]any{"error_code": "script_changed", "error": err.Error()})
	} else if err != nil && !errors.Is(err, errScriptNotFound) {
		return scriptToolResult(id, map[string]any{"error_code": "script_delete_failed", "error": err.Error()})
	}
	log.Printf("[Script] deleted %s (client=%s)", name, caller.ClientID)
	return scriptToolResult(id, map[string]any{"deleted": true, "name": name})
}

// scriptsStatus is what phone_status says about scripting.
func (a *App) scriptsStatus() map[string]any {
	pol := a.scriptPolicy()
	m := map[string]any{
		"policy":           pol.Policy,
		"effective_policy": pol.EffectivePolicy,
		"saved_count":      a.scripts.count(),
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
