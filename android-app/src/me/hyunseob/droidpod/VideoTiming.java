package me.hyunseob.droidpod;

/**
 * What a video picture proves about the screen, and whether the encoder still works.
 *
 * <p>An input may only be aimed with a picture that the display drew after the
 * last change. The encoder's time stamps alone do not say that: on a still
 * screen Android encodes the last picture again under a later time. And an
 * encoder can stop without an error, which looks just like a still screen until
 * it is asked for a picture that it has to produce.
 *
 * <p>Times are on the uptime clock. Plain Java, so the JVM tests cover it.
 */
final class VideoTiming {
    /**
     * How long a still screen waits before Android encodes its last picture
     * again. Between two frames at 60, 90 and 120 Hz, so that a screen drawing
     * at a steady pace is not taken for a repeat.
     */
    static final long REPEAT_US = 104_166;
    /** Android repeats a picture at most this many times. */
    private static final int REPEATS = 10;
    /** A picture that the encoder leaves out to keep to 30 a second came this soon after the last one. */
    private static final long DROPPED_US = 40_000;
    /** A change that shows is normally drawn by now. */
    static final long SETTLE_MS = 150;
    /** An encoder that owes a picture for this long is not going to send one. */
    static final long STALL_MS = 2500;
    /** This many pictures in a row with impossible times mean another clock. */
    private static final int UNTIMED_LIMIT = 30;

    private long lastUs = -1;
    private long lastDrawnAt;
    private boolean repeat;
    private int untimed;
    private long attachedAt;
    private boolean unsettled;
    // Set by the thread that asks, cleared by the one that gets the pictures.
    private long owedSince;
    private long staleSince = -1;

    VideoTiming(long now) {
        owedSince = now;
        attachedAt = now;
    }

    /**
     * The earliest time at which the display can have drawn a picture with this
     * time stamp, or 0 if the stamp says nothing. Call once for every picture.
     */
    synchronized long drawnAt(long us, long now) {
        long at = stamp(us, now);
        unsettled = !repeat && attachedAt >= 0 && at >= attachedAt;
        if (unsettled) attachedAt = -1;
        return at;
    }

    private long stamp(long us, long now) {
        long at = us / 1000;
        if (at > now || now - at > STALL_MS) {
            untimed++;
            repeat = false;
            lastUs = -1;
            return lastDrawnAt = 0;
        }
        untimed = 0;
        long gap = lastUs < 0 ? 0 : us - lastUs;
        long times = gap / REPEAT_US, rest = gap % REPEAT_US;
        lastUs = us;
        repeat = times >= 1 && times <= REPEATS && rest == 0;
        if (repeat) return lastDrawnAt;
        // It can also be the repeat of a picture that the encoder left out.
        // Nobody has seen that one, but it is older than this stamp says.
        if (times >= 1 && times <= REPEATS && rest <= DROPPED_US) at = (us - times * REPEAT_US) / 1000;
        return lastDrawnAt = at;
    }

    /** Whether the last picture given to {@link #drawnAt} shows the same as the one before it. */
    synchronized boolean repeat() {
        return repeat;
    }

    /**
     * Whether the last picture given to {@link #drawnAt} may be a black one: a
     * display can start with that on a new surface, and draw the screen one
     * frame later. The next picture settles it, also a repeat of this one.
     */
    synchronized boolean unsettled() {
        return unsettled;
    }

    /** Whether this encoder's time stamps are of no use. */
    synchronized boolean untimed() {
        return untimed >= UNTIMED_LIMIT;
    }

    /** The display got its surface again, so it has to draw and the encoder has to send a picture. */
    synchronized void attached(long now) {
        attachedAt = now;
        if (owedSince < 0) owedSince = now;
    }

    /** A picture came that the viewer can use. */
    synchronized void arrived() {
        owedSince = -1;
    }

    synchronized boolean stalled(long now) {
        return owedSince >= 0 && now - owedSince > STALL_MS;
    }

    /**
     * Whether to have the screen drawn once more, because the viewer's newest
     * picture is from before {@code change} and nothing newer has come.
     */
    synchronized boolean redraw(long drawnAt, long change, long now) {
        if (drawnAt >= change) {
            staleSince = -1;
            return false;
        }
        if (staleSince >= 0 && now - staleSince < SETTLE_MS) return false;
        boolean due = staleSince >= 0;
        staleSince = now;
        return due;
    }
}
