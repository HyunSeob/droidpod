package me.hyunseob.droidpod;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Which addresses the pages of phone_web can reach, and that the gate holds at the socket. */
final class WebGateTest {
    private static final String OWN = "https://phone.tail1.ts.net/mcp";

    static void run() throws Exception {
        for (String a : new String[] {"8.8.8.8", "172.15.0.1", "172.32.0.1", "100.63.255.255", "100.128.0.1", "192.167.1.1",
                "198.17.0.1", "2606:4700::1111", "2a00:1450:4028::200e", "64:ff9b::808:808", "2002:808:808::1"}) {
            Check.that(WebGate.isPublic(InetAddress.getByName(a)), "public: " + a);
        }
        for (String a : new String[] {"0.0.0.0", "127.0.0.1", "10.0.0.138", "192.168.1.1", "172.16.0.1", "172.31.255.255",
                "169.254.169.254", "100.64.0.1", "100.100.100.100", "100.127.255.255", "192.0.0.1", "198.18.0.1", "224.0.0.1",
                "255.255.255.255", "::", "::1", "fe80::1", "fd7a:115c:a1e0::1", "fec0::1", "ff02::1", "::ffff:192.168.1.1",
                "64:ff9b::c0a8:101", "2002:c0a8:101::1", "2001::1", "2001:db8::1"}) {
            Check.that(!WebGate.isPublic(InetAddress.getByName(a)), "not public: " + a);
        }

        List<InetAddress> phone = Arrays.asList(InetAddress.getByName("2a00:a040:1:1200::5"), InetAddress.getByName("192.168.1.7"),
                InetAddress.getByName("203.0.114.9"));
        for (String a : new String[] {"2a00:a040:1:1200::5", "2a00:a040:1:1200::1", "2a00:a040:1:12ff::1", "203.0.114.9"}) {
            Check.that(WebGate.isNear(InetAddress.getByName(a), phone), "at home: " + a);
        }
        for (String a : new String[] {"2a00:a040:1:1300::1", "2606:4700::1111", "203.0.114.10"}) {
            Check.that(!WebGate.isNear(InetAddress.getByName(a), phone), "not at home: " + a);
        }

        Check.that("example.com".equals(WebGate.openable("https://example.com/a?b=c", OWN)), "a plain link");
        Check.that("example.com".equals(WebGate.openable("https://example.com:443", OWN)), "port 443");
        for (String u : new String[] {"javascript:alert(1)", "file:///sdcard/x", "content://x/y", "ftp://example.com", "https://",
                "https://a@example.com", "https://example.com:8080/", "http://example.com:22", "https://exa mple.com",
                "https:\\\\example.com", "https://phone.tail1.ts.net/take", "HTTPS://PHONE.TAIL1.TS.NET.", null}) {
            Check.that(WebGate.openable(u, OWN) == null, "not openable: " + u);
        }

        // The site is a socket on loopback, which the gate must never connect to, whatever name leads there.
        try (ServerSocket home = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            home.setSoTimeout(300);
            WebGate gate = new WebGate(() -> OWN, host -> {
                switch (host) {
                    case "home.example": return new InetAddress[] {InetAddress.getByName("192.168.1.1")};
                    case "mixed.example": return new InetAddress[] {InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1")};
                    case "router.example": return new InetAddress[] {InetAddress.getByName("2a00:a040:1:1200::1")};
                    case "127.0.0.1": return new InetAddress[] {InetAddress.getByName(host)};
                    default: throw new UnknownHostException(host);
                }
            }, () -> phone);
            try {
                Check.that(ask(gate, "CONNECT home.example:443 HTTP/1.1").startsWith("HTTP/1.1 403"), "tunnel to a home device");
                Check.that(gate.refused("home.example") && !gate.refused("example.com"), "the gate knows what it refused");
                Check.that(ask(gate, "CONNECT router.example:443 HTTP/1.1").startsWith("HTTP/1.1 403"), "tunnel to a home device over IPv6");
                Check.that(ask(gate, "CONNECT mixed.example:443 HTTP/1.1").startsWith("HTTP/1.1 403"), "one private answer spoils a name");
                Check.that(ask(gate, "CONNECT 127.0.0.1:443 HTTP/1.1").startsWith("HTTP/1.1 403"), "tunnel to loopback");
                Check.that(ask(gate, "CONNECT 127.0.0.1:" + home.getLocalPort() + " HTTP/1.1").startsWith("HTTP/1.1 403"), "another port");
                Check.that(ask(gate, "GET http://home.example/ HTTP/1.1").startsWith("HTTP/1.1 403"), "plain http to a home device");
                Check.that(ask(gate, "CONNECT phone.tail1.ts.net:443 HTTP/1.1").startsWith("HTTP/1.1 403"), "DroidPod's own host");
                Check.that(ask(gate, "CONNECT nowhere.example:443 HTTP/1.1").startsWith("HTTP/1.1 502"), "an unknown name");
                Check.that(ask(gate, "hello").startsWith("HTTP/1.1 400"), "a request that is none");
                Check.that(ask(gate, "GET ftp://home.example/ HTTP/1.1").startsWith("HTTP/1.1 400"), "another scheme");
                boolean reached = true;
                try {
                    home.accept().close();
                } catch (java.net.SocketTimeoutException e) {
                    reached = false;
                }
                Check.that(!reached, "nothing reached loopback");
            } finally {
                gate.close();
            }
        }
    }

    private static String ask(WebGate gate, String line) throws Exception {
        try (Socket s = new Socket("127.0.0.1", gate.port())) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write((line + "\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            InputStream in = s.getInputStream();
            byte[] b = new byte[200];
            int n = in.read(b);
            return n < 0 ? "" : new String(b, 0, n, StandardCharsets.ISO_8859_1);
        }
    }

    private WebGateTest() {
    }
}
