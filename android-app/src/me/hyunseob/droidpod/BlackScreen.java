package me.hyunseob.droidpod;

import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Region;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A single owner-started session. Never holds or wakes the display. Android 13+. */
final class BlackScreen extends FrameLayout {
    private final PhoneAccessibilityService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout label;
    private final TextView status;
    private final GestureDetector taps;
    private int position = 3;
    private volatile Pass pass;

    BlackScreen(PhoneAccessibilityService service) {
        super(service);
        this.service = service;
        setBackgroundColor(Color.BLACK);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        label = new LinearLayout(service);
        label.setOrientation(LinearLayout.VERTICAL);
        label.setGravity(Gravity.CENTER);
        status = line(16, 0xff989898);
        status.setMaxLines(2);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        setOwner(null);
        TextView hint = line(13, 0xff818181);
        hint.setText(R.string.black_screen_hint);
        hint.setPadding(0, (int) (12 * getResources().getDisplayMetrics().density), 0, 0);
        addView(label, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        taps = new GestureDetector(service, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onDoubleTapEvent(MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_UP) service.closeBlackScreen(BlackScreen.this, true);
                return true;
            }
        });
        taps.setIsLongpressEnabled(false);
    }

    private TextView line(int size, int color) {
        TextView text = new TextView(getContext());
        text.setGravity(Gravity.CENTER);
        text.setTextSize(size);
        text.setTextColor(color);
        label.addView(text);
        return text;
    }

    void setOwner(String owner) {
        status.setText(owner == null ? getResources().getString(R.string.black_screen_idle)
                : getResources().getString(R.string.overlay_controlling, owner));
    }

    private final Runnable shift = new Runnable() {
        @Override public void run() {
            if (service.blackScreen != BlackScreen.this) return;
            position = (position + 1) % 7;
            moveLabel();
            main.postDelayed(this, 30_000);
        }
    };

    private void moveLabel() {
        // Spread the entire group across the panel, leaving the edges clear in landscape too.
        label.setTranslationX((getWidth() - label.getWidth()) * (((position * 3 + 1) % 7) - 3) / 12f);
        label.setTranslationY((getHeight() - label.getHeight()) * (((position * 5 + 2) % 7) - 3) / 10f);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        moveLabel();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        // A region for the old orientation could leave a whole strip uncovered.
        if (pass != null) {
            pass.intercepted = true;
            pass.restore();
        } else if (oldW != 0 && oldH != 0) {
            coverAll();
        }
    }

    void show() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.setTitle(AgentOverlay.WINDOW_TITLE);
        lp.setFitInsetsTypes(0);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.windowAnimations = 0;
        service.getSystemService(WindowManager.class).addView(this, lp);
        main.postDelayed(shift, 30_000);
    }

    void remove() {
        main.removeCallbacks(shift);
        try {
            service.getSystemService(WindowManager.class).removeViewImmediate(this);
        } catch (IllegalArgumentException alreadyRemoved) {
            // Android may have taken the service window down first.
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        // A gesture that Android routed back to us must never count as the owner's double tap.
        if (event.getDeviceId() < 0 || (event.getDevice() != null && event.getDevice().isVirtual())
                || (pass != null && pass.isStart((int) event.getX(), (int) event.getY()))) {
            if (pass != null) pass.intercepted = true;
        } else {
            taps.onTouchEvent(event);
        }
        return true;
    }

    // Android chooses a touch target on DOWN. Allow only the exact start pixels of a
    // dispatched gesture through, not a whole swipe path or a screen-wide time window.
    static Region touchRegion(int width, int height, int... starts) {
        Region region = new Region(0, 0, width, height);
        for (int i = 0; i < starts.length; i += 2) {
            int x = starts[i], y = starts[i + 1];
            region.op(x, y, x + 1, y + 1, Region.Op.DIFFERENCE);
        }
        return region;
    }

    private void coverAll() {
        try {
            if (getRootSurfaceControl() == null) return;
            // A null region can leave the previous holes in the input dispatcher until
            // unrelated window damage. Publish an explicit full region and a new frame.
            getRootSurfaceControl().setTouchableRegion(new Region(0, 0, getWidth(), getHeight()));
            invalidate();
        } catch (RuntimeException unavailable) {
            service.dismissBlackScreen(this);
        }
    }

    /** Called on the serialized input thread. Restore on rejection, cancellation and timeout too. */
    Pass allow(int... starts) throws BridgeException {
        Pass next = new Pass(starts);
        CountDownLatch ready = new CountDownLatch(1);
        main.post(() -> {
            if (next.closed || service.blackScreen != this || getRootSurfaceControl() == null || !isLaidOut()) {
                ready.countDown();
                return;
            }
            pass = next;
            try {
                next.region = touchRegion(getWidth(), getHeight(), starts);
                getRootSurfaceControl().setTouchableRegion(next.region);
                invalidate();
            } catch (RuntimeException unavailable) {
                next.restore();
                ready.countDown();
                return;
            }
            // setTouchableRegion takes effect during layout. Wait through a traversal.
            postOnAnimation(() -> postOnAnimation(ready::countDown));
        });
        try {
            long deadline = SystemClock.uptimeMillis() + 500;
            if (ready.await(500, TimeUnit.MILLISECONDS)) {
                // A frame callback can precede the actual window update on high-refresh displays.
                while (service.blackScreen == this && pass == next && !next.intercepted
                        && SystemClock.uptimeMillis() < deadline) {
                    if (service.hasCurtainRegion(next.region)) return next;
                    Thread.sleep(10);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException unavailable) {
            // No confirmed window region, so no gesture.
        }
        next.close();
        throw BridgeException.notSent("gesture_rejected", "Black screen could not route the gesture.");
    }

    final class Pass implements AutoCloseable {
        private final PhoneAccessibilityService.GestureTarget target = service.new GestureTarget();
        private final int[] starts;
        private Region region;
        private volatile boolean closed;
        volatile boolean intercepted;

        Pass(int[] starts) {
            this.starts = starts;
        }

        boolean canDispatch() {
            return target.unchanged() && service.blackScreen == BlackScreen.this && pass == this
                    && !closed && !intercepted;
        }

        boolean isStart(int x, int y) {
            for (int i = 0; i < starts.length; i += 2) {
                if (starts[i] == x && starts[i + 1] == y) return true;
            }
            return false;
        }

        private void restore() {
            if (pass != this) return;
            pass = null;
            coverAll();
        }

        @Override public void close() {
            closed = true;
            main.post(this::restore);
        }
    }
}
