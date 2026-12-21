package me.hyunseob.droidpod;

import java.nio.charset.StandardCharsets;

/** JVM tests for FileRules and LocalLink binary file framing. */
final class FileRulesTest {
    static void run() throws Exception {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 0x00};
        byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0};
        byte[] webp = {'R', 'I', 'F', 'F', 1, 2, 3, 4, 'W', 'E', 'B', 'P'};
        byte[] pdf = "%PDF-1.7\n".getBytes(StandardCharsets.UTF_8);

        Check.that(FileRules.matchesMimeContent(FileRules.MIME_PNG, png), "valid png");
        Check.that(FileRules.matchesMimeContent(FileRules.MIME_JPEG, jpeg), "valid jpeg");
        Check.that(FileRules.matchesMimeContent(FileRules.MIME_WEBP, webp), "valid webp");
        Check.that(FileRules.matchesMimeContent(FileRules.MIME_PDF, pdf), "valid pdf");
        Check.that(FileRules.matchesMimeContent(FileRules.MIME_TEXT, "hello\n".getBytes(StandardCharsets.UTF_8)), "valid txt");
        Check.that(FileRules.matchesMimeContent(FileRules.MIME_CSV, "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8)), "valid csv");

        Check.that(!FileRules.matchesMimeContent(FileRules.MIME_PNG, jpeg), "jpeg as png rejected");
        Check.that(!FileRules.matchesMimeContent(FileRules.MIME_TEXT, "<html>hi</html>".getBytes(StandardCharsets.UTF_8)), "html as txt rejected");
        Check.that(!FileRules.matchesMimeContent(FileRules.MIME_TEXT, "<svg></svg>".getBytes(StandardCharsets.UTF_8)), "svg as txt rejected");
        Check.that(!FileRules.matchesMimeContent(FileRules.MIME_TEXT, new byte[] {'P', 'K', 3, 4}), "zip as txt rejected");
        Check.that(!FileRules.matchesMimeContent(FileRules.MIME_TEXT, new byte[] {0x7f, 'E', 'L', 'F'}), "elf as txt rejected");
        Check.that(!FileRules.matchesMimeContent(FileRules.MIME_TEXT, new byte[] {'a', 0, 'b'}), "nul in txt rejected");

        Check.that(!FileRules.isMimeAllowedForDestination(FileRules.MIME_PDF, FileRules.DEST_GALLERY), "pdf not allowed in gallery");
        Check.that(FileRules.isMimeAllowedForDestination(FileRules.MIME_PDF, FileRules.DEST_DOWNLOADS), "pdf allowed in downloads");

        Check.eq(null, FileRules.validateFilename("openchat-cover.png"), "valid filename");
        Check.that(FileRules.validateFilename("../escape.png") != null, "traversal rejected");
        Check.that(FileRules.validateFilename("a/b.png") != null, "slash rejected");
        Check.that(FileRules.validateFilename(".hidden.png") != null, "leading dot rejected");
        Check.eq("cover.png", FileRules.sanitizeFilename("../../dir/cover.png", FileRules.MIME_PNG, "fb"), "sanitized basename");

        // Unicode code-point parity with Go (Hangul + emoji surrogate pairs).
        StringBuilder k50 = new StringBuilder();
        for (int i = 0; i < 50; i++) k50.append('가');
        Check.eq(null, FileRules.validateFilename(k50 + ".png"), "50 Hangul filename valid");
        StringBuilder emoji140 = new StringBuilder();
        for (int i = 0; i < 140; i++) emoji140.append("\uD83D\uDE00");
        String clippedEmoji = FileRules.sanitizeFilename(emoji140 + ".png", FileRules.MIME_PNG, "fb");
        Check.that(clippedEmoji.endsWith(".png"), "emoji clip keeps extension");
        Check.eq(FileRules.MAX_FILENAME_LEN, clippedEmoji.codePointCount(0, clippedEmoji.length()), "emoji clip exact code points");
        Check.eq(null, FileRules.validateFilename(clippedEmoji), "emoji clipped filename valid");

        // Binary framing round-trip and path-aware request size limit.
        Check.eq(LocalLink.MAX_REQUEST_BYTES, LocalLink.maxRequestBytesFor("/rpc"), "rpc stays 1 MiB");
        Check.eq(LocalLink.MAX_FILE_REQUEST_BYTES, LocalLink.maxRequestBytesFor(LocalLink.FILE_UPLOAD_PATH), "file upload gets 8 MiB + header");

        byte[] meta = "{\"caller_id\":\"c1\"}".getBytes(StandardCharsets.UTF_8);
        byte[] framed = LocalLink.encodeFileFrame(meta, png);
        LocalLink.FileFrame decoded = LocalLink.decodeFileFrame(framed);
        Check.eq(new String(meta, StandardCharsets.UTF_8), new String(decoded.metaJson, StandardCharsets.UTF_8), "frame meta round-trip");
        Check.eq(png.length, decoded.data.length, "frame data length round-trip");
        for (int i = 0; i < png.length; i++) {
            Check.eq(png[i], decoded.data[i], "frame byte " + i);
        }
    }
}
