package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"sort"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	maxAndroidDNSServers = 8
	dnsUDPServerTimeout  = 800 * time.Millisecond
	dnsMaxUDPBudget      = 2400 * time.Millisecond
	dnsTCPServerTimeout  = 2000 * time.Millisecond
	dnsDoHServerTimeout  = 2200 * time.Millisecond
	dnsFailCooldown      = 30 * time.Second
	dnsMaxPacketResponse = 4096
	dnsMaxStreamResponse = 65535
)

var (
	// Interleave IPv4 and IPv6 so if one address family blackholes UDP/53 on a
	// cellular bearer, the very next probe tries the other family.
	defaultPublicDNS = []string{
		"1.1.1.1:53",
		"[2606:4700:4700::1111]:53",
		"8.8.8.8:53",
		"[2001:4860:4860::8888]:53",
	}

	// IP-literal DoH endpoints (RFC 8484) need no DNS resolution themselves and
	// serve valid TLS certificates with IP SANs. Used when UDP/TCP:53 fail.
	defaultDoHEndpoints = []string{
		"https://1.1.1.1/dns-query",
		"https://[2606:4700:4700::1111]/dns-query",
		"https://8.8.8.8/dns-query",
		"https://[2001:4860:4860::8888]/dns-query",
	}
)

type dnsTransport uint8

const (
	dnsUDP dnsTransport = iota
	dnsTCP
	dnsDoH
)

type dnsEndpoint struct {
	kind dnsTransport
	addr string
}

// parseAndroidDNS parses a semicolon/comma/whitespace-separated list of DNS
// server IP addresses reported by Android's LinkProperties.getDnsServers().
// Loopback, unspecified, multicast, link-local, and zoned addresses are
// rejected: checking the zone-stripped base address prevents zoned forms like
// "::%12" from bypassing IsUnspecified(), and rejecting link-local/zoned IPv6
// avoids Go's net/interface zoneCache calling NETLINK_ROUTE (denied by Android
// SELinux on API 30+).
func parseAndroidDNS(raw string) []string {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return nil
	}
	fields := strings.FieldsFunc(raw, func(r rune) bool {
		return r == ';' || r == ',' || r == ' ' || r == '\t' || r == '\n' || r == '\r'
	})
	seen := make(map[string]bool, len(fields))
	out := make([]string, 0, len(fields))
	for _, tok := range fields {
		tok = strings.TrimSpace(tok)
		if tok == "" {
			continue
		}
		addr, err := netip.ParseAddr(tok)
		if err != nil {
			continue
		}
		if addr.Zone() != "" {
			continue
		}
		addr = addr.Unmap()
		if !addr.IsValid() || addr.IsLoopback() || addr.IsUnspecified() || addr.IsMulticast() ||
			addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast() {
			continue
		}
		hp := net.JoinHostPort(addr.String(), "53")
		if seen[hp] {
			continue
		}
		seen[hp] = true
		out = append(out, hp)
		if len(out) >= maxAndroidDNSServers {
			break
		}
	}
	return out
}

// androidDNSResolver handles pure-Go DNS resolution on Android where
// /etc/resolv.conf does not exist. Instead of returning a single connected UDP
// socket (whose DialContext succeeds locally even when packets are dropped),
// its Dial method returns a virtual net.PacketConn / net.Conn that performs
// real DNS exchanges across system DNS, public IPv4/IPv6 DNS, and IP-literal
// DoH, failing over on actual timeout or server error (SERVFAIL/REFUSED).
type androidDNSResolver struct {
	mu           sync.Mutex
	gen          uint64
	rawSystem    string
	systemDNS    []string
	publicDNS    []string
	dohEndpoints []string
	lastGood     dnsEndpoint
	hasLastGood  bool
	failedAt     map[dnsEndpoint]time.Time

	now          func() time.Time
	udpTimeout   time.Duration
	maxUDPBudget time.Duration
	tcpTimeout   time.Duration
	dohTimeout   time.Duration
	dialFn       func(ctx context.Context, network, addr string) (net.Conn, error)
	dohClient    *http.Client
}

func newAndroidDNSResolver() *androidDNSResolver {
	dialer := &net.Dialer{Timeout: dnsDoHServerTimeout}
	dohTransport := &http.Transport{
		// DoH endpoints are IP literals, so dialing directly avoids any
		// recursion back into net.DefaultResolver.
		DialContext:           dialer.DialContext,
		Proxy:                 nil,
		ForceAttemptHTTP2:     true,
		MaxIdleConns:          4,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   dnsDoHServerTimeout,
		ResponseHeaderTimeout: dnsDoHServerTimeout,
	}
	return &androidDNSResolver{
		publicDNS:    append([]string(nil), defaultPublicDNS...),
		dohEndpoints: append([]string(nil), defaultDoHEndpoints...),
		failedAt:     make(map[dnsEndpoint]time.Time),
		now:          time.Now,
		udpTimeout:   dnsUDPServerTimeout,
		maxUDPBudget: dnsMaxUDPBudget,
		tcpTimeout:   dnsTCPServerTimeout,
		dohTimeout:   dnsDoHServerTimeout,
		dialFn:       (&net.Dialer{}).DialContext,
		dohClient: &http.Client{
			Transport: dohTransport,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
}

var androidDNS = newAndroidDNSResolver()

// update replaces the system DNS server list from Android and clears cached
// failover state whenever the list changes or a network switch is forced.
func (r *androidDNSResolver) update(raw string, resetCache bool) bool {
	parsed := parseAndroidDNS(raw)
	r.mu.Lock()
	changed := r.rawSystem != raw || !stringSlicesEqual(r.systemDNS, parsed)
	r.rawSystem = raw
	r.systemDNS = parsed
	if changed || resetCache {
		r.gen++
		r.hasLastGood = false
		r.lastGood = dnsEndpoint{}
		clear(r.failedAt)
	}
	r.mu.Unlock()
	if changed {
		log.Printf("[DNS] System DNS updated (%d server(s))", len(parsed))
	}
	return changed
}

func (r *androidDNSResolver) resetOnNetworkChange() {
	r.mu.Lock()
	r.gen++
	r.hasLastGood = false
	r.lastGood = dnsEndpoint{}
	clear(r.failedAt)
	r.mu.Unlock()
	r.closeIdleConnections()
}

func (r *androidDNSResolver) closeIdleConnections() {
	if r.dohClient != nil {
		if tr, ok := r.dohClient.Transport.(*http.Transport); ok {
			tr.CloseIdleConnections()
		}
	}
}

func (r *androidDNSResolver) currentSystemDNS() []string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]string(nil), r.systemDNS...)
}

func stringSlicesEqual(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

// candidates returns the ordered list of DNS endpoints to try for one query
// along with the current network generation. A recently working server is
// promoted first; servers that failed within dnsFailCooldown are demoted to
// the back (ordered oldest failure first) so a follow-up exchange quickly
// reaches untried servers and DoH.
func (r *androidDNSResolver) candidates(forceTCP bool) ([]dnsEndpoint, uint64) {
	r.mu.Lock()
	defer r.mu.Unlock()

	now := r.now()
	gen := r.gen
	var base []dnsEndpoint
	seen := make(map[dnsEndpoint]bool)
	add := func(ep dnsEndpoint) {
		if ep.addr == "" || seen[ep] {
			return
		}
		seen[ep] = true
		base = append(base, ep)
	}

	if !forceTCP {
		for _, s := range r.systemDNS {
			add(dnsEndpoint{kind: dnsUDP, addr: s})
		}
		for _, s := range r.publicDNS {
			add(dnsEndpoint{kind: dnsUDP, addr: s})
		}
		for _, u := range r.dohEndpoints {
			add(dnsEndpoint{kind: dnsDoH, addr: u})
		}
		for _, s := range r.systemDNS {
			add(dnsEndpoint{kind: dnsTCP, addr: s})
		}
		for _, s := range r.publicDNS {
			add(dnsEndpoint{kind: dnsTCP, addr: s})
		}
	} else {
		for _, s := range r.systemDNS {
			add(dnsEndpoint{kind: dnsTCP, addr: s})
		}
		for _, s := range r.publicDNS {
			add(dnsEndpoint{kind: dnsTCP, addr: s})
		}
		for _, u := range r.dohEndpoints {
			add(dnsEndpoint{kind: dnsDoH, addr: u})
		}
	}

	if len(base) == 0 {
		return nil, gen
	}

	var fresh, cooled []dnsEndpoint
	for _, ep := range base {
		if t, ok := r.failedAt[ep]; ok && now.Sub(t) < dnsFailCooldown {
			cooled = append(cooled, ep)
		} else {
			if ok {
				delete(r.failedAt, ep)
			}
			fresh = append(fresh, ep)
		}
	}
	sort.SliceStable(cooled, func(i, j int) bool {
		return r.failedAt[cooled[i]].Before(r.failedAt[cooled[j]])
	})

	// Promote lastGood to the front if it is eligible for this transport mode
	// and not in cooldown.
	if r.hasLastGood && seen[r.lastGood] {
		if _, isCooled := r.failedAt[r.lastGood]; !isCooled {
			for i, ep := range fresh {
				if ep == r.lastGood {
					if i > 0 {
						copy(fresh[1:i+1], fresh[0:i])
						fresh[0] = ep
					}
					break
				}
			}
		}
	}

	return append(fresh, cooled...), gen
}

func (r *androidDNSResolver) markSuccess(ep dnsEndpoint, gen uint64) {
	r.mu.Lock()
	if r.gen == gen {
		r.lastGood = ep
		r.hasLastGood = true
		delete(r.failedAt, ep)
	}
	r.mu.Unlock()
}

func (r *androidDNSResolver) markFailure(ep dnsEndpoint, gen uint64) {
	r.mu.Lock()
	if r.gen == gen {
		r.failedAt[ep] = r.now()
		if r.hasLastGood && r.lastGood == ep {
			r.hasLastGood = false
			r.lastGood = dnsEndpoint{}
		}
	}
	r.mu.Unlock()
}

// Dial implements net.Resolver.Dial. Returning a net.PacketConn for UDP makes
// Go's pure-Go resolver speak raw DNS wire packets; returning a plain net.Conn
// for TCP makes it speak 2-byte length-prefixed DNS stream frames.
func (r *androidDNSResolver) Dial(ctx context.Context, network, _ string) (net.Conn, error) {
	cctx, cancel := context.WithCancel(ctx)
	if strings.HasPrefix(network, "tcp") {
		return &dnsStreamConn{resolver: r, ctx: cctx, cancel: cancel}, nil
	}
	return &dnsPacketConn{resolver: r, ctx: cctx, cancel: cancel}, nil
}

// exchange sends a raw DNS wire query across candidate servers until one
// returns a usable DNS answer (NOERROR or NXDOMAIN). When UDP/53 is blocked
// altogether, total UDP probe time is bounded by maxUDPBudget so DoH is still
// reached inside the first 5s Go resolver exchange (keeping total latency well
// under webhookTimeout).
func (r *androidDNSResolver) exchange(ctx context.Context, query []byte, forceTCP bool) ([]byte, error) {
	if len(query) < 12 {
		return nil, errors.New("dns query too short")
	}
	eps, gen := r.candidates(forceTCP)
	if len(eps) == 0 {
		return nil, errors.New("no DNS servers configured")
	}

	var lastErr error
	var errorRCodeResp []byte
	var udpSpent time.Duration
	hasNonUDP := false
	for _, ep := range eps {
		if ep.kind != dnsUDP {
			hasNonUDP = true
			break
		}
	}

	var deferredUDP []dnsEndpoint
	tryOne := func(ep dnsEndpoint, clampUDP bool) ([]byte, bool) {
		limit := r.endpointTimeout(ep.kind)
		budgetClamped := false
		if clampUDP && ep.kind == dnsUDP && hasNonUDP && r.maxUDPBudget > 0 {
			rem := r.maxUDPBudget - udpSpent
			if rem <= 0 {
				return nil, false
			}
			if rem < limit {
				limit = rem
				budgetClamped = true
			}
		}
		start := r.now()
		resp, fullBudget, err := r.tryEndpoint(ctx, ep, query, limit)
		if ep.kind == dnsUDP {
			udpSpent += r.now().Sub(start)
		}
		if err != nil {
			// Only penalize the server if it got a meaningful budget and the
			// outer context itself did not expire first.
			if fullBudget && !budgetClamped && ctx.Err() == nil {
				r.markFailure(ep, gen)
			}
			lastErr = err
			return nil, false
		}
		switch classifyDNSResponse(query, resp) {
		case dnsRespUsable:
			r.markSuccess(ep, gen)
			return resp, true
		case dnsRespServerError:
			r.markFailure(ep, gen)
			if errorRCodeResp == nil {
				errorRCodeResp = resp
			}
			lastErr = fmt.Errorf("dns server %s returned error rcode %d", ep.addr, resp[3]&0x0f)
		default:
			r.markFailure(ep, gen)
			lastErr = fmt.Errorf("invalid dns response from %s", ep.addr)
		}
		return nil, false
	}

	for _, ep := range eps {
		if ctx.Err() != nil {
			if lastErr == nil {
				lastErr = ctx.Err()
			}
			break
		}
		if ep.kind == dnsUDP && hasNonUDP && r.maxUDPBudget > 0 && udpSpent >= r.maxUDPBudget {
			deferredUDP = append(deferredUDP, ep)
			continue
		}
		if resp, ok := tryOne(ep, true); ok {
			return resp, nil
		}
	}
	// If non-UDP transports (DoH/TCP) also failed and budget remains, try any
	// deferred UDP endpoints before giving up.
	for _, ep := range deferredUDP {
		if ctx.Err() != nil {
			break
		}
		if resp, ok := tryOne(ep, false); ok {
			return resp, nil
		}
	}
	if errorRCodeResp != nil {
		return errorRCodeResp, nil
	}
	if lastErr == nil {
		lastErr = errors.New("dns resolution failed")
	}
	return nil, lastErr
}

type dnsRespClass uint8

const (
	dnsRespInvalid dnsRespClass = iota
	dnsRespUsable
	dnsRespServerError
)

func classifyDNSResponse(req, resp []byte) dnsRespClass {
	if len(req) < 12 || len(resp) < 12 {
		return dnsRespInvalid
	}
	var reqP, respP dnsmessage.Parser
	reqHdr, err := reqP.Start(req)
	if err != nil {
		return dnsRespInvalid
	}
	reqQ, err := reqP.Question()
	if err != nil {
		return dnsRespInvalid
	}
	respHdr, err := respP.Start(resp)
	if err != nil || !respHdr.Response || respHdr.ID != reqHdr.ID {
		return dnsRespInvalid
	}
	respQ, err := respP.Question()
	if err != nil {
		return dnsRespInvalid
	}
	if respQ.Type != reqQ.Type || respQ.Class != reqQ.Class ||
		!strings.EqualFold(respQ.Name.String(), reqQ.Name.String()) {
		return dnsRespInvalid
	}
	if respHdr.RCode == dnsmessage.RCodeSuccess || respHdr.RCode == dnsmessage.RCodeNameError {
		return dnsRespUsable
	}
	return dnsRespServerError
}

func (r *androidDNSResolver) endpointTimeout(kind dnsTransport) time.Duration {
	switch kind {
	case dnsUDP:
		return r.udpTimeout
	case dnsTCP:
		return r.tcpTimeout
	case dnsDoH:
		return r.dohTimeout
	default:
		return r.udpTimeout
	}
}

func (r *androidDNSResolver) tryEndpoint(ctx context.Context, ep dnsEndpoint, query []byte, limit time.Duration) ([]byte, bool, error) {
	switch ep.kind {
	case dnsUDP:
		sctx, cancel, full := r.subContext(ctx, limit)
		defer cancel()
		resp, err := r.exchangeUDP(sctx, ep.addr, query)
		return resp, full, err
	case dnsTCP:
		sctx, cancel, full := r.subContext(ctx, limit)
		defer cancel()
		resp, err := r.exchangeTCP(sctx, ep.addr, query)
		return resp, full, err
	case dnsDoH:
		sctx, cancel, full := r.subContext(ctx, limit)
		defer cancel()
		resp, err := r.exchangeDoH(sctx, ep.addr, query)
		return resp, full, err
	default:
		return nil, false, errors.New("unknown dns transport")
	}
}

func (r *androidDNSResolver) subContext(ctx context.Context, limit time.Duration) (context.Context, context.CancelFunc, bool) {
	full := true
	if d, ok := ctx.Deadline(); ok {
		rem := time.Until(d)
		if rem <= 0 {
			c, cancel := context.WithTimeout(ctx, 0)
			return c, cancel, false
		}
		if rem < limit/2 {
			full = false
		}
	}
	c, cancel := context.WithTimeout(ctx, limit)
	return c, cancel, full
}

func (r *androidDNSResolver) exchangeUDP(ctx context.Context, addr string, query []byte) ([]byte, error) {
	conn, err := r.dialFn(ctx, "udp", addr)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	if d, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(d)
	}
	if _, err := conn.Write(query); err != nil {
		return nil, err
	}
	buf := make([]byte, dnsMaxPacketResponse)
	for {
		n, err := conn.Read(buf)
		if err != nil {
			return nil, err
		}
		if n >= 12 && buf[0] == query[0] && buf[1] == query[1] && buf[2]&0x80 != 0 {
			return append([]byte(nil), buf[:n]...), nil
		}
	}
}

func (r *androidDNSResolver) exchangeTCP(ctx context.Context, addr string, query []byte) ([]byte, error) {
	if len(query) > dnsMaxStreamResponse {
		return nil, errors.New("dns query too large")
	}
	conn, err := r.dialFn(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	if d, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(d)
	}
	frame := make([]byte, 2+len(query))
	binary.BigEndian.PutUint16(frame[:2], uint16(len(query)))
	copy(frame[2:], query)
	if _, err := conn.Write(frame); err != nil {
		return nil, err
	}
	var hdr [2]byte
	if _, err := io.ReadFull(conn, hdr[:]); err != nil {
		return nil, err
	}
	n := int(binary.BigEndian.Uint16(hdr[:]))
	if n < 12 || n > dnsMaxStreamResponse {
		return nil, fmt.Errorf("invalid tcp dns response length %d", n)
	}
	resp := make([]byte, n)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return nil, err
	}
	return resp, nil
}

// A DNS subrequest shares the lookup's deadline and cancellation, but not
// its request values. In particular, the resolver's HTTPS connection must
// never fire the caller's httptrace hooks for the destination being resolved.
type dnsRequestContext struct{ context.Context }

func (dnsRequestContext) Value(any) any { return nil }

func (r *androidDNSResolver) exchangeDoH(ctx context.Context, endpoint string, query []byte) ([]byte, error) {
	if r.dohClient == nil {
		return nil, errors.New("doh disabled")
	}
	req, err := http.NewRequestWithContext(dnsRequestContext{ctx}, http.MethodPost, endpoint, bytes.NewReader(query))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/dns-message")
	req.Header.Set("Accept", "application/dns-message")

	resp, err := r.dohClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return nil, fmt.Errorf("doh %s returned HTTP %d", endpoint, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, dnsMaxStreamResponse+1))
	if err != nil {
		return nil, err
	}
	if len(body) > dnsMaxStreamResponse {
		return nil, errors.New("doh response too large")
	}
	return body, nil
}

type dnsDummyAddr string

func (a dnsDummyAddr) Network() string { return string(a) }
func (a dnsDummyAddr) String() string  { return "android-dns" }

// dnsPacketConn implements net.Conn and net.PacketConn for Go's pure-Go UDP
// resolver exchange path.
type dnsPacketConn struct {
	resolver *androidDNSResolver
	ctx      context.Context
	cancel   context.CancelFunc

	mu       sync.Mutex
	deadline time.Time
	query    []byte
	done     bool
	closed   bool
}

var _ net.PacketConn = (*dnsPacketConn)(nil)

func (c *dnsPacketConn) Write(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return 0, net.ErrClosed
	}
	c.query = append(c.query[:0], p...)
	c.done = false
	return len(p), nil
}

func (c *dnsPacketConn) Read(b []byte) (int, error) {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return 0, net.ErrClosed
	}
	if c.done {
		c.mu.Unlock()
		return 0, io.EOF
	}
	query := append([]byte(nil), c.query...)
	deadline := c.deadline
	c.done = true
	c.mu.Unlock()

	if len(query) == 0 {
		return 0, io.EOF
	}
	ctx := c.ctx
	var cancel context.CancelFunc
	if !deadline.IsZero() {
		ctx, cancel = context.WithDeadline(ctx, deadline)
		defer cancel()
	}
	resp, err := c.resolver.exchange(ctx, query, false)
	if err != nil {
		return 0, err
	}
	if len(resp) > len(b) {
		// Signal truncation (TC=1) so Go's resolver immediately retries over
		// the TCP stream path, which supports responses up to 64 KiB.
		n := copy(b, resp)
		if n >= 3 {
			b[2] |= 0x02
		}
		return n, nil
	}
	return copy(b, resp), nil
}

func (c *dnsPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, err := c.Read(p)
	return n, dnsDummyAddr("udp"), err
}

func (c *dnsPacketConn) WriteTo(p []byte, _ net.Addr) (int, error) {
	return c.Write(p)
}

func (c *dnsPacketConn) Close() error {
	c.mu.Lock()
	c.closed = true
	c.mu.Unlock()
	c.cancel()
	return nil
}

func (c *dnsPacketConn) LocalAddr() net.Addr  { return dnsDummyAddr("udp") }
func (c *dnsPacketConn) RemoteAddr() net.Addr { return dnsDummyAddr("udp") }

func (c *dnsPacketConn) SetDeadline(t time.Time) error {
	c.mu.Lock()
	c.deadline = t
	c.mu.Unlock()
	return nil
}

func (c *dnsPacketConn) SetReadDeadline(t time.Time) error  { return c.SetDeadline(t) }
func (c *dnsPacketConn) SetWriteDeadline(t time.Time) error { return c.SetDeadline(t) }

// dnsStreamConn implements net.Conn (without net.PacketConn) for Go's pure-Go
// TCP resolver exchange path (2-byte length-prefixed DNS frames).
type dnsStreamConn struct {
	resolver *androidDNSResolver
	ctx      context.Context
	cancel   context.CancelFunc

	mu       sync.Mutex
	deadline time.Time
	reqBuf   []byte
	respBuf  []byte
	respOff  int
	exchDone bool
	closed   bool
}

func (c *dnsStreamConn) Write(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return 0, net.ErrClosed
	}
	c.reqBuf = append(c.reqBuf, p...)
	return len(p), nil
}

func (c *dnsStreamConn) Read(b []byte) (int, error) {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return 0, net.ErrClosed
	}
	if !c.exchDone {
		raw := append([]byte(nil), c.reqBuf...)
		deadline := c.deadline
		c.exchDone = true
		c.mu.Unlock()

		if len(raw) < 2 {
			return 0, errors.New("incomplete tcp dns query")
		}
		qlen := int(binary.BigEndian.Uint16(raw[:2]))
		if qlen < 12 || len(raw) < 2+qlen {
			return 0, errors.New("truncated tcp dns query")
		}
		query := raw[2 : 2+qlen]
		ctx := c.ctx
		var cancel context.CancelFunc
		if !deadline.IsZero() {
			ctx, cancel = context.WithDeadline(ctx, deadline)
			defer cancel()
		}
		resp, err := c.resolver.exchange(ctx, query, true)
		if err != nil {
			return 0, err
		}
		if len(resp) > dnsMaxStreamResponse {
			return 0, errors.New("dns response too large")
		}
		framed := make([]byte, 2+len(resp))
		binary.BigEndian.PutUint16(framed[:2], uint16(len(resp)))
		copy(framed[2:], resp)

		c.mu.Lock()
		if c.closed {
			c.mu.Unlock()
			return 0, net.ErrClosed
		}
		c.respBuf = framed
		c.respOff = 0
	}
	if c.respOff >= len(c.respBuf) {
		c.mu.Unlock()
		return 0, io.EOF
	}
	n := copy(b, c.respBuf[c.respOff:])
	c.respOff += n
	c.mu.Unlock()
	return n, nil
}

func (c *dnsStreamConn) Close() error {
	c.mu.Lock()
	c.closed = true
	c.mu.Unlock()
	c.cancel()
	return nil
}

func (c *dnsStreamConn) LocalAddr() net.Addr  { return dnsDummyAddr("tcp") }
func (c *dnsStreamConn) RemoteAddr() net.Addr { return dnsDummyAddr("tcp") }

func (c *dnsStreamConn) SetDeadline(t time.Time) error {
	c.mu.Lock()
	c.deadline = t
	c.mu.Unlock()
	return nil
}

func (c *dnsStreamConn) SetReadDeadline(t time.Time) error  { return c.SetDeadline(t) }
func (c *dnsStreamConn) SetWriteDeadline(t time.Time) error { return c.SetDeadline(t) }

// updateAndroidDNS updates the active Android system DNS list and reports
// whether it changed.
func updateAndroidDNS(raw string) bool {
	return androidDNS.update(raw, false)
}
