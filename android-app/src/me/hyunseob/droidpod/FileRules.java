package me.hyunseob.droidpod;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared validation rules for {@code phone_files} and the binary file transfer
 * endpoints: allowed destinations, MIME types, magic-byte sniffing, safe file
 * names, SHA-256 verification and size bounds.
 *
 * <p>Plain Java (no {@code android.*} imports) so it runs in the JVM tests
 * alongside {@code tsfunnel/files_rules.go}. The two must stay in sync.
 */
final class FileRules {
    /** Largest raw file accepted inline via MCP phone_files write/get (700 KiB). */
    static final int MAX_INLINE_BYTES = 700 * 1024;
    /** Largest raw file accepted via HTTP POST /files, GET /files/{id} or Share Inbox (8 MiB). */
    static final int MAX_HTTP_FILE_BYTES = 8 * 1024 * 1024;
    /** Maximum length of a sanitized filename in Unicode code points (matches Go utf8.RuneCountInString). */
    static final int MAX_FILENAME_LEN = 128;

    static final String DEST_GALLERY = "gallery";
    static final String DEST_DOWNLOADS = "downloads";

    static final String LOC_INBOX = "inbox";
    static final String LOC_HANDLES = "handles";

    static final String MIME_JPEG = "image/jpeg";
    static final String MIME_PNG = "image/png";
    static final String MIME_WEBP = "image/webp";
    static final String MIME_PDF = "application/pdf";
    static final String MIME_TEXT = "text/plain";
    static final String MIME_CSV = "text/csv";

    static final Set<String> GALLERY_MIMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            MIME_JPEG, MIME_PNG, MIME_WEBP)));

    static final Set<String> DOWNLOADS_MIMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            MIME_JPEG, MIME_PNG, MIME_WEBP, MIME_PDF, MIME_TEXT, MIME_CSV)));

    private static final Map<String, String> MIME_TO_EXT;
    static {
        Map<String, String> m = new HashMap<>();
        m.put(MIME_JPEG, ".jpg");
        m.put(MIME_PNG, ".png");
        m.put(MIME_WEBP, ".webp");
        m.put(MIME_PDF, ".pdf");
        m.put(MIME_TEXT, ".txt");
        m.put(MIME_CSV, ".csv");
        MIME_TO_EXT = Collections.unmodifiableMap(m);
    }

    private FileRules() {}

    static boolean isAllowedDestination(String dest) {
        return DEST_GALLERY.equals(dest) || DEST_DOWNLOADS.equals(dest);
    }

    static boolean isAllowedLocation(String loc) {
        return LOC_INBOX.equals(loc) || LOC_HANDLES.equals(loc);
    }

    static String normalizeMime(String mime) {
        if (mime == null) return "";
        String s = mime.trim();
        int semi = s.indexOf(';');
        if (semi >= 0) s = s.substring(0, semi).trim();
        s = s.toLowerCase(Locale.US);
        if ("image/jpg".equals(s)) return MIME_JPEG;
        return s;
    }

    static boolean isAllowedMime(String mime) {
        return DOWNLOADS_MIMES.contains(normalizeMime(mime));
    }

    static boolean isMimeAllowedForDestination(String mime, String destination) {
        String norm = normalizeMime(mime);
        if (DEST_GALLERY.equals(destination)) return GALLERY_MIMES.contains(norm);
        if (DEST_DOWNLOADS.equals(destination)) return DOWNLOADS_MIMES.contains(norm);
        return false;
    }

    static String extensionForMime(String mime) {
        String ext = MIME_TO_EXT.get(normalizeMime(mime));
        return ext == null ? "" : ext;
    }

    /**
     * Validates a caller-supplied filename strictly: single path component,
     * no separators, no parent-directory traversal, no leading dot, no control
     * characters, bounded length.
     *
     * @return null if valid, or a short reason describing why it was rejected.
     */
    static String validateFilename(String name) {
        if (name == null) return "filename is required.";
        String trimmed = name.trim();
        if (trimmed.isEmpty()) return "filename must not be blank.";
        if (!trimmed.equals(name)) return "filename must not have leading or trailing whitespace.";
        if (name.codePointCount(0, name.length()) > MAX_FILENAME_LEN) {
            return "filename must be at most " + MAX_FILENAME_LEN + " characters.";
        }
        if (name.startsWith(".") || name.contains("..")) {
            return "filename must not start with '.' or contain '..'.";
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c < 0x20 || c == 0x7f
                    || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
                return "filename contains a forbidden character.";
            }
        }
        return null;
    }

    /**
     * Produces a safe filename from an untrusted source (such as an Android
     * ContentResolver DISPLAY_NAME or HTTP upload header), falling back to
     * {@code fallbackBase + extensionForMime(mime)}.
     */
    static String sanitizeFilename(String raw, String mime, String fallbackBase) {
        String ext = extensionForMime(mime);
        if (raw != null) {
            String base = raw.trim();
            int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
            if (slash >= 0) base = base.substring(slash + 1).trim();
            StringBuilder clean = new StringBuilder(Math.min(base.length(), MAX_FILENAME_LEN));
            for (int i = 0; i < base.length(); i++) {
                char c = base.charAt(i);
                if (c < 0x20 || c == 0x7f || c == '/' || c == '\\' || c == ':'
                        || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
                    clean.append('_');
                } else {
                    clean.append(c);
                }
            }
            String s = clean.toString().replace("..", "_").trim();
            while (s.startsWith(".")) s = s.substring(1).trim();
            if (s.codePointCount(0, s.length()) > MAX_FILENAME_LEN) {
                int dot = s.lastIndexOf('.');
                if (dot > 0 && s.codePointCount(dot, s.length()) <= 10) {
                    String suffix = s.substring(dot);
                    int keep = MAX_FILENAME_LEN - suffix.codePointCount(0, suffix.length());
                    s = clipCodePoints(s, keep) + suffix;
                } else {
                    s = clipCodePoints(s, MAX_FILENAME_LEN);
                }
            }
            if (!s.isEmpty() && validateFilename(s) == null) {
                return s;
            }
        }
        String fb = (fallbackBase == null || fallbackBase.isEmpty()) ? "file" : fallbackBase;
        return fb + ext;
    }

    static String clipCodePoints(String s, int maxCodePoints) {
        if (maxCodePoints <= 0 || s.isEmpty()) return "";
        if (s.codePointCount(0, s.length()) <= maxCodePoints) return s;
        return s.substring(0, s.offsetByCodePoints(0, maxCodePoints));
    }

    /** Ensures filename ends with an extension consistent with {@code mime}. */
    static String ensureExtension(String filename, String mime) {
        String ext = extensionForMime(mime);
        if (ext.isEmpty()) return filename;
        String lower = filename.toLowerCase(Locale.US);
        if (MIME_JPEG.equals(normalizeMime(mime)) && (lower.endsWith(".jpg") || lower.endsWith(".jpeg"))) {
            return filename;
        }
        if (lower.endsWith(ext)) return filename;
        int extCp = ext.codePointCount(0, ext.length());
        if (filename.codePointCount(0, filename.length()) + extCp <= MAX_FILENAME_LEN) {
            return filename + ext;
        }
        return clipCodePoints(filename, MAX_FILENAME_LEN - extCp) + ext;
    }

    /**
     * Checks that {@code bytes} actually match the declared {@code mime}.
     * Rejects empty payloads, magic-byte mismatches, HTML/SVG disguised as
     * text, and executable/archive payloads.
     */
    static boolean matchesMimeContent(String mime, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return false;
        String norm = normalizeMime(mime);
        switch (norm) {
            case MIME_JPEG:
                return bytes.length >= 3
                        && (bytes[0] & 0xff) == 0xff
                        && (bytes[1] & 0xff) == 0xd8
                        && (bytes[2] & 0xff) == 0xff;
            case MIME_PNG:
                return bytes.length >= 8
                        && (bytes[0] & 0xff) == 0x89
                        && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                        && bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a && bytes[7] == 0x0a;
            case MIME_WEBP:
                return bytes.length >= 12
                        && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                        && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
            case MIME_PDF:
                return bytes.length >= 5
                        && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D'
                        && bytes[3] == 'F' && bytes[4] == '-';
            case MIME_TEXT:
            case MIME_CSV:
                return isSafeUtf8Text(bytes);
            default:
                return false;
        }
    }

    /**
     * Infers a safe allowed MIME type from magic bytes and an optional declared
     * MIME or filename (used by ShareReceiverActivity when Android hands over
     * {@code application/octet-stream} or {@code image/*}). Returns empty string
     * if the bytes do not match any allowed type.
     */
    static String detectAllowedMime(String declaredMime, String filename, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        if (matchesMimeContent(MIME_JPEG, bytes)) return MIME_JPEG;
        if (matchesMimeContent(MIME_PNG, bytes)) return MIME_PNG;
        if (matchesMimeContent(MIME_WEBP, bytes)) return MIME_WEBP;
        if (matchesMimeContent(MIME_PDF, bytes)) return MIME_PDF;
        String norm = normalizeMime(declaredMime);
        String lowerName = filename == null ? "" : filename.toLowerCase(Locale.US);
        if (MIME_CSV.equals(norm) || lowerName.endsWith(".csv")) {
            return isSafeUtf8Text(bytes) ? MIME_CSV : "";
        }
        if (MIME_TEXT.equals(norm) || lowerName.endsWith(".txt")) {
            return isSafeUtf8Text(bytes) ? MIME_TEXT : "";
        }
        return "";
    }

    private static boolean isSafeUtf8Text(byte[] bytes) {
        if (bytes.length == 0) return false;
        // Reject executable/archive signatures even if somehow valid UTF-8.
        if (bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 3 && bytes[3] == 4) {
            return false;
        }
        if (bytes.length >= 4 && bytes[0] == 0x7f && bytes[1] == 'E' && bytes[2] == 'L' && bytes[3] == 'F') {
            return false;
        }
        if (bytes.length >= 2 && bytes[0] == 'M' && bytes[1] == 'Z') {
            return false;
        }
        for (byte b : bytes) {
            if (b == 0) return false;
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return false;
        }
        String lead = text;
        if (lead.startsWith("\uFEFF")) lead = lead.substring(1);
        lead = lead.trim().toLowerCase(Locale.US);
        if (lead.startsWith("<!doctype") || lead.startsWith("<html")
                || lead.startsWith("<script") || lead.startsWith("<svg")) {
            return false;
        }
        return true;
    }

    static boolean isValidSha256Hex(String hex) {
        if (hex == null || hex.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes == null ? new byte[0] : bytes);
            char[] hex = new char[digest.length * 2];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xff;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0f];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Safe file_id syntax for HTTP path / RPC lookup (alphanumeric, '_', '-'). */
    static boolean isValidFileId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-')) {
                return false;
            }
        }
        return true;
    }
}
