package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"
	"time"

	"github.com/fxamacker/cbor/v2"
)

const passkeyHost = "phone.example.com"
const passkeyOrigin = "https://" + passkeyHost

type passkeyAnswer struct {
	Flow      string `json:"flow"`
	PublicKey struct {
		Challenge string              `json:"challenge"`
		RPID      string              `json:"rpId"`
		RP        struct{ ID string } `json:"rp"`
		User      struct{ ID string } `json:"user"`
		Selection struct {
			UserVerification string
			ResidentKey      string
		} `json:"authenticatorSelection"`
		UserVerification string
		AllowCredentials []any
	} `json:"publicKey"`
	Cookie *http.Cookie `json:"-"`
}

func passkeyCall(t *testing.T, a *App, op string, body any, cookie *http.Cookie, want int) passkeyAnswer {
	t.Helper()
	raw, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest("POST", passkeyOrigin+"/take/auth/"+op, bytes.NewReader(raw))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Origin", passkeyOrigin)
	if cookie != nil {
		req.AddCookie(cookie)
	}
	rec := httptest.NewRecorder()
	a.ServeHTTP(rec, req)
	if rec.Code != want || rec.Header().Get("Cache-Control") != "no-store" || rec.Header().Get("Access-Control-Allow-Origin") != "" {
		t.Fatalf("%s response: %d, expected %d, cache=%q cors=%q", op, rec.Code, want, rec.Header().Get("Cache-Control"), rec.Header().Get("Access-Control-Allow-Origin"))
	}
	var out passkeyAnswer
	if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
		t.Fatal(err)
	}
	out.Cookie = ownerCookie(rec.Result())
	if out.Cookie != nil && (want != 200 || !out.Cookie.Secure || !out.Cookie.HttpOnly || out.Cookie.SameSite != http.SameSiteStrictMode) {
		t.Fatal("invalid owner cookie")
	}
	return out
}

// Simulate the browser's JSON serialization of an ES256 discoverable passkey.
// Exercise the real verifier and authenticator counter on both sides of a restart.
type testPasskey struct {
	key     *ecdsa.PrivateKey
	handle  string
	counter uint32
}

func (p *testPasskey) response(t *testing.T, opts passkeyAnswer, verified bool) map[string]any {
	t.Helper()
	create := opts.PublicKey.User.ID != ""
	typ := "webauthn.get"
	flags := byte(1)
	if verified {
		flags |= 4
	}
	if create {
		typ = "webauthn.create"
		p.handle = opts.PublicKey.User.ID
		flags |= 64
	}
	client, _ := json.Marshal(map[string]any{"type": typ, "challenge": opts.PublicKey.Challenge, "origin": passkeyOrigin})
	enc := base64.RawURLEncoding.EncodeToString
	response := map[string]string{"clientDataJSON": enc(client)}
	id := []byte("test-credential")
	hash := sha256.Sum256([]byte(passkeyHost))
	auth := append(hash[:], flags)
	auth = binary.BigEndian.AppendUint32(auth, p.counter)
	if create {
		var err error
		p.key, err = ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		pub, err := cbor.Marshal(map[int]any{1: 2, 3: -7, -1: 1, -2: p.key.X.FillBytes(make([]byte, 32)), -3: p.key.Y.FillBytes(make([]byte, 32))})
		if err != nil {
			t.Fatal(err)
		}
		auth = append(auth, make([]byte, 16)...)
		auth = binary.BigEndian.AppendUint16(auth, uint16(len(id)))
		auth = append(auth, id...)
		auth = append(auth, pub...)
		att, err := cbor.Marshal(map[string]any{"fmt": "none", "attStmt": map[string]any{}, "authData": auth})
		if err != nil {
			t.Fatal(err)
		}
		response["attestationObject"] = enc(att)
	} else {
		clientHash := sha256.Sum256(client)
		digest := sha256.Sum256(append(auth, clientHash[:]...))
		sig, err := ecdsa.SignASN1(rand.Reader, p.key, digest[:])
		if err != nil {
			t.Fatal(err)
		}
		response["userHandle"] = p.handle
		response["signature"] = enc(sig)
		response["authenticatorData"] = enc(auth)
	}
	p.counter++
	return map[string]any{"flow": opts.Flow, "credential": map[string]any{"id": enc(id), "rawId": enc(id), "type": "public-key", "response": response, "clientExtensionResults": map[string]any{}}}
}

func TestPasskeyBrowserRoundTrip(t *testing.T) {
	a, clock, _ := newTestApp(t)
	a.publicBase = passkeyOrigin
	pair := passkeyCall(t, a, "pair", map[string]string{"pairing_code": testCode}, nil, 200)
	if pair.Cookie == nil {
		t.Fatal("owner sign-in missing")
	}
	passkeyCall(t, a, "register-begin", nil, nil, 401)
	reg := passkeyCall(t, a, "register-begin", nil, pair.Cookie, 200)
	if reg.PublicKey.RP.ID != passkeyHost || reg.PublicKey.Selection.UserVerification != "required" || reg.PublicKey.Selection.ResidentKey != "required" {
		t.Fatal("registration must require a discoverable passkey with user verification, scoped to the exact host")
	}
	var phone testPasskey
	finish := phone.response(t, reg, true)
	passkeyCall(t, a, "register-finish", finish, pair.Cookie, 200)
	passkeyCall(t, a, "register-finish", finish, pair.Cookie, 401)
	a.endOwnerSessions("")
	restart := func() *App {
		app := newApp(filepath.Dir(a.statePath), "http://127.0.0.1:1/rpc", "secret")
		app.publicBase = passkeyOrigin
		app.now = clock.now
		return app
	}
	a = restart()
	begin := func() passkeyAnswer { return passkeyCall(t, a, "login-begin", nil, nil, 200) }
	opts := begin()
	if opts.PublicKey.RPID != passkeyHost || opts.PublicKey.UserVerification != "required" || len(opts.PublicKey.AllowCredentials) != 0 {
		t.Fatal("login must require user verification without disclosing credential IDs")
	}
	assertion := phone.response(t, opts, true)
	login := passkeyCall(t, a, "login-finish", assertion, nil, 200)
	if login.Cookie == nil || a.ownerSessionCount() != 1 || len(a.state.Tokens) != 0 || a.state.Passkeys.Keys[0].Authenticator.SignCount != 1 {
		t.Fatal("expected exactly an owner session and persisted counter")
	}
	passkeyCall(t, a, "login-finish", assertion, nil, 401)
	passkeyCall(t, a, "login-finish", phone.response(t, begin(), false), nil, 401)
	expired := phone.response(t, begin(), true)
	clock.t = clock.t.Add(passkeyTTL)
	passkeyCall(t, a, "login-finish", expired, nil, 401)
	pending := phone.response(t, begin(), true)
	a.state.TakeBlocked = true
	if _, _, err := a.revokeAll(); err != nil {
		t.Fatal(err)
	}
	passkeyCall(t, a, "login-finish", pending, nil, 401)
	if a.state.Passkeys != nil || a.ownerSessionCount() != 0 || len(a.passkeyFlows) != 0 {
		t.Fatal("revoke missed passkey state")
	}
	a = restart()
	if !a.state.TakeBlocked {
		t.Fatal("revoke or restart released the owner's hold")
	}
	passkeyCall(t, a, "login-finish", phone.response(t, begin(), true), nil, 401)
}

func TestPasskeyEnrollmentLimits(t *testing.T) {
	a, _, _ := newTestApp(t)
	a.publicBase = passkeyOrigin
	pair := func() *http.Cookie {
		return passkeyCall(t, a, "pair", map[string]string{"pairing_code": testCode}, nil, 200).Cookie
	}
	aCookie, bCookie := pair(), pair()
	begin := func() passkeyAnswer { return passkeyCall(t, a, "register-begin", nil, aCookie, 200) }
	var phone testPasskey
	passkeyCall(t, a, "register-finish", phone.response(t, begin(), true), bCookie, 401)
	passkeyCall(t, a, "register-finish", phone.response(t, begin(), false), aCookie, 401)
	reg := begin()
	for i := 0; i <= maxPasskeyFlows; i++ {
		passkeyCall(t, a, "login-begin", nil, nil, 200)
	}
	if len(a.passkeyFlows) > maxPasskeyFlows || a.passkeyFlows[reg.Flow].ownerSession == "" {
		t.Fatal("pending enrollments must be preserved in a bounded set")
	}
	a.stateReadOnly = true
	passkeyCall(t, a, "register-finish", phone.response(t, reg, true), aCookie, 401)
	if a.state.Passkeys != nil {
		t.Fatal("non-durable enrollment accepted")
	}
	a.stateReadOnly = false
	a.setPaused(true)
	passkeyCall(t, a, "register-begin", nil, aCookie, 503)
	a.setPaused(false)
	for i := 1; i <= pairingFreeAttempts; i++ {
		want := 401
		if i == pairingFreeAttempts {
			want = 429
		}
		passkeyCall(t, a, "pair", map[string]string{"pairing_code": "111111"}, nil, want)
	}
	passkeyCall(t, a, "pair", map[string]string{"pairing_code": testCode}, nil, 429)
}

func TestPasskeyRequiresSameOrigin(t *testing.T) {
	a, _, _ := newTestApp(t)
	a.publicBase = passkeyOrigin
	for _, test := range []struct {
		method, host, origin, typ string
		want                      int
	}{
		{"GET", passkeyHost, passkeyOrigin, "application/json", 405},
		{"POST", passkeyHost, "", "application/json", 403},
		{"POST", passkeyHost, "https://example.com", "application/json", 403},
		{"POST", "another.example.com", passkeyOrigin, "application/json", 403},
		{"POST", passkeyHost, passkeyOrigin, "text/plain", 415},
	} {
		req := httptest.NewRequest(test.method, "https://"+test.host+"/take/auth/login-begin", bytes.NewBufferString("{}"))
		req.Header.Set("Origin", test.origin)
		req.Header.Set("Content-Type", test.typ)
		rec := httptest.NewRecorder()
		a.ServeHTTP(rec, req)
		if rec.Code != test.want || len(a.passkeyFlows) != 0 {
			t.Errorf("%+v got %d", test, rec.Code)
		}
	}
}

func TestTakeSignInLastsThirtyDays(t *testing.T) {
	a, clock, _ := newTestApp(t)
	a.publicBase = passkeyOrigin
	pair := passkeyCall(t, a, "pair", map[string]string{"pairing_code": testCode}, nil, 200)
	reg := passkeyCall(t, a, "register-begin", nil, pair.Cookie, 200)
	var phone testPasskey
	passkeyCall(t, a, "register-finish", phone.response(t, reg, true), pair.Cookie, 200)
	login := passkeyCall(t, a, "login-begin", nil, nil, 200)
	signedIn := passkeyCall(t, a, "login-finish", phone.response(t, login, true), nil, 200)

	const ttl = 30 * 24 * time.Hour
	start := clock.t
	for method, cookie := range map[string]*http.Cookie{"pair": pair.Cookie, "passkey": signedIn.Cookie} {
		if cookie == nil || cookie.MaxAge != int(ttl/time.Second) {
			t.Fatalf("%s did not set a 30-day browser cookie", method)
		}
		req := httptest.NewRequest("POST", passkeyOrigin+"/take/api/status", nil)
		req.AddCookie(cookie)
		clock.t = start.Add(ttl - time.Millisecond)
		if a.ownerSession(req) == "" {
			t.Fatalf("%s session expired early", method)
		}
		clock.t = start.Add(ttl)
		if a.ownerSession(req) != "" {
			t.Fatalf("%s session outlived its original 30 days", method)
		}
	}
}
