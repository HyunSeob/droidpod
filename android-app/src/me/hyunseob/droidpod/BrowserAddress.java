package me.hyunseob.droidpod;

import java.util.regex.Pattern;

/** Display and typing only. BrowserUrls still checks every submitted address and redirect. */
final class BrowserAddress {
    private static final Pattern SCHEME = Pattern.compile("(?i)^[a-z][a-z0-9+.\\-]*:.*");
    private static final Pattern PORT = Pattern.compile("^[^:/?#]+:[0-9]+([/?#].*)?$");

    private static final Pattern RESERVED = Pattern.compile(
            "(?i)^(?:https?|javascript|data|file|blob|about|intent|content|chrome|tel|mailto|sms|ftp|wss?):.*");

    static String normalize(String typed) {
        String url = typed.trim();
        return SCHEME.matcher(url).matches() && (!PORT.matcher(url).matches() || RESERVED.matcher(url).matches()) ? url : "https://" + url;
    }

    static String display(String url) {
        int start = url.indexOf("://");
        if (start < 0) return "";
        String host = url.substring(start + 3).split("[/?#]", 2)[0];
        host = host.substring(host.lastIndexOf('@') + 1);
        return url.startsWith("http://") ? "http://" + host : host;
    }
}
