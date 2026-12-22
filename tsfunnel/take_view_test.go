package main

import (
	"encoding/json"
	"html"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"testing"
)

func TestTakeViewShell(t *testing.T) {
	app, _, _ := newTestApp(t)
	labelAttr := regexp.MustCompile(`data-labels="([^"]*)"`)
	labelUse := regexp.MustCompile(`labels\.([a-z_]+)`)
	for locale, cat := range catalogs {
		req := httptest.NewRequest(http.MethodGet, "/take?request=ignored", nil)
		req.Header.Set("Accept-Language", locale)
		rec := httptest.NewRecorder()
		app.ServeHTTP(rec, req)
		body := rec.Body.String()
		for _, want := range []string{`<html lang="` + locale + `">`, cat.T("take_claim"), cat.T("take_setup"), `id="viewer" hidden`, `src="/take/assets/take.js?v=` + takeJSVersion + `"`, `href="/take/assets/take.css?v=` + takeCSSVersion + `"`} {
			if !strings.Contains(body, want) {
				t.Errorf("%s: viewer lacks %q", locale, want)
			}
		}
		if strings.Contains(body, "ignored") || rec.Header().Get("Set-Cookie") != "" || app.take.blocked() {
			t.Error("GET must serve only a passive shell")
		}
		for _, directive := range []string{"default-src 'none'", "connect-src 'self'", "img-src 'self' data: blob:", "frame-ancestors 'none'", "form-action 'none'"} {
			if !strings.Contains(rec.Header().Get("Content-Security-Policy"), directive) {
				t.Errorf("missing %q", directive)
			}
		}
		var labels map[string]string
		attr := labelAttr.FindStringSubmatch(body)
		if len(attr) != 2 || json.Unmarshal([]byte(html.UnescapeString(attr[1])), &labels) != nil {
			t.Fatal("unreadable labels")
		}
		for _, m := range labelUse.FindAllSubmatch(takeJS, -1) {
			if k := string(m[1]); labels[k] == "" || labels[k] != cat.T(k) {
				t.Errorf("%s: missing viewer label %q", locale, k)
			}
		}
	}
}

func TestTakeViewRoutes(t *testing.T) {
	app, _, _ := newTestApp(t)
	for _, tc := range []struct {
		method, path, mime string
		code               int
	}{
		{"GET", "/take/", "text/html", 200},
		{"GET", "/take/assets/take.js", "text/javascript", 200},
		{"GET", "/take/assets/take.js?v=" + takeJSVersion, "text/javascript", 200},
		{"GET", "/take/assets/take.css?v=" + takeCSSVersion, "text/css", 200},
		{"GET", "/take/assets/take.css", "text/css", 200},
		{"GET", "/take/assets/take.html", "", 404},
		{"HEAD", "/take", "text/html", 200},
		{"POST", "/take", "", 405},
	} {
		rec := httptest.NewRecorder()
		app.ServeHTTP(rec, httptest.NewRequest(tc.method, tc.path, nil))
		h := rec.Header()
		if rec.Code != tc.code || h.Get("Cache-Control") != "no-store" || !strings.HasPrefix(h.Get("Content-Type"), tc.mime) || h.Get("Access-Control-Allow-Origin") != "" {
			t.Errorf("%s %s: got %d %v", tc.method, tc.path, rec.Code, h)
		}
		if tc.method == "HEAD" && rec.Body.Len() != 0 {
			t.Error("HEAD has body")
		}
	}
}
