package me.hyunseob.droidpod;

final class SafeUrlsTest {
    static void run() {
        String[] good = {
            "https://login.tailscale.com/a/1a2B3c4D5e",
            "https://login.tailscale.com/admin/dns",
            "https://tailscale.com/kb/1223/funnel",
            "HTTPS://Login.Tailscale.com/a/abc",
        };
        for (String u : good) Check.that(SafeUrls.isTailscale(u), "must be accepted: " + u);

        String[] bad = {
            null, "", "login.tailscale.com/a/abc",
            "http://login.tailscale.com/a/abc",
            "https://login.tailscale.com.evil.example/a/abc",
            "https://evil.example/login.tailscale.com/a/abc",
            "https://eviltailscale.com/a/abc",
            "https://login.tailscale.com@evil.example/a/abc",
            "https://user:pw@login.tailscale.com/a/abc",
            "https://login.tailscale.com:8443/a/abc",
            "https://login.tailscale.com/a/abc\nhttps://evil.example/",
            "https://login.tailscale.com\\@evil.example/",
            "https://login.tailscale.com /a/abc",
            "intent://login.tailscale.com/#Intent;scheme=https;end",
            "javascript:alert(1)//.tailscale.com",
            "file:///data/data/me.hyunseob.droidpod/shared_prefs/droidpod.xml",
            "content://me.hyunseob.droidpod/x",
        };
        for (String u : bad) Check.that(!SafeUrls.isTailscale(u), "must be refused: " + u);
        Check.eq("", SafeUrls.tailscaleOrEmpty("https://evil.example/"), "tailscaleOrEmpty drops other links");

        String own = "https://droidpod.tail1234.ts.net/mcp";
        String[] ownPages = {
            "https://droidpod.tail1234.ts.net/manage",
            "https://DroidPod.Tail1234.TS.net./approve?id=x",
            "http://droidpod.tail1234.ts.net:443/oauth/authorize",
            "https://user@droidpod.tail1234.ts.net/",
            "https://evil.example@droidpod.tail1234.ts.net/manage",
            "https:\\\\droidpod.tail1234.ts.net\\manage",
            "https://droid\tpod.tail1234.ts.net/manage",
            "https://droidpod%2Etail1234.ts.net/manage",
            "//droidpod.tail1234.ts.net/manage",
            "droidpod.tail1234.ts.net/manage",
            "  https://droidpod.tail1234.ts.net/  ",
        };
        for (String u : ownPages) Check.that(SafeUrls.isOwnHost(u, own), "own page must be refused: " + u);
        String[] others = {
            "https://example.com/droidpod.tail1234.ts.net",
            "https://droidpod.tail1234.ts.net.evil.example/",
            "https://other.tail1234.ts.net/manage",
            "https://example.com/?u=https://droidpod.tail1234.ts.net",
            "mailto:me@droidpod.tail1234.ts.net",
            "",
            null,
        };
        for (String u : others) Check.that(!SafeUrls.isOwnHost(u, own), "not an own page: " + u);
        Check.that(!SafeUrls.isOwnHost("https://example.com/", ""), "no own URL yet: nothing is own");
    }
}
