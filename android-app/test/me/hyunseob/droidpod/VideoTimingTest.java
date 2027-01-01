package me.hyunseob.droidpod;

/** Which pictures show the screen after a change, and when an encoder counts as stopped. */
final class VideoTimingTest {
    private static final long R = VideoTiming.REPEAT_US;

    static void run() {
        aMovingScreenIsAsNewAsItsStamps();
        aRepeatIsAsOldAsWhatItShows();
        aRepeatOfASkippedPictureIsNotNewEither();
        stampsFromAnotherClockProveNothing();
        aStillScreenIsDrawnOnceMoreAfterAChange();
        anEncoderThatOwesAPictureIsStalled();
        theFirstPictureOnASurfaceMayBeBlack();
    }

    private static long ms(long us) {
        return us / 1000;
    }

    private static void aMovingScreenIsAsNewAsItsStamps() {
        VideoTiming t = new VideoTiming(0);
        // Also at a steady ten pictures a second, on a 60 Hz display.
        for (long step : new long[] {16_667, 33_333, 50_000, 100_000, 5_000_000}) {
            long us = 10_000_000;
            for (int i = 0; i < 20; i++, us += step) {
                Check.eq(ms(us), t.drawnAt(us, ms(us) + 20), "every " + step + " us");
                Check.that(!t.repeat(), "a new picture every " + step + " us");
            }
            t = new VideoTiming(0);
        }
    }

    private static void aRepeatIsAsOldAsWhatItShows() {
        VideoTiming t = new VideoTiming(0);
        long us = 5_000_123;
        t.drawnAt(us, 5020);
        for (int i = 1; i <= 10; i++) {
            Check.eq(5000L, t.drawnAt(us + i * R, ms(us + i * R) + 20), "repeat " + i);
            Check.that(t.repeat(), "shows the same");
        }
        long next = us + 10 * R + 16_667;
        Check.eq(ms(next), t.drawnAt(next, ms(next) + 20), "the next one is new");
        Check.that(!t.repeat(), "and says so");
        // The encoder may leave a repeat out.
        Check.eq(ms(next), t.drawnAt(next + 2 * R, ms(next + 2 * R) + 20), "the second repeat");
        Check.that(t.repeat(), "still the same");
    }

    private static void aRepeatOfASkippedPictureIsNotNewEither() {
        VideoTiming t = new VideoTiming(0);
        long us = 5_000_000, skipped = us + 16_667;
        t.drawnAt(us, 5020);
        Check.eq(ms(skipped), t.drawnAt(skipped + R, ms(skipped + R) + 20), "drawn when it was skipped");
        Check.that(!t.repeat(), "but the viewer has not seen it");
        Check.eq(ms(skipped), t.drawnAt(skipped + 2 * R, ms(skipped + 2 * R) + 20), "and its repeat");
        Check.that(t.repeat(), "which it has");
    }

    private static void stampsFromAnotherClockProveNothing() {
        VideoTiming t = new VideoTiming(0);
        Check.eq(0L, t.drawnAt(9_000_000, 5000), "from the future");
        Check.eq(0L, t.drawnAt(1_000_000, 5000), "too old to be of use");
        Check.that(!t.untimed(), "one slow picture is no reason to give up");
        Check.eq(5000L, t.drawnAt(5_000_000, 5020), "right again");
        for (int i = 0; i < 30; i++) t.drawnAt(1000 * i, 5000);
        Check.that(t.untimed(), "a clock that never fits");
    }

    private static void aStillScreenIsDrawnOnceMoreAfterAChange() {
        VideoTiming t = new VideoTiming(0);
        Check.that(!t.redraw(900, 900, 1000), "nothing changed since");
        Check.that(!t.redraw(900, 950, 1000), "a change is usually drawn by itself");
        Check.that(!t.redraw(900, 950, 1149), "not yet");
        // More changes meanwhile do not put it off.
        Check.that(t.redraw(900, 1140, 1150), "nothing came");
        Check.that(!t.redraw(900, 1140, 1160), "one at a time");
        Check.that(t.redraw(900, 1140, 1300), "still nothing");
        Check.that(!t.redraw(1310, 1140, 1320), "there it is");
        Check.that(!t.redraw(1310, 1400, 1500), "the next change waits again");
    }

    private static void anEncoderThatOwesAPictureIsStalled() {
        VideoTiming t = new VideoTiming(1000);
        Check.that(!t.stalled(3500), "starting takes a moment");
        Check.that(t.stalled(3501), "never started");
        t.arrived();
        Check.that(!t.stalled(900_000), "a still screen owes nothing");
        t.attached(900_000);
        t.attached(902_000);
        Check.that(!t.stalled(902_500), "in time");
        Check.that(t.stalled(902_501), "counted from the first request");
        t.arrived();
        Check.that(!t.stalled(999_000), "it goes on");
    }

    private static void theFirstPictureOnASurfaceMayBeBlack() {
        VideoTiming t = new VideoTiming(4990);
        t.drawnAt(5_000_000, 5020);
        Check.that(t.unsettled(), "the first one ever");
        t.drawnAt(5_017_000, 5030);
        Check.that(!t.unsettled(), "the next one settles it");
        t.attached(5100);
        t.drawnAt(5_090_000, 5110);
        Check.that(!t.unsettled(), "drawn before the surface came back");
        t.drawnAt(5_090_000 + R, 5210);
        Check.that(t.repeat() && !t.unsettled(), "a repeat of that one is not black either");
        t.drawnAt(5_210_000, 5220);
        Check.that(t.unsettled(), "the first one after it");
        t.drawnAt(5_210_000 + R, 5330);
        Check.that(t.repeat() && !t.unsettled(), "nothing else was drawn, so this is the screen");
        t.drawnAt(6_000_000, 6010);
        Check.that(!t.unsettled(), "and it is over");
    }
}
