package main

import (
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func TestFunnelCheckDoesNotTimeDoHAsFunnelTLS(t *testing.T) {
	for _, tc := range []struct {
		want string
		code dnsmessage.RCode
	}{{"dns", dnsmessage.RCodeNameError}, {"tcp", dnsmessage.RCodeSuccess}} {
		t.Run(tc.want, func(t *testing.T) {
			var hits atomic.Int32
			doh := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				q, _ := io.ReadAll(r.Body)
				answer, err := buildTestDNSAnswer(q, tc.code, false, []byte{127, 0, 0, 1}, nil)
				if err != nil {
					t.Error(err)
					return
				}
				hits.Add(1)
				w.Write(answer)
			}))
			defer doh.Close()
			resolver := newAndroidDNSResolver()
			resolver.publicDNS = nil
			resolver.dohEndpoints = []string{doh.URL}
			resolver.dohClient = doh.Client()
			d := &net.Dialer{Resolver: &net.Resolver{PreferGo: true, Dial: resolver.Dial}, Control: publicProbeAddress}
			got := checkFunnel(t.Context(), &http.Transport{DialContext: d.DialContext}, "https://node.example.test./health")
			if hits.Load() == 0 || got.Result != tc.want || got.Connected != -1 || got.Secure != -1 {
				t.Fatalf("DoH requests %d, check %+v", hits.Load(), got)
			}
		})
	}
}

func TestTransportSampleIsLocalAndSurvivesReporting(t *testing.T) {
	app, _, _ := newTestApp(t)
	client, base, stats := testTransport(t, app, true)
	app.transport.Store(stats)
	if result := checkFunnel(t.Context(), client.Transport, base+"/health"); result.Result != "ok" {
		t.Fatalf("probe: %+v", result)
	}
	first := stats.snapshot()
	if first.AcceptedAt == 0 || first.OK != 1 || first.OKAt == 0 || first.HTTPAt != 0 || first.MCPAt != 0 {
		t.Fatalf("probe counted as external: %+v", first)
	}
	resp, err := client.Get(base + "/mcp")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	stats.handshake(handshakeTiming{}, time.Second, false, context.DeadlineExceeded)
	stats.take()
	before := stats.snapshot()
	if before.HTTPAt == 0 || before.MCPAt != before.HTTPAt || before.FailedAt == 0 || before.Failed != 1 || before.Timeouts != 1 || before.OK == 0 {
		t.Fatalf("missing cumulative observations: %+v", before)
	}
	time.Sleep(2 * time.Millisecond)
	if result := checkFunnel(t.Context(), client.Transport, base+"/health"); result.Result != "ok" || *stats.snapshot() != *before {
		t.Fatalf("self-check moved last request: %+v %+v", result, stats.snapshot())
	}
	status, out := control(t, newControlServer(t, app), "secret", "GET", "/control/status", "")
	b, _ := json.Marshal(out["transport"])
	var got transportSnapshot
	if status != 200 || json.Unmarshal(b, &got) != nil || got != *before {
		t.Fatalf("control snapshot %d %s", status, b)
	}
	resp, err = client.Get(base + "/health")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if strings.Contains(string(body), "transport") || strings.Contains(string(body), "mcp_at") {
		t.Fatalf("public diagnostics: %s", body)
	}
}

func TestFunnelCheckRequiresPublicListener(t *testing.T) {
	for _, tc := range []struct {
		mode, listener bool
		base           string
	}{
		{true, false, "https://node.test.ts.net"},
		{false, true, "https://node.test.ts.net"},
		{true, true, "https://invalid.example"},
	} {
		app, _, _ := newTestApp(t)
		app.funnelMode = tc.mode
		app.publicBase = tc.base
		if tc.listener {
			app.transport.Store(&transportStats{})
		}
		status, _ := control(t, newControlServer(t, app), "secret", "POST", "/control/funnel-check", `{"url":"https://example.org"}`)
		if status != 409 {
			t.Fatalf("unexpected check status %d", status)
		}
	}
	for _, addr := range []string{"127.0.0.1:443", "[::1]:443", "0.0.0.0:443", "[::ffff:127.0.0.1]:443", "10.1.2.3:443", "100.90.1.2:443", "1.1.1.1:18788"} {
		if publicProbeAddress("tcp", addr, nil) == nil {
			t.Errorf("accepted %q", addr)
		}
	}
	if publicProbeAddress("tcp", "1.1.1.1:443", nil) != nil {
		t.Fatal("public address refused")
	}
}

func TestCheckFunnelOneBoundedAnonymousRequest(t *testing.T) {
	var calls atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Method != "GET" || r.Header.Get(probeHeader) != "1" || r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" {
			t.Error("unexpected probe")
		}
		switch r.URL.Path {
		case "/redirect":
			http.Redirect(w, r, "/health", http.StatusFound)
		case "/large":
			io.WriteString(w, strings.Repeat(" ", 1025))
		case "/wrong":
			io.WriteString(w, `{"ok":true,"service":"other"}`)
		case "/health":
			io.WriteString(w, `{"ok":true,"service":"droidpod"}`)
		}
	}))
	defer server.Close()
	for path, want := range map[string]string{"/redirect": "http", "/large": "http", "/wrong": "http", "/health": "ok"} {
		if got := checkFunnel(t.Context(), server.Client().Transport, server.URL+path); got.Result != want {
			t.Errorf("%s got %+v", path, got)
		}
	}
	if calls.Load() != 4 {
		t.Fatal("unexpected retry or redirect")
	}
	if got := checkFunnel(t.Context(), &http.Transport{}, server.URL+"/health"); got.Result != "tls" || got.Connected < 0 || got.Secure != -1 {
		t.Fatalf("untrusted TLS: %+v", got)
	}
}
