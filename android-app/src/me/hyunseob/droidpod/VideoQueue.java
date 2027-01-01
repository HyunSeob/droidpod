package me.hyunseob.droidpod;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Encoded pictures between the video encoder and the owner's viewer.
 *
 * <p>A video picture builds on the one before it, so the viewer can skip ahead
 * only to a key picture. This is the one place that decides when to: a viewer
 * that asks from another position than the last delivery, or a connection that
 * leaves pictures waiting, starts over at the next key picture. A connection
 * that falls behind also gets a lower bit rate until it keeps up again.
 *
 * <p>Plain Java, so the JVM tests cover it.
 */
final class VideoQueue {
    /** One access unit in Annex B form. A key unit carries its parameter sets. */
    static final class Unit {
        final byte[] data;
        final boolean key;
        /** When the encoder got the picture, on the uptime clock. */
        final long at;
        /** The earliest time at which the display can have drawn it, or 0 if unknown. */
        final long drawnAt;
        /** Shows exactly what the picture before it shows. */
        final boolean repeat;
        /** Perhaps not a picture of the screen. Goes out only together with the next one. */
        final boolean unsettled;

        Unit(byte[] data, boolean key, long at, long drawnAt, boolean repeat, boolean unsettled) {
            this.data = data;
            this.key = key;
            this.at = at;
            this.drawnAt = drawnAt;
            this.repeat = repeat;
            this.unsettled = unsettled;
        }
    }

    // Older pictures than this only add delay for somebody who is driving.
    private static final long MAX_WAIT_MS = 700;
    private static final int MAX_BYTES = 2 << 20;
    private static final long RAISE_AFTER_MS = 10_000;

    private final int minRate, maxRate;
    private final ArrayDeque<Unit> units = new ArrayDeque<>();
    private int bytes;
    private int rate;
    private long rateAt;
    private long cursor;
    private boolean needKey = true;

    VideoQueue(int minRate, int maxRate) {
        this.minRate = Math.min(minRate, maxRate);
        this.maxRate = maxRate;
        rate = maxRate;
    }

    /** Takes one picture in. Returns false if the encoder has to start over with a key picture. */
    synchronized boolean add(Unit unit, long now) {
        if (needKey && !unit.key) return true; // One was already asked for.
        // Nothing before a key picture is needed to show it.
        if (unit.key) clear();
        needKey = false;
        units.addLast(unit);
        bytes += unit.data.length;
        if (now - units.peekFirst().at <= MAX_WAIT_MS && bytes <= MAX_BYTES) {
            if (rate < maxRate && now - rateAt >= RAISE_AFTER_MS) setRate(rate + rate / 4, now);
            return true;
        }
        restart();
        setRate(rate / 2, now);
        return false;
    }

    /**
     * Everything since {@code after}, the position of the last delivery (0 for
     * none), or null if the viewer cannot continue from there and has to wait
     * for a key picture.
     */
    synchronized List<Unit> take(long after) {
        if (after != cursor) {
            cursor = 0;
            restart();
            return null;
        }
        List<Unit> out = new ArrayList<>(units);
        Unit held = holding() ? out.remove(out.size() - 1) : null;
        if (!out.isEmpty()) cursor++;
        clear();
        if (held != null) {
            units.addLast(held);
            bytes = held.data.length;
        }
        return out;
    }

    /** The position to ask from next time. */
    synchronized long cursor() {
        return cursor;
    }

    /** Whether the viewer has nothing to show until the encoder makes another picture. */
    synchronized boolean waiting() {
        return needKey || cursor == 0 && units.size() == 1 && holding();
    }

    private boolean holding() {
        return !units.isEmpty() && units.peekLast().unsettled;
    }

    /** The bit rate that the connection seems to carry. */
    synchronized int rate() {
        return rate;
    }

    synchronized void restart() {
        clear();
        needKey = true;
    }

    private void clear() {
        units.clear();
        bytes = 0;
    }

    private void setRate(int value, long now) {
        rate = Math.max(minRate, Math.min(value, maxRate));
        rateAt = now;
    }
}
