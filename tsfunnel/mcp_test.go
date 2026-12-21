package main

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

type bridgeRequest struct {
	ScriptEpoch *int64         `json:"script_epoch,omitempty"`
	Action      string         `json:"action"`
	Params      map[string]any `json:"params"`
	DeadlineMs  int            `json:"deadline_ms"`
	CallerName  string         `json:"caller_name,omitempty"`
	CallerID    string         `json:"caller_id,omitempty"`
	LeaseTTLMs  int64          `json:"lease_ttl_ms,omitempty"`
}

// linkedBridge serves h as the phone bridge behind the local link, the way
// the Android app does: h sees the request tsfunnel meant and its answer is
// sealed on the way back.
func linkedBridge(secret string, h http.HandlerFunc) *httptest.Server {
	return httptest.NewServer(newLocalLink(secret).handler(h))
}

// rawBridge is a bridge that proves it holds the link secret and then
// answers the sealed request with h, unsealed, however h likes.
func rawBridge(secret string, h http.HandlerFunc) *httptest.Server {
	link := newLocalLink(secret)
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == linkHelloPath {
			link.accept(w, r)
			return
		}
		h(w, r)
	}))
}

// newBridgeApp returns an App whose phone bridge is the given handler. The
// handler's return value becomes the RPC result.
func newBridgeApp(t *testing.T, handle func(req bridgeRequest) any) *App {
	t.Helper()
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		var req bridgeRequest
		body, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(body, &req)
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "result": handle(req)})
	})
	t.Cleanup(bridge.Close)
	return newApp(t.TempDir(), bridge.URL, "secret")
}

// callTool runs tools/call and returns the result's text blocks and isError.
func callTool(t *testing.T, app *App, ctx context.Context, name string, args map[string]any) (string, bool) {
	t.Helper()
	resp := app.handleRPC(ctx, map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": name, "arguments": args},
	})
	result, ok := resp["result"].(map[string]any)
	if !ok {
		t.Fatalf("%s: no result in %v", name, resp)
	}
	isError, _ := result["isError"].(bool)
	var texts []string
	for _, c := range result["content"].([]map[string]any) {
		if c["type"] == "text" {
			texts = append(texts, c["text"].(string))
		}
	}
	return strings.Join(texts, "\n"), isError
}

func decode(t *testing.T, text string) map[string]any {
	t.Helper()
	var m map[string]any
	if err := json.Unmarshal([]byte(text), &m); err != nil {
		t.Fatalf("result is not JSON: %v\n%s", err, text)
	}
	return m
}

func TestToolsListCoversAllTools(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	tools := resp["result"].(map[string]any)["tools"].([]map[string]any)

	listed := map[string]bool{}
	for _, tool := range tools {
		name, _ := tool["name"].(string)
		listed[name] = true
		if _, ok := toolActions[name]; !ok {
			t.Errorf("tool %q is listed but cannot be called", name)
		}
		if desc, _ := tool["description"].(string); desc == "" {
			t.Errorf("tool %q has no description", name)
		}
		if s, _ := tool["inputSchema"].(map[string]any); s["type"] != "object" {
			t.Errorf("tool %q has no object input schema", name)
		}
	}
	if len(tools) != len(toolActions) || len(listed) != len(toolActions) {
		t.Fatalf("got %d tools (%d distinct), want %d", len(tools), len(listed), len(toolActions))
	}
	for name := range toolActions {
		if !listed[name] {
			t.Errorf("tool %q can be called but is not listed", name)
		}
	}
	for _, name := range []string{"phone_clipboard", "phone_wait", "phone_open_url", "phone_release", "phone_read_list", "phone_drag", "phone_pinch", "phone_key", "phone_script", "phone_run_script", "phone_scripts"} {
		if !listed[name] {
			t.Errorf("new tool %q is missing", name)
		}
	}
}

func TestNewToolsReachTheirBridgeActions(t *testing.T) {
	var got []bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		got = append(got, req)
		return map[string]any{"matched": true}
	})
	callTool(t, app, context.Background(), "phone_wait", map[string]any{"text": "Open", "exact": true})
	callTool(t, app, context.Background(), "phone_open_url", map[string]any{"url": "https://example.com"})
	if len(got) != 2 || got[0].Action != "wait" || got[1].Action != "open_url" {
		t.Fatalf("bridge requests = %+v, want [wait open_url]", got)
	}
	if got[0].Params["exact"] != true {
		t.Errorf("phone_wait exact was not forwarded: %v", got[0].Params)
	}
}

func TestExactSchemaExposedOnWaitAndScroll(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "tools/list"})
	tools := resp["result"].(map[string]any)["tools"].([]map[string]any)
	found := map[string]bool{}
	for _, tool := range tools {
		name, _ := tool["name"].(string)
		if name == "phone_wait" || name == "phone_scroll" {
			props := tool["inputSchema"].(map[string]any)["properties"].(map[string]any)
			p, ok := props["exact"].(map[string]any)
			if !ok || p["type"] != "boolean" {
				t.Errorf("%s missing boolean exact property: %v", name, props["exact"])
			}
			found[name] = true
		}
	}
	if len(found) != 2 {
		t.Fatalf("checked %v, want phone_wait and phone_scroll", found)
	}
}

func TestStatusIssuesPassThroughCompact(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"battery_optimization_ignored": false,
			"post_notifications_granted":   true,
			"issues": []any{
				map[string]any{"code": "battery_optimization_active", "user_action": "Set battery to Unrestricted."},
			},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_status", nil)
	if isError {
		t.Fatalf("phone_status with issues should not be a tool error: %s", text)
	}
	m := decode(t, text)
	if m["battery_optimization_ignored"] != false || m["post_notifications_granted"] != true {
		t.Errorf("diagnostic booleans missing: %s", text)
	}
	issues, _ := m["issues"].([]any)
	if len(issues) != 1 || issues[0].(map[string]any)["code"] != "battery_optimization_active" {
		t.Errorf("issues not preserved: %s", text)
	}
}

// Each source may be the only one the client has cached when the phone goes offline.
func checkConnectionHelp(t *testing.T, source, text string) {
	t.Helper()
	for _, label := range []string{"Settings → Network → Connection diagnostics", "Check Public Funnel", "Copy diagnostics"} {
		if !strings.Contains(text, label) {
			t.Errorf("%s is missing the phone-side step %q", source, label)
		}
	}
}

func TestInitializeCarriesInstructions(t *testing.T) {
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "initialize",
		"params": map[string]any{"protocolVersion": "2025-06-18"},
	})
	result := resp["result"].(map[string]any)
	instructions, _ := result["instructions"].(string)
	if instructions == "" {
		t.Fatal("initialize has no instructions")
	}
	checkConnectionHelp(t, "initialize", instructions)
	if n := len(strings.Fields(instructions)); n > 150 {
		t.Errorf("instructions are %d words, want at most 150", n)
	}
	for _, want := range []string{"`sent`", "`not_sent`", "`unknown`", "return_tree", "phone_wait", "stale_node", "phone_reply_notification", "operation_id"} {
		if !strings.Contains(instructions, want) {
			t.Errorf("instructions do not mention %s", want)
		}
	}
	if result["protocolVersion"] != "2025-06-18" {
		t.Errorf("protocolVersion = %v, want the client's", result["protocolVersion"])
	}
}

// A request that never reached the phone is not_sent; once it may have, the
// outcome is unknown.
func TestTransportErrorsMapToOutcomes(t *testing.T) {
	refused := func(t *testing.T) *App {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		addr := ln.Addr().String()
		ln.Close() // nothing listens here any more
		return newApp(t.TempDir(), "http://"+addr+"/rpc", "secret")
	}
	hanging := func(t *testing.T) *App {
		release := make(chan struct{})
		bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			select {
			case <-release:
			case <-r.Context().Done():
			}
		})
		t.Cleanup(func() { close(release); bridge.Close() })
		app := newApp(t.TempDir(), bridge.URL, "secret")
		app.httpClient = &http.Client{Timeout: 150 * time.Millisecond}
		return app
	}
	dropping := func(t *testing.T) *App {
		bridge := rawBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			_, _ = io.ReadAll(r.Body)
			conn, _, err := w.(http.Hijacker).Hijack()
			if err == nil {
				conn.Close() // read the request, then hang up without answering
			}
		})
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}
	garbled := func(t *testing.T) *App {
		bridge := rawBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte("<html>not json"))
		})
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}
	notJSON := func(t *testing.T) *App {
		bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte("<html>not json"))
		})
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}
	// Another app that took the bridge's port answers everything with 200.
	impostor := func(t *testing.T) *App {
		bridge := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			body, _ := io.ReadAll(r.Body)
			if r.URL.Path != linkHelloPath || len(body) != 0 {
				t.Errorf("an unverified listener was sent %s with a %d-byte body", r.URL.Path, len(body))
			}
			_, _ = w.Write([]byte(`{"ok":true,"result":{"code":"000000"}}`))
		}))
		t.Cleanup(bridge.Close)
		return newApp(t.TempDir(), bridge.URL, "secret")
	}

	cases := []struct {
		name    string
		app     func(*testing.T) *App
		outcome string
		code    string
	}{
		{"connection refused", refused, outcomeNotSent, "bridge_unreachable"},
		{"timeout", hanging, outcomeUnknown, "bridge_timeout"},
		{"connection dropped", dropping, outcomeUnknown, "bridge_interrupted"},
		{"unsealed answer", garbled, outcomeUnknown, "bridge_bad_response"},
		{"sealed answer that is not JSON", notJSON, outcomeUnknown, "bridge_bad_response"},
		{"listener without the link secret", impostor, outcomeNotSent, "bridge_unverified"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			text, isError := callTool(t, tc.app(t), context.Background(), "phone_click", map[string]any{"text": "OK"})
			m := decode(t, text)
			if !isError {
				t.Error("a transport failure must be a tool error")
			}
			if m["outcome"] != tc.outcome || m["error_code"] != tc.code {
				t.Errorf("got outcome=%v error_code=%v, want %s / %s\n%s", m["outcome"], m["error_code"], tc.outcome, tc.code, text)
			}
			if hint, _ := m["hint"].(string); hint == "" {
				t.Error("a transport failure should say what to do next")
			}
		})
	}

	t.Run("request cancelled", func(t *testing.T) {
		app := hanging(t)
		app.httpClient = &http.Client{Timeout: 5 * time.Second}
		ctx, cancel := context.WithCancel(context.Background())
		time.AfterFunc(100*time.Millisecond, cancel)
		text, _ := callTool(t, app, ctx, "phone_type", map[string]any{"text": "hi"})
		m := decode(t, text)
		if m["outcome"] != outcomeUnknown || m["error_code"] != "request_cancelled" {
			t.Errorf("got outcome=%v error_code=%v, want unknown / request_cancelled", m["outcome"], m["error_code"])
		}
	})

	t.Run("read-only tool has no outcome", func(t *testing.T) {
		text, isError := callTool(t, refused(t), context.Background(), "phone_get_tree", nil)
		m := decode(t, text)
		if !isError || m["error_code"] != "bridge_unreachable" {
			t.Errorf("got isError=%v error_code=%v", isError, m["error_code"])
		}
		if _, has := m["outcome"]; has {
			t.Errorf("a read-only tool delivers nothing, so it has no outcome: %s", text)
		}
	})
}

// A bridge that holds a different secret cannot prove itself, so the request
// is never sent to it.
func TestBridgeWithAnotherSecretIsNotSent(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		t.Error("the request reached a bridge that did not prove the secret")
	})
	defer bridge.Close()
	app := newApp(t.TempDir(), bridge.URL, "wrong-secret")

	text, isError := callTool(t, app, context.Background(), "phone_scroll", nil)
	m := decode(t, text)
	if !isError || m["outcome"] != outcomeNotSent || m["error_code"] != "bridge_unverified" {
		t.Fatalf("got isError=%v %s", isError, text)
	}
}

// The bridge answers ok:false only for requests it refused to run.
func TestBridgeRefusalIsNotSent(t *testing.T) {
	bridge := linkedBridge("secret", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = w.Write([]byte(`{"ok":false,"error":"unknown action"}`))
	})
	defer bridge.Close()
	app := newApp(t.TempDir(), bridge.URL, "secret")

	text, isError := callTool(t, app, context.Background(), "phone_scroll", nil)
	m := decode(t, text)
	if !isError || m["outcome"] != outcomeNotSent || m["error_code"] != "bridge_error" {
		t.Fatalf("got isError=%v %s", isError, text)
	}
}

func TestBridgeGetsDeadlineInsideHTTPTimeout(t *testing.T) {
	var seen bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		seen = req
		return map[string]any{}
	})
	callTool(t, app, context.Background(), "phone_scroll", map[string]any{"until_text": "About phone"})

	if seen.DeadlineMs != phoneBudgetMs {
		t.Errorf("deadline_ms = %d, want %d", seen.DeadlineMs, phoneBudgetMs)
	}
	if seen.Params["until_text"] != "About phone" {
		t.Errorf("arguments were not forwarded: %v", seen.Params)
	}
	want := time.Duration(phoneBudgetMs+5000) * time.Millisecond
	if app.httpClient.Timeout != want {
		t.Errorf("HTTP timeout = %v, want %v (5s past the phone's budget)", app.httpClient.Timeout, want)
	}
}

func TestResultsAreCompactAndVerdictFirst(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"value":         "naïve ☕ <b>&</b>",
			"value_matches": true,
			"outcome":       "sent",
			"method":        "set_text",
			"nested":        map[string]any{"a": []int{1, 2}},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_type", map[string]any{"text": "x"})
	if isError {
		t.Error("a sent result is not an error")
	}
	if strings.ContainsAny(text, "\n\t") || strings.Contains(text, ": ") || strings.Contains(text, ", ") {
		t.Errorf("result is not compact: %q", text)
	}
	if !strings.HasPrefix(text, `{"outcome":"sent",`) {
		t.Errorf("outcome should come first: %s", text)
	}
	if !strings.Contains(text, "naïve ☕ <b>&</b>") {
		t.Errorf("text should not be escaped: %s", text)
	}
	if m := decode(t, text); m["method"] != "set_text" {
		t.Errorf("fields were lost: %s", text)
	}
}

func screenFixture(format string) map[string]any {
	sc := map[string]any{
		"format":      format,
		"package":     "com.android.settings",
		"screen_on":   true,
		"is_locked":   false,
		"ime_visible": false,
		"truncated":   false,
		"node_count":  2,
		"windows": []any{
			map[string]any{"type": "app", "package": "com.android.settings", "title": "Settings", "bounds": []int{0, 0, 1080, 2400}, "active": true},
			map[string]any{"type": "system", "package": "com.android.systemui", "bounds": []int{0, 0, 1080, 90}},
		},
	}
	if format == "json" {
		sc["nodes"] = []any{map[string]any{"node_id": 7001, "class": "TextView", "text": "Wi-Fi", "bounds": []int{0, 300, 1080, 450}}}
	} else {
		sc["tree"] = "[7001] LinearLayout \"Wi-Fi | Home\" click [0,300,1080,450]\n[7002] RecyclerView #list scroll [0,200,1080,2400]"
	}
	return sc
}

func TestCompactScreenIsLinePerNode(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action == "get_tree" {
			return map[string]any{"screen": screenFixture("compact")}
		}
		return map[string]any{"outcome": "sent", "window_changed": true, "app_changed": false, "screen": screenFixture("compact")}
	})

	tree, _ := callTool(t, app, context.Background(), "phone_get_tree", nil)
	lines := strings.Split(tree, "\n")
	want := []string{
		"screen: package=com.android.settings screen_on=true is_locked=false ime_visible=false truncated=false nodes=2",
		`windows: app com.android.settings "Settings" [0,0,1080,2400] active | system com.android.systemui [0,0,1080,90]`,
		`[7001] LinearLayout "Wi-Fi | Home" click [0,300,1080,450]`,
		"[7002] RecyclerView #list scroll [0,200,1080,2400]",
	}
	if len(lines) != len(want) {
		t.Fatalf("got %d lines, want %d:\n%s", len(lines), len(want), tree)
	}
	for i := range want {
		if lines[i] != want[i] {
			t.Errorf("line %d:\n got %s\nwant %s", i, lines[i], want[i])
		}
	}

	// An input tool leads with its verdict, then the same screen block.
	click, _ := callTool(t, app, context.Background(), "phone_click", map[string]any{"text": "Wi-Fi"})
	clickLines := strings.Split(click, "\n")
	if clickLines[0] != `{"outcome":"sent","app_changed":false,"window_changed":true}` {
		t.Errorf("verdict line = %s", clickLines[0])
	}
	if strings.Join(clickLines[1:], "\n") != tree {
		t.Errorf("screen block differs from phone_get_tree:\n%s", click)
	}
}

func TestJSONScreenStaysJSON(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"screen": screenFixture("json")}
	})
	text, _ := callTool(t, app, context.Background(), "phone_get_tree", map[string]any{"format": "json"})
	if strings.Contains(text, "\n") {
		t.Errorf("JSON tree should be one compact line: %q", text)
	}
	screen, _ := decode(t, text)["screen"].(map[string]any)
	nodes, _ := screen["nodes"].([]any)
	if len(nodes) != 1 || nodes[0].(map[string]any)["node_id"] != float64(7001) {
		t.Fatalf("nodes were not passed through: %s", text)
	}
}

func TestStructuredRejectionIsErrorWithHint(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"outcome":    "not_sent",
			"error_code": "ambiguous_selector",
			"error":      "2 targets match; refusing to guess.",
			"candidates": []any{
				map[string]any{"node_id": 8003, "text": "OK"},
				map[string]any{"node_id": 8009, "text": "OK"},
			},
			"screen": screenFixture("compact"),
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_click", map[string]any{"text": "OK"})
	if !isError {
		t.Error("a rejection must be a tool error")
	}
	head, screen, _ := strings.Cut(text, "\n")
	m := decode(t, head)
	if m["outcome"] != outcomeNotSent || m["error_code"] != "ambiguous_selector" {
		t.Errorf("verdict lost: %s", head)
	}
	if hint, _ := m["hint"].(string); !strings.Contains(hint, "candidates") {
		t.Errorf("hint should point at the candidates, got %q", hint)
	}
	if c, _ := m["candidates"].([]any); len(c) != 2 {
		t.Errorf("candidates lost: %s", head)
	}
	if !strings.HasPrefix(screen, "screen: package=com.android.settings") {
		t.Errorf("fresh screen should follow the verdict:\n%s", text)
	}

	// An unknown outcome always tells the agent to look before retrying.
	unknown := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"outcome": "unknown", "error_code": "gesture_cancelled", "error": "cancelled"}
	})
	text, _ = callTool(t, unknown, context.Background(), "phone_scroll", nil)
	if hint, _ := decode(t, text)["hint"].(string); hint != unknownHint {
		t.Errorf("unknown outcome hint = %q", hint)
	}
}

func TestScreenshotKeepsImageAndCompactMeta(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"mime_type": "image/jpeg", "base64": "QUJD",
			"screen_width": 1080, "screen_height": 2400, "image_width": 540, "image_height": 1200,
		}
	})
	resp := app.handleRPC(context.Background(), map[string]any{
		"jsonrpc": "2.0", "id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_screenshot"},
	})
	content := resp["result"].(map[string]any)["content"].([]map[string]any)
	if len(content) != 2 || content[0]["type"] != "image" || content[0]["data"] != "QUJD" {
		t.Fatalf("unexpected content: %v", content)
	}
	meta, _ := content[1]["text"].(string)
	if strings.Contains(meta, "\n") || decode(t, meta)["screen_width"] != float64(1080) {
		t.Errorf("meta should be compact JSON with the screen size: %q", meta)
	}
}

func TestGuardRefusalsCarryHints(t *testing.T) {
	for code, want := range map[string]string{
		"blocked_app":          "Sensitive App Guard",
		"blocked_notification": "phone_get_tree still reads this screen",
		"protected_ui":         "pairing code is never included",
		"paused":               "Resume",
	} {
		app := newBridgeApp(t, func(req bridgeRequest) any {
			return map[string]any{"outcome": "not_sent", "error_code": code, "error": "refused"}
		})
		for _, tc := range []struct {
			tool string
			args map[string]any
		}{
			{"phone_get_tree", nil},
			{"phone_open_app", map[string]any{"app": "com.x8bit.bitwarden"}},
		} {
			text, isError := callTool(t, app, context.Background(), tc.tool, tc.args)
			m := decode(t, text)
			if !isError || m["outcome"] != outcomeNotSent || m["error_code"] != code {
				t.Errorf("%s / %s: got isError=%v %s", tc.tool, code, isError, text)
			}
			if hint, _ := m["hint"].(string); !strings.Contains(hint, want) {
				t.Errorf("%s / %s: hint %q should mention %q", tc.tool, code, hint, want)
			}
		}
	}
}

// A lock screen that needs no PIN is for the agent to open, any other for the
// user; the phone says which it is.
func TestDeviceLockedHintFollowsTheCredential(t *testing.T) {
	for _, tc := range []struct {
		required any
		want     string
	}{
		{false, "action \"wake\""},
		{true, "Ask the user to unlock"},
		{nil, "Ask the user to unlock"},
	} {
		app := newBridgeApp(t, func(req bridgeRequest) any {
			m := map[string]any{"outcome": "not_sent", "error_code": "device_locked", "error": "refused"}
			if tc.required != nil {
				m["credential_required"] = tc.required
			}
			return m
		})
		text, _ := callTool(t, app, context.Background(), "phone_click", map[string]any{"text": "OK"})
		if hint, _ := decode(t, text)["hint"].(string); !strings.Contains(hint, tc.want) {
			t.Errorf("credential_required=%v: hint %q should mention %q", tc.required, hint, tc.want)
		}
	}
}

func TestLockReachesThePhone(t *testing.T) {
	var got string
	app := newBridgeApp(t, func(req bridgeRequest) any {
		got, _ = req.Params["action"].(string)
		return map[string]any{"outcome": "sent", "action": "lock", "screen_on": false, "is_locked": true, "credential_required": true}
	})
	text, isError := callTool(t, app, context.Background(), "phone_global_action", map[string]any{"action": "lock"})
	if m := decode(t, text); isError || got != "lock" || m["credential_required"] != true {
		t.Fatalf("isError=%v action=%q: %s", isError, got, text)
	}
}

// A tree that had a protected app's notification cut out of it says so, since
// the rows around the gap would otherwise look like the whole screen.
func TestHiddenProtectedContentIsExplained(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"screen": map[string]any{
				"format": "compact", "package": "com.android.chrome", "tree_package": "com.android.systemui",
				"screen_on": true, "is_locked": false, "ime_visible": false, "truncated": false,
				"node_count": 1, "hidden_protected": 2, "tree": "[7001] Button \"Clear all\"",
			},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_get_tree", map[string]any{})
	if isError {
		t.Fatalf("a tree with rows left out is still a tree: %s", text)
	}
	if !strings.Contains(text, "hidden_protected=2") || !strings.Contains(text, "note: "+hiddenProtectedNote) {
		t.Errorf("the gap is not explained:\n%s", text)
	}
	if !strings.Contains(text, "Clear all") {
		t.Errorf("the rest of the tree is missing:\n%s", text)
	}
}

// An input that lands in a protected app is still "sent", but the screen it
// led to comes back hidden, with a note saying why.
func TestBlockedScreenIsExplained(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{
			"outcome": "sent",
			"screen": map[string]any{
				"format": "compact", "package": "com.x8bit.bitwarden", "screen_on": true, "is_locked": false,
				"ime_visible": false, "truncated": false, "node_count": 0, "error": "blocked_app", "tree": "",
			},
		}
	})
	text, isError := callTool(t, app, context.Background(), "phone_click", map[string]any{"text": "Bitwarden"})
	if isError {
		t.Errorf("the click itself was delivered: %s", text)
	}
	if !strings.Contains(text, "error=blocked_app") || !strings.Contains(text, "note: "+blockedScreenNote) {
		t.Errorf("hidden screen is not explained:\n%s", text)
	}
}

func TestServerVersion(t *testing.T) {
	if !regexp.MustCompile(`^\d+\.\d+\.\d+$`).MatchString(serverVersion) {
		t.Fatalf("serverVersion = %q, want X.Y.Z semver", serverVersion)
	}
	app := newApp(t.TempDir(), "http://127.0.0.1:1/rpc", "secret")
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 1, "method": "initialize"})
	info := resp["result"].(map[string]any)["serverInfo"].(map[string]any)
	if info["name"] != "droidpod" || info["version"] != serverVersion {
		t.Errorf("serverInfo = %v, want droidpod %s", info, serverVersion)
	}

	manifest, err := os.ReadFile(filepath.Join("..", "android-app", "AndroidManifest.xml"))
	if err != nil {
		t.Fatalf("read AndroidManifest.xml: %v", err)
	}
	m := regexp.MustCompile(`android:versionName="([^"]+)"`).FindSubmatch(manifest)
	var manifestVersion string
	if len(m) == 2 {
		manifestVersion = string(m[1])
	}
	if manifestVersion != serverVersion {
		t.Errorf("AndroidManifest.xml versionName = %q, want %s", manifestVersion, serverVersion)
	}

	rawRegistry, err := os.ReadFile(filepath.Join("..", "server.json"))
	if err != nil {
		t.Fatalf("read server.json: %v", err)
	}
	var registry struct {
		Version string `json:"version"`
	}
	if err := json.Unmarshal(rawRegistry, &registry); err != nil {
		t.Fatalf("parse server.json: %v", err)
	}
	if registry.Version != serverVersion {
		t.Errorf("server.json version = %q, want %s", registry.Version, serverVersion)
	}
}

// A JSON-RPC notification (no "id", or any "notifications/..." method) gets
// no answer at all, so the HTTP layer replies 202 with an empty body. An
// error with "id": null breaks strict MCP clients.
func TestNotificationsGetNoAnswer(t *testing.T) {
	called := false
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called = true
		return map[string]any{"ok": true}
	})
	for _, msg := range []map[string]any{
		{"jsonrpc": "2.0", "method": "notifications/roots/list_changed"},
		{"jsonrpc": "2.0", "method": "notifications/initialized"},
		{"jsonrpc": "2.0", "method": "notifications/cancelled", "params": map[string]any{"requestId": 3}},
		{"jsonrpc": "2.0", "method": "notifications/progress", "id": nil},
		{"jsonrpc": "2.0", "method": "something/unknown"},
		{"jsonrpc": "2.0", "method": "tools/call", "params": map[string]any{"name": "phone_status"}},
	} {
		if resp := app.handleRPC(context.Background(), msg); resp != nil {
			t.Errorf("%v: answered %v, want no answer", msg["method"], resp)
		}
	}
	if called {
		t.Error("a tools/call sent as a notification reached the phone")
	}
	// A request with an id still gets its error.
	resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 7, "method": "something/unknown"})
	if resp == nil || resp["error"] == nil || resp["id"] != 7 {
		t.Errorf("unknown method with an id: %v, want a -32601 error", resp)
	}
}

// A message with no method is no notification: it is answered -32600. An
// MCP notification sent with an id is a request and gets an empty result.
func TestRPCValidationIsSeparateFromNotifications(t *testing.T) {
	called := false
	app := newBridgeApp(t, func(req bridgeRequest) any {
		called = true
		return map[string]any{"ok": true}
	})
	rpcCode := func(resp map[string]any) any {
		e, _ := resp["error"].(map[string]any)
		return e["code"]
	}
	for _, msg := range []map[string]any{
		{},
		{"jsonrpc": "2.0"},
		{"jsonrpc": "1.0", "method": "ping"},
		{"jsonrpc": "1.0", "id": 1, "method": "ping"},
		{"jsonrpc": "2.0", "id": 3},
		{"jsonrpc": "2.0", "id": 4, "method": ""},
		{"jsonrpc": "2.0", "id": 5, "method": 12},
		{"jsonrpc": "2.0", "id": map[string]any{"x": 1}, "method": "ping"},
	} {
		if isNotification(msg) {
			t.Errorf("%v counted as a notification", msg)
		}
		resp := app.handleRPC(context.Background(), msg)
		if resp == nil || rpcCode(resp) != -32600 {
			t.Errorf("%v: answered %v, want -32600", msg, resp)
		}
	}
	if resp := app.handleRPC(context.Background(), map[string]any{}); resp["id"] != nil {
		t.Errorf("{} answered with id %v, want null", resp["id"])
	}
	if resp := app.handleRPC(context.Background(), map[string]any{"jsonrpc": "2.0", "id": 3}); resp["id"] != 3 {
		t.Errorf("request without a method answered with id %v, want 3", resp["id"])
	}

	withID := map[string]any{"jsonrpc": "2.0", "id": 9, "method": "notifications/roots/list_changed"}
	if isNotification(withID) {
		t.Error("a notifications/* method with an id counted as a notification")
	}
	resp := app.handleRPC(context.Background(), withID)
	if resp == nil || resp["id"] != 9 || resp["error"] != nil {
		t.Errorf("notifications/* with an id: %v, want an empty result", resp)
	}
	if r, ok := resp["result"].(map[string]any); !ok || len(r) != 0 {
		t.Errorf("result = %v, want {}", resp["result"])
	}

	plain := map[string]any{"jsonrpc": "2.0", "method": "notifications/roots/list_changed"}
	if !isNotification(plain) || app.handleRPC(context.Background(), plain) != nil {
		t.Error("a notification without an id was answered")
	}
	if called {
		t.Error("an invalid request or a notification reached the phone")
	}
}

func TestScreenshotGrid(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action != "screenshot" || req.Params["grid"] != true {
			t.Errorf("missing grid: %v", req)
		}
		return map[string]any{"base64": "QUJD", "image_width": 540, "grid": true, "grid_step": 50}
	})
	resp := app.handleRPC(context.Background(), map[string]any{"id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_screenshot", "arguments": map[string]any{"grid": true}}})
	content := resp["result"].(map[string]any)["content"].([]map[string]any)
	meta := decode(t, content[1]["text"].(string))
	if content[0]["data"] != "QUJD" || meta["grid"] != true || meta["grid_step"] != float64(50) {
		t.Fatalf("grid result: %v", content)
	}
}

// The file_id is part of the text block, next to screenshot_id: the JPEG itself never carries it.
func TestScreenshotFileIdMetadata(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Action != "screenshot" {
			t.Errorf("unexpected action: %v", req)
		}
		if v, ok := req.Params["save_to_gallery"]; ok {
			t.Errorf("save_to_gallery must not be sent any more: %v", v)
		}
		return map[string]any{"base64": "QUJD", "image_width": 540, "screenshot_id": "shot-1",
			"file_id": "file_abcdefghijklmnopqrstuvwxyz012345", "file_id_ttl_seconds": 300}
	})
	resp := app.handleRPC(context.Background(), map[string]any{"id": 1, "method": "tools/call",
		"params": map[string]any{"name": "phone_screenshot"}})
	content := resp["result"].(map[string]any)["content"].([]map[string]any)
	meta := decode(t, content[1]["text"].(string))
	if meta["file_id"] != "file_abcdefghijklmnopqrstuvwxyz012345" || meta["file_id_ttl_seconds"] != float64(300) ||
		meta["screenshot_id"] != "shot-1" {
		t.Fatalf("file_id metadata: %v", meta)
	}
	if _, has := meta["gallery"]; has {
		t.Errorf("gallery must not be in the capture metadata: %v", meta)
	}
	if note, _ := meta["note"].(string); !strings.Contains(note, "phone_files") {
		t.Errorf("note does not mention phone_files: %q", note)
	}

	// Without a usable handle (best-effort issuing failed) the capture simply has none.
	plain := newBridgeApp(t, func(req bridgeRequest) any {
		return map[string]any{"base64": "QUJD", "screenshot_id": "shot-2"}
	})
	resp = plain.handleRPC(context.Background(), map[string]any{"id": 2, "method": "tools/call",
		"params": map[string]any{"name": "phone_screenshot"}})
	content = resp["result"].(map[string]any)["content"].([]map[string]any)
	meta = decode(t, content[1]["text"].(string))
	if _, has := meta["file_id"]; has {
		t.Fatalf("a capture without a handle must not report one: %v", meta)
	}
	if note, _ := meta["note"].(string); strings.Contains(note, "phone_files") {
		t.Errorf("note mentions phone_files without a file_id: %q", note)
	}
}

func TestPhoneFilesCopyReachesTheBridge(t *testing.T) {
	var got bridgeRequest
	app := newBridgeApp(t, func(req bridgeRequest) any {
		got = req
		return map[string]any{"outcome": outcomeSent, "destination": "gallery",
			"file_name": "droidpod-20261218-223638.jpg",
			"path":      "Pictures/DroidPod/droidpod-20261218-223638.jpg",
			"uri":       "content://media/external/images/media/51", "size_bytes": 33799}
	})
	text, isErr := callTool(t, app, context.Background(), "phone_files", map[string]any{
		"action": "copy", "source": "file_abcdefghijklmnopqrstuvwxyz012345", "destination": "gallery"})
	if isErr {
		t.Fatalf("phone_files copy failed: %s", text)
	}
	if got.Action != "files" || got.Params["action"] != "copy" || got.Params["source"] != "file_abcdefghijklmnopqrstuvwxyz012345" ||
		got.Params["destination"] != "gallery" {
		t.Fatalf("bridge request = %+v", got)
	}
	m := decode(t, text)
	if m["outcome"] != outcomeSent || m["destination"] != "gallery" ||
		m["file_name"] != "droidpod-20261218-223638.jpg" || m["path"] != "Pictures/DroidPod/droidpod-20261218-223638.jpg" ||
		m["uri"] != "content://media/external/images/media/51" || m["size_bytes"] != float64(33799) {
		t.Fatalf("copy result: %s", text)
	}
}

func TestPhoneFilesErrorsCarryHints(t *testing.T) {
	cases := map[string]string{
		"file_id_not_found":           "phone_screenshot",
		"gallery_failed":              "Retry",
		"storage_permission_required": "storage permission",
	}
	for code, want := range cases {
		app := newBridgeApp(t, func(req bridgeRequest) any {
			if req.Action != "files" {
				t.Errorf("unexpected action %q", req.Action)
			}
			return map[string]any{"outcome": outcomeNotSent, "error_code": code, "error": "failed: " + code}
		})
		text, isErr := callTool(t, app, context.Background(), "phone_files", map[string]any{
			"action": "copy", "source": "file_abcdefghijklmnopqrstuvwxyz012345", "destination": "gallery"})
		if !isErr {
			t.Fatalf("%s: expected an error: %s", code, text)
		}
		m := decode(t, text)
		if m["outcome"] != outcomeNotSent || m["error_code"] != code {
			t.Errorf("%s: %s", code, text)
		}
		if hint, _ := m["hint"].(string); !strings.Contains(hint, want) {
			t.Errorf("%s: hint %q does not contain %q", code, hint, want)
		}
	}
}

func TestScreenshotZoom(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		crop, ok := req.Params["crop"].(map[string]any)
		if req.Action != "screenshot" || !ok || crop["coord_space"] != "screenshot" || crop["x"] != float64(12) || req.Params["grid_step"] != float64(10) {
			t.Errorf("unexpected crop request: %v", req)
		}
		return map[string]any{"base64": "QUJD", "screenshot_id": "zoom", "image_width": 600, "image_height": 300, "screen_width": 1080, "screen_height": 2400,
			"grid": true, "grid_step": 10, "crop": map[string]any{"x": 24, "y": 64, "width": 200, "height": 100, "coord_space": "screen"}}
	})
	args := map[string]any{"grid_step": 10, "max_width": 600, "crop": map[string]any{"x": 12, "y": 32, "width": 100, "height": 50, "coord_space": "screenshot"}}
	resp := app.handleRPC(context.Background(), map[string]any{"id": 1, "method": "tools/call", "params": map[string]any{"name": "phone_screenshot", "arguments": args}})
	content := resp["result"].(map[string]any)["content"].([]map[string]any)
	meta := decode(t, content[1]["text"].(string))
	crop, ok := meta["crop"].(map[string]any)
	if !ok || meta["screenshot_id"] != "zoom" || crop["x"] != float64(24) || crop["coord_space"] != "screen" || meta["grid_step"] != float64(10) || meta["image_height"] != float64(300) || meta["screen_width"] != float64(1080) || !strings.Contains(meta["note"].(string), "top-left") {
		t.Errorf("incorrect zoom metadata: %v", meta)
	}
}

func TestUnknownOutcomeHintPreservesReplyLookup(t *testing.T) {
	for _, code := range []string{"in_flight", "paused", "ime_text_unavailable"} {
		result := map[string]any{"outcome": outcomeUnknown}
		addHint(result, code)
		want := unknownHint
		if code == "in_flight" {
			want = errorHints[code]
		}
		if result["hint"] != want {
			t.Errorf("%s: got %v, want %s", code, result["hint"], want)
		}
	}
}

func TestImageGesturesForwardCaptureID(t *testing.T) {
	app := newBridgeApp(t, func(req bridgeRequest) any {
		if req.Params["coord_space"] != "screenshot" || req.Params["screenshot_id"] != "image-2" {
			t.Errorf("missing image reference: %v", req)
		}
		return map[string]any{"outcome": outcomeNotSent, "error_code": "stale_screenshot"}
	})
	for tool, args := range map[string]map[string]any{
		"phone_click":  {"x": 450, "y": 170},
		"phone_scroll": {"x1": 194, "y1": 941, "x2": 358, "y2": 941},
		"phone_drag":   {"x1": 100, "y1": 200, "x2": 300, "y2": 400},
		"phone_pinch":  {"scale": 2.0, "center_x": 360, "center_y": 800},
	} {
		args["coord_space"], args["screenshot_id"] = "screenshot", "image-2"
		body, _ := callTool(t, app, context.Background(), tool, args)
		if !strings.Contains(body, "stale_screenshot") || !strings.Contains(body, "phone_screenshot") {
			t.Errorf("%s: %s", tool, body)
		}
	}
}

func TestClickReturnsFreshScreenshotUnderSameLease(t *testing.T) {
	b := &scriptBridge{}
	var app *App
	app = newBridgeApp(t, func(req bridgeRequest) any {
		b.record(req)
		if req.CallerID != fullCaller.ClientID || req.LeaseTTLMs == 0 {
			t.Errorf("lost caller or lease: %v", req)
		}
		if req.Action == "click" {
			return map[string]any{"outcome": outcomeSent, "method": "gesture_xy", "x": 314, "screen": compactScreen("board")}
		}
		if req.Action != "screenshot" || len(req.Params) != 0 {
			t.Errorf("capture reused click arguments: %v", req)
		}
		if lease := app.lease.snapshot(req.CallerID); lease == nil || !lease.InFlight {
			t.Errorf("lease no longer held during screenshot: %v", lease)
		}
		return map[string]any{"base64": "QUJD", "image_width": 540, "screenshot_id": "new",
			"file_id": "file_returned01", "file_id_ttl_seconds": 300}
	})
	ctx := withCaller(context.Background(), fullCaller)
	msg := map[string]any{"id": 4, "method": "tools/call", "params": map[string]any{"name": "phone_click", "arguments": map[string]any{
		"x": 157, "y": 38, "coord_space": "screenshot", "screenshot_id": "old", "return_screenshot": true}}}
	result := app.handleRPC(ctx, msg)["result"].(map[string]any)
	content := result["content"].([]map[string]any)
	if len(content) != 2 || content[0]["data"] != "QUJD" || result["isError"] == true || strings.Join(b.list(), ",") != "click,screenshot" {
		t.Fatalf("result: %v, calls: %v", result, b.list())
	}
	body := content[1]["text"].(string)
	meta := decode(t, strings.SplitN(body, "\n", 2)[0])
	if meta["outcome"] != outcomeSent || meta["x"] != float64(314) || meta["screenshot"].(map[string]any)["screenshot_id"] != "new" ||
		meta["screenshot"].(map[string]any)["file_id"] != "file_returned01" ||
		meta["screenshot"].(map[string]any)["file_id_ttl_seconds"] != float64(300) ||
		!strings.Contains(body, "board") || strings.Contains(body, "QUJD") {
		t.Fatal(body)
	}
}

func TestClickCaptureFailureNeverRetriesOrReclassifiesClick(t *testing.T) {
	for _, code := range []string{"blocked_app", "protected_ui", "blocked_notification", "unsupported", "screenshot_failed", "paused", "revoked", "malformed"} {
		t.Run(code, func(t *testing.T) {
			var app *App
			b := &scriptBridge{}
			ctx, cancel := context.WithCancelCause(context.Background())
			defer cancel(nil)
			app = newBridgeApp(t, func(req bridgeRequest) any {
				b.record(req)
				if req.Action == "click" {
					return map[string]any{"outcome": outcomeSent, "method": "gesture_xy", "screen": compactScreen("old tree")}
				}
				switch code {
				case "paused":
					app.setPaused(true)
				case "revoked":
					cancel(errAccessRevoked)
				case "malformed":
					return map[string]any{}
				default:
					return map[string]any{"error_code": code, "outcome": outcomeNotSent, "base64": "SECRET"}
				}
				return map[string]any{"base64": "SECRET", "screenshot_id": "private"}
			})
			body, bad := callTool(t, app, ctx, "phone_click", map[string]any{"x": 5, "y": 10, "return_screenshot": true})
			out := decode(t, strings.SplitN(body, "\n", 2)[0])
			want := code
			if code == "malformed" {
				want = "screenshot_failed"
			}
			if bad || out["outcome"] != outcomeSent || out["screenshot_error"] != want || out["screenshot"] != nil || strings.Contains(body, "SECRET") ||
				!strings.Contains(body, "Do not repeat") || strings.Join(b.list(), ",") != "click,screenshot" {
				t.Fatalf("result: %v, calls: %v", body, b.list())
			}
			if (code == "paused" || code == "revoked") && strings.Contains(body, "old tree") {
				t.Fatal(body)
			}
		})
	}
}

func TestClickOnlyCapturesOnExplicitOptInAndConfirmedDelivery(t *testing.T) {
	for _, tc := range []struct {
		name       string
		option     any
		outcome    string
		wantClicks int
	}{
		{"invalid", "true", outcomeNotSent, 0}, {"off", false, outcomeSent, 1}, {"omitted", nil, outcomeSent, 1},
		{"unknown", true, outcomeUnknown, 1}, {"refused", true, outcomeNotSent, 1}, {"protected", true, outcomeSent, 1}, {"pause", true, outcomeSent, 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var app *App
			b := &scriptBridge{}
			app = newBridgeApp(t, func(req bridgeRequest) any {
				b.record(req)
				m := map[string]any{"outcome": tc.outcome}
				if tc.name == "protected" {
					m["screen"] = map[string]any{"error": "blocked_app"}
				}
				if tc.name == "pause" {
					app.setPaused(true)
				}
				return m
			})
			args := map[string]any{"x": 2, "y": 5}
			if tc.option != nil {
				args["return_screenshot"] = tc.option
			}
			body, _ := callTool(t, app, context.Background(), "phone_click", args)
			out := decode(t, strings.SplitN(body, "\n", 2)[0])
			if out["outcome"] != tc.outcome || b.count("click") != tc.wantClicks || b.count("screenshot") != 0 {
				t.Fatalf("%s calls=%v", body, b.list())
			}
		})
	}
}

func TestScriptCannotRequestImageInsideClick(t *testing.T) {
	app, b := newScriptApp(t, nil)
	for _, code := range []string{
		`click("OK",{return_screenshot:true})`,
		`drag({x1:10,y1:20,x2:50,y2:80,return_screenshot:true})`,
		`pinch(2.0,{return_screenshot:true})`,
	} {
		out := runTestScript(t, app, fullCaller, code, nil)
		if out["error_code"] != "invalid_args" || b.count("click")+b.count("drag")+b.count("pinch")+b.count("screenshot") != 0 {
			t.Fatalf("%s: out=%v calls=%v", code, out, b.list())
		}
	}
}

func TestDragAndPinchReturnScreenshotAndRejectReadOnly(t *testing.T) {
	for _, tc := range []struct {
		tool   string
		action string
		args   map[string]any
	}{
		{"phone_drag", "drag", map[string]any{"x1": 10, "y1": 20, "x2": 80, "y2": 120, "return_screenshot": true}},
		{"phone_pinch", "pinch", map[string]any{"scale": 2.0, "return_screenshot": true}},
	} {
		t.Run(tc.tool, func(t *testing.T) {
			b := &scriptBridge{}
			app := newBridgeApp(t, func(req bridgeRequest) any {
				b.record(req)
				if req.Action == tc.action {
					return map[string]any{"outcome": outcomeSent, "method": "gesture_" + tc.action}
				}
				return map[string]any{"base64": "QUJD", "image_width": 720, "screenshot_id": "after-" + tc.action, "rotation": 90, "package": "com.maps"}
			})
			// Read-only caller is refused before touching the phone.
			roCtx := withCaller(context.Background(), readCaller)
			body, isErr := callTool(t, app, roCtx, tc.tool, tc.args)
			if !isErr || !strings.Contains(body, "insufficient_scope") || len(b.list()) != 0 {
				t.Fatalf("read-only %s: err=%v body=%s calls=%v", tc.tool, isErr, body, b.list())
			}
			// Control caller gets the action + fresh screenshot with rotation/package metadata.
			ctx := withCaller(context.Background(), fullCaller)
			resp := app.handleRPC(ctx, map[string]any{"id": 9, "method": "tools/call",
				"params": map[string]any{"name": tc.tool, "arguments": tc.args}})
			res := resp["result"].(map[string]any)
			content := res["content"].([]map[string]any)
			if len(content) != 2 || content[0]["data"] != "QUJD" || strings.Join(b.list(), ",") != tc.action+",screenshot" {
				t.Fatalf("%s: res=%v calls=%v", tc.tool, res, b.list())
			}
			meta := decode(t, content[1]["text"].(string))
			shot := meta["screenshot"].(map[string]any)
			if shot["screenshot_id"] != "after-"+tc.action || shot["rotation"] != float64(90) || shot["package"] != "com.maps" {
				t.Fatalf("%s shot meta: %v", tc.tool, shot)
			}
		})
	}
}

func TestPhoneKeyRequiresControlScope(t *testing.T) {
	b := &scriptBridge{}
	app := newBridgeApp(t, func(req bridgeRequest) any {
		b.record(req)
		return map[string]any{"outcome": outcomeSent, "key": req.Params["key"], "method": "ime_key", "sent_count": 1}
	})
	body, isErr := callTool(t, app, withCaller(context.Background(), readCaller), "phone_key", map[string]any{"key": "enter"})
	if !isErr || !strings.Contains(body, "insufficient_scope") || len(b.list()) != 0 {
		t.Fatalf("read-only phone_key: err=%v body=%s calls=%v", isErr, body, b.list())
	}
	body, isErr = callTool(t, app, withCaller(context.Background(), fullCaller), "phone_key", map[string]any{"key": "backspace", "repeat": 3})
	if isErr || b.count("key") != 1 || !strings.Contains(body, `"outcome":"sent"`) {
		t.Fatalf("control phone_key: err=%v body=%s calls=%v", isErr, body, b.list())
	}
}
