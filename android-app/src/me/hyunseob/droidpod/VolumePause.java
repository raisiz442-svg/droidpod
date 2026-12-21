package me.hyunseob.droidpod;

/** Receives only Volume Down. A held key (including its repeats) is never two presses. */
final class VolumePause {
    private static final long WINDOW_MS = 400;
    private long firstDown = -1;
    private int device;
    private boolean released;

    boolean press(int deviceId, boolean down, long at, boolean repeatOrCancelled) {
        if (repeatOrCancelled) {
            reset();
            return false;
        }
        if (firstDown >= 0 && (deviceId != device || at < firstDown || at - firstDown > WINDOW_MS)) {
            reset();
        }
        if (!down) {
            released = firstDown >= 0;
            return false;
        }
        if (released && at > firstDown) {
            reset();
            return true;
        }
        device = deviceId;
        firstDown = at;
        released = false;
        return false;
    }

    void reset() {
        firstDown = -1;
        released = false;
        device = 0;
    }
}
