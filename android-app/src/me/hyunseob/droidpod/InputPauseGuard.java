package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The bridge runs a whole input on one RPC thread. Check again right before each
 * handoff to Android: finding a target, moving the cursor or waiting for focus
 * may outlive a pause, even if the owner has resumed in the meantime.
 */
final class InputPauseGuard {
    private static final String EPOCH = "input_pause_epoch";
    private static final ThreadLocal<InputPauseGuard> current = new ThreadLocal<>();
    final long epoch;
    final boolean pausedAtArrival;
    private boolean attempted;

    private InputPauseGuard(Context ctx) {
        epoch = prefs(ctx).getLong(EPOCH, 0);
        pausedAtArrival = Prefs.isPaused(ctx);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
    }

    // The activity and the accessibility key callback both run on the main thread.
    static synchronized void setPaused(Context ctx, boolean paused) {
        SharedPreferences p = prefs(ctx);
        SharedPreferences.Editor edit = p.edit().putBoolean(Prefs.KEY_PAUSED, paused);
        if (paused) edit.putLong(EPOCH, p.getLong(EPOCH, 0) + 1);
        edit.commit();
    }

    // Read the epoch and pause bit as one state, even across an immediate resume.
    static synchronized InputPauseGuard capture(Context ctx) {
        return new InputPauseGuard(ctx);
    }

    /** Bind the pause state before a queued request can block reading its body. */
    static Runnable atArrival(Context ctx, Runnable work) {
        InputPauseGuard request = capture(ctx);
        return () -> {
            current.set(request);
            try {
                work.run();
            } finally {
                end();
            }
        };
    }

    static boolean attached() {
        return current.get() != null;
    }

    static void begin(Context ctx) {
        current.set(capture(ctx));
    }

    static void end() {
        current.remove();
    }

    static InputPauseGuard request(Context ctx) {
        InputPauseGuard guard = current.get();
        return guard != null ? guard : capture(ctx);
    }

    boolean stale(Context ctx) {
        synchronized (InputPauseGuard.class) {
            return pausedAtArrival || epoch != prefs(ctx).getLong(EPOCH, 0) || Prefs.isPaused(ctx);
        }
    }

    static boolean blocked(Context ctx) {
        InputPauseGuard request = current.get();
        return request == null ? Prefs.isPaused(ctx) : request.stale(ctx);
    }

    static void beforeInput(Context ctx) throws BridgeException {
        InputPauseGuard request = current.get();
        if (blocked(ctx)) {
            if (request != null && request.attempted) {
                throw BridgeException.unknown("paused", "Paused on the phone. Earlier input may have reached the app.");
            }
            throw BridgeException.guarded("paused", "DroidPod was paused on the phone.");
        }
        if (request != null) request.attempted = true;
    }
}
