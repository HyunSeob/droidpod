package me.hyunseob.droidpod;

/** The list of protected apps: the built-in one, and what the owner adds to it and takes off it. */
final class SensitiveAppsTest {
    static void run() {
        builtIn();
        entries();
        matching();
        saved();
        changes();
    }

    private static void builtIn() {
        SensitiveApps list = SensitiveApps.of("");
        for (String pkg : new String[] {"com.venmo", "com.x8bit.bitwarden", "com.kbstar", "com.kbstar.kbbank",
                "keepass2android.keepass2android", "com.eg.android.AlipayGphone",
                // Korea: identity verification, payments, cards, banks and tax
                "com.sktelecom.tauth", "kr.go.mobileid", "com.sci.siren24.ipin",
                "com.kjbank.smart.airbank", "com.dreammirae.nh.android", "com.softforum.xecureanysign",
                "com.naverfin.payapp", "com.nhnent.payapp", "com.mysmilepay.app", "com.lotte.lpay",
                "com.elevenst.skpay", "kvp.jjy.MispAndroid320", "com.finnq.f1",
                "com.shcard.smartpay", "com.shinhancard.localpayplatform", "com.hanaskcard.paycla",
                "com.hyundaicard.appcard", "kr.co.samsungcard.mpocket", "com.lcacApp",
                "kr.co.busanbank.mbp", "com.wr.biz.sb", "com.truefriend.smartnewa",
                "com.kftc.payinfo.android", "kr.go.nts.android", "kr.go.wetax.android",
                "kr.or.giro.android"}) {
            Check.that(list.covers(pkg), "protected from the start: " + pkg);
            Check.that(SensitiveApps.isBuiltIn(pkg), "built in: " + pkg);
        }
        for (String pkg : new String[] {"com.venmoney", "com.venmo.other", "com.kbstars", "com.example.chat", "", null}) {
            Check.that(!list.covers(pkg), "not protected: " + pkg);
        }
        Check.eq("", list.saved, "an unchanged list saves nothing");
    }

    private static void entries() {
        for (String s : new String[] {"com.example", "com.example.*", "org.*", "a.b_c.D1", "cmb.pb"}) {
            Check.that(SensitiveApps.isEntry(s), "an entry: " + s);
        }
        StringBuilder huge = new StringBuilder("com");
        while (huge.length() <= 255) huge.append(".part");
        for (String s : new String[] {"", "*", ".*", "com", "com.", ".com.a", "com..a", "com.*.a", "com.a*", "com.1a",
                "com.a b", "com.a,com.b", "!com.a", "com.a.*.*", "com.은행", "com.a\n", huge.toString()}) {
            Check.that(!SensitiveApps.isEntry(s), "not an entry: " + s);
        }
    }

    private static void saved() {
        SensitiveApps list = SensitiveApps.of("com.example.bank, org.acme.*,!com.venmo  !com.kbstar.card");
        Check.that(list.covers("com.example.bank"), "an added app");
        Check.that(!list.covers("com.example.bank.beta"), "an added app covers nothing but itself");
        Check.that(list.covers("org.acme") && list.covers("org.acme.chat"), "an added prefix");
        Check.that(!list.covers("org.acmeworks"), "a prefix stops at a dot");
        Check.that(!list.covers("com.venmo"), "an app taken off the built-in list");
        Check.that(!list.covers("com.kbstar.card") && list.covers("com.kbstar.kbbank"),
                "one app taken out from under a built-in prefix");
        Check.that(SensitiveApps.isBuiltIn("com.venmo"), "the built-in list itself does not change");
        Check.that(SensitiveApps.of(list.saved) == list, "the same text is read once");

        // Whatever is stored, damage can only leave the built-in list as it is.
        SensitiveApps odd = SensitiveApps.of("!com.kbstar.*, !*, !, *, com, !!com.venmo,,");
        Check.eq("[] []", odd.added() + " " + odd.allowed(), "pieces that are no entries are skipped");
        Check.that(odd.covers("com.kbstar.kbbank") && odd.covers("com.venmo"), "and take nothing off the list");
        Check.that(SensitiveApps.of("com.example.a, !com.example.a").covers("com.example.a"),
                "an app both added and taken off is protected");
    }

    private static void changes() {
        SensitiveApps list = SensitiveApps.of("");

        list = list.protect("com.example.chat");
        Check.eq("com.example.chat", list.saved, "an app is added");
        Check.eq("", list.unprotect("com.example.chat").saved, "and taken away again without a trace");

        list = list.unprotect("com.venmo");
        Check.eq("com.example.chat, !com.venmo", list.saved, "a built-in app becomes an exception");
        Check.that(!list.covers("com.venmo") && !list.has("com.venmo"), "and is no longer protected");
        list = list.protect("com.venmo");
        Check.eq("com.example.chat", list.saved, "protecting it again drops the exception and adds nothing");
        Check.that(list.covers("com.venmo"), "and the built-in list covers it");

        list = list.protect("org.acme.*");
        Check.that(list.has("org.acme.*") && list.covers("org.acme.mail"), "a prefix is added");
        list = list.unprotect("org.acme.mail");
        Check.that(!list.covers("org.acme.mail") && list.covers("org.acme.chat"), "one app under it is taken out");
        Check.that(list.protect("org.acme.*").covers("org.acme.mail"), "adding the prefix again protects all of it");
        list = list.unprotect("org.acme.*");
        Check.eq("com.example.chat", list.saved, "its exceptions go with the prefix");
        Check.that(list.protect("org.acme.mail").covers("org.acme.mail"), "so they cannot hold back a later entry");

        list = SensitiveApps.of("").protect("com.kbstar.*").unprotect("com.kbstar.*");
        Check.that(list.covers("com.kbstar.kbbank"), "taking away an added prefix leaves the built-in one");

        Check.eq("", SensitiveApps.of("").unprotect("com.example.none").saved, "an app that was never protected");
    }

    /** The one matching rule, which the webhook's app filter uses too. */
    private static void matching() {
        Check.that(SensitiveApps.entryCovers("com.a.*", "com.a"), "a prefix covers its own name");
        Check.that(SensitiveApps.entryCovers("com.a.*", "com.a.b.c"), "and everything below it");
        Check.that(!SensitiveApps.entryCovers("com.a.*", "com.ab"), "but not a longer word");
        Check.that(!SensitiveApps.entryCovers("com.a.*", "com"), "nor what is above it");
        Check.that(SensitiveApps.entryCovers("com.a", "com.a"), "a package name covers itself");
        Check.that(!SensitiveApps.entryCovers("com.a", "com.a.b"), "and nothing below it");
        Check.that(!SensitiveApps.entryCovers(".*", "com.a"), "a bare star covers nothing");
    }
}
