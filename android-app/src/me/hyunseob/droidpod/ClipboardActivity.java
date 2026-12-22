package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Android 10+ lets an ordinary app read the clipboard only with window focus.
 * A read briefly opens a separate task. Writes never take focus. */
public final class ClipboardActivity extends Activity {
    private static final int MAX_MS = 2000;
    private static final int CLOSE_MS = 500;
    private static final String REQUEST_ID = "clipboard_request";
    private static final String SENSITIVE = "android.content.extra.IS_SENSITIVE";
    private static final AtomicReference<Request> pending = new AtomicReference<>();

    private static final class Request {
        final String id = UUID.randomUUID().toString();
        final CountDownLatch done = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final long deadline;
        volatile boolean cancelled;
        JSONObject result;
        BridgeException error;

        Request(long deadline) { this.deadline = deadline; }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable close = this::finishAndRemoveTask;
    private Request request;
    private boolean handled;

    static JSONObject write(Context ctx, String text) throws Exception {
        ClipData clip = ClipData.newPlainText("DroidPod", text);
        try {
            ctx.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        } catch (RuntimeException e) {
            throw BridgeException.unknown("clipboard_unavailable", "Could not confirm clipboard write.");
        }
        return new JSONObject().put("outcome", "sent").put("action", "write");
    }

    static JSONObject read(Context ctx, long deadline) throws Exception {
        if (Build.VERSION.SDK_INT < 29) return readFocused(ctx);
        Request r = new Request(Math.min(deadline, SystemClock.uptimeMillis() + MAX_MS));
        pending.set(r);
        try {
            ctx.startActivity(new Intent(ctx, ClipboardActivity.class)
                    .putExtra(REQUEST_ID, r.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
            if (r.done.await(r.deadline - SystemClock.uptimeMillis(), TimeUnit.MILLISECONDS)) {
                // Let the previous app regain focus, but keep a completed read even if destruction lags.
                r.closed.await(Math.min(CLOSE_MS, r.deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
                if (r.error != null) throw r.error;
                if (r.result != null) return r.result;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            throw unavailable();
        } finally {
            r.cancelled = true;
            pending.compareAndSet(r, null);
        }
        throw unavailable();
    }

    private static BridgeException unavailable() {
        return BridgeException.notSent("clipboard_unavailable", "Could not read clipboard text.");
    }

    static JSONObject readFocused(Context ctx) throws Exception {
        ClipData clip = ctx.getSystemService(ClipboardManager.class).getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) throw unavailable();
        // Never coerce a URI or intent into text or open a content provider.
        CharSequence raw = clip.getItemAt(0).getText();
        if (raw == null) throw unavailable();
        PersistableBundle extras = clip.getDescription().getExtras();
        String text = raw.toString();
        Prefs.getPairingCode(ctx);
        Prefs.webhookUrl(ctx);
        String authKey = ctx.getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).getString(Prefs.KEY_AUTHKEY, "");
        if (text.contains("tskey-") || (!authKey.isEmpty() && text.contains(authKey))
                || (extras != null && extras.getBoolean(SENSITIVE))
                || !text.equals(Prefs.redactOwnSecrets(text))
                || (Prefs.sensitiveGuardEnabled(ctx) && GuardText.matches(text, NotificationBridgeService.protectedTexts()))) {
            throw BridgeException.guarded("clipboard_protected", "Protected clipboard content.");
        }
        return new JSONObject().put("outcome", "sent").put("action", "read").put("text", text);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // A delayed launch must never claim a newer call.
        Request r = pending.get();
        if (r == null || !r.id.equals(getIntent().getStringExtra(REQUEST_ID)) || !pending.compareAndSet(r, null)) {
            finishAndRemoveTask();
            return;
        }
        request = r;
        main.postAtTime(close, r.deadline);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || handled || request == null) return;
        handled = true;
        try {
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (request.cancelled || SystemClock.uptimeMillis() >= request.deadline) return;
            if (Prefs.isPaused(this)) throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
            if (ax == null) throw AccessibilityMonitor.disconnected(this);
            ax.guardScreen(false); // This activity itself is now in front.
            ax.guardInput(false);
            request.result = readFocused(this);
        } catch (BridgeException e) {
            request.error = e;
        } catch (Exception e) {
            request.error = unavailable();
        } finally {
            request.done.countDown();
            finishAndRemoveTask();
        }
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(close);
        if (request != null) {
            request.closed.countDown();
            request.done.countDown();
        }
        super.onDestroy();
    }
}
