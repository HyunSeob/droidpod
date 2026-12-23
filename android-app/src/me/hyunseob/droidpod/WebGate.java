package me.hyunseob.droidpod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The only way out for pages of phone_web: a small proxy on loopback that
 * connects to public web addresses and to nothing else. A page is not ours, so
 * it must not reach the phone's own ports, the owner's home network, the
 * tailnet or DroidPod's own pages. The check sits here and not in the WebView's
 * callbacks, because those never see a WebSocket, a redirect of a subresource
 * or a service worker. The address that was checked is the address that is
 * dialed, so a name that changes its answer in between gains nothing.
 *
 * <p>Other apps on the phone can connect to it too. They gain nothing: it leads
 * only to where their own network permission already takes them.
 */
final class WebGate {
    private static final int MAX_HEAD = 64 * 1024;
    private static final int CONNECT_MS = 8000;
    private static final int IDLE_MS = 120000;
    /** Two for each connection; a WebView opens at most 32 to a proxy at a time, WebSockets aside. */
    private static final int MAX_THREADS = 192;
    private static final int MAX_TRIES = 3;

    /** Looks a name up; replaced in tests. */
    interface Resolver {
        InetAddress[] resolve(String host) throws IOException;
    }

    private final Supplier<String> ownUrl;
    private final Resolver resolver;
    private final Supplier<List<InetAddress>> ownAddresses;
    private final ExecutorService pool = new ThreadPoolExecutor(0, MAX_THREADS, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final ServerSocket server;
    private final Set<String> refused = Collections.synchronizedSet(new LinkedHashSet<>());

    WebGate(Supplier<String> ownUrl) throws IOException {
        this(ownUrl, InetAddress::getAllByName, WebGate::phoneAddresses);
    }

    WebGate(Supplier<String> ownUrl, Resolver resolver, Supplier<List<InetAddress>> ownAddresses) throws IOException {
        this.ownUrl = ownUrl;
        this.resolver = resolver;
        this.ownAddresses = ownAddresses;
        server = new ServerSocket(0, 64, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        pool.execute(this::accept);
    }

    int port() {
        return server.getLocalPort();
    }

    /** Whether this host was refused: tells "not allowed" from "did not answer". */
    boolean refused(String host) {
        return refused.contains(plain(host));
    }

    private static String plain(String host) {
        return host.toLowerCase(Locale.ROOT).replaceAll("[\\[\\]]|\\.$", "");
    }

    void close() {
        try {
            server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    /** Whether an address is on the public internet, as opposed to this phone, a home network or a tailnet. */
    static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) return false;
        byte[] b = a.getAddress();
        if (b.length == 4) return isPublic4(b, 0);
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        // Only global unicast (2000::/3) and NAT64, which carries an IPv4 address.
        if (first == 0x00 && second == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) {
            for (int i = 4; i < 12; i++) if (b[i] != 0) return false;
            return isPublic4(b, 12);
        }
        if ((first & 0xe0) != 0x20) return false;
        if (first == 0x20 && second == 0x02) return isPublic4(b, 2); // 6to4
        // 2001::/23 is for protocols (Teredo among them), 2001:db8::/32 for documentation.
        return !(first == 0x20 && second == 0x01 && ((b[2] & 0xfe) == 0 || ((b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8)));
    }

    private static boolean isPublic4(byte[] b, int at) {
        int x = b[at] & 0xff;
        int y = b[at + 1] & 0xff;
        int z = b[at + 2] & 0xff;
        return !(x == 0 || x == 10 || x == 127 || x >= 224
                || (x == 100 && y >= 64 && y < 128) // carrier NAT, which Tailscale uses
                || (x == 169 && y == 254)
                || (x == 172 && y >= 16 && y < 32)
                || (x == 192 && y == 168)
                || (x == 192 && y == 0 && (z == 0 || z == 2))
                || (x == 198 && (y == 18 || y == 19 || (y == 51 && z == 100)))
                || (x == 203 && y == 0 && z == 113));
    }

    /** The phone's own addresses, or null when Android does not tell. */
    private static List<InetAddress> phoneAddresses() {
        try {
            List<InetAddress> out = new ArrayList<>();
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                out.addAll(Collections.list(i.getInetAddresses()));
            }
            return out;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Whether an address is the phone's own or, over IPv6, next to it. Devices at
     * home have public IPv6 addresses, so {@link #isPublic} does not tell them
     * apart. A home gets a /56 or less, and every device in it shares that.
     */
    static boolean isNear(InetAddress a, List<InetAddress> own) {
        byte[] x = a.getAddress();
        for (InetAddress o : own) {
            byte[] y = o.getAddress();
            if (x.length != y.length) continue;
            int same = 0;
            while (same < x.length && x[same] == y[same]) same++;
            if (same == x.length || (x.length == 16 && same >= 7)) return true;
        }
        return false;
    }

    /** The host of a link an agent may open, or null: http(s), no user info, the usual ports, not DroidPod's own. */
    static String openable(String url, String ownUrl) {
        if (url == null || url.length() > 4096) return null;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\') return null;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        int port = lower.startsWith("https://") ? 443 : lower.startsWith("http://") ? 80 : -1;
        if (port < 0) return null;
        String rest = url.substring(url.indexOf("://") + 3);
        int end = 0;
        while (end < rest.length() && "/?#".indexOf(rest.charAt(end)) < 0) end++;
        String authority = rest.substring(0, end);
        if (authority.indexOf('@') >= 0) return null;
        String host = authority;
        int colon = authority.lastIndexOf(':');
        if (colon > authority.lastIndexOf(']')) {
            String p = authority.substring(colon + 1);
            if (!p.isEmpty() && !p.equals("80") && !p.equals("443")) return null;
            host = authority.substring(0, colon);
        }
        return host.isEmpty() || SafeUrls.isOwnHost(url, ownUrl) ? null : host;
    }

    /** The addresses of a host that may be dialed, IPv4 first. Empty when the host is not allowed. */
    private List<InetAddress> vetted(String host, int port) throws IOException {
        List<InetAddress> none = Collections.emptyList();
        if (port != 80 && port != 443) return none;
        String name = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (name.isEmpty() || SafeUrls.isOwnHost("https://" + host, ownUrl.get())) return none;
        InetAddress[] all = resolver.resolve(name);
        List<InetAddress> own = ownAddresses.get();
        List<InetAddress> v4 = new ArrayList<>();
        List<InetAddress> v6 = new ArrayList<>();
        // One private answer spoils the name: a public site has no reason to give it.
        for (InetAddress a : all) {
            if (!isPublic(a) || (own != null && isNear(a, own))) return none;
            if (a.getAddress().length == 4) v4.add(a);
            else if (own != null) v6.add(a);
        }
        v4.addAll(v6);
        return v4;
    }

    private void accept() {
        while (!server.isClosed()) {
            try {
                Socket s = server.accept();
                try {
                    pool.execute(() -> serve(s));
                } catch (RejectedExecutionException e) {
                    s.close();
                }
            } catch (IOException e) {
                if (server.isClosed()) return;
            }
        }
    }

    private void serve(Socket client) {
        try (Socket c = client) {
            c.setSoTimeout(IDLE_MS);
            c.setTcpNoDelay(true);
            InputStream in = c.getInputStream();
            byte[] head = readHead(in);
            if (head == null) return;
            String text = new String(head, StandardCharsets.ISO_8859_1);
            String[] request = text.substring(0, text.indexOf("\r\n")).split(" ");
            if (request.length != 3) {
                refuse(c, "400 Bad Request");
                return;
            }
            boolean tunnel = "CONNECT".equals(request[0]);
            String host;
            int port;
            String path = "";
            try {
                URI u = new URI(tunnel ? "tcp://" + request[1] : request[1]);
                host = u.getHost();
                port = u.getPort() >= 0 ? u.getPort() : tunnel ? 443 : 80;
                if (host == null || u.getRawUserInfo() != null || (!tunnel && !"http".equalsIgnoreCase(u.getScheme()))) throw new IOException();
                if (!tunnel) {
                    path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
                    if (u.getRawQuery() != null) path += "?" + u.getRawQuery();
                }
            } catch (Exception e) {
                refuse(c, "400 Bad Request");
                return;
            }
            List<InetAddress> to;
            try {
                to = vetted(host, port);
            } catch (IOException e) {
                refuse(c, "502 Bad Gateway");
                return;
            }
            if (to.isEmpty()) {
                if (refused.size() > 200) refused.clear();
                refused.add(plain(host));
                refuse(c, "403 Forbidden");
                return;
            }
            Socket reached = dial(to, port);
            if (reached == null) {
                refuse(c, "502 Bad Gateway");
                return;
            }
            try (Socket site = reached) {
                site.setSoTimeout(IDLE_MS);
                site.setTcpNoDelay(true);
                if (tunnel) {
                    c.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                } else {
                    site.getOutputStream().write(plainHead(text, request[0], path));
                }
                pool.execute(() -> copy(in, site));
                copy(site.getInputStream(), c);
            }
        } catch (IOException | RuntimeException ignored) {
            // The page sees a broken connection, which is all there is to say.
        }
    }

    /** Connects to the first address that answers, or null: one of several can be down. */
    private static Socket dial(List<InetAddress> to, int port) {
        for (InetAddress a : to.subList(0, Math.min(MAX_TRIES, to.size()))) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(a, port), CONNECT_MS);
                return s;
            } catch (IOException e) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }
        return null;
    }

    /** The head of a plain http request as the site expects it. One request per connection keeps every one checked. */
    private static byte[] plainHead(String head, String method, String path) {
        StringBuilder out = new StringBuilder(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        String[] lines = head.split("\r\n");
        boolean upgrade = false;
        for (int i = 1; i < lines.length; i++) {
            String name = lines[i].toLowerCase(Locale.ROOT);
            if (name.startsWith("upgrade:")) upgrade = true;
            if (name.startsWith("proxy-") || name.startsWith("connection:")) continue;
            out.append(lines[i]).append("\r\n");
        }
        out.append(upgrade ? "Connection: Upgrade\r\n\r\n" : "Connection: close\r\n\r\n");
        return out.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        int seen = 0;
        while (seen < 4) {
            int b = in.read();
            if (b < 0 || out.size() >= MAX_HEAD) return null;
            out.write(b);
            seen = b == ((seen & 1) == 0 ? '\r' : '\n') ? seen + 1 : b == '\r' ? 1 : 0;
        }
        return out.toByteArray();
    }

    private static void refuse(Socket c, String status) throws IOException {
        c.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
    }

    /** Copies until one side ends, then ends the other's input. */
    private static void copy(InputStream from, Socket to) {
        byte[] buf = new byte[16384];
        try {
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = from.read(buf)) > 0) out.write(buf, 0, n);
            to.shutdownOutput();
        } catch (IOException e) {
            try {
                to.close();
            } catch (IOException ignored) {
            }
        }
    }
}
