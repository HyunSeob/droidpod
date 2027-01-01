package me.hyunseob.droidpod;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Owner-enabled shared volumes only. Never return an exception containing a path. */
final class SharedFiles {
    private static final int CHUNK = 128 << 10;
    private static final ReentrantLock changes = new ReentrantLock();
    private final Context ctx;
    private final long generation;
    private final Map<String, Path> roots = new LinkedHashMap<>();
    private final Check active;

    private interface Check { void check() throws BrowserException; }

    static boolean enabled(Context ctx) {
        if (!Prefs.fileAccess(ctx)) return false;
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                && ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private SharedFiles(Context ctx, Check active) throws BrowserException, IOException {
        this.ctx = ctx;
        this.active = active;
        generation = Prefs.fileAccessGeneration(ctx);
        check();
        if (Build.VERSION.SDK_INT >= 30) {
            for (StorageVolume volume : ctx.getSystemService(StorageManager.class).getStorageVolumes()) {
                File dir = volume.getDirectory();
                if (!volume.isPrimary() && dir != null && dir.getPath().matches("/storage/[^/]+")
                        && (Environment.MEDIA_MOUNTED.equals(volume.getState())
                        || Environment.MEDIA_MOUNTED_READ_ONLY.equals(volume.getState()))) {
                    roots.put(dir.getPath(), dir.getCanonicalFile().toPath());
                }
            }
        }
        roots.put("/sdcard", Environment.getExternalStorageDirectory().getCanonicalFile().toPath());
    }

    private boolean current() {
        return generation == Prefs.fileAccessGeneration(ctx) && enabled(ctx);
    }

    private void check() throws BrowserException {
        active.check();
        if (!current()) throw BrowserException.notSent("storage_permission_required",
                "Enable shared file access in DroidPod and grant Android storage permission.");
    }

    private static BrowserException invalid() {
        return BrowserException.notSent("invalid_args", "Use a valid shared storage path and file options.");
    }

    private static BrowserException storage() {
        return BrowserException.notSent("storage_error", "Could not access shared storage.");
    }

    private static BrowserException exists() {
        return BrowserException.notSent("invalid_state", "The destination already exists.");
    }

    private record Entry(Path root, Path path, String display) {
        boolean directory() { return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS); }
        void regular() throws BrowserException {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                throw BrowserException.notSent("no_match", "Expected an existing regular file.");
        }
        void mutable() throws BrowserException {
            if (path.equals(root) || path.getParent().equals(root) && path.getFileName().toString().equalsIgnoreCase("Android"))
                throw invalid();
        }
        JSONObject info() throws JSONException, BrowserException {
            File file = path.toFile();
            boolean dir = directory();
            if (!dir) regular();
            return new JSONObject().put("path", display).put("name", display.substring(display.lastIndexOf('/') + 1))
                    .put("directory", dir).put("size_bytes", dir ? 0 : file.length()).put("modified_ms", file.lastModified());
        }
    }

    private static boolean component(String part) {
        return !part.isEmpty() && !part.equals(".") && !part.equals("..") && !part.contains("\\")
                && part.getBytes(StandardCharsets.UTF_8).length <= 255 && !part.codePoints().anyMatch(Character::isISOControl);
    }

    private Entry resolve(String path) throws BrowserException, IOException {
        if (path.getBytes(StandardCharsets.UTF_8).length > 4096) throw invalid();
        for (var volume : roots.entrySet()) {
            Path root = volume.getValue();
            String prefix = volume.getKey();
            if (root.toString().startsWith("/storage/") && (path.equals(root.toString()) || path.startsWith(root + "/")))
                prefix = root.toString();
            if (path.equals(prefix)) return new Entry(root, root, path);
            if (!path.startsWith(prefix + "/")) continue;
            Path result = root;
            String[] parts = path.substring(prefix.length() + 1).split("/", -1);
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (!component(part) || (i == 1 && parts[0].equalsIgnoreCase("Android")
                        && (part.equalsIgnoreCase("data") || part.equalsIgnoreCase("obb")))) throw invalid();
                result = result.resolve(part);
                if (Files.isSymbolicLink(result)) throw invalid();
            }
            if (!result.toFile().getCanonicalFile().toPath().equals(result)) throw invalid();
            return new Entry(root, result, path);
        }
        throw invalid();
    }

    static JSONObject dispatch(Context ctx, JSONObject p, long deadline) {
        InputPauseGuard pause = InputPauseGuard.request(ctx);
        String client = p.optString(RpcDispatcher.PARAM_CALLER_ID);
        long auth = p.optLong("_auth_gen", -1);
        try {
            SharedFiles session = new SharedFiles(ctx, () -> {
                if (pause.stale(ctx)) throw BrowserException.notSent("paused", "DroidPod was paused.");
                if (LegacyScreenCapture.consentPending()) {
                    throw BrowserException.notSent("protected_ui", "DroidPod is asking for screen capture permission.");
                }
                if (!BrowserRpc.get(ctx).clientActive(client, auth)) throw BrowserException.notSent("revoked", "Client access ended.");
                if (TakeControl.ownerWaiting()) throw BrowserException.notSent("owner_control", "The owner requested control.");
                if (SystemClock.uptimeMillis() >= deadline) throw BrowserException.notSent("deadline_exceeded", "File operation timed out.");
                if (Updater.installing()) throw BrowserException.notSent(UpdateRules.RUNNING, "DroidPod is updating.");
            });
            return session.run(p, deadline);
        } catch (BrowserException e) {
            return (e.outcome == BrowserException.Outcome.UNKNOWN ? BridgeException.unknown(e.code, e.getMessage())
                    : BridgeException.notSent(e.code, e.getMessage())).toJson(true);
        } catch (FileAlreadyExistsException e) {
            return BridgeException.notSent("invalid_state", "The destination already exists.").toJson(true);
        } catch (NoSuchFileException e) {
            return BridgeException.notSent("no_match", "The file or parent directory does not exist.").toJson(true);
        } catch (Exception e) {
            return BridgeException.notSent("storage_error", "Could not access shared storage.").toJson(true);
        }
    }

    private static String string(JSONObject p, String key, String fallback) throws BrowserException {
        if (!p.has(key) && fallback != null) return fallback;
        if (p.opt(key) instanceof String s) return s;
        throw invalid();
    }

    private static long number(JSONObject p, String key, long fallback, long min, long max) throws BrowserException {
        if (!p.has(key)) return fallback;
        if (p.opt(key) instanceof Number n && n.doubleValue() == n.longValue()
                && n.longValue() >= min && n.longValue() <= max) return n.longValue();
        throw invalid();
    }

    private static boolean binary(JSONObject p) throws BrowserException {
        return switch (string(p, "encoding", "utf8")) {
            case "base64" -> true;
            case "utf8" -> false;
            default -> throw invalid();
        };
    }

    private JSONObject run(JSONObject p, long deadline) throws Exception {
        String op = string(p, "op", null);
        Set<String> keys = switch (op) {
            case "roots" -> Set.of();
            case "search" -> Set.of("query", "path", "offset", "limit");
            case "list" -> Set.of("path", "offset", "limit");
            case "stat", "delete", "mkdir" -> Set.of("path");
            case "read" -> Set.of("path", "offset", "max_bytes", "encoding");
            case "write" -> Set.of("path", "data", "mode", "encoding");
            case "move", "copy" -> Set.of("path", "to");
            default -> throw invalid();
        };
        for (var it = p.keys(); it.hasNext();) {
            String k = it.next();
            if (!keys.contains(k) && !k.equals("op") && !k.equals("_auth_gen") && !k.equals(RpcDispatcher.PARAM_CALLER_ID))
                throw invalid();
        }
        JSONObject answer = new JSONObject().put("ok", true);
        Object result;
        switch (op) {
            case "roots" -> result = new JSONArray(roots.keySet());
            case "list", "search" -> result = new Listing(p, op.equals("search"), deadline).scan(p);
            case "stat" -> result = resolve(string(p, "path", null)).info();
            case "read" -> result = read(p);
            default -> {
                lock();
                try {
                    change(op, p);
                    return answer.put("outcome", BridgeException.SENT);
                } finally {
                    changes.unlock();
                }
            }
        }
        check();
        return answer.put("result", result);
    }

    private static void lock() throws BrowserException {
        if (!changes.tryLock()) throw BrowserException.notSent("busy", "Another file operation is in progress.");
    }

    private final class Listing {
        final JSONArray entries = new JSONArray();
        final int offset, limit;
        final long deadline;
        final String query;
        int matches, visited;
        boolean more, incomplete, stop;

        Listing(JSONObject p, boolean search, long deadline) throws BrowserException {
            this.deadline = deadline;
            offset = (int) number(p, "offset", 0, 0, 100000);
            limit = (int) number(p, "limit", 50, 1, 100);
            query = search ? string(p, "query", null).toLowerCase(Locale.ROOT) : null;
            if (search && (query.trim().isEmpty() || query.getBytes(StandardCharsets.UTF_8).length > 255)) throw invalid();
        }

        JSONObject scan(JSONObject p) throws Exception {
            if (query != null && !p.has("path")) {
                for (String root : roots.keySet()) if (!stop) visit(resolve(root), 0);
            } else visit(resolve(string(p, "path", null)), 0);
            return new JSONObject().put("entries", entries).put("incomplete", incomplete)
                    .put("next_offset", more ? offset + entries.length() : JSONObject.NULL);
        }

        private void visit(Entry dir, int depth) throws Exception {
            if (!dir.directory()) throw BrowserException.notSent("no_match", "Expected an existing directory.");
            try (DirectoryStream<Path> children = Files.newDirectoryStream(dir.path)) {
                for (Path child : children) {
                    if ((visited++ & 31) == 0) check();
                    // Leave time for the final authorization check and RPC response.
                    if (visited > 100000 || deadline - SystemClock.uptimeMillis() <= 150) {
                        stop = incomplete = true;
                        break;
                    }
                    Entry entry;
                    try {
                        entry = resolve(dir.display + "/" + child.getFileName());
                    } catch (BrowserException excluded) {
                        continue;
                    }
                    boolean folder = entry.directory();
                    if (!folder && !Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (query == null || child.getFileName().toString().toLowerCase(Locale.ROOT).contains(query)) {
                        if (matches++ >= offset) {
                            if (entries.length() == limit) { more = stop = true; break; }
                            entries.put(entry.info());
                        }
                    }
                    if (folder && query != null) {
                        if (depth < 48) visit(entry, depth + 1);
                        else incomplete = true;
                    }
                    if (stop) break;
                }
            } catch (IOException | java.nio.file.DirectoryIteratorException | SecurityException e) {
                if (depth == 0) throw storage();
                incomplete = true;
            }
        }
    }

    // Android's decoder can consume a partial sequence even when it emits no character.
    // Trim only an incomplete final character. Strict decoding still checks the whole prefix.
    private static int utf8Prefix(ByteBuffer bytes) {
        int end = bytes.limit();
        int start = end - 1;
        while (start >= 0 && end - start <= 3 && (bytes.get(start) & 0xc0) == 0x80) start--;
        if (start < 0) return end;
        int lead = bytes.get(start) & 0xff;
        int width = lead >= 0xf0 && lead <= 0xf4 ? 4
                : lead >= 0xe0 && lead <= 0xef ? 3
                : lead >= 0xc2 && lead <= 0xdf ? 2 : 1;
        return end - start < width ? start : end;
    }

    private JSONObject read(JSONObject p) throws Exception {
        Entry file = resolve(string(p, "path", null));
        file.regular();
        boolean binary = binary(p);
        long offset = number(p, "offset", 0, 0, (1L << 53) - 1);
        ByteBuffer bytes = ByteBuffer.allocate((int) number(p, "max_bytes", 16384, 1, CHUNK));
        try (SeekableByteChannel input = Files.newByteChannel(file.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            input.position(offset);
            while (bytes.hasRemaining() && input.read(bytes) > 0) check();
            long size = input.size();
            bytes.flip();
            String data;
            if (binary) data = Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(bytes.array(), bytes.limit()));
            else {
                if (offset + bytes.limit() < size) {
                    bytes.limit(utf8Prefix(bytes));
                    if (!bytes.hasRemaining()) throw BrowserException.notSent("invalid_args",
                            "Increase max_bytes to fit the next UTF-8 character or use base64.");
                }
                try {
                    data = StandardCharsets.UTF_8.newDecoder().decode(bytes).toString();
                } catch (CharacterCodingException malformed) {
                    throw BrowserException.notSent("invalid_args", "Read from a UTF-8 character boundary or use base64.");
                }
            }
            long next = offset + bytes.limit();
            return new JSONObject().put("data", data).put("next_offset", next).put("eof", next >= size);
        }
    }

    private void change(String op, JSONObject p) throws Exception {
        Entry file = resolve(string(p, "path", null));
        check();
        switch (op) {
            case "mkdir" -> Files.createDirectory(file.path);
            case "delete" -> {
                file.mutable();
                if (!file.directory()) file.regular();
                check();
                Files.delete(file.path);
            }
            case "move" -> {
                file.mutable();
                Entry to = resolve(string(p, "to", null));
                if (!file.root.equals(to.root)) throw invalid();
                if (Files.exists(to.path, LinkOption.NOFOLLOW_LINKS)) throw exists();
                check();
                Files.move(file.path, to.path);
            }
            case "copy" -> {
                file.regular();
                copy(file.path, resolve(string(p, "to", null)), null);
            }
            case "write" -> {
                String data = string(p, "data", null);
                byte[] bytes;
                try {
                    bytes = binary(p) ? Base64.getDecoder().decode(data) : data.getBytes(StandardCharsets.UTF_8);
                } catch (IllegalArgumentException bad) { throw invalid(); }
                if (bytes.length > CHUNK) throw invalid();
                String mode = string(p, "mode", "create");
                if (!mode.equals("create")) file.regular();
                StandardOpenOption option = switch (mode) {
                    case "create" -> StandardOpenOption.CREATE_NEW;
                    case "replace" -> StandardOpenOption.TRUNCATE_EXISTING;
                    case "append" -> StandardOpenOption.APPEND;
                    default -> throw invalid();
                };
                check();
                try (OutputStream out = Files.newOutputStream(file.path, option, LinkOption.NOFOLLOW_LINKS)) {
                    out.write(bytes);
                } catch (FileAlreadyExistsException | NoSuchFileException refused) {
                    throw refused;
                } catch (IOException error) {
                    throw BrowserException.unknown("storage_error", "Check the destination before retrying the write.");
                }
            }
            default -> throw invalid();
        }
    }

    private void copy(Path source, Entry to, ManagedBrowserEngine.Op op) throws IOException, BrowserException {
        if (Files.exists(to.path, LinkOption.NOFOLLOW_LINKS)) throw exists();
        check();
        Path tmp = Files.createTempFile(to.path.getParent(), ".droidpod-", ".part");
        try {
            try (InputStream in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
                 OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[CHUNK];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    check();
                    out.write(buffer, 0, n);
                }
            }
            resolve(to.display);
            check();
            if (op != null) op.commit();
            Files.move(tmp, to.path);
            tmp = null;
        } finally {
            if (tmp != null) Files.deleteIfExists(tmp);
        }
    }

    static BrowserSessionManager.AgentFile upload(Context ctx, String path) throws BrowserException {
        try {
            SharedFiles access = new SharedFiles(ctx, () -> {});
            Entry item = access.resolve(path);
            item.regular();
            File file = item.path.toFile();
            return new BrowserSessionManager.AgentFile(file.getName(), file.length(),
                    () -> Files.newInputStream(item.path, LinkOption.NOFOLLOW_LINKS), access::current);
        } catch (IOException | RuntimeException e) {
            throw storage();
        }
    }

    static void save(Context ctx, File source, String path, ManagedBrowserEngine.Op op) throws BrowserException {
        lock();
        try {
            SharedFiles access = new SharedFiles(ctx, op::check);
            access.copy(source.toPath(), access.resolve(path), op);
        } catch (IOException | RuntimeException e) {
            throw storage();
        } finally {
            changes.unlock();
        }
    }
}
