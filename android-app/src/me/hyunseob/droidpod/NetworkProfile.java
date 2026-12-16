package me.hyunseob.droidpod;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** A locally selected coordination server. The empty origin keeps the original Tailscale data. */
final class NetworkProfile {
    static final NetworkProfile TAILSCALE = new NetworkProfile("");
    private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
    final String controlUrl;
    final boolean headscale;
    private final String suffix;

    private NetworkProfile(String origin) {
        controlUrl = origin;
        headscale = !origin.isEmpty();
        suffix = headscale ? "-" + digest(origin) : "";
    }

    // Must agree with tsfunnel/headscale.go. No userinfo, ports, paths, IP literals or queries.
    static boolean validOrigin(String url) {
        return url != null && url.length() <= 8 + 253
                && url.matches("https://(?:" + LABEL + "\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?");
    }

    static NetworkProfile headscale(String control) {
        if (!validOrigin(control)) throw new IllegalArgumentException("Invalid Headscale origin");
        return new NetworkProfile(control);
    }

    // Make a fresh identity on every activation, even on a switch back to the same server.
    // A malformed saved origin must leave the network off until the owner corrects it.
    static NetworkProfile load(String control) {
        if ("".equals(control)) return new NetworkProfile("");
        return validOrigin(control) ? headscale(control) : new NetworkProfile("invalid");
    }

    boolean usable() {
        return !headscale || validOrigin(controlUrl);
    }

    String key(String name) {
        return name + suffix;
    }

    private static String digest(String origin) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(origin.getBytes(StandardCharsets.US_ASCII));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
