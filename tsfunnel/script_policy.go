package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"time"
)

// What scripted automation (phone_script, phone_run_script, phone_scripts)
// may do. The owner picks one on the phone or from an approval page; the approval page
// can also lift it to full for a while.
const (
	// scriptPolicyOff: no script runs and none is saved or deleted, not even
	// on a one-time approval, and no temporary elevation applies; saved
	// scripts can still be listed and read (phone_scripts list / get).
	scriptPolicyOff = "off"
	// scriptPolicySavedOnly: only approved, enabled saved scripts run; saving
	// and deleting wait for the owner's approval.
	scriptPolicySavedOnly = "saved_only"
	// scriptPolicyRunApproveSave (the default): ad-hoc scripts and approved,
	// enabled saved scripts run; saving and deleting wait for approval.
	scriptPolicyRunApproveSave = "run_approve_save"
	// scriptPolicyFull: everything runs, and saves and deletes apply at once.
	scriptPolicyFull = "full"

	scriptPolicyDefault = scriptPolicyRunApproveSave
)

func validScriptPolicy(p string) bool {
	switch p {
	case scriptPolicyOff, scriptPolicySavedOnly, scriptPolicyRunApproveSave, scriptPolicyFull:
		return true
	}
	return false
}

// scriptPolicyRank orders the policies from the most to the least restrictive.
func scriptPolicyRank(p string) int {
	switch p {
	case scriptPolicyOff:
		return 0
	case scriptPolicySavedOnly:
		return 1
	case scriptPolicyRunApproveSave:
		return 2
	case scriptPolicyFull:
		return 3
	}
	return 0
}

const (
	maxTempElevation = 60 * time.Minute
)

// normalizeScriptPolicyLocked repairs what a damaged or hand-edited state
// file could hold. An unknown stored policy falls back to the most
// restrictive one rather than to a guess. The caller holds a.mu.
func (a *App) normalizeScriptPolicyLocked() {
	if a.state.ScriptPolicy != "" && !validScriptPolicy(a.state.ScriptPolicy) {
		a.state.ScriptPolicy = scriptPolicyOff
	}
	if a.state.TempScriptPolicy != "" && !validScriptPolicy(a.state.TempScriptPolicy) {
		a.state.TempScriptPolicy = ""
		a.state.TempScriptPolicyUntil = 0
	}
	// A temporary elevation never outlives its cap, whatever the clock or
	// the file says.
	if limit := a.now().Add(maxTempElevation).UnixMilli(); a.state.TempScriptPolicyUntil > limit {
		a.state.TempScriptPolicyUntil = limit
	}
}

// scriptPolicyView is the policy as it stands right now.
type scriptPolicyView struct {
	Policy          string `json:"policy"`
	EffectivePolicy string `json:"effective_policy"`
	TempPolicy      string `json:"temp_policy,omitempty"`
	TempPolicyUntil int64  `json:"temp_policy_until,omitempty"`
}

// scriptPolicyLocked reports the stored and effective policy. It changes
// nothing: an expired elevation is simply not reported (and is dropped by
// the next change of the policy). The caller holds a.mu.
func (a *App) scriptPolicyLocked() scriptPolicyView {
	base := a.state.ScriptPolicy
	if base == "" {
		base = scriptPolicyDefault
	}
	v := scriptPolicyView{Policy: base, EffectivePolicy: base}
	// Off is strict: no temporary elevation lifts it.
	if base == scriptPolicyOff {
		return v
	}
	if a.state.TempScriptPolicy != "" && a.now().UnixMilli() < a.state.TempScriptPolicyUntil {
		v.TempPolicy = a.state.TempScriptPolicy
		v.TempPolicyUntil = a.state.TempScriptPolicyUntil
		// An elevation only ever widens: a temporary policy below the
		// stored one would be a restriction nobody asked for.
		if scriptPolicyRank(v.TempPolicy) > scriptPolicyRank(base) {
			v.EffectivePolicy = v.TempPolicy
		}
	}
	return v
}

// dropExpiredTempLocked forgets an elevation whose time is up. The caller
// holds a.mu and saves the state.
func (a *App) dropExpiredTempLocked() {
	if a.state.TempScriptPolicy != "" && a.now().UnixMilli() >= a.state.TempScriptPolicyUntil {
		a.state.TempScriptPolicy = ""
		a.state.TempScriptPolicyUntil = 0
	}
}

// errScriptsOff refuses what the off policy does not allow, whoever asks.
var errScriptsOff = errors.New("scripting is switched off: change the script policy first")

type policySnapshot struct {
	policy, temp string
	until        int64
}

func (a *App) policySnapshotLocked() policySnapshot {
	return policySnapshot{a.state.ScriptPolicy, a.state.TempScriptPolicy, a.state.TempScriptPolicyUntil}
}

func (a *App) restorePolicyLocked(p policySnapshot) {
	a.state.ScriptPolicy, a.state.TempScriptPolicy, a.state.TempScriptPolicyUntil = p.policy, p.temp, p.until
}

func (a *App) policySnapshot() policySnapshot {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.policySnapshotLocked()
}

func (a *App) restorePolicy(p policySnapshot) {
	a.mu.Lock()
	a.restorePolicyLocked(p)
	_ = a.saveStateLocked()
	a.mu.Unlock()
}

func (a *App) scriptPolicy() scriptPolicyView {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.scriptPolicyLocked()
}

// setScriptPolicy stores a new persistent policy. clearTemp also ends a
// temporary elevation; switching to off always does and stops running scripts.
// When the change cannot be written to disk it is undone in memory too, so
// what is enforced is always what a restart would bring back.
func (a *App) setScriptPolicy(policy string, clearTemp bool) (scriptPolicyView, error) {
	a.mu.Lock()
	prev := a.policySnapshotLocked()
	if policy != "" {
		a.state.ScriptPolicy = policy
	}
	if clearTemp || policy == scriptPolicyOff {
		a.state.TempScriptPolicy = ""
		a.state.TempScriptPolicyUntil = 0
	}
	a.dropExpiredTempLocked()
	if err := a.saveStateLocked(); err != nil {
		a.restorePolicyLocked(prev)
		v := a.scriptPolicyLocked()
		a.mu.Unlock()
		return v, err
	}
	v := a.scriptPolicyLocked()
	a.mu.Unlock()
	if policy == scriptPolicyOff {
		a.cancelRunsWithCause("", errScriptsOff)
	}
	return v, nil
}

// elevateScriptPolicy sets a temporary full policy for d (at most
// maxTempElevation). It is refused while the policy is off: off is lifted
// only by changing the policy itself.
func (a *App) elevateScriptPolicy(d time.Duration) (scriptPolicyView, error) {
	if d > maxTempElevation {
		d = maxTempElevation
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.state.ScriptPolicy == scriptPolicyOff {
		return a.scriptPolicyLocked(), errScriptsOff
	}
	prev := a.policySnapshotLocked()
	a.state.TempScriptPolicy = scriptPolicyFull
	a.state.TempScriptPolicyUntil = a.now().Add(d).UnixMilli()
	if err := a.saveStateLocked(); err != nil {
		a.restorePolicyLocked(prev)
		return a.scriptPolicyLocked(), err
	}
	return a.scriptPolicyLocked(), nil
}

// ---------------------------------------------------------------- approvals

const (
	approvalTTL        = 5 * time.Minute
	maxPendingApproval = 50
)

// What a pending request asks for.
const (
	approvalRunScript    = "run_script"
	approvalSaveScript   = "save_script"
	approvalDeleteScript = "delete_script"
)

// Where a request stands.
const (
	approvalPending        = "pending"
	approvalApprovedOnce   = "approved_once"
	approvalApprovedSaved  = "approved_saved"
	approvalApprovedDelete = "approved_deleted"
	approvalApprovedTemp   = "approved_temp"
	approvalApprovedPolicy = "approved_policy"
	approvalDenied         = "denied"
)

// approvalRequest is one script action waiting for the owner. It lives in
// memory only: a restart, Revoke All or five minutes end it.
type approvalRequest struct {
	ID          string
	Kind        string
	ClientID    string
	ClientName  string
	ScriptName  string
	Description string
	Code        string
	// CodeHash binds the request to the code the owner reads: the code to
	// run or save, or the saved code a run-saved or delete request is about.
	CodeHash string
	// PrevHash is, for a save, the hash of the code saved under the name
	// when the request was made ("" if none): the save applies only if that
	// is still what is there.
	PrevHash string
	// ArgsHash and ArgsJSON bind a run to the args it was asked with, so a
	// one-time approval cannot be replayed with other args.
	ArgsHash  string
	ArgsJSON  string
	CreatedAt time.Time
	ExpiresAt time.Time
	Status    string
	Used      bool
	// Reason is the error code the request answered, so the page can say why
	// the owner is being asked.
	Reason string
}

func codeHash(code string) string {
	sum := sha256.Sum256([]byte(code))
	return hex.EncodeToString(sum[:])
}

// maxArgsPreview bounds the args shown on the approval page.
const maxArgsPreview = 4 << 10

// argsDigest is the canonical JSON of a script's args (object keys sorted,
// as encoding/json writes maps) and its hash.
func argsDigest(args map[string]any) (hash, preview string) {
	if args == nil {
		args = map[string]any{}
	}
	b, err := json.Marshal(args)
	if err != nil {
		b = []byte("{}")
	}
	sum := sha256.Sum256(b)
	preview = string(b)
	if len(preview) > maxArgsPreview {
		preview = clipRunes(preview[:maxArgsPreview], maxArgsPreview) + "…"
	}
	return hex.EncodeToString(sum[:]), preview
}

// sameRequest reports whether r is a request for exactly what req asks.
func (r *approvalRequest) sameRequest(req approvalRequest) bool {
	return r.Kind == req.Kind && r.ClientID == req.ClientID && r.ScriptName == req.ScriptName &&
		r.CodeHash == req.CodeHash && r.ArgsHash == req.ArgsHash
}

// pruneApprovalsLocked drops expired requests and keeps at most
// maxPendingApproval, oldest first. The caller holds a.mu.
func (a *App) pruneApprovalsLocked(now time.Time) {
	for id, r := range a.approvals {
		if !now.Before(r.ExpiresAt) {
			delete(a.approvals, id)
		}
	}
	if len(a.approvals) <= maxPendingApproval {
		return
	}
	all := make([]*approvalRequest, 0, len(a.approvals))
	for _, r := range a.approvals {
		all = append(all, r)
	}
	sort.Slice(all, func(i, j int) bool { return all[i].CreatedAt.Before(all[j].CreatedAt) })
	for _, r := range all[:len(all)-maxPendingApproval] {
		delete(a.approvals, r.ID)
	}
}

// requestApproval files a request, or returns the pending one the same
// client already has for the same action on the same code.
func (a *App) requestApproval(req approvalRequest) *approvalRequest {
	a.mu.Lock()
	defer a.mu.Unlock()
	now := a.now()
	a.pruneApprovalsLocked(now)
	for _, r := range a.approvals {
		if r.Status == approvalPending && r.sameRequest(req) {
			cp := *r
			return &cp
		}
	}
	req.ID = "ap_" + randomB64(18)
	req.CreatedAt = now
	req.ExpiresAt = now.Add(approvalTTL)
	req.Status = approvalPending
	a.approvals[req.ID] = &req
	a.pruneApprovalsLocked(now)
	cp := req
	return &cp
}

// approval looks a request up. It changes nothing (an expired request is
// just not found), so the GET of an approval page is read-only.
func (a *App) approval(id string) (*approvalRequest, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	r, ok := a.approvals[id]
	if !ok || !a.now().Before(r.ExpiresAt) {
		return nil, false
	}
	cp := *r
	return &cp, true
}

// decideApproval records the owner's decision on a pending request. It
// fails when the request is gone or was already decided.
func (a *App) decideApproval(id, status string) (*approvalRequest, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	now := a.now()
	a.pruneApprovalsLocked(now)
	r, ok := a.approvals[id]
	if !ok || r.Status != approvalPending {
		return nil, false
	}
	r.Status = status
	// A decision is good for one retry within a fresh five minutes.
	r.ExpiresAt = now.Add(approvalTTL)
	cp := *r
	return &cp, true
}

// usableApproval reports whether id is an unused approved_once decision on
// exactly req (client, kind, script, code and args), without using it.
func (a *App) usableApprovalLocked(id string, req approvalRequest) *approvalRequest {
	if id == "" {
		return nil
	}
	r, ok := a.approvals[id]
	if !ok || !a.now().Before(r.ExpiresAt) || r.Used || r.Status != approvalApprovedOnce || !r.sameRequest(req) {
		return nil
	}
	// Off is strict: a one-time approval granted earlier does not lift it.
	if a.scriptPolicyLocked().EffectivePolicy == scriptPolicyOff {
		return nil
	}
	return r
}

func (a *App) approvalUsable(id string, req approvalRequest) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.usableApprovalLocked(id, req) != nil
}

// consumeApproval hands out an approved_once decision exactly once, and only
// to the client it was asked for, for the code and args it was asked for.
func (a *App) consumeApproval(id string, req approvalRequest) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	r := a.usableApprovalLocked(id, req)
	if r == nil {
		return false
	}
	r.Used = true
	return true
}

// ---------------------------------------------------------------- owner sessions

const (
	ownerCookieName    = "droidpod_owner"
	ownerSessionTTL    = 30 * 24 * time.Hour
	maxOwnerSessions   = 10
	ownerCSRFTTL       = 2 * time.Hour
	ownerSessionPrefix = "os_"
)

// OwnerSessionRecord is one browser the owner signed in with: by entering
// the pairing code on a consent page or an approval page. Times are Unix ms.
type OwnerSessionRecord struct {
	CreatedAt  int64  `json:"created_at"`
	LastUsedAt int64  `json:"last_used_at"`
	ExpiresAt  int64  `json:"expires_at"`
	Label      string `json:"label,omitempty"`
}

// purgeOwnerSessionsLocked drops expired sessions and keeps the newest
// maxOwnerSessions. The caller holds a.mu.
func (a *App) purgeOwnerSessionsLocked(now time.Time) {
	ms := now.UnixMilli()
	for k, s := range a.state.OwnerSessions {
		if ms >= s.ExpiresAt {
			delete(a.state.OwnerSessions, k)
		}
	}
	if len(a.state.OwnerSessions) <= maxOwnerSessions {
		return
	}
	keys := make([]string, 0, len(a.state.OwnerSessions))
	for k := range a.state.OwnerSessions {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool {
		si, sj := a.state.OwnerSessions[keys[i]], a.state.OwnerSessions[keys[j]]
		if si.CreatedAt != sj.CreatedAt {
			return si.CreatedAt < sj.CreatedAt
		}
		return keys[i] < keys[j]
	})
	for _, k := range keys[:len(keys)-maxOwnerSessions] {
		delete(a.state.OwnerSessions, k)
	}
}

// requestIsHTTPS reports whether the browser reached us over HTTPS, so the
// cookie can be marked Secure. The public listener (Funnel or tailnet) only
// ever serves HTTPS. Keep the connection marker as an independent check
// through the listener wrapper (connIsTLS). Only a plain-HTTP test server with
// no public base gets a cookie without Secure.
func (a *App) requestIsHTTPS(r *http.Request) bool {
	if strings.HasPrefix(a.publicBase, "https://") || r.TLS != nil || connIsTLS(r.Context()) {
		return true
	}
	return strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https")
}

// unlessRevoked runs fn, the part of an approval that gives access, unless
// Revoke All ran since the caller read gen from authGen, which it does before
// it checks the client or the pairing code. Revoke All takes ownerGate
// exclusively, so it comes either before fn, which then does not run, or after
// it, and then takes away what fn gave.
func (a *App) unlessRevoked(gen uint64, fn func()) bool {
	a.ownerGate.RLock()
	defer a.ownerGate.RUnlock()
	if gen != a.authGen.Load() {
		return false
	}
	fn()
	return true
}

// issueOwnerSession starts an owner session and sets its cookie on w. It is
// called only after the pairing code was checked, and on a consent page only
// when the owner ticked remember_owner. The caller runs it in unlessRevoked,
// so a racing Revoke All cannot be outlived by a newly minted session.
func (a *App) issueOwnerSession(w http.ResponseWriter, r *http.Request, label string) {
	if a.isPaused() {
		return
	}
	raw := ownerSessionPrefix + randomB64(32)
	now := a.now()
	a.mu.Lock()
	a.state.OwnerSessions[tokenHash(raw)] = OwnerSessionRecord{
		CreatedAt:  now.UnixMilli(),
		LastUsedAt: now.UnixMilli(),
		ExpiresAt:  now.Add(ownerSessionTTL).UnixMilli(),
		Label:      clipRunes(label, 64),
	}
	a.purgeOwnerSessionsLocked(now)
	_ = a.saveStateLocked()
	a.mu.Unlock()
	a.recordEvent(activityOwnerSignedIn, "", "", "", "")
	http.SetCookie(w, &http.Cookie{
		Name:     ownerCookieName,
		Value:    raw,
		Path:     "/",
		MaxAge:   int(ownerSessionTTL / time.Second),
		HttpOnly: true,
		Secure:   a.requestIsHTTPS(r),
		SameSite: http.SameSiteStrictMode,
	})
}

// ownerSession returns the hash of the owner session the request carries,
// or "" when it has none that is valid. Only a POST notes the session's last
// use (in memory, between saves; it is only shown, never checked): a GET
// changes nothing.
func (a *App) ownerSession(r *http.Request) string {
	c, err := r.Cookie(ownerCookieName)
	if err != nil || !strings.HasPrefix(c.Value, ownerSessionPrefix) || len(c.Value) > 128 {
		return ""
	}
	key := tokenHash(c.Value)
	now := a.now()
	a.mu.Lock()
	defer a.mu.Unlock()
	s, ok := a.state.OwnerSessions[key]
	if !ok || now.UnixMilli() >= s.ExpiresAt {
		return ""
	}
	if r.Method == http.MethodPost {
		s.LastUsedAt = now.UnixMilli()
		a.state.OwnerSessions[key] = s
	}
	return key
}

// ownerSessionValidLocked reports whether the session key is still signed
// in. The caller holds a.mu.
func (a *App) ownerSessionValidLocked(key string) bool {
	if key == "" {
		return false
	}
	s, ok := a.state.OwnerSessions[key]
	return ok && a.now().UnixMilli() < s.ExpiresAt
}

// errOwnerSignedOut refuses an owner form whose session ended (sign-out,
// Revoke All, expiry) while the form was on its way.
var errOwnerSignedOut = errors.New("the owner session has ended")

// asOwner runs fn, a change an owner page asked for, only while session is
// still signed in. The check and the change happen under ownerGate, which
// Revoke All takes exclusively, so a form whose body was still arriving when
// the owner tapped Revoke All changes nothing.
func (a *App) asOwner(session string, fn func() error) error {
	a.ownerGate.RLock()
	defer a.ownerGate.RUnlock()
	a.mu.Lock()
	ok := a.ownerSessionValidLocked(session)
	a.mu.Unlock()
	if !ok {
		return errOwnerSignedOut
	}
	return fn()
}

func (a *App) clearOwnerCookie(w http.ResponseWriter, r *http.Request) {
	http.SetCookie(w, &http.Cookie{
		Name: ownerCookieName, Value: "", Path: "/", MaxAge: -1,
		HttpOnly: true, Secure: a.requestIsHTTPS(r), SameSite: http.SameSiteStrictMode,
	})
}

// endOwnerSessions signs out one session (key) or, with key "", all of them.
func (a *App) endOwnerSessions(key string) int {
	a.mu.Lock()
	defer a.mu.Unlock()
	n := 0
	if key == "" {
		n = len(a.state.OwnerSessions)
		a.state.OwnerSessions = make(map[string]OwnerSessionRecord)
	} else if _, ok := a.state.OwnerSessions[key]; ok {
		delete(a.state.OwnerSessions, key)
		n = 1
	}
	_ = a.saveStateLocked()
	return n
}

// ownerSessionCount counts the sessions still signed in. It changes nothing.
func (a *App) ownerSessionCount() int {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.ownerSessionCountLocked()
}

func (a *App) ownerSessionCountLocked() int {
	ms := a.now().UnixMilli()
	n := 0
	for _, s := range a.state.OwnerSessions {
		if ms < s.ExpiresAt {
			n++
		}
	}
	return n
}

// csrfToken is a per-page token bound to one owner session: a timestamp, a
// nonce and an HMAC over both and the session, under a key that lives as
// long as this process. A form from another session, an old page or another
// run of tsfunnel is refused.
func (a *App) csrfToken(session string) string {
	ts := strconv.FormatInt(a.now().Unix(), 10)
	nonce := randomB64(12)
	return ts + "." + nonce + "." + a.csrfMAC(session, ts, nonce)
}

func (a *App) csrfMAC(session, ts, nonce string) string {
	m := hmac.New(sha256.New, a.csrfKey)
	m.Write([]byte(session + "|" + ts + "|" + nonce))
	return hex.EncodeToString(m.Sum(nil))
}

func (a *App) checkCSRF(session, token string) bool {
	if session == "" {
		return false
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return false
	}
	ts, err := strconv.ParseInt(parts[0], 10, 64)
	if err != nil {
		return false
	}
	age := a.now().Sub(time.Unix(ts, 0))
	if age < -time.Minute || age > ownerCSRFTTL {
		return false
	}
	want := a.csrfMAC(session, parts[0], parts[1])
	return subtle.ConstantTimeCompare([]byte(want), []byte(parts[2])) == 1
}
