package me.hyunseob.droidpod;

final class VolumePauseTest {
    static void run() {
        VolumePause key = new VolumePause();
        Check.that(!key.press(1, true, 0, false), "one press is not enough");
        Check.that(!key.press(1, false, 25, false), "first release is not a trigger");
        Check.that(key.press(1, true, 400, false), "second press at the boundary pauses");
        Check.that(!key.press(1, false, 450, false), "release after a match does not re-arm");
        Check.that(!key.press(1, true, 500, false), "third press is not a second match");
        Check.that(!key.press(1, true, 510, false), "requires a release between presses");
        key.reset();
        key.press(1, true, 600, false);
        Check.that(!key.press(1, true, 610, true), "long press repeat clears the sequence");
        key.press(1, false, 620, false);
        Check.that(!key.press(1, true, 630, false), "next real press starts over");
        key.press(1, false, 640, true);
        Check.that(!key.press(1, true, 700, false), "cancelled key is not a release");
        key.press(1, false, 710, false);
        Check.that(!key.press(1, true, 1101, false), "a late second press starts over");
        key.press(1, false, 1110, false);
        Check.that(!key.press(2, true, 1120, false), "two different devices do not count");
        key.press(2, false, 1130, false);
        key.reset();
        Check.that(!key.press(2, true, 1140, false), "service reconfiguration clears partial presses");
        key.press(2, false, 1150, false);
        Check.that(!key.press(2, true, 1100, false), "an out-of-order press is not a match");
    }
}
