package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** The text and the address of a page, as a client or the owner gets to see them. */
final class WebText {
    private static final int BEFORE = 2;
    private static final int AFTER = 12;

    private WebText() {
    }

    /** The text in pieces of at most max characters, cut between lines where there are any. */
    static List<String> parts(String text, int max) {
        List<String> out = new ArrayList<>();
        int at = 0;
        while (text.length() - at > max) {
            int end = text.lastIndexOf('\n', at + max);
            if (end <= at) end = at + max;
            out.add(text.substring(at, end));
            at = end < text.length() && text.charAt(end) == '\n' ? end + 1 : end;
        }
        out.add(text.substring(at));
        return out;
    }

    /** The lines that hold words, with a few lines before and more after each. Gaps are marked with "…". */
    static String around(String text, String words, int max) {
        String w = plain(words);
        String[] lines = text.split("\n");
        StringBuilder out = new StringBuilder();
        int next = 0;
        for (int i = 0; i < lines.length && !w.isEmpty(); i++) {
            if (!plain(lines[i]).contains(w)) continue;
            int from = Math.max(next, i - BEFORE);
            if (from > next && out.length() > 0) out.append("…\n");
            int to = Math.min(lines.length - 1, i + AFTER);
            for (int k = from; k <= to; k++) {
                if (out.length() + lines[k].length() > max) return out.append("…").toString();
                out.append(lines[k]).append('\n');
            }
            next = Math.max(next, to + 1);
        }
        return out.toString().trim();
    }

    /**
     * An address for the owner to check: scheme, whole host and path. A name in
     * front of the host ("https://bank.example@evil.example") only misleads, and
     * what follows the path can hold tokens.
     */
    static String address(String url) {
        if (url == null) return "";
        int end = first(url, "?#", 0);
        int from = url.indexOf("://") + 3;
        if (from < 3 || from > end) return url.substring(0, end);
        int slash = Math.min(first(url, "/", from), end);
        int at = url.lastIndexOf('@', slash);
        return url.substring(0, from) + url.substring(at >= from ? at + 1 : from, end);
    }

    /** The same without the path: "https://example.com". */
    static String origin(String url) {
        String all = address(url);
        int from = all.indexOf("://") + 3;
        return from < 3 ? all : all.substring(0, first(all, "/", from));
    }

    private static int first(String s, String any, int from) {
        int i = from;
        while (i < s.length() && any.indexOf(s.charAt(i)) < 0) i++;
        return i;
    }

    /** A client picks its own name. Without this it could turn around or push away the address shown next to it. */
    static String name(String client) {
        String s = client.replaceAll("[\\p{Cc}\\p{Cf}\\p{Z}]+", " ").trim();
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    /** Quotes, hyphens and vowel points differ between what is said and what is written. */
    private static String plain(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\u0591-\\u05c7\"'״׳`’“”.,:;!?()\\[\\]{}|·•–—_\\-/\\\\▸✎▾‹›*]+", " ")
                .replaceAll("\\s+", " ").trim();
    }
}
