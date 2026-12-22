package main

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"mime"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/go-webauthn/webauthn/protocol"
	wa "github.com/go-webauthn/webauthn/webauthn"
)

const (
	passkeyTTL      = 2 * time.Minute
	maxPasskeyFlows = 64
	maxPasskeys     = 10
)

// One owner per installation. Records are replaced as a whole under a.mu;
// verification can safely read the old snapshot without blocking other calls.
type passkeyOwner struct {
	Handle []byte          `json:"handle"`
	Keys   []wa.Credential `json:"keys"`
}

func (p *passkeyOwner) WebAuthnID() []byte                   { return p.Handle }
func (p *passkeyOwner) WebAuthnName() string                 { return "DroidPod" }
func (p *passkeyOwner) WebAuthnDisplayName() string          { return "DroidPod" }
func (p *passkeyOwner) WebAuthnCredentials() []wa.Credential { return p.Keys }

// A registration requires the same signed-in browser at both ends. Sign-in
// starts with an empty session, and reveals no credential IDs to strangers.
type passkeyFlow struct {
	ownerSession string
	data         wa.SessionData
	expires      time.Time
	generation   uint64
}

type passkeyRequest struct {
	PairingCode string          `json:"pairing_code"`
	Flow        string          `json:"flow"`
	Credential  json.RawMessage `json:"credential"`
}

func passkeyError(w http.ResponseWriter, status int, code string) {
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": code})
}

// handlePasskey accepts only JSON POSTs from our exact HTTPS origin. No
// forwarded header, request Host, MCP token or request link selects the RP.
func (a *App) handlePasskey(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.Method != http.MethodPost {
		passkeyError(w, 405, "method_not_allowed")
		return
	}
	base, err := url.Parse(a.publicBase)
	if err != nil || base.Scheme != "https" || base.Host == "" || r.Host != base.Host ||
		r.Header.Get("Origin") != a.publicBase || len(r.Header.Values("Origin")) != 1 {
		passkeyError(w, 403, "forbidden")
		return
	}
	if a.isPaused() {
		passkeyError(w, 503, "server_paused")
		return
	}
	typ, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || typ != "application/json" {
		passkeyError(w, 415, "invalid_request")
		return
	}
	raw, err := readBody(w, r, 64<<10, a.bodyTimeout)
	var req passkeyRequest
	if err != nil || json.Unmarshal(raw, &req) != nil || a.isPaused() {
		passkeyError(w, 400, "invalid_request")
		return
	}
	op := strings.TrimPrefix(r.URL.Path, "/take/auth/")
	if op == "pair" {
		switch status, _ := a.ownerLogin(w, r, catalogForRequest(r), req.PairingCode); status {
		case 0:
			_ = json.NewEncoder(w).Encode(map[string]bool{"ok": true})
		case 429:
			passkeyError(w, status, "pairing_locked")
		case 503:
			passkeyError(w, status, "pairing_unavailable")
		default:
			passkeyError(w, status, "pairing_invalid")
		}
		return
	}
	rp, err := wa.New(&wa.Config{
		RPID: base.Hostname(), RPDisplayName: "DroidPod", RPOrigins: []string{a.publicBase},
		AuthenticatorSelection: protocol.AuthenticatorSelection{UserVerification: protocol.VerificationRequired},
		Timeouts: wa.TimeoutsConfig{
			Login:        wa.TimeoutConfig{Timeout: passkeyTTL},
			Registration: wa.TimeoutConfig{Timeout: passkeyTTL},
		},
	})
	if err != nil {
		passkeyError(w, 503, "authentication_unavailable")
		return
	}
	var session string
	if op == "register-begin" || op == "register-finish" {
		if session = a.ownerSession(r); session == "" {
			passkeyError(w, 401, "unauthorized")
			return
		}
	}
	switch op {
	case "register-begin", "login-begin":
		a.beginPasskey(w, rp, session)
	case "register-finish", "login-finish":
		a.finishPasskey(w, r, rp, session, req)
	default:
		passkeyError(w, 404, "not_found")
	}
}

func (a *App) beginPasskey(w http.ResponseWriter, rp *wa.WebAuthn, session string) {
	gen := a.authGen.Load()
	var options any
	var data *wa.SessionData
	if session != "" {
		a.mu.Lock()
		owner := a.state.Passkeys
		a.mu.Unlock()
		if owner == nil {
			owner = &passkeyOwner{Handle: make([]byte, 32)}
			_, _ = rand.Read(owner.Handle)
		}
		if len(owner.Keys) >= maxPasskeys {
			passkeyError(w, 409, "too_many_passkeys")
			return
		}
		var excluded []protocol.CredentialDescriptor
		for i := range owner.Keys {
			excluded = append(excluded, owner.Keys[i].Descriptor())
		}
		create, s, err := rp.BeginRegistration(owner, wa.WithExclusions(excluded), wa.WithResidentKeyRequirement(protocol.ResidentKeyRequirementRequired))
		if err != nil {
			passkeyError(w, 503, "authentication_unavailable")
			return
		}
		options, data = create.Response, s
	} else {
		get, s, err := rp.BeginDiscoverableLogin()
		if err != nil {
			passkeyError(w, 503, "authentication_unavailable")
			return
		}
		options, data = get.Response, s
	}
	id := randomB64(24)
	now := a.now()
	a.mu.Lock()
	if gen != a.authGen.Load() || a.isPaused() || (session != "" && !a.ownerSessionValidLocked(session)) {
		a.mu.Unlock()
		passkeyError(w, 401, "unauthorized")
		return
	}
	if a.passkeyFlows == nil {
		a.passkeyFlows = make(map[string]passkeyFlow)
	}
	// Bound unauthenticated begins without allowing them to evict an
	// enrollment already in progress on the owner's personal browser.
	var oldest string
	for k, f := range a.passkeyFlows {
		if !now.Before(f.expires) || (session != "" && f.ownerSession == session) {
			delete(a.passkeyFlows, k)
		} else if f.ownerSession == "" && (oldest == "" || f.expires.Before(a.passkeyFlows[oldest].expires)) {
			oldest = k
		}
	}
	if len(a.passkeyFlows) >= maxPasskeyFlows {
		if oldest == "" {
			a.mu.Unlock()
			passkeyError(w, 429, "too_many_requests")
			return
		}
		delete(a.passkeyFlows, oldest)
	}
	a.passkeyFlows[id] = passkeyFlow{session, *data, now.Add(passkeyTTL), gen}
	a.mu.Unlock()
	_ = json.NewEncoder(w).Encode(map[string]any{"flow": id, "publicKey": options})
}

func (a *App) finishPasskey(w http.ResponseWriter, r *http.Request, rp *wa.WebAuthn, session string, req passkeyRequest) {
	a.mu.Lock()
	flow, ok := a.passkeyFlows[req.Flow]
	delete(a.passkeyFlows, req.Flow)
	owner := a.state.Passkeys
	a.mu.Unlock()
	if !ok || flow.ownerSession != session || !a.now().Before(flow.expires) || flow.generation != a.authGen.Load() || flow.data.RelyingPartyID != rp.Config.RPID {
		passkeyError(w, 401, "authentication_failed")
		return
	}
	next := verifyPasskey(rp, flow, owner, req.Credential)
	if next == nil {
		passkeyError(w, 401, "authentication_failed")
		return
	}
	// No verifier runs under the owner gate. Recheck revocation, expiry,
	// sign-out and competing updates before committing a credential or
	// issuing a browser session. Never give a key access on a failed write.
	saved := false
	if !a.unlessRevoked(flow.generation, func() {
		a.mu.Lock()
		if a.state.Passkeys == owner && !a.isPaused() && a.now().Before(flow.expires) &&
			(session == "" || a.ownerSessionValidLocked(session)) {
			a.state.Passkeys = next
			if a.saveStateLocked() == nil {
				saved = true
			} else {
				a.state.Passkeys = owner
			}
		}
		a.mu.Unlock()
		if saved && session == "" {
			a.issueOwnerSession(w, r, "passkey")
		}
	}) || !saved {
		passkeyError(w, 401, "authentication_failed")
		return
	}
	_ = json.NewEncoder(w).Encode(map[string]bool{"ok": true})
}

func verifyPasskey(rp *wa.WebAuthn, flow passkeyFlow, owner *passkeyOwner, raw json.RawMessage) *passkeyOwner {
	if flow.ownerSession != "" {
		if owner == nil {
			owner = &passkeyOwner{Handle: flow.data.UserID}
		}
		if len(owner.Keys) >= maxPasskeys {
			return nil
		}
		parsed, err := protocol.ParseCredentialCreationResponseBytes(raw)
		if err != nil {
			return nil
		}
		key, err := rp.CreateCredential(owner, flow.data, parsed)
		if err != nil {
			return nil
		}
		for _, known := range owner.Keys {
			if bytes.Equal(known.ID, key.ID) {
				return nil
			}
		}
		// No attestation service or tracking. Keep only the record needed
		// for future sign-ins, never the original client response.
		key.Attestation = wa.CredentialAttestation{}
		keys := append([]wa.Credential(nil), owner.Keys...)
		return &passkeyOwner{owner.Handle, append(keys, *key)}
	}
	if owner == nil {
		return nil
	}
	parsed, err := protocol.ParseCredentialRequestResponseBytes(raw)
	if err != nil {
		return nil
	}
	// The library checks both the discovered user handle and the
	// credential ID against the single owner's record.
	_, key, err := rp.ValidatePasskeyLogin(func([]byte, []byte) (wa.User, error) { return owner, nil }, flow.data, parsed)
	if err != nil || key.Authenticator.CloneWarning {
		return nil
	}
	for i, known := range owner.Keys {
		if bytes.Equal(known.ID, key.ID) {
			keys := append([]wa.Credential(nil), owner.Keys...)
			keys[i] = *key
			return &passkeyOwner{owner.Handle, keys}
		}
	}
	return nil
}
