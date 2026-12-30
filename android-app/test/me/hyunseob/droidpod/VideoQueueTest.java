package me.hyunseob.droidpod;

import java.util.List;

/** When the owner's video may continue, and when it has to skip ahead. */
final class VideoQueueTest {
    static void run() {
        startsWithAKeyPicture();
        anotherPositionStartsOver();
        aKeyPictureReplacesWhatItMakesUseless();
        aSlowViewerSkipsAheadAtALowerRate();
        hugePicturesNeverPileUp();
        aPictureThatMayBeBlackWaitsForTheNext();
    }

    private static VideoQueue.Unit unit(boolean key, long at) {
        return new VideoQueue.Unit(new byte[100], key, at, at, false, false);
    }

    private static VideoQueue.Unit unsettled(boolean key, long at) {
        return new VideoQueue.Unit(new byte[100], key, at, at, false, true);
    }

    private static void aPictureThatMayBeBlackWaitsForTheNext() {
        VideoQueue q = new VideoQueue(1000, 8000);
        q.add(unsettled(true, 0), 0);
        Check.that(q.waiting(), "nothing to show yet");
        Check.eq(0, q.take(0).size(), "held back");
        Check.eq(0L, q.cursor(), "and not counted");
        q.add(unit(false, 17), 17);
        Check.that(!q.waiting(), "ready");
        Check.eq(2, q.take(0).size(), "both at once, so only the second one stays on the screen");
        q.add(unit(false, 50), 50);
        q.add(unsettled(false, 80), 80);
        List<VideoQueue.Unit> out = q.take(1);
        Check.eq(1, out.size(), "what is certain goes out");
        Check.eq(50L, out.get(0).at, "without the last one");
        Check.that(!q.waiting(), "the viewer has a picture");
        Check.eq(0, q.take(2).size(), "still held back");
        q.add(unit(false, 97), 97);
        Check.eq(2, q.take(2).size(), "nothing is lost");
    }

    private static void startsWithAKeyPicture() {
        VideoQueue q = new VideoQueue(1000, 8000);
        Check.eq(0, q.take(0).size(), "nothing yet");
        Check.that(q.waiting(), "waits for a key picture");
        Check.that(q.add(unit(false, 0), 0), "a picture without a base needs no second request");
        Check.eq(0, q.take(0).size(), "and is never delivered");
        q.add(unit(true, 10), 10);
        q.add(unit(false, 20), 20);
        List<VideoQueue.Unit> first = q.take(0);
        Check.eq(2, first.size(), "both pictures");
        Check.that(first.get(0).key, "key picture first");
        Check.eq(1L, q.cursor(), "position after one delivery");
        Check.eq(0, q.take(1).size(), "a still screen");
        Check.eq(1L, q.cursor(), "nothing delivered, same position");
        Check.that(!q.waiting(), "still in step");
    }

    private static void anotherPositionStartsOver() {
        VideoQueue q = new VideoQueue(1000, 8000);
        q.add(unit(true, 0), 0);
        q.take(0);
        q.add(unit(false, 10), 10);
        // The viewer moved to another connection and has no base picture there.
        Check.that(q.take(0) == null, "cannot continue");
        q.add(unit(false, 20), 20);
        Check.eq(0, q.take(0).size(), "waits for the new key picture");
        q.add(unit(true, 30), 30);
        Check.eq(1, q.take(0).size(), "and starts with it");
        Check.that(q.take(5) == null, "a position that never existed");
    }

    private static void aKeyPictureReplacesWhatItMakesUseless() {
        VideoQueue q = new VideoQueue(1000, 8000);
        q.add(unit(true, 0), 0);
        q.take(0);
        q.add(unit(false, 10), 10);
        q.add(unit(true, 20), 20);
        q.add(unit(false, 30), 30);
        List<VideoQueue.Unit> next = q.take(1);
        Check.eq(2, next.size(), "older pictures only cost time");
        Check.that(next.get(0).key, "starts at the key picture");
    }

    private static void aSlowViewerSkipsAheadAtALowerRate() {
        VideoQueue q = new VideoQueue(1000, 8000);
        Check.eq(8000, q.rate(), "starts at the full rate");
        q.add(unit(true, 0), 0);
        q.take(0);
        long t = 0;
        while (q.add(unit(false, t), t)) t += 33;
        Check.that(t > 700 && t < 800, "gave up after " + t + " ms");
        Check.eq(0, q.take(1).size(), "old pictures are gone");
        Check.that(q.waiting(), "until a key picture");
        Check.eq(4000, q.rate(), "half the rate");
        q.add(unit(true, t), t);
        q.take(1);
        q.add(unit(false, t + 5000), t + 5000);
        Check.eq(4000, q.rate(), "a short good stretch proves nothing");
        q.take(2);
        q.add(unit(false, t + 11_000), t + 11_000);
        Check.eq(5000, q.rate(), "raised in steps");
        for (int i = 0; i < 20; i++) {
            q.add(unit(true, 0), 100_000);
        }
        Check.eq(1000, q.rate(), "never below the floor");
    }

    private static void hugePicturesNeverPileUp() {
        VideoQueue q = new VideoQueue(1000, 8000);
        q.add(unit(true, 0), 0);
        q.take(0);
        Check.that(q.add(new VideoQueue.Unit(new byte[1 << 20], false, 1, 1, false, false), 1), "one fits");
        Check.that(q.add(new VideoQueue.Unit(new byte[1 << 20], false, 2, 2, false, false), 2), "two fit");
        Check.that(!q.add(new VideoQueue.Unit(new byte[1 << 20], false, 3, 3, false, false), 3), "three do not");
        Check.eq(0, q.take(1).size(), "all dropped together");
    }
}
