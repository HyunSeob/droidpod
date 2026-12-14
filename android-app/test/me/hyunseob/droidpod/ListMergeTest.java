package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** The sliding-window merge read_list uses to return each row once. */
final class ListMergeTest {
    static void run() {
        plainOverlap();
        repeatedShortTextsAreKept();
        singleRepeatAfterNewRowKeepsIt();
        stickyHeaderAndCutOffRow();
        noOverlapMeansAllNew();
        sameScreenMeansNothingNew();
        scrollingUp();
        wholeListOnce();
    }

    private static List<String> l(String... s) {
        return new ArrayList<>(Arrays.asList(s));
    }

    private static void plainOverlap() {
        ListMerge.Result r = ListMerge.merge(l("a", "b", "c", "d"), l("c", "d", "e", "f"));
        Check.eq(2, r.fresh, "new rows start after the shared run");
        Check.eq(2, r.overlap, "two rows shared");
        Check.that(r.aligned(), "aligned");
    }

    private static void repeatedShortTextsAreKept() {
        // "OK" was on the last screen, and a new row further down says "OK" too.
        ListMerge.Result r = ListMerge.merge(l("x", "OK", "y", "z"), l("y", "z", "OK", "w"));
        Check.eq(2, r.fresh, "the new OK row is kept");
        // Repeats inside the overlap pick the longest run, not the first hit.
        r = ListMerge.merge(l("1", "2", "1", "2"), l("1", "2", "1", "2", "3"));
        Check.eq(4, r.fresh, "the longest shared run wins");
    }

    /**
     * [A, OK] then [B, OK, C]: lining up on the lone "OK" would drop B as a
     * sticky header. One shared row is not enough for that: B is kept.
     */
    private static void singleRepeatAfterNewRowKeepsIt() {
        ListMerge.Result r = ListMerge.merge(l("A", "OK"), l("B", "OK", "C"));
        Check.eq(0, r.fresh, "B is new, not a header (down)");
        r = ListMerge.merge(l("x", "A", "OK"), l("B", "OK", "C", "D"));
        Check.eq(0, r.fresh, "B is new with a longer previous screen");
        // Scrolling up: the screens are reversed by the caller.
        List<String> prev = l("OK", "A");
        List<String> next = l("C", "OK", "B");
        Collections.reverse(prev);
        Collections.reverse(next);
        r = ListMerge.merge(prev, next);
        Check.eq(0, r.fresh, "B is new (up)");
        Check.eq("B", next.get(r.fresh), "and comes first");
        // A real sticky header still lines up on two shared rows.
        r = ListMerge.merge(l("a", "b", "OK", "d"), l("HEADER", "OK", "d", "e"));
        Check.eq(3, r.fresh, "a header before two shared rows is still skipped");
    }

    private static void stickyHeaderAndCutOffRow() {
        ListMerge.Result r = ListMerge.merge(l("a", "b", "c", "d"), l("HEADER", "c", "d", "e"));
        Check.eq(3, r.fresh, "a sticky header at the top is skipped");
        r = ListMerge.merge(l("a", "b", "c", "d-partial"), l("c", "d", "e"));
        Check.eq(1, r.fresh, "a row cut off at the bottom of the old screen comes back whole");
    }

    private static void noOverlapMeansAllNew() {
        ListMerge.Result r = ListMerge.merge(l("a", "b"), l("x", "y"));
        Check.eq(0, r.fresh, "nothing shared: every row is new");
        Check.that(!r.aligned(), "not aligned");
        Check.eq(0, ListMerge.merge(l(), l("x")).fresh, "empty previous screen");
    }

    private static void sameScreenMeansNothingNew() {
        ListMerge.Result r = ListMerge.merge(l("a", "b", "c"), l("a", "b", "c"));
        Check.eq(3, r.fresh, "the same screen again: nothing new");
    }

    private static void scrollingUp() {
        // On screen top-to-bottom; scrolling up reveals rows above. The caller reverses both.
        List<String> prev = l("e", "f", "g");
        List<String> next = l("c", "d", "e", "f");
        Collections.reverse(prev);
        Collections.reverse(next);
        ListMerge.Result r = ListMerge.merge(prev, next);
        Check.eq(2, r.fresh, "scrolling up: d and c are new");
        Check.eq("d", next.get(r.fresh), "nearest row first");
    }

    private static void wholeListOnce() {
        // A list of 30 rows with many repeats, seen 6 at a time, scrolled 4 rows per step.
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 30; i++) rows.add(i % 7 == 0 ? "Today" : "row" + (i % 5));
        List<String> out = new ArrayList<>();
        List<String> prev = null;
        for (int top = 0; ; top += 4) {
            int end = Math.min(top + 6, rows.size());
            List<String> screen = new ArrayList<>(rows.subList(Math.max(0, end - 6), end));
            if (prev == null) {
                out.addAll(screen);
            } else {
                ListMerge.Result r = ListMerge.merge(prev, screen);
                out.addAll(screen.subList(r.fresh, screen.size()));
            }
            prev = screen;
            if (end == rows.size()) break;
        }
        Check.eq(rows, out, "each row once, repeats kept");
    }
}
