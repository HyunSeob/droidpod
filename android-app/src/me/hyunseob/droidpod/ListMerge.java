package me.hyunseob.droidpod;

import java.util.List;

/**
 * Lines up two successive screens of a scrolling list, so read_list returns
 * each row once. It works on row keys (what a row shows, not where), with no
 * Android types, so it is tested on a plain JVM.
 *
 * <p>The rows still visible after a scroll are a run at the end of the
 * previous screen and at the start of the next one. Matching that run by
 * position, rather than dropping every key seen before, keeps rows that
 * merely repeat a short text ("OK", "1", a date) further down the list.
 * A little slack on both edges allows for a sticky header at the top of the
 * new screen and for a row cut off at the bottom of the old one.
 *
 * <p>Both lists are in scroll order: top to bottom when scrolling down. The
 * caller reverses them when scrolling up.
 */
final class ListMerge {
    /** Rows at either edge that may be ignored while lining the screens up. */
    static final int EDGE_SLACK = 2;
    /**
     * The shortest shared run that may follow ignored leading rows of the new
     * screen. Those rows are dropped as a sticky header, so a single shared
     * row is not enough evidence: in [A, OK] then [B, OK, C], the one "OK"
     * may be another row, and B is new.
     */
    static final int MIN_RUN_AFTER_HEADER = 2;

    private ListMerge() {}

    /** Where the new rows of a screen start. */
    static final class Result {
        /** Index into next of the first row not on the previous screen. */
        final int fresh;
        /** Length of the run the two screens share; 0 when they share nothing. */
        final int overlap;

        Result(int fresh, int overlap) {
            this.fresh = fresh;
            this.overlap = overlap;
        }

        /** The two screens share a run of rows. */
        boolean aligned() {
            return overlap > 0;
        }
    }

    /**
     * Finds the run of rows that ends the previous screen and starts the next
     * one. A clean alignment (no edge rows ignored) is taken whenever one
     * exists, the longest if several do; only then are up to
     * {@link #EDGE_SLACK} leading rows of next (a sticky header) or trailing
     * rows of prev (a row cut off) ignored, fewest first. Preferring the
     * least slack keeps a list whose rows repeat in a pattern from lining up
     * on a longer but wrong run. Ignoring leading rows of next drops them, so
     * it needs a run of at least {@link #MIN_RUN_AFTER_HEADER}; ignoring
     * trailing rows of prev loses nothing. With no shared run every row of
     * next is new: a row read twice is better than a row lost.
     */
    static Result merge(List<String> prev, List<String> next) {
        if (prev.isEmpty() || next.isEmpty()) return new Result(0, 0);
        for (int cost = 0; cost <= 2 * EDGE_SLACK; cost++) {
            int bestLen = 0;
            int bestSkip = 0;
            for (int skip = Math.min(cost, EDGE_SLACK); skip >= 0; skip--) {
                int tail = cost - skip;
                if (tail > EDGE_SLACK || skip >= next.size() || tail >= prev.size()) continue;
                int end = prev.size() - tail;
                // The longest run prev[end-len, end) == next[skip, skip+len).
                int minLen = skip > 0 ? MIN_RUN_AFTER_HEADER : 1;
                for (int len = Math.min(end, next.size() - skip); len > bestLen && len >= minLen; len--) {
                    if (runMatches(prev, end - len, next, skip, len)) {
                        bestLen = len;
                        bestSkip = skip;
                        break;
                    }
                }
            }
            if (bestLen > 0) return new Result(bestSkip + bestLen, bestLen);
        }
        return new Result(0, 0);
    }

    private static boolean runMatches(List<String> a, int aFrom, List<String> b, int bFrom, int len) {
        for (int i = 0; i < len; i++) {
            if (!a.get(aFrom + i).equals(b.get(bFrom + i))) return false;
        }
        return true;
    }

    /** The key a row is compared by: what it shows, not where it is. */
    static String key(String text, String desc, String resId, String cls) {
        return text + '\u0001' + desc + '\u0001' + resId + '\u0001' + cls;
    }
}
