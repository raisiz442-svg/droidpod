package me.hyunseob.droidpod;

import android.content.Context;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONObject;

/**
 * Short-lived, client-bound handles ({@code file_...}) uploaded via HTTP
 * {@code POST /files}, plus client-scoped idempotency tracking for
 * {@code phone_files} {@code write} and {@code copy} calls.
 *
 * <p>Unlike screenshot handles in {@link ImageStore}, uploaded bytes come from
 * the agent itself rather than the phone screen, so they are NOT dropped on
 * screen-off or protected-app detection. They ARE cleared on pause, client
 * revocation, revoke-all, and service teardown, and expire after {@link #TTL_MS}.
 */
final class FileTransferStore {
    private static final String TAG = "DroidPod";

    static final long TTL_MS = 5L * 60L * 1000L;
    static final int MAX_ENTRIES_PER_CLIENT = 8;
    static final long MAX_BYTES_PER_CLIENT = 16L * 1024L * 1024L;
    static final long MAX_BYTES_TOTAL = 32L * 1024L * 1024L;

    private static final int TOKEN_BYTES = 24;
    private static final String PREFIX = "file_";
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final FileTransferStore INSTANCE = new FileTransferStore();

    static FileTransferStore shared() {
        return INSTANCE;
    }

    static final class Entry {
        final String id;
        final String client;
        final byte[] bytes;
        final String filename;
        final String mimeType;
        final String sha256;
        final long createdAt;
        final long storedAt;
        /** "destination\0filename" -> cached first success result. */
        final Map<String, JSONObject> copies = new LinkedHashMap<>();

        Entry(String id, String client, byte[] bytes, String filename, String mimeType,
                String sha256, long createdAt, long storedAt) {
            this.id = id;
            this.client = client;
            this.bytes = bytes;
            this.filename = filename;
            this.mimeType = mimeType;
            this.sha256 = sha256;
            this.createdAt = createdAt;
            this.storedAt = storedAt;
        }

        JSONObject metaJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("file_id", id);
                o.put("filename", filename);
                o.put("mime_type", mimeType);
                o.put("size_bytes", bytes.length);
                o.put("sha256", sha256);
                o.put("created_at", createdAt);
                o.put("download_path", "/files/" + id);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private static final class ClientState {
        int count;
        long bytes;
    }

    private final Object lock = new Object();
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, ClientState> clients = new HashMap<>();
    private long totalBytes;
    private volatile OperationLog writeOps = new OperationLog(256);

    FileTransferStore() {}

    /**
     * Stores an uploaded file for {@code client} and returns its handle.
     * Caller must have validated size, MIME/content, filename, and SHA-256.
     */
    Entry put(String client, byte[] data, String filename, String mimeType, String sha256,
            long createdAt) throws BridgeException {
        if (data == null || data.length == 0) {
            throw BridgeException.notSent("invalid_args", "File content must not be empty.");
        }
        if (data.length > FileRules.MAX_HTTP_FILE_BYTES) {
            throw BridgeException.notSent("file_too_large",
                    "File exceeds the " + FileRules.MAX_HTTP_FILE_BYTES + " byte limit.");
        }
        String c = client == null ? "" : client;
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            purgeExpiredLocked(now);
            while (true) {
                ClientState cs = clients.get(c);
                int count = cs == null ? 0 : cs.count;
                long used = cs == null ? 0 : cs.bytes;
                if (count < MAX_ENTRIES_PER_CLIENT && used + data.length <= MAX_BYTES_PER_CLIENT) {
                    break;
                }
                Entry victim = eldestForLocked(c);
                if (victim == null) {
                    throw BridgeException.notSent("file_too_large",
                            "Uploaded file exceeds per-client handle storage limit.");
                }
                removeLocked(victim);
            }
            while (totalBytes + data.length > MAX_BYTES_TOTAL) {
                Entry victim = eldestLocked();
                if (victim == null) {
                    throw BridgeException.notSent("file_too_large",
                            "Uploaded file exceeds total handle storage limit.");
                }
                removeLocked(victim);
            }
            String id = newIdLocked();
            Entry e = new Entry(id, c, data, filename, mimeType, sha256, createdAt, now);
            entries.put(id, e);
            ClientState cs = clients.get(c);
            if (cs == null) {
                cs = new ClientState();
                clients.put(c, cs);
            }
            cs.count++;
            cs.bytes += data.length;
            totalBytes += data.length;
            return e;
        }
    }

    Entry find(String client, String fileId) {
        String c = client == null ? "" : client;
        String id = fileId == null ? "" : fileId;
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            Entry e = entries.get(id);
            if (e == null) return null;
            if (now - e.storedAt >= TTL_MS) {
                removeLocked(e);
                return null;
            }
            if (!e.client.equals(c)) return null;
            return e;
        }
    }

    /** Active uploaded handles for {@code client}, newest first. */
    List<Entry> list(String client, String query, int limit) {
        String c = client == null ? "" : client;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.US);
        List<Entry> matched = new ArrayList<>();
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            purgeExpiredLocked(now);
            for (Entry e : entries.values()) {
                if (!e.client.equals(c)) continue;
                if (!q.isEmpty() && !e.filename.toLowerCase(Locale.US).contains(q)) continue;
                matched.add(e);
            }
        }
        Collections.reverse(matched);
        if (limit > 0 && matched.size() > limit) {
            return matched.subList(0, limit);
        }
        return matched;
    }

    /** Executes a copy (uploaded handle or screenshot handle) under unified operation_id tracking. */
    interface CopyAction {
        JSONObject run() throws Exception;
    }

    /**
     * Runs {@code action} with client-scoped {@code operation_id} idempotency when
     * {@code operationId} is non-empty, checking the operation log BEFORE looking up
     * the source handle so expired-handle retries still replay the original result.
     */
    JSONObject runCopyWithOperationId(String client, String operationId, String destination,
            String source, String requestedFilename, CopyAction action) throws Exception {
        boolean hasOp = operationId != null && !operationId.isEmpty();
        if (!hasOp) {
            return action.run();
        }
        String opPrint = "copy\0" + destination + "\0" + source + "\0"
                + (requestedFilename == null ? "" : requestedFilename);
        OperationLog.Claim claim = writeOps.begin(client, operationId, opPrint);
        if (claim.state == OperationLog.CONFLICT) {
            throw BridgeException.notSent("operation_id_conflict",
                    "operation_id was already used for a different file operation.");
        }
        if (claim.state == OperationLog.IN_FLIGHT) {
            throw BridgeException.notSent("in_flight",
                    "The same file operation is already in progress.");
        }
        if (claim.state == OperationLog.DONE) {
            JSONObject replayed = withReplayed(claim.result, true);
            replayed.put("operation_id", operationId);
            return replayed;
        }
        try {
            JSONObject base = action.run();
            JSONObject stored = copyOf(base);
            stored.remove("operation_id");
            stored.remove("replayed");
            writeOps.finish(client, operationId, opPrint, stored.toString());
            JSONObject out = copyOf(base);
            out.put("operation_id", operationId);
            if (!out.has("replayed")) out.put("replayed", false);
            return out;
        } catch (BridgeException ex) {
            writeOps.finish(client, operationId, opPrint, null);
            throw ex;
        } catch (Exception ex) {
            writeOps.finish(client, operationId, opPrint, null);
            throw ex;
        }
    }

    /**
     * Copies an uploaded handle to {@code gallery} or {@code downloads}.
     * Idempotent per {@code (destination, effectiveFilename)} while the handle lives;
     * handle cache stores clean storage facts without per-call operation_id/replayed.
     */
    JSONObject copy(Context ctx, String client, String fileId, String destination,
            String requestedFilename) throws BridgeException {
        Entry e = find(client, fileId);
        if (e == null) {
            Log.i(TAG, "phone_files copy: uploaded file_id " + ImageStore.mask(fileId) + " not usable");
            throw ImageStore.notFound();
        }
        String effectiveName = (requestedFilename != null && !requestedFilename.isEmpty())
                ? requestedFilename : e.filename;
        if (!FileRules.isMimeAllowedForDestination(e.mimeType, destination)) {
            throw BridgeException.notSent("invalid_file_type",
                    "File type " + e.mimeType + " cannot be saved to \"" + destination + "\".");
        }
        String copyKey = destination + "\0" + effectiveName;
        try {
            synchronized (e) {
                synchronized (lock) {
                    if (entries.get(e.id) != e || SystemClock.elapsedRealtime() - e.storedAt >= TTL_MS) {
                        if (entries.get(e.id) == e) removeLocked(e);
                        throw ImageStore.notFound();
                    }
                }
                JSONObject cached = e.copies.get(copyKey);
                if (cached != null) {
                    JSONObject replayed = copyOf(cached);
                    replayed.put("replayed", true);
                    return replayed;
                }
                GallerySave.Saved saved = GallerySave.save(
                        ctx, destination, e.bytes, effectiveName, e.mimeType, e.createdAt);
                JSONObject base = saved.toJson(destination);
                base.put("sha256", e.sha256);
                e.copies.put(copyKey, copyOf(base));
                JSONObject out = copyOf(base);
                out.put("replayed", false);
                return out;
            }
        } catch (BridgeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw BridgeException.notSent("save_failed",
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        }
    }

    /**
     * Inline {@code phone_files} {@code write} with client-scoped {@code operation_id}
     * idempotency: retries return {@code replayed: true} without creating a second file.
     */
    JSONObject writeFile(Context ctx, String client, String filename, String mimeType,
            String destination, byte[] data, String sha256, String operationId) throws BridgeException {
        String print = "write\0" + destination + "\0" + filename + "\0" + mimeType + "\0" + sha256;
        OperationLog.Claim claim = writeOps.begin(client, operationId, print);
        if (claim.state == OperationLog.CONFLICT) {
            throw BridgeException.notSent("operation_id_conflict",
                    "operation_id was already used for a different file operation.");
        }
        if (claim.state == OperationLog.IN_FLIGHT) {
            throw BridgeException.notSent("in_flight",
                    "The same file operation is already in progress.");
        }
        if (claim.state == OperationLog.DONE) {
            return withReplayed(claim.result, true);
        }
        try {
            GallerySave.Saved saved = GallerySave.save(
                    ctx, destination, data, filename, mimeType, System.currentTimeMillis());
            JSONObject result = saved.toJson(destination);
            result.put("operation_id", operationId);
            result.put("sha256", sha256);
            result.put("replayed", false);
            writeOps.finish(client, operationId, print, result.toString());
            return result;
        } catch (BridgeException ex) {
            writeOps.finish(client, operationId, print, null);
            throw ex;
        } catch (Exception ex) {
            writeOps.finish(client, operationId, print, null);
            throw BridgeException.notSent("save_failed",
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        }
    }

    void clearClient(String client) {
        if (client == null || client.isEmpty()) return;
        synchronized (lock) {
            Iterator<Entry> it = entries.values().iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (e.client.equals(client)) {
                    untrackLocked(e);
                    it.remove();
                }
            }
        }
    }

    void clear() {
        synchronized (lock) {
            entries.clear();
            clients.clear();
            totalBytes = 0;
        }
    }

    /** For tests: clears both handles and write operation history. */
    void resetForTest() {
        clear();
        writeOps = new OperationLog(256);
    }

    int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    long bytes() {
        synchronized (lock) {
            return totalBytes;
        }
    }

    private static JSONObject withReplayed(String json, boolean replayed) throws BridgeException {
        try {
            JSONObject o = new JSONObject(json);
            o.put("replayed", replayed);
            return o;
        } catch (Exception e) {
            throw BridgeException.unknown("save_unconfirmed", "Could not read cached file operation result.");
        }
    }

    private static JSONObject copyOf(JSONObject o) {
        try {
            return new JSONObject(o.toString());
        } catch (Exception e) {
            return o;
        }
    }

    private void purgeExpiredLocked(long now) {
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (now - e.storedAt >= TTL_MS) {
                untrackLocked(e);
                it.remove();
            }
        }
    }

    private Entry eldestLocked() {
        Iterator<Entry> it = entries.values().iterator();
        return it.hasNext() ? it.next() : null;
    }

    private Entry eldestForLocked(String client) {
        for (Entry e : entries.values()) {
            if (e.client.equals(client)) return e;
        }
        return null;
    }

    private void removeLocked(Entry e) {
        if (entries.remove(e.id) == null) return;
        untrackLocked(e);
    }

    private void untrackLocked(Entry e) {
        ClientState cs = clients.get(e.client);
        if (cs != null) {
            cs.count--;
            cs.bytes -= e.bytes.length;
            if (cs.count <= 0) clients.remove(e.client);
        }
        totalBytes -= e.bytes.length;
        if (totalBytes < 0) totalBytes = 0;
    }

    private String newIdLocked() {
        while (true) {
            byte[] token = new byte[TOKEN_BYTES];
            RANDOM.nextBytes(token);
            String id = PREFIX + Base64.encodeToString(token,
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if (!entries.containsKey(id)) return id;
        }
    }
}
