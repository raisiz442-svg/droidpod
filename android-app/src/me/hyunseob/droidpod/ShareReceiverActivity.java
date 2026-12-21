package me.hyunseob.droidpod;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.util.Log;
import android.view.WindowManager;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Receives files shared from other apps via Android's Share menu
 * ({@code ACTION_SEND} / {@code ACTION_SEND_MULTIPLE}) and adds them to
 * {@link InboxStore} ONLY after explicit confirmation on DroidPod's own UI.
 *
 * <p>Because DroidPod's own windows are always refused to remote agents as
 * {@code protected_ui}, an agent driving another app's share sheet cannot
 * tap the confirmation button on its own.
 */
public final class ShareReceiverActivity extends Activity {
    private static final String TAG = "DroidPod";
    static final int MAX_SHARED_ITEMS = 10;

    private final ExecutorService ioPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-share");
        t.setDaemon(true);
        return t;
    });
    private AlertDialog activeDialog;

    static final class PendingFile {
        final String displayName;
        final String mimeType;
        final byte[] bytes;

        PendingFile(String displayName, String mimeType, byte[] bytes) {
            this.displayName = displayName;
            this.mimeType = mimeType;
            this.bytes = bytes;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        List<Uri> uris = extractUris(getIntent());
        if (uris.isEmpty()) {
            finish();
            return;
        }
        String intentMime = getIntent() == null ? "" : getIntent().getType();

        ioPool.execute(() -> {
            List<PendingFile> ready = new ArrayList<>();
            int skipped = 0;
            int count = Math.min(uris.size(), MAX_SHARED_ITEMS);
            skipped += Math.max(0, uris.size() - count);
            for (int i = 0; i < count; i++) {
                PendingFile pf = readUri(uris.get(i), intentMime);
                if (pf != null) ready.add(pf);
                else skipped++;
            }
            final int skippedFinal = skipped;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ready.isEmpty()) {
                    showUnsupportedDialog();
                } else {
                    showConfirmDialog(ready, skippedFinal);
                }
            });
        });
    }

    @SuppressWarnings("deprecation")
    private static List<Uri> extractUris(Intent intent) {
        List<Uri> out = new ArrayList<>();
        if (intent == null) return out;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri uri = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                    : intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) out.add(uri);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class)
                    : intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) {
                for (Uri u : list) {
                    if (u != null) out.add(u);
                }
            }
        }
        return out;
    }

    private PendingFile readUri(Uri uri, String fallbackMime) {
        if (uri == null) return null;
        try {
            if (!"content".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            ContentResolver resolver = getContentResolver();
            String name = queryDisplayName(resolver, uri);
            String declared = resolver.getType(uri);
            if (declared == null || declared.trim().isEmpty()) declared = fallbackMime;
            byte[] bytes;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) return null;
                bytes = readBounded(in, FileRules.MAX_HTTP_FILE_BYTES);
            }
            if (bytes == null || bytes.length == 0) return null;
            String mime = FileRules.detectAllowedMime(declared, name, bytes);
            if (mime.isEmpty()) return null;
            String safeName = FileRules.ensureExtension(
                    FileRules.sanitizeFilename(name, mime, "shared"), mime);
            return new PendingFile(safeName, mime, bytes);
        } catch (Exception e) {
            Log.w(TAG, "ShareReceiverActivity skipped shared item: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static String queryDisplayName(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (out.size() + n > maxBytes) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private void showUnsupportedDialog() {
        activeDialog = new AlertDialog.Builder(this, R.style.Dialog)
                .setTitle(R.string.share_inbox_title)
                .setMessage(R.string.share_inbox_unsupported)
                .setPositiveButton(android.R.string.ok, (d, w) -> finish())
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void showConfirmDialog(List<PendingFile> files, int skipped) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < files.size(); i++) {
            PendingFile f = files.get(i);
            if (i > 0) body.append('\n');
            body.append("• ").append(f.displayName)
                    .append(" (").append(Formatter.formatShortFileSize(this, f.bytes.length)).append(')');
        }
        if (skipped > 0) {
            body.append("\n\n").append(getString(R.string.share_inbox_skipped, skipped));
        }
        body.append("\n\n").append(getString(R.string.share_inbox_note));

        activeDialog = new AlertDialog.Builder(this, R.style.Dialog)
                .setTitle(R.string.share_inbox_title)
                .setMessage(body.toString())
                .setNegativeButton(R.string.share_inbox_cancel, (d, w) -> finish())
                .setPositiveButton(R.string.share_inbox_confirm, (d, w) -> commitSharedFiles(files))
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void commitSharedFiles(List<PendingFile> files) {
        ioPool.execute(() -> {
            int added = 0;
            for (PendingFile f : files) {
                try {
                    InboxStore.add(getApplicationContext(), f.displayName, f.mimeType, f.bytes);
                    added++;
                } catch (Exception e) {
                    Log.w(TAG, "ShareReceiverActivity failed to store inbox file: " + e.getClass().getSimpleName());
                }
            }
            final int count = added;
            runOnUiThread(() -> {
                if (count > 0) {
                    Toast.makeText(getApplicationContext(),
                            getResources().getQuantityString(R.plurals.share_inbox_added, count, count),
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(getApplicationContext(),
                            R.string.share_inbox_failed,
                            Toast.LENGTH_SHORT).show();
                }
                finish();
            });
        });
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        ioPool.shutdownNow();
        super.onDestroy();
    }
}
