package me.hyunseob.droidpod;

import java.util.Arrays;

/** What a client gets of a page's text, and what the owner sees of its address. */
final class WebTextTest {
    static void run() {
        Check.eq(Arrays.asList("short"), WebText.parts("short", 10), "a short page is one part");
        Check.eq(Arrays.asList("one\ntwo", "three"), WebText.parts("one\ntwo\nthree", 8), "cut between lines");
        Check.eq(Arrays.asList("abcde", "fgh"), WebText.parts("abcdefgh", 5), "a long line is cut anyway");
        String text = "first\nPrice: 5\nlast";
        StringBuilder joined = new StringBuilder();
        for (String s : WebText.parts(text, 9)) joined.append(joined.length() > 0 ? "\n" : "").append(s);
        Check.eq(text, joined.toString(), "nothing is lost between parts");

        StringBuilder page = new StringBuilder();
        for (int i = 0; i < 60; i++) page.append(i == 5 || i == 50 ? "The \"Price\" is " + i : "line " + i).append('\n');
        String found = WebText.around(page.toString(), "price", 6000);
        Check.that(found.startsWith("line 3\nline 4\nThe \"Price\" is 5\n"), "lines before the word");
        Check.that(found.contains("line 17\n…\nline 48\n") && !found.contains("line 30"), "a gap is marked");
        Check.eq("", WebText.around(page.toString(), "missing", 6000), "no such words");
        Check.eq("", WebText.around(page.toString(), "?!", 6000), "nothing to look for");
        Check.that(WebText.around(page.toString(), "line", 100).length() <= 101, "stays within the limit");

        String[][] addresses = {
                {"https://example.com/login?token=secret#top", "https://example.com/login", "https://example.com"},
                {"https://example.com", "https://example.com", "https://example.com"},
                {"https://example.com?next=/a", "https://example.com", "https://example.com"},
                {"https://bank.example@evil.example/a@b", "https://evil.example/a@b", "https://evil.example"},
                {"https://bank.example:x@y@evil.example", "https://evil.example", "https://evil.example"},
                {"http://bank.example.evil.example/", "http://bank.example.evil.example/", "http://bank.example.evil.example"},
                {"about:blank", "about:blank", "about:blank"},
                {null, "", ""},
        };
        for (String[] a : addresses) {
            Check.eq(a[1], WebText.address(a[0]), "address of " + a[0]);
            Check.eq(a[2], WebText.origin(a[0]), "origin of " + a[0]);
        }
        Check.eq("Claude evil", WebText.name(" Claude\n\u202e\u2066evil\u0000 "), "no line breaks and no turned text");
        Check.eq(41, WebText.name(String.join("", java.util.Collections.nCopies(90, "a"))).length(), "a long name is cut");
    }

    private WebTextTest() {
    }
}
