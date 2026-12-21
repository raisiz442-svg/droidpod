package me.hyunseob.droidpod;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import org.json.JSONObject;

/**
 * Writes validated files into the phone's shared storage ({@code Pictures/DroidPod}
 * for {@code gallery} and {@code Download/DroidPod} for {@code downloads}), for
 * {@code phone_files}. Nothing else in DroidPod writes to shared storage.
 *
 * <p>On Android 10 and newer the file becomes a MediaStore row the app owns:
 * inserted as pending, written, then published, so no gallery or file manager
 * shows a half-written file, and a failed write deletes the row again. On
 * Android 9 and older MediaStore has no scoped storage: the file goes directly
 * to {@code Pictures/DroidPod} or {@code Download/DroidPod} and a row points at
 * it, which needs the {@code WRITE_EXTERNAL_STORAGE} permission the phone's
 * owner grants there. A write that fails there deletes the partial file (and
 * any row it had inserted), so nothing is left behind.
 *
 * <p>When MediaStore renames a file because the name is already taken, the
 * name it actually stored (DISPLAY_NAME) is the one reported back.
 */
final class GallerySave {
    /** Album / subfolder under the phone's Pictures and Download directories. */
    static final String ALBUM = "DroidPod";

    private static final String GALLERY_PATH = Environment.DIRECTORY_PICTURES + "/" + ALBUM;
    private static final String DOWNLOADS_PATH = Environment.DIRECTORY_DOWNLOADS + "/" + ALBUM;
    private static final String JPEG = "image/jpeg";

    /** The MediaStore calls one save makes; a fake stands in for them in tests. */
    interface Store {
        Uri insert(ContentValues values);

        OutputStream open(Uri uri) throws IOException;

        int update(Uri uri, ContentValues values);

        int delete(Uri uri);

        /** The DISPLAY_NAME MediaStore actually stored for uri, or null when unknown. */
        String displayName(Uri uri);
    }

    /** The file calls an Android 9 save makes; a fake can make the write fail in tests. */
    interface Files {
        OutputStream open(File file) throws IOException;

        boolean delete(File file);
    }

    private static volatile Store testStore;
    private static volatile Store testDownloadsStore;
    private static volatile Files testFiles;

    static void setStoreForTest(Store store) {
        testStore = store;
    }

    static void setDownloadsStoreForTest(Store store) {
        testDownloadsStore = store;
    }

    static void setFilesForTest(Files files) {
        testFiles = files;
    }

    private GallerySave() {}

    /** What a successful save leaves in shared storage. */
    static final class Saved {
        final String fileName;
        final String path;
        /** MediaStore content URI; null on Android 9 when the row insert was refused. */
        final String uri;
        final int sizeBytes;
        final String mimeType;

        Saved(String fileName, String path, String uri, int sizeBytes) {
            this(fileName, path, uri, sizeBytes, JPEG);
        }

        Saved(String fileName, String path, String uri, int sizeBytes, String mimeType) {
            this.fileName = fileName;
            this.path = path;
            this.uri = uri;
            this.sizeBytes = sizeBytes;
            this.mimeType = mimeType == null || mimeType.isEmpty() ? JPEG : mimeType;
        }

        /** The {@code phone_files} save/copy result: outcome sent plus storage facts. */
        JSONObject toJson(String destination) {
            JSONObject out = new JSONObject();
            try {
                out.put("outcome", BridgeException.SENT);
                out.put("destination", destination);
                out.put("file_name", fileName);
                out.put("path", path);
                if (uri != null) out.put("uri", uri);
                out.put("mime_type", mimeType);
                out.put("size_bytes", sizeBytes);
                out.put("verified", true);
                out.put("published", true);
            } catch (Exception impossible) {
                // JSONObject.put throws only for a null key or a non-finite number.
            }
            return out;
        }
    }

    /** The file name a capture taken at {@code capturedAt} gets: droidpod-yyyyMMdd-HHmmss.jpg. */
    static String fileName(long capturedAt) {
        return fileName(capturedAt, JPEG);
    }

    /** Default timestamped filename for {@code mimeType}. */
    static String fileName(long timestampMs, String mimeType) {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        String ext = FileRules.extensionForMime(mimeType);
        if (ext.isEmpty()) ext = ".jpg";
        return "droidpod-" + format.format(new Date(timestampMs)) + ext;
    }

    /**
     * Saves {@code jpeg} into Pictures/DroidPod. Fails with
     * {@code storage_permission_required} (Android 9 and older without the
     * permission) or {@code gallery_failed} (the phone refused the write), and
     * leaves nothing behind in the gallery in either case.
     */
    static Saved save(Context ctx, byte[] jpeg, long capturedAt) throws BridgeException {
        return save(ctx, FileRules.DEST_GALLERY, jpeg, fileName(capturedAt, JPEG), JPEG, capturedAt);
    }

    /**
     * Saves {@code data} into {@code gallery} (Pictures/DroidPod) or
     * {@code downloads} (Download/DroidPod). Never overwrites existing files.
     */
    static Saved save(Context ctx, String destination, byte[] data, String name, String mimeType,
            long timestampMs) throws BridgeException {
        boolean isGallery = FileRules.DEST_GALLERY.equals(destination);
        if (!isGallery && !FileRules.DEST_DOWNLOADS.equals(destination)) {
            throw BridgeException.notSent("invalid_args",
                    "destination must be \"gallery\" or \"downloads\".");
        }
        String normMime = FileRules.normalizeMime(mimeType);
        if (!FileRules.isMimeAllowedForDestination(normMime, destination)) {
            throw BridgeException.notSent("invalid_file_type",
                    "File type " + normMime + " is not allowed for destination \"" + destination + "\".");
        }
        String finalName = (name == null || name.trim().isEmpty())
                ? fileName(timestampMs, normMime)
                : FileRules.ensureExtension(name.trim(), normMime);
        try {
            Store store = isGallery ? store(ctx) : downloadsStore(ctx);
            return Build.VERSION.SDK_INT >= 29
                    ? saveScoped(store, isGallery, data, finalName, normMime, timestampMs)
                    : saveLegacy(ctx, store, isGallery, data, finalName, normMime, timestampMs);
        } catch (BridgeException e) {
            throw e;
        } catch (Exception e) {
            if (isGallery) {
                throw BridgeException.notSent("gallery_failed", "The gallery refused the image: " + message(e));
            }
            throw BridgeException.notSent("save_failed", "Could not save file to Downloads: " + message(e));
        }
    }

    /** Android 10 and newer: a MediaStore row we own, pending until it is complete. */
    static Saved saveScoped(Store store, byte[] jpeg, String name, long capturedAt) throws Exception {
        return saveScoped(store, true, jpeg, name, JPEG, capturedAt);
    }

    static Saved saveScoped(Store store, boolean isGallery, byte[] data, String name,
            String mimeType, long timestampMs) throws Exception {
        String relPath = isGallery ? GALLERY_PATH : DOWNLOADS_PATH;
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
        if (isGallery) {
            values.put(MediaStore.MediaColumns.DATE_TAKEN, timestampMs);
        }
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = store.insert(values);
        if (uri == null) throw new IOException("MediaStore took no entry for " + name);
        boolean published = false;
        try {
            write(store, uri, data);
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (store.update(uri, done) != 1) {
                throw new IOException("the entry was no longer pending");
            }
            published = true;
        } finally {
            // A half-written file must not be left behind for apps to see.
            if (!published) store.delete(uri);
        }
        String actual = actualName(store, uri, name);
        return new Saved(actual, relPath + "/" + actual, uri.toString(), data.length, mimeType);
    }

    /** Android 9 and older: the file goes to public storage, and a row points at it. */
    static Saved saveLegacy(Context ctx, Store store, byte[] jpeg, String name, long capturedAt)
            throws Exception {
        return saveLegacy(ctx, store, true, jpeg, name, JPEG, capturedAt);
    }

    static Saved saveLegacy(Context ctx, Store store, boolean isGallery, byte[] data, String name,
            String mimeType, long timestampMs) throws Exception {
        if (ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            throw BridgeException.notSent("storage_permission_required",
                    "Android 9 and older need the storage permission to write to shared storage."
                            + " Grant it to DroidPod in the phone's Settings > Apps > DroidPod > Permissions.");
        }
        String rootDir = isGallery ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DOWNLOADS;
        String relPath = isGallery ? GALLERY_PATH : DOWNLOADS_PATH;
        File dir = new File(Environment.getExternalStoragePublicDirectory(rootDir), ALBUM);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir.getAbsolutePath());
        }
        File file = freeName(dir, name);
        Uri uri = null;
        try {
            writeLegacy(file, data);
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DATA, file.getAbsolutePath());
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, file.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            if (isGallery) {
                values.put(MediaStore.MediaColumns.DATE_TAKEN, timestampMs);
            }
            values.put(MediaStore.MediaColumns.SIZE, (long) data.length);
            uri = store.insert(values);
            if (uri == null) {
                // The file is on the phone either way; without the row only the name is known.
                return new Saved(file.getName(), relPath + "/" + file.getName(), null, data.length, mimeType);
            }
            String actual = actualName(store, uri, file.getName());
            return new Saved(actual, relPath + "/" + actual, uri.toString(), data.length, mimeType);
        } catch (Exception e) {
            // No pending row exists here: remove the partial or orphaned file and
            // any row this save inserted before it failed.
            if (uri != null) {
                try {
                    store.delete(uri);
                } catch (Exception ignored) {
                }
            }
            try {
                files().delete(file);
            } catch (Exception ignored) {
            }
            throw e;
        }
    }

    /** The DISPLAY_NAME MediaStore stored, which differs from the requested one on a collision. */
    private static String actualName(Store store, Uri uri, String requested) {
        try {
            String actual = store.displayName(uri);
            if (actual != null && !actual.trim().isEmpty()) return actual.trim();
        } catch (Exception ignored) {
        }
        return requested;
    }

    /** {@code name}, or {@code stem-1.ext} when that name is already taken on disk. */
    private static File freeName(File dir, String name) {
        File file = new File(dir, name);
        if (!file.exists()) return file;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; file.exists() && i < 1000; i++) {
            file = new File(dir, stem + "-" + i + ext);
        }
        return file;
    }

    private static void write(Store store, Uri uri, byte[] jpeg) throws IOException {
        OutputStream out = store.open(uri);
        if (out == null) throw new IOException("no stream for " + uri);
        try {
            out.write(jpeg);
        } finally {
            out.close();
        }
    }

    private static void writeLegacy(File file, byte[] jpeg) throws IOException {
        OutputStream out = files().open(file);
        if (out == null) throw new IOException("no stream for " + file.getAbsolutePath());
        try {
            out.write(jpeg);
        } finally {
            out.close();
        }
    }

    private static Files files() {
        Files fake = testFiles;
        if (fake != null) return fake;
        return new Files() {
            @Override
            public OutputStream open(File file) throws IOException {
                return new FileOutputStream(file);
            }

            @Override
            public boolean delete(File file) {
                return file.delete();
            }
        };
    }

    private static Store store(Context ctx) {
        Store fake = testStore;
        if (fake != null) return fake;
        return mediaStore(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
    }

    private static Store downloadsStore(Context ctx) {
        Store fake = testDownloadsStore != null ? testDownloadsStore : testStore;
        if (fake != null) return fake;
        Uri collection = Build.VERSION.SDK_INT >= 29
                ? MediaStore.Downloads.EXTERNAL_CONTENT_URI
                : MediaStore.Files.getContentUri("external");
        return mediaStore(ctx, collection);
    }

    private static Store mediaStore(Context ctx, Uri collection) {
        ContentResolver resolver = ctx.getContentResolver();
        return new Store() {
            @Override
            public Uri insert(ContentValues values) {
                return resolver.insert(collection, values);
            }

            @Override
            public OutputStream open(Uri uri) throws IOException {
                return resolver.openOutputStream(uri);
            }

            @Override
            public int update(Uri uri, ContentValues values) {
                return resolver.update(uri, values, null, null);
            }

            @Override
            public int delete(Uri uri) {
                return resolver.delete(uri, null, null);
            }

            @Override
            public String displayName(Uri uri) {
                try (Cursor c = resolver.query(uri,
                        new String[] {MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst()) return c.getString(0);
                } catch (Exception ignored) {
                }
                return null;
            }
        };
    }

    private static String message(Exception e) {
        String text = e.getMessage();
        return text == null || text.isEmpty() ? e.getClass().getSimpleName() : text;
    }
}
