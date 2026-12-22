package main

import (
	"bytes"
	"context"
	"errors"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestSafeRPCActionAllowlist(t *testing.T) {
	if got := safeRPCAction("get_tree"); got != "get_tree" {
		t.Fatalf("got %q, want get_tree", got)
	}
	if got := safeRPCAction("status"); got != "status" {
		t.Fatalf("got %q, want status", got)
	}
	for _, bad := range []string{"", "https://private.invalid/secret", "org.mozilla.firefox", "custom_action"} {
		if got := safeRPCAction(bad); got != "other" {
			t.Fatalf("safeRPCAction(%q) = %q, want other", bad, got)
		}
	}
}

func TestCallPhoneRPCTimeoutLogsTimingWithoutSecrets(t *testing.T) {
	const secret = "rpc-timeout-test-secret"
	recv := newLocalLink(secret)
	release := make(chan struct{})
	srv := httptest.NewServer(recv.handler(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-release:
		case <-r.Context().Done():
		}
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"ok":true,"result":{}}`))
	})))
	defer func() {
		close(release)
		srv.Close()
	}()

	a := newApp(t.TempDir(), srv.URL+"/rpc", secret)
	a.httpClient = &http.Client{Timeout: 80 * time.Millisecond}

	var buf bytes.Buffer
	prevOut := log.Writer()
	log.SetOutput(&buf)
	defer log.SetOutput(prevOut)

	_, err := a.callPhoneRPCBudget(context.Background(), "get_tree",
		map[string]any{"secret_arg": "https://private.invalid/secret"}, rpcCaller{}, 0, 50)
	if err == nil {
		t.Fatal("expected bridge_timeout error")
	}
	var pe *phoneError
	if !errors.As(err, &pe) || pe.Code != "bridge_timeout" {
		t.Fatalf("got err=%v, want bridge_timeout", err)
	}
	if got := a.rpcInFlight.Load(); got != 0 {
		t.Fatalf("rpcInFlight = %d, want 0", got)
	}
	logged := buf.String()
	if !strings.Contains(logged, "[RPC] bridge_timeout action=get_tree ") {
		t.Fatalf("expected structured timeout log, got: %s", logged)
	}
	if !strings.Contains(logged, "header_ms=-1 sent=true in_flight=1") {
		t.Fatalf("expected header_ms=-1 sent=true in_flight=1 in log, got: %s", logged)
	}
	if strings.Contains(logged, "private.invalid") || strings.Contains(logged, "secret_arg") {
		t.Fatalf("log leaked request data: %s", logged)
	}
}
