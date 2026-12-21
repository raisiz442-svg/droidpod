package me.hyunseob.droidpod;

import android.content.Context;
import android.util.Base64;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Persistent inbox for files explicitly shared to DroidPod by the phone owner
 * through Android's Share menu ({@link ShareReceiverActivity}).
 *
 * <p>Stored inside {@link Context#getNoBackupFilesDir()} (excluded from cloud
 * backup and device transfer), bounded in count, per-file size, total bytes
 * and retention time (24 hours). Never stores source app package names or
 * original content URIs.
 */
final class InboxStore {
    private static final String TAG = "DroidPod";

    static final String PREFIX = "inbox_";
    static final long TTL_MS = 24L * 60L * 60L * 1000L;
    static final int MAX_FILES = 32;
    static final long MAX_TOTAL_BYTES = 64L * 1024L * 1024L;

    private static final int TOKEN_BYTES = 24;
    private static final String DIR_NAME = "inbox";
    private static final String INDEX_FILE = "index.json";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Object LOCK = new Object();

    static final class Entry {
        final String id;
        final String filename;
        final String mimeType;
        final int sizeBytes;
        final String sha256;
        final long createdAt;
        final long expiresAt;

        Entry(String id, String filename, String mimeType, int sizeBytes, String sha256,
                long createdAt, long expiresAt) {
            this.id = id;
            this.filename = filename;
            this.mimeType = mimeType;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("file_id", id);
                o.put("filename", filename);
                o.put("mime_type", mimeType);
                o.put("size_bytes", sizeBytes);
                o.put("sha256", sha256);
                o.put("created_at", createdAt);
                o.put("expires_at", expiresAt);
                o.put("download_path", "/files/" + id);
            } catch (Exception ignored) {
            }
            return o;
        }

        static Entry fromJson(JSONObject o) {
            if (o == null) return null;
            String id = o.optString("file_id", "");
            String filename = o.optString("filename", "");
            String mime = o.optString("mime_type", "");
            int size = o.optInt("size_bytes", -1);
            String sha = o.optString("sha256", "");
            long created = o.optLong("created_at", 0L);
            long expires = o.optLong("expires_at", 0L);
            if (!id.startsWith(PREFIX) || !FileRules.isValidFileId(id)
                    || FileRules.validateFilename(filename) != null
                    || !FileRules.isAllowedMime(mime)
                    || size <= 0 || size > FileRules.MAX_HTTP_FILE_BYTES
                    || !FileRules.isValidSha256Hex(sha)
                    || created <= 0L || expires <= created) {
                return null;
            }
            return new Entry(id, filename, mime, size, sha, created, expires);
        }
    }

    static final class Loaded {
        final Entry entry;
        final byte[] bytes;

        Loaded(Entry entry, byte[] bytes) {
            this.entry = entry;
            this.bytes = bytes;
        }
    }

    private InboxStore() {}

    static File dir(Context ctx) {
        return new File(ctx.getNoBackupFilesDir(), DIR_NAME);
    }

    /**
     * Adds one owner-confirmed shared file to the inbox. Validates MIME,
     * magic bytes and size, sanitizes filename, and enforces storage caps.
     */
    static Entry add(Context ctx, String rawFilename, String declaredMime, byte[] bytes) throws IOException {
        return add(ctx, rawFilename, declaredMime, bytes, System.currentTimeMillis());
    }

    static Entry add(Context ctx, String rawFilename, String declaredMime, byte[] bytes, long nowMs)
            throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("empty file");
        }
        if (bytes.length > FileRules.MAX_HTTP_FILE_BYTES) {
            throw new IOException("file exceeds 8 MiB limit");
        }
        String mime = FileRules.detectAllowedMime(declaredMime, rawFilename, bytes);
        if (mime.isEmpty()) {
            throw new IOException("unsupported file type");
        }
        String fallback = "shared-" + (nowMs / 1000L);
        String filename = FileRules.ensureExtension(
                FileRules.sanitizeFilename(rawFilename, mime, fallback), mime);
        String sha256 = FileRules.sha256Hex(bytes);

        synchronized (LOCK) {
            File inboxDir = dir(ctx);
            if (!inboxDir.isDirectory() && !inboxDir.mkdirs()) {
                throw new IOException("cannot create inbox directory");
            }
            List<Entry> list = loadAndPurgeLocked(inboxDir, nowMs, true);
            List<Entry> victims = new ArrayList<>();
            long total = 0L;
            for (Entry e : list) total += e.sizeBytes;
            while (!list.isEmpty() && (list.size() >= MAX_FILES || total + bytes.length > MAX_TOTAL_BYTES)) {
                Entry victim = list.remove(0);
                total -= victim.sizeBytes;
                victims.add(victim);
            }
            String id = newId(inboxDir);
            File target = dataFile(inboxDir, id);
            writeAtomic(target, bytes);
            Entry added = new Entry(id, filename, mime, bytes.length, sha256, nowMs, nowMs + TTL_MS);
            list.add(added);
            try {
                saveIndexLocked(inboxDir, list);
            } catch (IOException e) {
                deleteQuietly(target);
                throw e;
            }
            // Delete evicted files only after the new data file and index are safely committed.
            for (Entry v : victims) deleteQuietly(dataFile(inboxDir, v.id));
            return added;
        }
    }

    /** Lists non-expired inbox entries, newest first. */
    static List<Entry> list(Context ctx, String query, int limit) {
        return list(ctx, query, limit, System.currentTimeMillis());
    }

    static List<Entry> list(Context ctx, String query, int limit, long nowMs) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.US);
        synchronized (LOCK) {
            File inboxDir = dir(ctx);
            if (!inboxDir.isDirectory()) return Collections.emptyList();
            List<Entry> all;
            try {
                all = loadAndPurgeLocked(inboxDir, nowMs, false);
            } catch (IOException e) {
                return Collections.emptyList();
            }
            List<Entry> out = new ArrayList<>();
            for (int i = all.size() - 1; i >= 0; i--) {
                Entry e = all.get(i);
                if (!q.isEmpty() && !e.filename.toLowerCase(Locale.US).contains(q)) continue;
                out.add(e);
                if (limit > 0 && out.size() >= limit) break;
            }
            return out;
        }
    }

    /** Loads one non-expired inbox entry and its exact bytes, or null if absent/expired. */
    static Loaded get(Context ctx, String fileId) {
        return get(ctx, fileId, System.currentTimeMillis());
    }

    static Loaded get(Context ctx, String fileId, long nowMs) {
        if (fileId == null || !fileId.startsWith(PREFIX) || !FileRules.isValidFileId(fileId)) {
            return null;
        }
        synchronized (LOCK) {
            File inboxDir = dir(ctx);
            if (!inboxDir.isDirectory()) return null;
            List<Entry> all;
            try {
                all = loadAndPurgeLocked(inboxDir, nowMs, false);
            } catch (IOException e) {
                return null;
            }
            Entry found = null;
            for (Entry e : all) {
                if (e.id.equals(fileId)) {
                    found = e;
                    break;
                }
            }
            if (found == null) return null;
            File f = dataFile(inboxDir, found.id);
            if (!f.isFile()) {
                all.remove(found);
                saveIndexQuietly(inboxDir, all);
                return null;
            }
            try {
                byte[] bytes = readBytesBounded(f, FileRules.MAX_HTTP_FILE_BYTES);
                if (bytes.length != found.sizeBytes) {
                    all.remove(found);
                    deleteQuietly(f);
                    saveIndexQuietly(inboxDir, all);
                    return null;
                }
                return new Loaded(found, bytes);
            } catch (IOException e) {
                Log.w(TAG, "InboxStore read failed: " + e.getClass().getSimpleName());
                return null;
            }
        }
    }

    /** Deletes all files in the inbox. */
    static void clear(Context ctx) {
        synchronized (LOCK) {
            File inboxDir = dir(ctx);
            if (!inboxDir.isDirectory()) return;
            File[] files = inboxDir.listFiles();
            if (files != null) {
                for (File f : files) deleteQuietly(f);
            }
        }
    }

    private static List<Entry> loadAndPurgeLocked(File inboxDir, long nowMs, boolean strictOnCorrupt)
            throws IOException {
        File idx = new File(inboxDir, INDEX_FILE);
        List<Entry> list = new ArrayList<>();
        boolean dirty = false;
        java.util.Set<String> activeNames = new java.util.HashSet<>();
        if (idx.isFile()) {
            try {
                byte[] raw = readBytesBounded(idx, 512 * 1024);
                JSONArray arr = new JSONArray(new String(raw, StandardCharsets.UTF_8));
                for (int i = 0; i < arr.length(); i++) {
                    Entry e = Entry.fromJson(arr.optJSONObject(i));
                    if (e == null) {
                        dirty = true;
                        continue;
                    }
                    File f = dataFile(inboxDir, e.id);
                    if (nowMs >= e.expiresAt || !f.isFile()) {
                        deleteQuietly(f);
                        dirty = true;
                        continue;
                    }
                    list.add(e);
                    activeNames.add(f.getName());
                }
            } catch (Exception e) {
                Log.w(TAG, "InboxStore index unreadable; preserving existing file: " + e.getClass().getSimpleName());
                if (strictOnCorrupt) {
                    throw new IOException("inbox index unreadable");
                }
                throw new IOException("inbox index unreadable", e);
            }
            // Clean up orphan .tmp and unreferenced .bin files once index loaded cleanly.
            File[] children = inboxDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    String n = child.getName();
                    if (INDEX_FILE.equals(n)) continue;
                    if (n.endsWith(".tmp") || (n.endsWith(".bin") && !activeNames.contains(n))) {
                        deleteQuietly(child);
                    }
                }
            }
        }
        if (dirty) saveIndexQuietly(inboxDir, list);
        return list;
    }

    private static void saveIndexLocked(File inboxDir, List<Entry> list) throws IOException {
        JSONArray arr = new JSONArray();
        for (Entry e : list) arr.put(e.toJson());
        writeAtomic(new File(inboxDir, INDEX_FILE), arr.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void saveIndexQuietly(File inboxDir, List<Entry> list) {
        try {
            saveIndexLocked(inboxDir, list);
        } catch (IOException e) {
            Log.w(TAG, "InboxStore index save failed: " + e.getClass().getSimpleName());
        }
    }

    private static File dataFile(File inboxDir, String id) {
        return new File(inboxDir, id + ".bin");
    }

    private static String newId(File inboxDir) {
        while (true) {
            byte[] token = new byte[TOKEN_BYTES];
            RANDOM.nextBytes(token);
            String id = PREFIX + Base64.encodeToString(token,
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if (!dataFile(inboxDir, id).exists()) return id;
        }
    }

    private static void writeAtomic(File target, byte[] bytes) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw e;
        }
        // POSIX rename replaces target atomically without ever deleting target first.
        if (!tmp.renameTo(target)) {
            deleteQuietly(tmp);
            throw new IOException("atomic rename failed for " + target.getName());
        }
    }

    private static byte[] readBytesBounded(File file, int maxBytes) throws IOException {
        long len = file.length();
        if (len < 0 || len > maxBytes) {
            throw new IOException("file exceeds bound");
        }
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) len);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (out.size() + n > maxBytes) throw new IOException("file exceeds bound");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void deleteQuietly(File f) {
        try {
            if (f != null) f.delete();
        } catch (Exception ignored) {
        }
    }
}
