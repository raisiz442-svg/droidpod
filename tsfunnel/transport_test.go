package main

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"
)

func TestTransportReportsActiveWindowsWithoutPeerText(t *testing.T) {
	done := captureOutput(t, "test-secret")
	synctest.Test(t, func(t *testing.T) {
		var stats transportStats
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go stats.report(ctx)
		synctest.Wait()

		stats.handshake(handshakeTiming{hello: 5 * time.Millisecond, cert: 3 * time.Millisecond}, 40*time.Millisecond, false, nil)
		stats.handshake(handshakeTiming{}, 20*time.Millisecond, true, nil)
		stats.handshake(handshakeTiming{}, time.Second, false, context.DeadlineExceeded)
		stats.request(false, 1, false, false)
		stats.request(false, 2, false, false)
		stats.request(true, 2, false, false)
		time.Sleep(61 * time.Second) // one busy interval, then one empty interval
		synctest.Wait()
		if w := stats.take(); w != (transportWindow{}) {
			t.Fatalf("counters survived a reporting interval: %+v", w)
		}
	})
	logger := newPublicServer(http.NotFoundHandler()).ErrorLog
	logger.Print("http: TLS handshake error from peer.example: example failure")
	logger.Print("http: server error from peer.example")
	lines := done()
	const summary = "[Transport] tls_ok=2 resumed=1 failed=1 timeout=1 failed_max_ms=1000 tls_avg_ms=30 tls_max_ms=40 hello_max_ms=5 cert_max_ms=3 http1=1 http2=2 reused=1"
	if len(lines) != 2 || !strings.HasSuffix(lines[0], summary) ||
		!strings.HasSuffix(lines[1], "[Transport] HTTP server error (details omitted)") {
		t.Fatalf("unexpected transport log: %q", lines)
	}
}

// Use the same TLS config, listener cap and server as the phone. With one
// slot available, a second connection cannot mask a failure to multiplex.
func testTransport(t *testing.T, h http.Handler, h2 bool) (*http.Client, string, *transportStats) {
	t.Helper()
	seed := httptest.NewTLSServer(http.NotFoundHandler())
	cert := seed.TLS.Certificates[0]
	tr := seed.Client().Transport.(*http.Transport).Clone()
	seed.Close()
	tr.Protocols = new(http.Protocols)
	tr.Protocols.SetHTTP1(true)
	tr.Protocols.SetHTTP2(h2)
	tr.TLSClientConfig.ClientSessionCache = tls.NewLRUClientSessionCache(2)
	client := &http.Client{Transport: tr, Timeout: 5 * time.Second}

	cfg := publicTLSConfig(func(*tls.ClientHelloInfo) (*tls.Certificate, error) {
		// Keep the simulated certificate lookup above clock resolution.
		time.Sleep(2 * time.Millisecond)
		return &cert, nil
	})
	ln, err := tls.Listen("tcp", "127.0.0.1:0", cfg)
	if err != nil {
		t.Fatal(err)
	}
	public := limitListener(ln, 1)
	srv := newPublicServer(h)
	go srv.Serve(public)
	t.Cleanup(func() {
		client.CloseIdleConnections()
		srv.Close()
	})
	return client, "https://" + ln.Addr().String(), &public.stats
}

func TestFunnelMultiplexesMCPAndChecksEachRequest(t *testing.T) {
	app, _, auth := newTestApp(t)
	token, _ := issueToken(t, auth, registerClient(t, auth, testRedirect))
	app.bodyTimeout = 500 * time.Millisecond
	client, base, stats := testTransport(t, app, true)
	do := func(method, bearer string, body io.Reader, want int) *http.Response {
		t.Helper()
		req, _ := http.NewRequest(method, base+"/mcp", body)
		if bearer != "" {
			req.Header.Set("Authorization", "Bearer "+bearer)
		}
		req.Header.Set("Content-Type", "application/json")
		resp, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		if resp.ProtoMajor != 2 || resp.StatusCode != want || resp.Header.Get("Connection") != "" {
			resp.Body.Close()
			t.Fatalf("got %s %d, want HTTP/2 %d", resp.Proto, resp.StatusCode, want)
		}
		return resp
	}
	stream := do("GET", token, nil, 200)
	defer stream.Body.Close()
	buf := make([]byte, len(": connected"))
	if _, err := io.ReadFull(stream.Body, buf); err != nil || string(buf) != ": connected" {
		t.Fatalf("opening stream: %q %v", buf, err)
	}

	post := func(bearer string, data string, status int) {
		t.Helper()
		res := do("POST", bearer, strings.NewReader(data), status)
		defer res.Body.Close()
		if _, err := io.Copy(io.Discard, res.Body); err != nil {
			t.Fatal(err)
		}
	}
	const ping = `{"jsonrpc":"2.0","id":1,"method":"ping"}`
	post("", ping, 401)
	post(token, strings.Repeat(" ", maxMCPBody+1), 413)
	// A stalled body must time out only its own stream.
	pr, pw := io.Pipe()
	defer pw.Close()
	stalled := do("POST", token, pr, 408)
	stalled.Body.Close()
	post(token, ping, 200)
	w := stats.take()
	if w.ok != 1 || w.h2 != 5 || w.reused != 4 || w.failed != 0 || w.h1 != 0 ||
		w.helloMax <= 0 || w.certMax < time.Millisecond || w.longest < w.helloMax+w.certMax {
		t.Fatalf("unexpected TLS or request counts: %+v", w)
	}
	post(token, ping, 200)
	if next := stats.take(); next != (transportWindow{h2: 1, reused: 1}) {
		t.Fatalf("connection reuse across windows: %+v", next)
	}
}

func TestFunnelHTTP1KeepAliveAndResumption(t *testing.T) {
	t.Run("HTTP1Client", func(t *testing.T) {
		checkHTTP1Reuse(t, false)
	})
	t.Run("HTTP2ServerDisabled", func(t *testing.T) {
		t.Setenv("GODEBUG", "http2server=0")
		checkHTTP1Reuse(t, true)
	})
}

func checkHTTP1Reuse(t *testing.T, offerH2 bool) {
	t.Helper()
	client, base, stats := testTransport(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.TLS == nil || !connIsTLS(r.Context()) {
			t.Error("TLS state missing behind the cap")
		}
		w.WriteHeader(204)
	}), offerH2)
	for i := range 3 {
		if i == 2 {
			client.CloseIdleConnections()
		}
		r, err := client.Get(base)
		if err != nil {
			t.Fatal(err)
		}
		r.Body.Close()
		if r.ProtoMajor != 1 || r.StatusCode != 204 {
			t.Fatalf("unexpected response %s %d", r.Proto, r.StatusCode)
		}
	}
	if w := stats.take(); w.ok != 2 || w.resumed != 1 || w.h1 != 3 || w.reused != 1 || w.h2 != 0 {
		t.Fatalf("expected one reused request and one resumed handshake: %+v", w)
	}
}

func TestTLSHandshakeTimeoutReleasesSlot(t *testing.T) {
	raw, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ln := tls.NewListener(raw, &tls.Config{})
	public := limitListener(ln, 1)
	srv := newPublicServer(http.NotFoundHandler())
	srv.ReadHeaderTimeout = 100 * time.Millisecond
	go srv.Serve(public)
	defer srv.Close()
	for range 2 {
		c, err := net.DialTimeout("tcp", ln.Addr().String(), time.Second)
		if err != nil {
			t.Fatal(err)
		}
		c.SetReadDeadline(time.Now().Add(3 * time.Second))
		_, err = c.Read(make([]byte, 1))
		c.Close()
		if err != io.EOF {
			t.Fatalf("waiting for server to close idle connection: %v", err)
		}
	}
	if w := public.stats.take(); w.failed != 2 || w.timedOut != 2 || w.failedMax < srv.ReadHeaderTimeout || w.ok != 0 {
		t.Fatalf("timeouts: %+v", w)
	}
	if w := public.stats.take(); w != (transportWindow{}) {
		t.Fatalf("window did not reset: %+v", w)
	}
}
