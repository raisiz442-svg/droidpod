package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strings"
	"unicode/utf8"
)

// Canonical file transfer limits and validation rules shared with
// android-app/src/me/hyunseob/droidpod/FileRules.java. The two must stay in sync.
const (
	maxInlineFileBytes = 700 << 10 // 716,800 bytes (fits inside 1 MiB /mcp JSON-RPC body after Base64)
	maxHTTPFileBytes   = 8 << 20   // 8 MiB raw binary via POST /files and GET /files/{id}
	maxFilenameLen     = 128

	fileDestGallery   = "gallery"
	fileDestDownloads = "downloads"

	fileLocInbox   = "inbox"
	fileLocHandles = "handles"

	mimeJPEG = "image/jpeg"
	mimePNG  = "image/png"
	mimeWebP = "image/webp"
	mimePDF  = "application/pdf"
	mimeText = "text/plain"
	mimeCSV  = "text/csv"
)

var (
	galleryMIMEs = map[string]bool{
		mimeJPEG: true,
		mimePNG:  true,
		mimeWebP: true,
	}
	downloadsMIMEs = map[string]bool{
		mimeJPEG: true,
		mimePNG:  true,
		mimeWebP: true,
		mimePDF:  true,
		mimeText: true,
		mimeCSV:  true,
	}
	mimeExtensions = map[string]string{
		mimeJPEG: ".jpg",
		mimePNG:  ".png",
		mimeWebP: ".webp",
		mimePDF:  ".pdf",
		mimeText: ".txt",
		mimeCSV:  ".csv",
	}
)

func normalizeFileMIME(raw string) string {
	s := strings.TrimSpace(raw)
	if idx := strings.IndexByte(s, ';'); idx >= 0 {
		s = strings.TrimSpace(s[:idx])
	}
	s = strings.ToLower(s)
	if s == "image/jpg" {
		return mimeJPEG
	}
	return s
}

func isAllowedFileMIME(mime string) bool {
	return downloadsMIMEs[normalizeFileMIME(mime)]
}

func isMIMEAllowedForDestination(mime, dest string) bool {
	norm := normalizeFileMIME(mime)
	switch dest {
	case fileDestGallery:
		return galleryMIMEs[norm]
	case fileDestDownloads:
		return downloadsMIMEs[norm]
	default:
		return false
	}
}

func extensionForMIME(mime string) string {
	return mimeExtensions[normalizeFileMIME(mime)]
}

func validateFilename(name string) string {
	trimmed := strings.TrimSpace(name)
	if trimmed == "" {
		return "filename must not be blank."
	}
	if trimmed != name {
		return "filename must not have leading or trailing whitespace."
	}
	if utf8.RuneCountInString(name) > maxFilenameLen {
		return fmt.Sprintf("filename must be at most %d characters.", maxFilenameLen)
	}
	if strings.HasPrefix(name, ".") || strings.Contains(name, "..") {
		return "filename must not start with '.' or contain '..'."
	}
	for i := 0; i < len(name); i++ {
		c := name[i]
		if c == '/' || c == '\\' || c == 0 || c < 0x20 || c == 0x7f ||
			c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|' {
			return "filename contains a forbidden character."
		}
	}
	return ""
}

func sanitizeFilename(raw, mime, fallbackBase string) string {
	ext := extensionForMIME(mime)
	base := strings.TrimSpace(raw)
	if base != "" {
		if idx := strings.LastIndexAny(base, "/\\"); idx >= 0 {
			base = strings.TrimSpace(base[idx+1:])
		}
		var b strings.Builder
		b.Grow(min(len(base), maxFilenameLen))
		for i := 0; i < len(base); i++ {
			c := base[i]
			if c < 0x20 || c == 0x7f || c == '/' || c == '\\' || c == ':' ||
				c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|' {
				b.WriteByte('_')
			} else {
				b.WriteByte(c)
			}
		}
		s := strings.TrimSpace(strings.ReplaceAll(b.String(), "..", "_"))
		for strings.HasPrefix(s, ".") {
			s = strings.TrimSpace(s[1:])
		}
		if utf8.RuneCountInString(s) > maxFilenameLen {
			dot := strings.LastIndexByte(s, '.')
			if dot > 0 && utf8.RuneCountInString(s[dot:]) <= 10 {
				suffix := s[dot:]
				keep := maxFilenameLen - utf8.RuneCountInString(suffix)
				s = clipRunes(s, keep) + suffix
			} else {
				s = clipRunes(s, maxFilenameLen)
			}
		}
		if s != "" && validateFilename(s) == "" {
			return s
		}
	}
	if fallbackBase == "" {
		fallbackBase = "file"
	}
	return fallbackBase + ext
}

func matchesMIMEContent(mime string, data []byte) bool {
	if len(data) == 0 {
		return false
	}
	switch normalizeFileMIME(mime) {
	case mimeJPEG:
		return len(data) >= 3 && data[0] == 0xff && data[1] == 0xd8 && data[2] == 0xff
	case mimePNG:
		return len(data) >= 8 && bytes.Equal(data[:8], []byte{0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a})
	case mimeWebP:
		return len(data) >= 12 && string(data[:4]) == "RIFF" && string(data[8:12]) == "WEBP"
	case mimePDF:
		return len(data) >= 5 && string(data[:5]) == "%PDF-"
	case mimeText, mimeCSV:
		return isSafeUTF8Text(data)
	default:
		return false
	}
}

func detectAllowedMIME(declaredMIME, filename string, data []byte) string {
	if len(data) == 0 {
		return ""
	}
	if matchesMIMEContent(mimeJPEG, data) {
		return mimeJPEG
	}
	if matchesMIMEContent(mimePNG, data) {
		return mimePNG
	}
	if matchesMIMEContent(mimeWebP, data) {
		return mimeWebP
	}
	if matchesMIMEContent(mimePDF, data) {
		return mimePDF
	}
	norm := normalizeFileMIME(declaredMIME)
	lowerName := strings.ToLower(filename)
	if norm == mimeCSV || strings.HasSuffix(lowerName, ".csv") {
		if isSafeUTF8Text(data) {
			return mimeCSV
		}
		return ""
	}
	if norm == mimeText || strings.HasSuffix(lowerName, ".txt") {
		if isSafeUTF8Text(data) {
			return mimeText
		}
		return ""
	}
	return ""
}

func isSafeUTF8Text(data []byte) bool {
	if len(data) == 0 {
		return false
	}
	if len(data) >= 4 && data[0] == 'P' && data[1] == 'K' && data[2] == 3 && data[3] == 4 {
		return false
	}
	if len(data) >= 4 && data[0] == 0x7f && data[1] == 'E' && data[2] == 'L' && data[3] == 'F' {
		return false
	}
	if len(data) >= 2 && data[0] == 'M' && data[1] == 'Z' {
		return false
	}
	if bytes.IndexByte(data, 0) >= 0 {
		return false
	}
	if !utf8.Valid(data) {
		return false
	}
	lead := strings.TrimPrefix(string(data), "\uFEFF")
	lead = strings.ToLower(strings.TrimSpace(lead))
	if strings.HasPrefix(lead, "<!doctype") || strings.HasPrefix(lead, "<html") ||
		strings.HasPrefix(lead, "<script") || strings.HasPrefix(lead, "<svg") {
		return false
	}
	return true
}

func isValidSHA256Hex(s string) bool {
	if len(s) != 64 {
		return false
	}
	for i := 0; i < 64; i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}

func sha256HexBytes(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func isValidFileID(id string) bool {
	if id == "" || len(id) > 128 {
		return false
	}
	for i := 0; i < len(id); i++ {
		c := id[i]
		if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
			return false
		}
	}
	return true
}
