package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"errors"
	"log"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"
)

// Both listeners terminate TLS on the phone with tsnet's certificate provider.
// HTTP/2 lets input POSTs share a connection with the viewer's live stream.
func publicTLSConfig(getCert func(*tls.ClientHelloInfo) (*tls.Certificate, error)) *tls.Config {
	http1 := &tls.Config{
		NextProtos: []string{"http/1.1"},
		GetCertificate: func(hi *tls.ClientHelloInfo) (*tls.Certificate, error) {
			start := time.Now()
			cert, err := getCert(hi)
			if t, ok := hi.Context().Value(timingKey{}).(*handshakeTiming); ok {
				t.cert = time.Since(start)
			}
			return cert, err
		},
	}
	cfg := http1.Clone()
	cfg.NextProtos = []string{"h2", "http/1.1"}
	cfg.GetConfigForClient = func(hi *tls.ClientHelloInfo) (*tls.Config, error) {
		if t, ok := hi.Context().Value(timingKey{}).(*handshakeTiming); ok {
			t.hello = time.Since(t.accepted)
		}
		// The listener owns this TLS config, so net/http cannot adjust its ALPN
		// list. Serve registers the h2 handler before accepting connections
		// unless HTTP/2 is disabled (e.g. GODEBUG=http2server=0).
		if srv, ok := hi.Context().Value(http.ServerContextKey).(*http.Server); ok && srv.TLSNextProto["h2"] == nil {
			return http1, nil
		}
		return nil, nil
	}
	return cfg
}

type timingKey struct{}

type handshakeTiming struct {
	accepted    time.Time
	hello, cert time.Duration
}

// Go 1.27 net/http uses these two methods to perform TLS with its handshake
// deadline and dispatch by ALPN even when the listener wraps *tls.Conn.
// Close still goes through limitedConn. Never handshake in Accept: one slow
// peer would block every other connection.
type limitedTLSConn struct {
	*limitedConn
	conn     *tls.Conn
	stats    *transportStats
	accepted time.Time
	used     atomic.Bool
}

func (c *limitedTLSConn) ConnectionState() tls.ConnectionState {
	return c.conn.ConnectionState()
}

func (c *limitedTLSConn) HandshakeContext(ctx context.Context) error {
	t := &handshakeTiming{accepted: c.accepted}
	err := c.conn.HandshakeContext(context.WithValue(ctx, timingKey{}, t))
	elapsed := time.Since(c.accepted)
	c.stats.handshake(*t, elapsed, c.conn.ConnectionState().DidResume, err)
	return err
}

// net/http includes peer addresses and peer-supplied text in handshake
// errors. Report handshake failures through the counters only.
type publicErrorLog struct{}

func (publicErrorLog) Write(p []byte) (int, error) {
	if !bytes.HasPrefix(p, []byte("http: TLS handshake error")) {
		log.Print("[Transport] HTTP server error (details omitted)")
	}
	return len(p), nil
}

// Fixed-size, process-local counters. No peer, hostname, request, token or
// error string is retained. A reused request may cross a reporting boundary.
type transportStats struct {
	mu       sync.Mutex
	window   transportWindow
	lifetime transportSnapshot
}

// These observations survive take(). Only the sealed control API reads them.
type transportSnapshot struct {
	AcceptedAt int64 `json:"accepted_at"`
	OK         int64 `json:"ok"`
	Failed     int64 `json:"failed"`
	Timeouts   int64 `json:"timeouts"`
	OKAt       int64 `json:"ok_at"`
	FailedAt   int64 `json:"failed_at"`
	HTTPAt     int64 `json:"http_at"`
	MCPAt      int64 `json:"mcp_at"`
}

func (s *transportStats) snapshot() *transportSnapshot {
	s.mu.Lock()
	defer s.mu.Unlock()
	v := s.lifetime
	return &v
}

func (s *transportStats) accept(at time.Time) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.lifetime.AcceptedAt = at.UnixMilli()
}

type transportWindow struct {
	ok, resumed, failed, timedOut                int
	h1, h2, reused                               int
	total, longest, failedMax, helloMax, certMax time.Duration
}

func (s *transportStats) handshake(t handshakeTiming, elapsed time.Duration, resumed bool, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	w := &s.window
	w.helloMax = max(w.helloMax, t.hello)
	w.certMax = max(w.certMax, t.cert)
	if err != nil {
		w.failed++
		s.lifetime.Failed++
		s.lifetime.FailedAt = time.Now().UnixMilli()
		w.failedMax = max(w.failedMax, elapsed)
		var ne net.Error
		if errors.As(err, &ne) && ne.Timeout() {
			w.timedOut++
			s.lifetime.Timeouts++
		}
		return
	}
	w.ok++
	s.lifetime.OK++
	s.lifetime.OKAt = time.Now().UnixMilli()
	if resumed {
		w.resumed++
	}
	w.total += elapsed
	w.longest = max(w.longest, elapsed)
}

func (s *transportStats) request(reused bool, proto int, mcp, probe bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !probe {
		s.lifetime.HTTPAt = time.Now().UnixMilli()
		if mcp {
			s.lifetime.MCPAt = s.lifetime.HTTPAt
		}
	}
	if proto == 2 {
		s.window.h2++
	} else {
		s.window.h1++
	}
	if reused {
		s.window.reused++
	}
}

func (s *transportStats) take() transportWindow {
	s.mu.Lock()
	defer s.mu.Unlock()
	w := s.window
	s.window = transportWindow{}
	return w
}

func (s *transportStats) report(ctx context.Context) {
	ticker := time.NewTicker(30 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			w := s.take()
			if w == (transportWindow{}) {
				continue
			}
			avg := w.total / time.Duration(max(1, w.ok))
			log.Printf("[Transport] tls_ok=%d resumed=%d failed=%d timeout=%d failed_max_ms=%d tls_avg_ms=%d tls_max_ms=%d hello_max_ms=%d cert_max_ms=%d http1=%d http2=%d reused=%d",
				w.ok, w.resumed, w.failed, w.timedOut, w.failedMax.Milliseconds(),
				avg.Milliseconds(), w.longest.Milliseconds(), w.helloMax.Milliseconds(),
				w.certMax.Milliseconds(), w.h1, w.h2, w.reused)
		}
	}
}
