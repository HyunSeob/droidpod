package me.hyunseob.droidpod.browser;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/** Private files for a remote chooser or an agent selection. Disk operations never hold the session monitor. */
final class BrowserUpload {
    static final int MAX_BYTES = 512 << 20;
    static final int MAX_FILES = 32;
    static final int CHUNK = 512 << 10;

    private final List<File> files = new ArrayList<>();
    private int size, written;
    private boolean discarded;
    int total;

    // Never use an untrusted suggested name as a directory, even inside private cache.
    static String downloadName(String raw) {
        if (raw == null) return "download";
        if (raw.length() > 256) return fallbackName(raw);
        String name = raw.replaceAll("[\\\\/:*?\"<>|\\p{Cc}\\p{Cf}\\p{Cs}]", "_")
                .replaceAll("^\\p{Z}+|\\p{Z}+$", "");
        if (name.isEmpty() || name.startsWith(".") || name.contains("..")
                || name.codePointCount(0, name.length()) > 128
                || name.getBytes(StandardCharsets.UTF_8).length > 240) return fallbackName(name);
        return name;
    }

    private static String fallbackName(String name) {
        int dot = name.lastIndexOf('.');
        if (dot > 0 && name.length() - dot <= 17 && name.substring(dot + 1).matches("[A-Za-z0-9]+")) {
            return "download" + name.substring(dot);
        }
        return "download";
    }

    synchronized File download(File root, String name, long expected) throws BrowserException {
        if (discarded || root == null || !files.isEmpty()) throw storage();
        try {
            Files.createDirectories(root.toPath());
            if (root.getUsableSpace() < expected + (32L << 20)) throw storage();
            File dir = Files.createTempDirectory(root.toPath(), "download-").toFile();
            File file = new File(dir, downloadName(name));
            files.add(file);
            return file;
        } catch (IOException | SecurityException failure) {
            throw storage();
        }
    }

    synchronized boolean downloaded(long received) {
        if (discarded || files.size() != 1 || received < 0 || received > MAX_BYTES) return false;
        File file = files.get(0);
        if (!file.isFile() || file.length() != received) return false;
        total = size = written = (int) received;
        return true;
    }

    synchronized void append(File root, int index, int offset, String name, int length, byte[] data,
                             int limit, int count) throws BrowserException {
        if (discarded || index < 0 || index >= count || offset < 0 || length < 0 || offset > length
                || data.length > CHUNK || data.length > length - offset || data.length == 0 && length != 0
                || name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/")
                || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)
                || name.getBytes(StandardCharsets.UTF_8).length > 255) throw invalid();
        if (root == null) throw storage();
        try {
            if (offset == 0) {
                if (index != files.size() || written != size || length > limit - total) throw invalid();
                Files.createDirectories(root.toPath());
                if (root.getUsableSpace() < length + (32L << 20)) throw storage();
                // Callers supply a display name only. Even equal names get distinct private paths.
                File dir = Files.createTempDirectory(root.toPath(), "choice-").toFile();
                File file = new File(dir, name);
                files.add(file);
                Files.createFile(file.toPath());
                size = length;
                total += size;
                written = 0;
            }
            if (index != files.size() - 1 || offset != written || length != size
                    || !files.get(index).getName().equals(name)) throw invalid();
            Files.write(files.get(index).toPath(), data, StandardOpenOption.APPEND);
            written += data.length;
        } catch (IOException | SecurityException failure) {
            throw storage();
        }
    }

    synchronized List<File> complete(int count) throws BrowserException {
        if (discarded || count <= 0 || count != files.size() || size != written) throw invalid();
        long bytes = 0;
        for (File file : files) {
            if (!file.isFile()) throw storage();
            bytes += file.length();
        }
        if (total != bytes) throw storage();
        return List.copyOf(files);
    }

    synchronized void discard() {
        discarded = true;
        for (File file : files) {
            file.delete();
            new File(file.getParentFile(), file.getName() + ".crdownload").delete();
            file.getParentFile().delete();
        }
        files.clear();
    }

    static BrowserException invalid() {
        return BrowserException.notSent("invalid_args", "Invalid file selection or chunk.");
    }

    static BrowserException storage() {
        return BrowserException.notSent("storage_error", "Could not stage the selected files.");
    }
}
