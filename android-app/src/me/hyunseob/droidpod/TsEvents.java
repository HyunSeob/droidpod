package me.hyunseob.droidpod;

/**
 * What one of tsfunnel's events does to the app's state. An event is a line
 * tsfunnel marked with this launch's event tag (events.go); the marker has
 * to open the line. contract/events.txt lists every event tsfunnel prints.
 *
 * Nothing here touches Android: the service applies the change, shows the
 * status and refreshes the alert.
 */
final class TsEvents {
    static final String ERR_IPV6_UNAVAILABLE = "ipv6_unavailable";
    static final String ERR_TIMEOUT = "timeout";
    static final String ERR_RESET_FAILED = "reset_failed";
    static final String ERR_START_FAILED = "start_failed";

    private TsEvents() {
    }

    /** What the service has to do after the state has changed. */
    static final class Outcome {
        /** The status to show, or null to leave the status as it is. */
        final String status;
        /** Whether the conditions behind the alert notification may have changed. */
        final boolean refreshAlert;

        private Outcome(String status, boolean refreshAlert) {
            this.status = status;
            this.refreshAlert = refreshAlert;
        }
    }

    private static final Outcome NOTHING = new Outcome(null, false);

    private static Outcome status(String status) {
        return new Outcome(status, false);
    }

    private static Outcome statusAndAlert(String status) {
        return new Outcome(status, true);
    }

    /**
     * Applies one event to the state being edited.
     *
     * @param tailnetOnly whether the app is in Tailnet Only mode
     * @param elapsedNow the device's elapsed-time clock, in milliseconds
     */
    static Outcome apply(BridgeState.Editor bs, String event, boolean tailnetOnly, long elapsedNow) {
        return apply(bs, event, tailnetOnly, elapsedNow, UiStrings.english());
    }

    static Outcome apply(BridgeState.Editor bs, String event, boolean tailnetOnly, long elapsedNow, UiStrings s) {
        UiStrings text = s != null ? s : UiStrings.english();
        String v;
        if ((v = marker(event, "FUNNEL_HELP_URL=")) != null) {
            bs.funnelHelpUrl = SafeUrls.tailscaleOrEmpty(v);
            return NOTHING;
        }
        if ((v = marker(event, "FUNNEL_ERROR=")) != null) {
            bs.setupError = v;
            bs.certError = "";
            bs.tsStartError = "";
            return status(text.get(UiStrings.Key.STATUS_FUNNEL_NOT_ENABLED));
        }
        if ((v = marker(event, "TAILNET_ERROR=")) != null) {
            bs.setupError = v;
            bs.certError = "";
            bs.tsStartError = "";
            return status(text.get(UiStrings.Key.STATUS_TAILNET_HTTPS_NOT_ENABLED));
        }
        if (event.equals("FUNNEL_LISTENING") || event.equals("TAILNET_LISTENING")) {
            bs.setupError = "";
            bs.funnelHelpUrl = "";
            bs.tsStartError = "";
            return NOTHING;
        }
        if ((v = marker(event, "MCP_URL=")) != null) {
            if (BuildProfile.ORIGIN && !v.equals(BuildProfile.PUBLIC_ORIGIN + "/mcp")) return NOTHING;
            bs.mcpUrl = v;
            bs.authUrl = "";
            bs.tsStartError = "";
            if (BuildProfile.ORIGIN) return status(text.get(UiStrings.Key.BANNER_STARTING_LISTENER_TITLE));
            return status(text.get(tailnetOnly
                    ? UiStrings.Key.STATUS_JOINED_TAILNET_ONLY
                    : UiStrings.Key.STATUS_JOINED_FUNNEL));
        }
        if (marker(event, "CERT_PROVISIONING=") != null) {
            bs.certProvisioning = true;
            if (bs.certProvisioningSince == 0L) bs.certProvisioningSince = elapsedNow;
            return status(text.get(UiStrings.Key.STATUS_CERT_PROVISIONING));
        }
        if ((v = marker(event, "CERT_ERROR=")) != null) {
            bs.certError = v;
            return status(text.get(UiStrings.Key.STATUS_CERT_RETRYING, v));
        }
        if (marker(event, "CERT_READY=") != null) {
            bs.certProvisioning = false;
            bs.certProvisioningSince = 0L;
            bs.certError = "";
            return NOTHING;
        }
        if (BuildProfile.ORIGIN && event.startsWith("READY ")
                && !event.equals("READY Origin listening on " + BuildProfile.PUBLIC_ORIGIN + "/mcp")) {
            return NOTHING;
        }
        if (event.startsWith("READY Origin listening on ")) {
            listening(bs);
            return statusAndAlert(text.get(UiStrings.Key.ORIGIN_READY));
        }
        if (event.startsWith("READY Funnel listening")) {
            listening(bs);
            return statusAndAlert(text.get(UiStrings.Key.STATUS_SERVING_FUNNEL));
        }
        if (event.startsWith("READY Tailnet-only listening")) {
            listening(bs);
            return statusAndAlert(text.get(UiStrings.Key.STATUS_SERVING_TAILNET));
        }
        if ((v = marker(event, "TS_NEEDS_LOGIN=")) != null) {
            bs.funnelReady = false;
            bs.tsOnline = false;
            bs.tsStartError = "";
            bs.authUrl = SafeUrls.loginOrEmpty(v);
            return statusAndAlert(text.get(BuildProfile.ORIGIN
                    ? UiStrings.Key.ORIGIN_LOGIN : UiStrings.Key.STATUS_TS_NEEDS_LOGIN));
        }
        if ((v = marker(event, "TS_OFFLINE=")) != null) {
            boolean keyExpired = "key_expired".equals(v);
            boolean needsLogin = "needs_login".equals(v);
            bs.tsOnline = false;
            if (keyExpired) bs.tsKeyExpired = true;
            if (keyExpired || needsLogin) bs.funnelReady = false;
            if (keyExpired) return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_KEY_EXPIRED));
            if (needsLogin) return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_LOGIN_REQUIRED));
            if (bs.funnelReady) return statusAndAlert(text.get(UiStrings.Key.STATUS_TS_RECONNECTING));
            return statusAndAlert(null);
        }
        if (event.equals("TS_ONLINE")) {
            bs.tsOnline = true;
            bs.tsKeyExpired = false;
            bs.authUrl = "";
            bs.tsStartError = "";
            if (bs.mcpUrl.isEmpty() || bs.certProvisioning || !bs.setupError.isEmpty()) {
                return statusAndAlert(null);
            }
            bs.funnelReady = true;
            if (BuildProfile.ORIGIN) return statusAndAlert(text.get(UiStrings.Key.ORIGIN_READY));
            return statusAndAlert(text.get(tailnetOnly
                    ? UiStrings.Key.STATUS_SERVING_TAILNET
                    : UiStrings.Key.STATUS_SERVING_FUNNEL));
        }
        if ((v = marker(event, "TS_START_ERROR=")) != null) {
            String code = normalizeStartError(v);
            bs.funnelReady = false;
            bs.tsOnline = false;
            bs.authUrl = "";
            bs.tsStartError = code;
            return status(text.get(startErrorStatusKey(code)));
        }
        if ((v = marker(event, "TS_LOGIN_URL=")) != null) {
            // The sign-in link tsnet prints while the node is logged out.
            String link = SafeUrls.loginOrEmpty(v);
            if (link.isEmpty() || bs.funnelReady) return NOTHING;
            bs.authUrl = link;
            bs.tsStartError = "";
            return statusAndAlert(text.get(BuildProfile.ORIGIN
                    ? UiStrings.Key.ORIGIN_LOGIN : UiStrings.Key.STATUS_TS_SIGN_IN_BRING_ONLINE));
        }
        return NOTHING;
    }

    /** Maps a TS_START_ERROR payload to a fixed code so raw backend text never reaches UI or notifications. */
    static String normalizeStartError(String raw) {
        if (raw == null || raw.isEmpty()) return ERR_START_FAILED;
        if (ERR_IPV6_UNAVAILABLE.equals(raw) || ERR_TIMEOUT.equals(raw)
                || ERR_RESET_FAILED.equals(raw) || ERR_START_FAILED.equals(raw)) {
            return raw;
        }
        String lower = raw.toLowerCase(java.util.Locale.US);
        if (lower.contains("ipv6") || lower.contains("no ip available")) return ERR_IPV6_UNAVAILABLE;
        if (lower.contains("timeout") || lower.contains("deadline exceeded")) return ERR_TIMEOUT;
        return ERR_START_FAILED;
    }

    private static UiStrings.Key startErrorStatusKey(String code) {
        if (ERR_IPV6_UNAVAILABLE.equals(code)) return UiStrings.Key.STATUS_TS_START_ERROR_IPV6;
        if (ERR_TIMEOUT.equals(code)) return UiStrings.Key.STATUS_TS_START_ERROR_TIMEOUT;
        if (ERR_RESET_FAILED.equals(code)) return UiStrings.Key.STATUS_RESET_TAILSCALE_FAILED;
        return UiStrings.Key.STATUS_TS_START_ERROR;
    }

    private static void listening(BridgeState.Editor bs) {
        bs.funnelReady = true;
        bs.tsOnline = true;
        bs.tsKeyExpired = false;
        bs.authUrl = "";
        bs.certProvisioning = false;
        bs.certProvisioningSince = 0L;
        bs.certError = "";
        bs.tsStartError = "";
    }

    /** The value of an event that opens with key, or null for any other event. */
    private static String marker(String event, String key) {
        return event.startsWith(key) ? event.substring(key.length()).trim() : null;
    }
}
