package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What the user has set, as it is kept in SharedPreferences, and the values
 * among it that must never be read off DroidPod's own screen.
 */
final class Prefs {
    private static final String TAG = "DroidPod";

    public static final String PREFS = "droidpod_prefs";
    static final String KEY_CONTROL_URL = "control_url";
    static final String EXTRA_HOSTNAME = "ts_hostname";
    public static final String KEY_HOSTNAME = EXTRA_HOSTNAME;
    // Keep registration, pairing and notification destinations separate across
    // control servers. The owner's pause and sensitive app protections stay global.
    public static final String KEY_AUTHKEY = "ts_authkey";
    public static final String KEY_PAIRING_CODE = "pairing_code";
    /** Kill switch: while true, nothing remote reaches the phone. Survives restarts. */
    public static final String KEY_PAUSED = "paused";
    /** Sensitive App Guard, on unless the user turns it off. */
    public static final String KEY_SENSITIVE_GUARD = "sensitive_guard";
    /** The owner's changes to the built-in list of protected apps, as {@link SensitiveApps#of} reads them. */
    static final String KEY_GUARD_APPS = "guard_apps";
    /** On-screen edge glow, status label and agent cursor while an agent controls the phone, on by default. */
    public static final String KEY_SHOW_OVERLAY = "show_overlay";
    private static final String KEY_KEEP_SCREEN_ON = "keep_screen_on";
    /** Each Headscale server starts in Tailnet Only mode until the owner opts in to Funnel. */
    public static final String KEY_NETWORK_MODE = "network_mode";
    public static final String MODE_FUNNEL = "funnel";
    public static final String MODE_TAILNET = "tailnet";
    static final String TS_STATE_DIR = "tsnet-state";
    /** Where new notifications are pushed. Empty means the webhook is off. */
    public static final String KEY_WEBHOOK_URL = "webhook_url";
    /** Optional HMAC-SHA256 signing secret for webhook bodies. */
    public static final String KEY_WEBHOOK_SECRET = "webhook_secret";
    /** Optional comma-separated package filter; empty pushes every app the guard allows. */
    public static final String KEY_WEBHOOK_PACKAGES = "webhook_packages";
    public static final String DEFAULT_HOSTNAME = "droidpod";
    /** Set by MainActivity once the initial 5-step setup has completed at least once. */
    public static final String KEY_SETUP_COMPLETED = "setup_completed_once";
    /** Set when the user requests a Tailscale node reset; cleared only after tsnet state is deleted. */
    static final String KEY_PENDING_TS_RESET = "pending_ts_reset";
    static final String KEY_LAST_EXIT_TS = "last_seen_exit_ts";
    private static volatile Pattern pairingCodePattern;
    /** The saved webhook URL and signing secret, blanked out of DroidPod's own screen like the code. */
    private static volatile String[] webhookRedactions = new String[0];

    /** The 6-digit code a client must enter on the OAuth consent page. Created on first use. */
    public static String getPairingCode(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        synchronized (Prefs.class) {
            NetworkProfile profile = BridgeState.get().profile;
            String code = sp.getString(profile.key(KEY_PAIRING_CODE), "");
            if (code.length() != 6) {
                code = newPairingCode();
                sp.edit().putString(profile.key(KEY_PAIRING_CODE), code).apply();
            }
            rememberForRedaction(code);
            return code;
        }
    }

    /** Replaces the pairing code. tsfunnel reads it per approval, so this needs no restart. */
    public static String rotatePairingCode(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        synchronized (Prefs.class) {
            NetworkProfile profile = BridgeState.get().profile;
            String code = newPairingCode();
            sp.edit().putString(profile.key(KEY_PAIRING_CODE), code).apply();
            rememberForRedaction(code);
            return code;
        }
    }

    private static String newPairingCode() {
        return String.format(Locale.US, "%06d", new SecureRandom().nextInt(1_000_000));
    }

    /**
     * Every caller that can put the code on screen gets it from the two
     * methods above, so the pattern is always in place before the code is.
     */
    private static void rememberForRedaction(String code) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < code.length(); i++) {
            // Digits may be grouped or spaced out on screen ("123 456").
            if (i > 0) re.append("[\\s\\p{Z}\\p{Pd}._]*");
            re.append(code.charAt(i));
        }
        pairingCodePattern = Pattern.compile(re.toString());
    }

    /**
     * Blanks the pairing code out of text read from DroidPod's own screen. A
     * remote client that could read the code could pass it on and let someone
     * else pair, so no tool result may ever contain it.
     */
    public static String redactPairingCode(String s) {
        Pattern p = pairingCodePattern;
        if (p == null || s == null || s.isEmpty()) return s;
        return p.matcher(s).replaceAll("[hidden]");
    }

    /**
     * Everything that must not be read off DroidPod's own screen: the pairing
     * code, and the webhook URL and signing secret. A webhook URL often carries
     * a token of its own, and the secret lets its holder forge deliveries.
     */
    public static String redactOwnSecrets(String s) {
        if (s == null || s.isEmpty()) return s;
        for (String secret : webhookRedactions) {
            if (s.contains(secret)) s = s.replace(secret, "[hidden]");
        }
        return redactPairingCode(s);
    }

    public static String networkMode(Context ctx) {
        return networkMode(ctx, BridgeState.get().profile);
    }

    static String networkMode(Context ctx, NetworkProfile profile) {
        String fallback = profile.headscale ? MODE_TAILNET : MODE_FUNNEL;
        String mode = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(profile.key(KEY_NETWORK_MODE), fallback);
        if (profile.headscale && !MODE_FUNNEL.equals(mode)) return MODE_TAILNET;
        return MODE_TAILNET.equals(mode) ? MODE_TAILNET : MODE_FUNNEL;
    }

    public static boolean isPaused(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAUSED, false);
    }

    static boolean isPendingTsReset(Context ctx) {
        return isPendingTsReset(ctx, BridgeState.get().profile);
    }

    static boolean isPendingTsReset(Context ctx, NetworkProfile profile) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(profile.key(KEY_PENDING_TS_RESET), false);
    }

    static boolean setPendingTsReset(Context ctx, boolean pending) {
        return setPendingTsReset(ctx, BridgeState.get().profile, pending);
    }

    static boolean setPendingTsReset(Context ctx, NetworkProfile profile, boolean pending) {
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        if (pending) ed.putBoolean(profile.key(KEY_PENDING_TS_RESET), true);
        else ed.remove(profile.key(KEY_PENDING_TS_RESET));
        return ed.commit();
    }

    public static boolean sensitiveGuardEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SENSITIVE_GUARD, true);
    }

    public static void setSensitiveGuard(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SENSITIVE_GUARD, enabled).apply();
        Log.i(TAG, "sensitive_guard=" + enabled);
    }

    /**
     * The protected apps: the built-in list with the owner's changes. Read for
     * every check and never kept by a caller for longer than one pass, so a
     * change counts at once and a fresh process cannot check without it.
     */
    static SensitiveApps sensitiveApps(Context ctx) {
        return SensitiveApps.of(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_GUARD_APPS, ""));
    }

    /** Saves the list and brings what was worked out from the old one up to date. Only the app's own screen calls this. */
    static void saveSensitiveApps(Context ctx, SensitiveApps list) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_GUARD_APPS, list.saved).commit();
        NotificationBridgeService.protectedAppsChanged(ctx);
        PhoneAccessibilityService.clearScreenshotsNow();
        // Numbers only: which apps someone protects says a lot about them.
        Log.i(TAG, "guard_apps added=" + list.added().size() + " allowed=" + list.allowed().size());
    }

    public static boolean showOverlayEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SHOW_OVERLAY, true);
    }

    public static void setShowOverlay(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SHOW_OVERLAY, enabled).apply();
        Log.i(TAG, "show_overlay=" + enabled);
        if (!enabled) PhoneAccessibilityService.hideOverlayNow();
    }

    static boolean keepScreenOn(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_KEEP_SCREEN_ON, true);
    }

    static void setKeepScreenOn(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_KEEP_SCREEN_ON, enabled).apply();
        if (!enabled) PhoneAccessibilityService.releaseScreenHold();
    }

    public static String webhookUrl(Context ctx) {
        return webhookPref(ctx, KEY_WEBHOOK_URL);
    }

    public static String webhookSecret(Context ctx) {
        return webhookPref(ctx, KEY_WEBHOOK_SECRET);
    }

    public static String webhookPackages(Context ctx) {
        return webhookPref(ctx, KEY_WEBHOOK_PACKAGES);
    }

    /** Every read refreshes the redaction list, so it is in place before a value can reach the screen. */
    private static String webhookPref(Context ctx, String key) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        NetworkProfile profile = BridgeState.get().profile;
        rememberWebhookForRedaction(sp.getString(profile.key(KEY_WEBHOOK_URL), ""), sp.getString(profile.key(KEY_WEBHOOK_SECRET), ""));
        return sp.getString(profile.key(key), "");
    }

    private static void rememberWebhookForRedaction(String url, String secret) {
        List<String> out = new ArrayList<>();
        // Anything shorter would blank ordinary words out of the tree.
        if (url.length() >= 4) out.add(url);
        if (secret.length() >= 4) out.add(secret);
        webhookRedactions = out.toArray(new String[0]);
    }

    /** Whether url is something the webhook can be pointed at. The real checks run in tsfunnel. */
    public static boolean looksLikeWebhookUrl(String url) {
        Uri u = Uri.parse(url);
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.US);
        return ("http".equals(scheme) || "https".equals(scheme)) && u.getHost() != null && !u.getHost().isEmpty();
    }

    public static void saveWebhook(Context ctx, String url, String secret, String packages) {
        StringBuilder filter = new StringBuilder();
        for (String pkg : packages.split("[,\\s]+")) {
            if (pkg.isEmpty()) continue;
            if (filter.length() > 0) filter.append(", ");
            filter.append(pkg);
        }
        NetworkProfile profile = BridgeState.get().profile;
        rememberWebhookForRedaction(url, secret);
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(profile.key(KEY_WEBHOOK_URL), url)
                .putString(profile.key(KEY_WEBHOOK_SECRET), secret)
                .putString(profile.key(KEY_WEBHOOK_PACKAGES), filter.toString())
                .commit();
        BridgeState.update(bs -> {
            bs.webhookLast = "";
            bs.webhookLastOk = true;
        });
        // Never the URL or the secret: logcat is readable over adb.
        Log.i(TAG, "webhook " + (url.isEmpty() ? "off" : "saved") + " signed=" + !secret.isEmpty()
                + " filtered=" + (filter.length() > 0));
    }

    private Prefs() {
    }
}
