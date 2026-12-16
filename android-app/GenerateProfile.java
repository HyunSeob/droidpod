import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Build-time only, run by the JDK. These three values are public configuration,
 * never credentials. Keep the input rules in sync with tsfunnel.
 */
final class GenerateProfile {
    private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";

    static boolean origin(String url) {
        return url != null && url.length() <= 8 + 253
                && url.matches("https://(?:" + LABEL + "\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?");
    }

    static boolean peer(String ip) {
        if (ip == null || ip.equals("100.100.100.100")
                || !ip.matches("100\\.(?:6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])(?:\\.(?:0|[1-9][0-9]{0,2})){2}")) {
            return false;
        }
        String[] parts = ip.split("\\.");
        return Integer.parseInt(parts[2]) <= 255 && Integer.parseInt(parts[3]) <= 255;
    }

    static String generate(String control, String publicOrigin, String proxy) throws Exception {
        boolean configured = control != null || publicOrigin != null || proxy != null;
        String suffix = "";
        if (configured) {
            if (!origin(control) || !origin(publicOrigin) || control.equals(publicOrigin) || !peer(proxy)) {
                throw new IllegalArgumentException("Set TS_CONTROL_URL and TS_PUBLIC_ORIGIN to distinct lowercase HTTPS "
                        + "DNS origins without paths or ports, and TS_PROXY_IP to a tailnet IPv4 address in 100.64.0.0/10.");
            }
            // A new trust boundary must never inherit the previous node identity or OAuth clients.
            byte[] id = (control + "\n" + publicOrigin + "\n" + proxy).getBytes(StandardCharsets.US_ASCII);
            suffix = "-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id));
        }
        return """
                package me.hyunseob.droidpod;

                final class BuildProfile {
                    static final boolean ORIGIN = %s;
                    static final String CONTROL_URL = "%s";
                    static final String PUBLIC_ORIGIN = "%s";
                    static final String PROXY_IP = "%s";
                    static final String SUFFIX = "%s";
                }
                """.formatted(configured, configured ? control : "", configured ? publicOrigin : "",
                        configured ? proxy : "", suffix);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--stock".equals(args[0])) {
            System.out.print(generate(null, null, null));
        } else if (args.length == 0) {
            System.out.print(generate(System.getenv("TS_CONTROL_URL"),
                    System.getenv("TS_PUBLIC_ORIGIN"), System.getenv("TS_PROXY_IP")));
        } else {
            throw new IllegalArgumentException("Unexpected build profile argument");
        }
    }
}
