package me.hyunseob.droidpod;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** GitHub's side of an update. A new one has no release at all and answers nothing. */
final class FakeReleases implements Updater.Net {
    /** What the address of the latest release redirects to; null when GitHub cannot be reached. */
    String location;
    /** The files of the releases, by address. */
    final Map<String, byte[]> files = new HashMap<>();
    /** Every address that was asked for. */
    final List<String> asked = new ArrayList<>();
    /** Runs while the app waits to hear which release is the latest. */
    Runnable whileAsked = () -> { };
    /** Runs while the APK is being sent, after its first bytes. */
    Runnable midway = () -> { };
    /** Runs once the APK has been sent and stored. */
    Runnable afterwards = () -> { };

    /** Publishes a release the way the release workflow does. */
    void publish(String version, byte[] apk) {
        location = UpdateRules.RELEASES + "/tag/v" + version;
        String name = "droidpod-v" + version + ".apk";
        files.put(UpdateRules.downloadUrl(version, name), apk);
        files.put(UpdateRules.downloadUrl(version, UpdateRules.SUMS_FILE),
                (sha256(apk) + "  " + name + "\n").getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public synchronized String latestRelease() throws IOException {
        asked.add(UpdateRules.LATEST);
        whileAsked.run();
        if (location == null) throw new IOException("offline");
        return location;
    }

    @Override
    public synchronized Updater.Download open(String url) {
        asked.add(url);
        byte[] body = files.get(url);
        if (body == null) return null;
        if (!url.endsWith(".apk")) return new Updater.Download(new ByteArrayInputStream(body), body.length, () -> { });
        InputStream in = new InputStream() {
            private int at;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] into, int from, int length) {
                if (at == body.length) return -1;
                if (at > 0) midway.run();
                int n = Math.min(Math.min(length, body.length - at), body.length / 2);
                System.arraycopy(body, at, into, from, n);
                at += n;
                return n;
            }
        };
        return new Updater.Download(in, body.length, () -> afterwards.run());
    }

    static String sha256(byte[] bytes) {
        try {
            StringBuilder out = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) out.append(String.format("%02x", b));
            return out.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
