package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The apps Sensitive App Guard keeps remote clients out of: their screens are
 * not read, captured or touched, they are not launched, and their
 * notifications are neither listed nor answered.
 *
 * <p>An entry is a full package name, or a prefix ending in {@code .*} that
 * covers the package of that name and everything below it. The built-in list
 * is a safety net for well-known apps, not a guarantee: an app that is missing
 * here is not protected. Add entries in the group they belong to.
 *
 * <p>An instance is the list in force: the built-in one with the owner's
 * changes, as {@link Prefs#sensitiveApps} reads them. Every check asks that
 * one, so no path can miss an app the owner added. Plain Java, so it runs in
 * the JVM tests.
 */
final class SensitiveApps {
    private static final String[] PASSWORD_MANAGERS = {
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "keepass2android.*",
        "com.kunzisoft.keepass.*",
        "proton.android.pass",
    };

    private static final String[] AUTHENTICATORS = {
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.azure.authenticator",
        "com.duosecurity.duomobile",
        "com.beemdevelopment.aegis",
        "org.fedorahosted.freeotp",
        "com.yubico.yubioath",
        "com.bitwarden.authenticator",
        "com.twofasapp",
        "com.okta.android.auth",
        // Korea: identity verification, certificates and OTP
        "com.sktelecom.tauth",
        "kr.go.mobileid",
        "com.sci.siren24.ipin",
        "com.kjbank.smart.airbank",
        "com.dreammirae.nh.android",
        "com.softforum.xecureanysign",
    };

    private static final String[] WALLETS_PAYMENTS_BANKING = {
        // Wallets and payments
        "com.google.android.apps.walletnfcrel",
        "com.samsung.android.spay",
        "com.paypal.android.p2pmobile",
        "com.venmo",
        "com.squareup.cash",
        "com.revolut.revolut",
        "com.transferwise.android",
        "com.kakaopay.app",
        // Crypto
        "com.coinbase.android",
        "io.metamask",
        "com.wallet.crypto.trustapp",
        "com.binance.dev",
        // Banks
        "viva.republica.toss",
        "com.kakaobank.channel",
        "com.kbankwith.smartbank",
        "com.kbstar.*",
        "com.kbcard.*",
        "com.shinhan.*",
        "com.wooribank.*",
        "com.hanabank.*",
        "com.ibk.*",
        "nh.smart.*",
        "com.chase.*",
        "com.wf.wellsfargomobile",
        "com.infonow.bofa",
        "com.citi.citimobile",
        // Korea: payments and wallets
        "com.naverfin.payapp",
        "com.nhnent.payapp",
        "com.mysmilepay.app",
        "com.lotte.lpay",
        "com.elevenst.skpay",
        "kvp.jjy.MispAndroid320",
        "com.finnq.f1",
        // Korea: card companies
        "com.shcard.smartpay",
        "com.shinhancard.localpayplatform",
        "com.hanaskcard.paycla",
        "com.hyundaicard.appcard",
        "kr.co.samsungcard.mpocket",
        "com.lcacApp",
        // Korea: banks, securities, account aggregation and tax
        "kr.co.busanbank.mbp",
        "com.wr.biz.sb",
        "com.truefriend.smartnewa",
        "com.kftc.payinfo.android",
        "kr.go.nts.android",
        "kr.go.wetax.android",
        "kr.or.giro.android",
        // China: payments
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.chinatelecom.bestpayclient",
        "com.jd.jrapp",
        "com.huawei.wallet",
        // China: banks
        "com.icbc",
        "com.chinamworld.main",
        "com.android.bankabc",
        "com.chinamworld.bocmbci",
        "com.cmbchina.ccd.pluto.cmbActivity",
        "cmb.pb",
        "com.bankcomm.Bankcomm",
        "com.yitong.mbank.psbc",
        "cn.com.spdb.mobilebank.per",
        "com.cib.cibmb",
        "cn.com.cmbc.newmbank",
        "com.cebbank.mobile.cemb",
        "com.pingan.paces.ccms",
    };

    private static final Set<String> BUILT_IN = new HashSet<>();
    private static final List<String> BUILT_IN_PREFIXES = new ArrayList<>();

    static {
        for (String[] group : new String[][] {PASSWORD_MANAGERS, AUTHENTICATORS, WALLETS_PAYMENTS_BANKING}) {
            for (String entry : group) (isPrefix(entry) ? BUILT_IN_PREFIXES : BUILT_IN).add(entry);
        }
    }

    private static final Pattern ENTRY =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*(\\.[A-Za-z][A-Za-z0-9_]*|\\.\\*)");
    private static final int MAX_ENTRY = 255;
    /** Marks a package the owner took off the list, in the saved text. */
    private static final char ALLOWED = '!';

    private static volatile SensitiveApps last =
            new SensitiveApps("", new LinkedHashSet<>(), new LinkedHashSet<>());

    /** The text this was read from. */
    final String saved;
    /** What the owner added: package names and prefixes. */
    private final Set<String> added;
    private final List<String> addedPrefixes = new ArrayList<>();
    /** What the owner took off the list. Full names only: an exception is never wider than the app it was made for. */
    private final Set<String> allowed;

    private SensitiveApps(String saved, Set<String> added, Set<String> allowed) {
        this.saved = saved;
        this.added = added;
        this.allowed = allowed;
        for (String entry : added) {
            if (isPrefix(entry)) addedPrefixes.add(entry);
        }
    }

    /**
     * The built-in list with the owner's saved changes: entries separated by
     * commas, each one added, or taken off the list when it starts with "!".
     * A piece that is neither is skipped, which leaves the built-in list as
     * it is. Cheap to call for every check: the last text read is kept parsed.
     */
    static SensitiveApps of(String saved) {
        SensitiveApps known = last;
        if (known.saved.equals(saved)) return known;
        Set<String> added = new LinkedHashSet<>();
        Set<String> allowed = new LinkedHashSet<>();
        for (String piece : saved.split("[,\\s]+")) {
            boolean off = !piece.isEmpty() && piece.charAt(0) == ALLOWED;
            String entry = off ? piece.substring(1) : piece;
            if (!isEntry(entry) || (off && isPrefix(entry))) continue;
            (off ? allowed : added).add(entry);
        }
        SensitiveApps list = new SensitiveApps(saved, added, allowed);
        last = list;
        return list;
    }

    /** Whether text is a package name with at least two parts, or a prefix ending in ".*". */
    static boolean isEntry(String text) {
        return text.length() <= MAX_ENTRY && ENTRY.matcher(text).matches();
    }

    static boolean isPrefix(String entry) {
        return entry.endsWith(".*");
    }

    /** Whether one entry covers pkg. Matching is exact: "com.venmo" does not cover "com.venmoney". */
    static boolean entryCovers(String entry, String pkg) {
        if (!isPrefix(entry)) return entry.equals(pkg);
        int stem = entry.length() - 2;
        return pkg.startsWith(entry.substring(0, stem)) && (pkg.length() == stem || pkg.charAt(stem) == '.');
    }

    /** Whether the list that comes with the app has pkg, whatever the owner changed. */
    static boolean isBuiltIn(String pkg) {
        return BUILT_IN.contains(pkg) || anyCovers(BUILT_IN_PREFIXES, pkg);
    }

    private static boolean anyCovers(Collection<String> entries, String pkg) {
        for (String entry : entries) {
            if (entryCovers(entry, pkg)) return true;
        }
        return false;
    }

    /** Whether pkg is protected. An app the owner added by name stays protected whatever else is saved. */
    boolean covers(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        return added.contains(pkg) || (!allowed.contains(pkg) && listed(pkg));
    }

    private boolean listed(String pkg) {
        return isBuiltIn(pkg) || anyCovers(addedPrefixes, pkg);
    }

    /** Whether a switch for entry is on: the package is protected, or the owner added the prefix. */
    boolean has(String entry) {
        return isPrefix(entry) ? added.contains(entry) : covers(entry);
    }

    /** This list with entry, and everything it covers, protected. */
    SensitiveApps protect(String entry) {
        Set<String> more = new LinkedHashSet<>(added);
        Set<String> less = new LinkedHashSet<>(allowed);
        less.removeIf(pkg -> entryCovers(entry, pkg));
        if (isPrefix(entry) || !listed(entry)) more.add(entry);
        return with(more, less);
    }

    /**
     * This list without entry. A package that something else still covers
     * becomes an exception; an exception nothing covers any more is dropped,
     * so that it cannot hold back an entry added later.
     */
    SensitiveApps unprotect(String entry) {
        Set<String> more = new LinkedHashSet<>(added);
        Set<String> less = new LinkedHashSet<>(allowed);
        more.remove(entry);
        if (!isPrefix(entry)) less.add(entry);
        SensitiveApps rest = with(more, less);
        less.removeIf(pkg -> !rest.listed(pkg));
        return with(more, less);
    }

    private static SensitiveApps with(Set<String> added, Set<String> allowed) {
        StringBuilder text = new StringBuilder();
        for (String entry : added) text.append(text.length() > 0 ? ", " : "").append(entry);
        for (String pkg : allowed) text.append(text.length() > 0 ? ", " : "").append(ALLOWED).append(pkg);
        return new SensitiveApps(text.toString(), new LinkedHashSet<>(added), new LinkedHashSet<>(allowed));
    }

    /** The entries the owner added. */
    Set<String> added() {
        return new LinkedHashSet<>(added);
    }

    /** The packages the owner took off the list. */
    Set<String> allowed() {
        return new LinkedHashSet<>(allowed);
    }
}
