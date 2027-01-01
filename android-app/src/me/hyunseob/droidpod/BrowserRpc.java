package me.hyunseob.droidpod;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import androidx.core.content.FileProvider;
import java.io.File;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Call;
import me.hyunseob.droidpod.browser.BrowserSessionManager.LocalView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerFrame;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerStatus;
import me.hyunseob.droidpod.browser.BrowserSessionManager.PageView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Prepared;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Receipt;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Saved;
import me.hyunseob.droidpod.browser.BrowserSessionManager.SeenNode;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.BrowserSessionManager.BrowserSpace;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Summary;
import me.hyunseob.droidpod.browser.BrowserSessionManager.TabInfo;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Target;
import me.hyunseob.droidpod.browser.CefriumBrowserEngine;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;
import me.hyunseob.droidpod.browser.UnavailableBrowserEngine;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The {@code browser_*} actions of the sealed local link: arguments and answers
 * around {@link BrowserSessionManager}. android-app/BROWSER_RPC.md lists them.
 *
 * <p>tsfunnel names the client of every call an agent makes. An action of the
 * owner's comes without one, and is refused with one. The browser takes no part
 * in the screen lease. A separate, optional viewer never wakes or unlocks the phone.
 *
 * <p>Only an action's name and an exception's class are ever logged.
 */
final class BrowserRpc {
    private static final String LOCAL = BrowserSessionManager.LOCAL;
    private static final String TAG = "DroidPod";
    private static final int MAX_VALUE = 20_000;
    private static final int WAIT_MS = 10_000;
    private static final int WAIT_MAX_MS = 30_000;
    private static final int FRAME_WAIT_MS = 10_000;
    private static final int UNDO_MS = 1_000;
    /** The engine lives as long as the process, and what it has open with it. */
    private static BrowserRpc shared;

    private final Context ctx;
    private final BrowserSessionManager sessions;
    private volatile BrowserSpace manager;
    private volatile boolean picked;
    private static final java.util.concurrent.atomic.AtomicLong turns = new java.util.concurrent.atomic.AtomicLong();
    final OsrInputQueue inputs = new OsrInputQueue(this);

    BrowserRpc(Context ctx, ManagedBrowserEngine engine) {
        Context app = ctx.getApplicationContext();
        this.ctx = app;
        sessions = new BrowserSessionManager(engine, new BrowserSessionManager.Host() {
            @Override
            public long now() {
                return SystemClock.uptimeMillis();
            }

            @Override
            public void schedule(Runnable work, long delayMs) {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(work, delayMs);
            }

            @Override public void taskChanged(String id) {
                BrowserDisplay.taskChanged(id);
            }

            @Override public void watchChanged() {
                BrowserDisplay.changed();
            }

            @Override
            public void pointer(String space, String page, long document, int x, int y, int scroll) {
                BrowserDisplay.pointer(space, page, document, x, y, scroll);
            }

            @Override
            public boolean paused() {
                return Prefs.isPaused(app);
            }

            @Override
            public boolean disabled() {
                return !Prefs.browserEnabled(app);
            }

            @Override
            public boolean isOwnHost(String url) {
                return SafeUrls.isOwnHost(url, BridgeState.get().mcpUrl);
            }

            @Override
            public boolean sensitiveGuardEnabled() {
                return Prefs.sensitiveGuardEnabled(app);
            }

            @Override
            public String pasteText(long deadline) throws BrowserException {
                try {
                    return RpcDispatcher.pagePasteText(app, deadline);
                } catch (BridgeException e) {
                    throw BrowserException.notSent(e.code, e.getMessage());
                } catch (Exception e) {
                    throw BrowserException.notSent("clipboard_unavailable", "Could not read the clipboard.");
                }
            }

            @Override public BrowserSessionManager.AgentFile agentFile(String client, String id) {
                PhoneFiles.Resolved entry = PhoneFiles.resolveReadable(app, PhoneAccessibilityService.instance, client, id);
                return entry == null ? null : new BrowserSessionManager.AgentFile(entry.filename, entry.bytes, entry.current);
            }

            @Override public BrowserSessionManager.AgentFile sharedFile(String path) throws BrowserException {
                return SharedFiles.upload(app, path);
            }

            @Override public void saveDownload(File file, String path, ManagedBrowserEngine.Op op) throws BrowserException {
                SharedFiles.save(app, file, path, op);
            }

            @Override public File uploadRoot() {
                return BrowserUploadProvider.root(app);
            }

            @Override public String uploadUri(File file) throws BrowserException {
                try {
                    return FileProvider.getUriForFile(app, app.getPackageName() + ".browser.upload", file).toString();
                } catch (RuntimeException unavailable) {
                    throw BrowserException.notSent("storage_error", "Could not open the selected file.");
                }
            }

            @Override
            public Saved load() {
                return Prefs.browser(app);
            }

            @Override
            public boolean save(Saved saved) {
                return Prefs.saveBrowser(app, saved);
            }
        });
        manager = sessions.personalSpace;
    }

    boolean clientActive(String client, long generation) {
        return sessions.clientActive(client, generation);
    }

    static synchronized BrowserRpc get(Context ctx) {
        if (shared == null) {
            // The engine's classes are not even loaded where they cannot run.
            shared = new BrowserRpc(ctx, Build.VERSION.SDK_INT < ManagedBrowserEngine.MIN_ANDROID_API
                    ? new UnavailableBrowserEngine("android_version") : new CefriumBrowserEngine(ctx));
        }
        return shared;
    }

    /** For tests; null forgets everything but what is saved, as a new process does. */
    static synchronized void replace(BrowserRpc next) {
        shared = next;
    }

    static void trimMemory() {
        BrowserRpc rpc = existing();
        if (rpc != null) new Thread(() -> rpc.sessions.all().forEach(BrowserSpace::trimMemory), "DroidPod-browser-trim").start();
    }

    static void resumeTrim() {
        BrowserRpc rpc = existing();
        if (rpc != null) {
            rpc.sessions.all().forEach(BrowserSpace::resumeTrim);
            rpc.sessions.syncPreviewTask();
        }
    }

    private static synchronized BrowserRpc existing() {
        return shared;
    }

    /** Whether an action may take longer than the others: pages load as slowly as they like. */
    static boolean mayTakeLong(String action) {
        switch (action) {
            case "browser_open":
            case "browser_goto":
            case "browser_back":
            case "browser_reload":
            case "browser_upload":
            case "browser_save_download":
            case "browser_wait":
                return true;
            default:
                return false;
        }
    }

    // ---- What ends a turn ----------------------------------------------------------------------

    /** Pause, revocation and the end of the service. Does not block; {@link TakeControl#freeze} calls it. */
    static void freeze() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.sessions.freeze();
        BrowserDisplay.close();
    }

    static void interruptAgent() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.sessions.all().forEach(BrowserSpace::interruptAgent);
    }

    static void phoneControlEnded() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.sessions.syncPreviewTask();
    }

    static void serviceStopped() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.sessions.all().forEach(BrowserSpace::stopped);
    }

    static long nextGeneration(Context ctx) {
        BrowserRpc rpc = get(ctx);
        return rpc.sessions.nextGeneration();
    }

    static void revokedAll(Context ctx, long generation) {
        get(ctx).sessions.revoked(null, generation);
        BrowserDisplay.close();
    }

    static void revoked(Context ctx, String client) {
        get(ctx).sessions.revoked(client);
    }

    // ---- On the phone itself ---------------------------------------------------------------------
    // The owner's switch and buttons, called by the app's own screens and never
    // over the local link. All but glance() block, off the main thread.

    /**
     * What the phone's own screen shows of the browser: never an address, a page
     * or a client. {@code reason} is empty where the browser can be used.
     */
    record Glance(String reason, State state, boolean locked, boolean used, int count) {
    }

    static Glance glance(Context ctx) {
        var rows = get(ctx).spaces();
        OwnerStatus now = rows.get(rows.size() == 1 ? 0 : 1).ownerStatus();
        return new Glance(now.reason(), now.state(), now.locked(), now.used(), rows.size() - 1);
    }

    List<BrowserSpace> spaces() {
        List<BrowserSpace> rows = sessions.all();
        rows.sort(java.util.Comparator.comparingInt(s -> s == sessions.personalSpace ? -1 : switch (s.ownerStatus().state()) {
            case WAITING -> 0;
            case OWNER, DISCONNECTED -> 1;
            case READY -> 2;
            default -> 3;
        }));
        return rows;
    }

    BrowserSpace currentSpace() { return manager; }

    void endSpace(BrowserSpace space, OwnerStatus seen, long deadline) throws BrowserException, BridgeException {
        transition(space, deadline, () -> {
            OwnerStatus now = space.ownerStatus();
            if (!seen.task().equals(now.task()) || !seen.prepare().equals(now.prepare())
                    || seen.state() != now.state() || seen.takeover() != now.takeover()) throw denied();
            OwnerStatus ended = space.ownerEnd("", 0);
            queue(new LocalChange("end", seen.task(), "", ""));
            return ended;
        });
        syncChange(pending.get(seen.task()), 1000);
    }

    boolean select(String id) {
        BrowserSpace next = sessions.find(id);
        if (next == null) return false;
        picked = true;
        manager = next;
        return true;
    }

    private void follow() {
        if (manager.id() == null) { manager = sessions.personalSpace; picked = false; }
        if (picked || manager != sessions.personalSpace || manager.localOwner()) return;
        var list = spaces();
        if (list.size() > 1) manager = list.get(1);
    }

    private void stopAll(boolean clear) throws BridgeException {
        try { sessions.endAll(clear); }
        catch (BrowserException e) { throw failed(e); }
        finally { BrowserDisplay.changed(); }
    }

    /** Ends whatever the browser is doing, for an agent or the owner. */
    static void endAll(Context ctx, long deadline) throws BridgeException {
        get(ctx).stopAll(false);
    }

    static void clearProfile(Context ctx, long deadline) throws BridgeException {
        get(ctx).stopAll(true);
    }

    /** The owner's switch. Off means at once: what is open is closed. */
    static void setEnabled(Context ctx, boolean on, long deadline) throws BridgeException {
        boolean written = Prefs.setBrowserEnabled(ctx, on);
        if (!on) BrowserDisplay.close();
        // It counts from here on, written or not.
        try {
            if (!on) {
                endAll(ctx, deadline);
            }
        } finally {
            BridgeService.refreshOngoingNotification();
        }
        if (!written) throw BridgeException.failed("storage_error", "The setting could not be saved.");
    }

    LocalView localView() {
        follow();
        return manager.localView();
    }

    boolean localOwner() {
        return manager.localOwner();
    }

    LocalView attach(ManagedBrowserEngine.LocalFrameListener listener) {
        follow();
        return manager.watch(listener);
    }

    BrowserSessionManager.Preview preview(String task, ManagedBrowserEngine.LocalFrameListener listener) {
        BrowserSpace space = sessions.find(task);
        return space == null ? null : space.preview(task, listener);
    }

    void detach(ManagedBrowserEngine.LocalFrameListener listener) {
        for (var space : sessions.all()) space.detach(listener);
    }

    private record LocalChange(String op, String task, String token, String page) { }
    private final java.util.concurrent.ConcurrentMap<String, LocalChange> pending = new java.util.concurrent.ConcurrentHashMap<>();

    static void retryLocalChange() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.pending.values().forEach(change -> rpc.syncChange(change, 1000));
    }

    private void queue(LocalChange change) {
        if (!change.task.isEmpty()) pending.put(change.task, change);
    }

    private void syncChange(LocalChange change, int delay) {
        if (change == null || pending.get(change.task) != change) return;
        BrowserSpace space = sessions.find(change.task);
        if (space != null && !space.ownerStatus().prepare().equals(change.token)) {
            pending.remove(change.task, change);
            return;
        }
        try {
            JSONObject body = new JSONObject().put("space_id", change.task);
            if (space != null) body.put("op", change.op).put("prepare_token", change.token).put("page", change.page);
            JSONObject result = ControlClient.controlCall("POST",
                    space == null ? "/control/browser-ended" : "/control/browser-local", body, 5000);
            if (result.optInt("http_status") == 200 && result.optBoolean("ok")) {
                pending.remove(change.task, change);
                return;
            }
        } catch (Exception ignored) { }
        if (pending.get(change.task) == change && !change.op.equals("claim")) {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() ->
                    ControlClient.controlPool.execute(() -> syncChange(change, Math.min(30_000, delay * 2))), delay);
        }
    }

    /** Only the phone UI calls these methods. Never accept a local identity over RPC. */
    void localTake(LocalView seen, long deadline) throws BridgeException, BrowserException {
        transition(manager, deadline, () -> {
            OwnerStatus s = seen.status();
            OwnerStatus now = manager.ownerStatus();
            if (now.state() != s.state() || !now.prepare().equals(s.prepare()) || s.state() == State.OWNER
                    || (s.state() == State.IDLE && s.locked())) throw denied();
            OwnerStatus result;
            try {
                result = begin(manager, LOCAL, seen.page(), s.task(), s.prepare(), deadline);
            } catch (BridgeException | BrowserException | RuntimeException e) {
                manager.cancelLocalPrepare(s);
                throw e;
            }
            if (result.locked()) queue(new LocalChange("claim", result.task(), result.prepare(), ""));
            return result;
        });
        syncChange(pending.get(seen.status().task()), 1000);
    }

    void localFinish(LocalView seen, boolean giveBack, long deadline) throws BridgeException, BrowserException {
        transition(manager, deadline, () -> {
            long turn = localTurn(seen);
            String session = BrowserSessionManager.localSession(turn);
            if (!seen.status().locked()) {
                if (giveBack) throw BrowserException.notSent("no_agent", "There is no agent to return to.");
                return manager.ownerEnd(session, turn);
            }
            if (giveBack) manager.prepareReturn(turn, seen.page(), deadline);
            OwnerStatus result;
            try {
                result = giveBack
                        ? manager.ownerReturn(session, seen.page(), turn, deadline) : manager.ownerEnd(session, turn);
            } finally {
                if (giveBack) manager.cancelReturn(turn);
            }
            queue(new LocalChange(giveBack ? "return" : "end", seen.status().task(), result.prepare(), seen.page()));
            return result;
        });
        syncChange(pending.get(seen.status().task()), 1000);
    }

    private long localTurn(LocalView seen) throws BridgeException, BrowserException {
        if (!seen.controlling() || seen.status().takeover() == 0 || Updater.installing()) throw denied();
        return turn(manager, BrowserSessionManager.localSession(seen.status().takeover()), seen.status().takeover());
    }

    void mount(LocalView seen, ManagedBrowserEngine.SurfaceHost host, long deadline)
            throws BrowserException, BridgeException {
        manager.mount(localTurn(seen), seen.page(), host, deadline);
    }

    void ensureLocal(LocalView seen, ManagedBrowserEngine.SurfaceHost host, long deadline)
            throws BrowserException, BridgeException {
        manager.ensureLocal(localTurn(seen), seen.page(), host, deadline);
    }

    void localInput(LocalView seen, long seq, OwnerInput input, java.util.function.BooleanSupplier active)
            throws BrowserException, BridgeException {
        long turn = localTurn(seen);
        manager.ownerInput(BrowserSessionManager.localSession(turn), seen.page(), seen.document(), seq,
                input, SystemClock.uptimeMillis() + 5000, active);
    }

    void newTab(LocalView seen, ManagedBrowserEngine.SurfaceHost host, long deadline)
            throws BrowserException, BridgeException {
        manager.localBlank(localTurn(seen), host, deadline);
    }

    android.view.View surface(ManagedBrowserEngine.SurfaceHost host, LocalView seen) {
        return (android.view.View) manager.present(host, seen);
    }

    ManagedBrowserEngine.Presentation presentation(ManagedBrowserEngine.SurfaceHost host, LocalView seen) {
        return manager.presentation(host, seen);
    }

    boolean accepts(ManagedBrowserEngine.Presentation token, boolean file) {
        return manager.accepts(token, file);
    }

    boolean canCapture(ManagedBrowserEngine.Presentation token) {
        return manager.canCapture(token);
    }

    void resetInput(ManagedBrowserEngine.Presentation token) {
        manager.resetInput(token);
    }

    void pauseSurface(ManagedBrowserEngine.SurfaceHost host, ManagedBrowserEngine.Presentation picker) {
        manager.hide(host, false, picker);
    }

    void hideSurface(ManagedBrowserEngine.SurfaceHost host, boolean destroy) {
        manager.hide(host, destroy);
    }

    void checkAddress(String url) throws BrowserException { manager.checkAddress(url); }
    void configureSurfaces() { manager.configureSurfaces(); }
    void stop(LocalView seen) { manager.surfaceAction(seen, false); }
    void printPage(LocalView seen) { manager.printPage(seen); }
    void exitFullscreen(LocalView seen) { manager.surfaceAction(seen, true); }

    String tabOrigin(String page) { return manager.tabOrigin(page); }

    void endWatching(LocalView seen, long deadline) throws BridgeException, BrowserException {
        transition(manager, deadline, () -> {
            OwnerStatus ended = manager.endWatching(seen.status());
            queue(new LocalChange("end", seen.status().task(), ended.prepare(), ""));
            return ended;
        });
        syncChange(pending.get(seen.status().task()), 1000);
    }

    enum Navigation { SELECT, CLOSE, BACK, FORWARD, RELOAD, GO, MODE }

    void localNavigate(LocalView seen, Navigation action, String value, long deadline)
            throws BrowserException, BridgeException {
        long number = localTurn(seen);
        String session = BrowserSessionManager.localSession(number);
        String page = seen.page();
        switch (action) {
            case SELECT -> manager.ownerSelect(session, value, deadline);
            case CLOSE -> {
                String spaceId = seen.status().task();
                OwnerStatus after = manager.ownerClose(session, value, deadline);
                if (!spaceId.isEmpty() && !BrowserSessionManager.PERSONAL.equals(spaceId)
                        && after.state() == State.IDLE && sessions.find(spaceId) == null) {
                    queue(new LocalChange("end", spaceId, "", ""));
                    syncChange(pending.get(spaceId), 1000);
                }
            }
            case BACK -> manager.ownerBack(session, page, deadline);
            case FORWARD -> manager.localForward(number, page, deadline);
            case RELOAD -> manager.ownerReload(session, page, deadline);
            case GO -> manager.ownerGoTo(session, page, value, deadline);
            case MODE -> manager.ownerResize(session, page,
                    seen.mode() == Mode.MOBILE ? Mode.DESKTOP : Mode.MOBILE, deadline);
        }
    }

    private static BridgeException failed(BrowserException e) {
        return BridgeException.failed(e.code, e.getMessage());
    }

    private interface Transition<T> {
        T run() throws BridgeException, BrowserException;
    }

    private static <T> T transition(BrowserSpace manager, long deadline, Transition<T> change) throws BridgeException, BrowserException {
        try {
            long wait = Math.max(0, deadline - SystemClock.uptimeMillis() - 100);
            if (!manager.transitions.tryLock(wait, TimeUnit.MILLISECONDS)) throw changing();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw changing();
        }
        try {
            return change.run();
        } finally {
            manager.transitions.unlock();
            BrowserDisplay.changed();
        }
    }

    private static BridgeException changing() {
        return BridgeException.notSent("busy", "The browser is just changing hands.");
    }

    /** The actions that tell whether an input was delivered. */
    private static boolean isInput(String action) {
        switch (action) {
            case "browser_click":
            case "browser_type":
            case "browser_upload":
            case "browser_save_download":
            case "browser_paste":
            case "browser_press":
            case "browser_scroll":
            case "browser_evaluate":
            case "browser_cdp":
            case "browser_owner_input":
            case "browser_owner_dialog":
            case "browser_owner_file":
                return true;
            default:
                return false;
        }
    }

    // ---- Dispatch ----------------------------------------------------------------------------------

    JSONObject dispatch(String action, JSONObject p, long deadline) {
        boolean input = isInput(action);
        PowerManager.WakeLock awake = null;
        try {
            // The processor only: pages load and draw with the display off.
            PowerManager power = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (power != null) {
                awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidPod:Browser");
                awake.acquire(Math.max(1, deadline - SystemClock.uptimeMillis()) + 5_000);
            }
            String client = p.optString(RpcDispatcher.PARAM_CALLER_ID, "");
            JSONObject answer = client.isEmpty() ? owner(action, new Args(p), deadline)
                    : agent(action, new Args(p), client, deadline);
            if (input) answer.put("outcome", BridgeException.SENT);
            return answer;
        } catch (BrowserException e) {
            switch (e.outcome) {
                case NOT_SENT:
                    return BridgeException.guarded(e.code, e.getMessage()).toJson(true);
                case UNKNOWN:
                    return BridgeException.unknown(e.code, e.getMessage()).toJson(true);
                default:
                    // An input that failed for another reason was never delivered.
                    return BridgeException.failed(e.code, e.getMessage()).toJson(input);
            }
        } catch (BridgeException e) {
            return e.toJson(input);
        } catch (Exception e) {
            Log.e(TAG, "RPC " + Diagnostics.safeAction(action) + " failed: " + e.getClass().getSimpleName());
            return (input ? BridgeException.unknown("internal_error", "The browser call failed.")
                    : BridgeException.failed("internal_error", "The browser call failed.")).toJson(input);
        } finally {
            if (awake != null && awake.isHeld()) awake.release();
        }
    }

    // ---- Agents ---------------------------------------------------------------------------------------

    private JSONObject agent(String action, Args a, String client, long deadline) throws Exception {
        InputPauseGuard request = InputPauseGuard.request(ctx);
        if (request.stale(ctx)) throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
        if (action.equals("browser_status") || action.equals("browser_space_list")) {
            a.only();
            return status(sessions.inventory(client));
        }
        // No browser call may straddle a change of owner, of the phone or of the browser.
        if (!TakeControl.enterAgent(ctx)) {
            throw BridgeException.guarded("owner_control", "The owner has control.");
        }
        try {
            if (Updater.installing()) {
                throw BridgeException.notSent(UpdateRules.RUNNING,
                        "DroidPod is installing an update and is about to restart.");
            }
            Call call = new Call(client, a.string("space_id", ""), deadline, () -> request.stale(ctx), a.number("_auth_gen", 1));
            if (action.equals("browser_space_use_or_create")) {
                a.only("name");
                var binding = sessions.useOrCreate(call, a.string("name"));
                return ok().put("space", summary(binding.space())).put("created", binding.created());
            }
            if (action.startsWith("browser_owner_") || action.equals("browser_invite_end") || action.equals("browser_revoke")) throw denied();
            if (call.task().isEmpty() && !action.equals("browser_open")) {
                if (a.p.has("session") || a.p.has("client_id")) throw denied();
                throw invalid("space_id is required.");
            }
            BrowserSpace manager = sessions.agent(call, action.equals("browser_open"));
            if (action.equals("browser_space_rename")) {
                a.only("space_id", "name");
                return ok().put("space", summary(manager.rename(call, a.string("name"))));
            }
            if (action.equals("browser_stage")) {
                boolean cancel = a.flag("cancel");
                if (cancel) a.only("space_id", "file_id", "cancel");
                else a.only("space_id", "file_id", "offset", "name", "size", "data");
                manager.stage(call, a.string("file_id"), cancel ? null : a.chunk());
                return ok();
            }
            if (action.equals("browser_touch")) {
                a.only("space_id");
                manager.touch(call);
                return ok();
            }
            JSONObject answer;
            BrowserActivity watching = BrowserDisplay.actionStarted(client, call.task());
            try {
                answer = act(manager, action, a, call);
            } finally {
                BrowserDisplay.actionEnded(watching);
            }
            // Return only the calling Space’s receipt.
            if (answer.has("space") || answer.has("error_code")) return answer;
            if (action.equals("browser_release") || action.equals("browser_invite")) return answer;
            try {
                return answer.put("space", summary(manager.summary(call)));
            } catch (BrowserException e) {
                // Interrupted right after an input went out: it was still sent.
                if (isInput(action)) return answer;
                throw e;
            }
        } finally {
            TakeControl.exitAgent();
        }
    }

    private JSONObject act(BrowserSpace manager, String action, Args a, Call call) throws Exception {
        switch (action) {
            case "browser_open": {
                a.only("space_id", "url", "mode");
                BrowserSessionManager.Opened opened = manager.open(call, a.string("url"), a.mode(Mode.MOBILE));
                Call next = new Call(call.client(), opened.task(), call.deadline(), call.stopped(), call.authGen());
                return ok().put("page", opened.page()).put("space", summary(manager.summary(next)));
            }
            case "browser_downloads": {
                a.only("space_id");
                JSONArray downloads = new JSONArray();
                for (var item : manager.downloads(call)) {
                    downloads.put(new JSONObject().put("name", item.name()).put("file_id", item.id())
                            .put("size_bytes", item.bytes()).put("status", item.status()));
                }
                return ok().put("downloads", downloads);
            }
            case "browser_tabs":
                a.only("space_id");
                return ok().put("tabs", tabs(manager.tabs(call)));
            case "browser_goto":
                a.only("space_id", "page", "url");
                BrowserSessionManager.Location location = manager.goTo(call, a.page(), a.string("url"));
                return ok().put("url", location.url()).put("title", location.title());
            case "browser_back":
                a.only("space_id", "page");
                manager.back(call, a.page());
                return ok();
            case "browser_reload":
                a.only("space_id", "page");
                manager.reload(call, a.page());
                return ok();
            case "browser_resize":
                a.only("space_id", "page", "mode");
                manager.resize(call, a.page(), a.mode(null));
                return ok();
            case "browser_close":
                a.only("space_id", "page");
                manager.close(call, a.page());
                return ok();
            case "browser_snapshot":
                a.only("space_id", "page");
                return nodes(manager.snapshot(call, a.page()));
            case "browser_find":
                a.only("space_id", "page", "target");
                return nodes(manager.find(call, a.page(), a.target(true)));
            case "browser_read_field": {
                a.only("space_id", "page", "target");
                String value = manager.readField(call, a.page(), a.target(true));
                boolean cut = value.length() > MAX_VALUE;
                return ok().put("value", cut ? value.substring(0, MAX_VALUE) : value).put("truncated", cut);
            }
            case "browser_save_download":
                a.only("space_id", "file_id", "path");
                manager.saveDownload(call, a.string("file_id"), a.string("path"));
                return ok();
            case "browser_upload":
                a.only("space_id", "page", "target", "file_id", "name", "path");
                return receipt(manager.upload(call, a.page(), a.target(true), a.string("file_id", null),
                        a.string("name", null), a.string("path", null)));
            case "browser_click":
                a.only("space_id", "page", "target");
                return receipt(manager.click(call, a.page(), a.target(true)));
            case "browser_type":
                a.only("space_id", "page", "target", "text", "submit");
                return receipt(manager.type(call, a.page(), a.target(true), a.text(), a.flag("submit")));
            case "browser_paste":
                a.only("space_id", "page", "target");
                return receipt(manager.paste(call, a.page(), a.target(false)));
            case "browser_press":
                a.only("space_id", "page", "key");
                return receipt(manager.press(call, a.page(), a.webKey()));
            case "browser_scroll": {
                a.only("space_id", "page", "target", "direction");
                String direction = a.string("direction");
                if (!direction.equals("up") && !direction.equals("down")) throw invalid("direction is up or down.");
                Receipt moved = manager.scroll(call, a.page(), direction.equals("down"), a.target(false));
                return receipt(moved).put("moved", moved.moved());
            }
            case "browser_wait": {
                a.only("space_id", "page", "target", "state", "timeout_ms");
                String state = a.string("state", "visible");
                if (!state.equals("visible") && !state.equals("hidden")) throw invalid("state is visible or hidden.");
                int timeout = a.integer("timeout_ms", WAIT_MS);
                if (timeout < 0 || timeout > WAIT_MAX_MS) throw invalid("timeout_ms is 0 to " + WAIT_MAX_MS + ".");
                manager.waitFor(call, a.page(), a.target(true), state.equals("visible"), timeout);
                return ok();
            }
            case "browser_screenshot": {
                a.only("space_id", "page", "format");
                String format = a.string("format", "jpeg");
                if (!format.equals("jpeg") && !format.equals("png")) throw invalid("format is jpeg or png.");
                return image(ok(), manager.screenshot(call, a.page(), format.equals("png")));
            }
            case "browser_evaluate":
                a.only("space_id", "page", "script", "arg");
                return reply(manager.evaluate(call, a.page(), a.string("script"), a.json("arg")));
            case "browser_cdp": {
                a.only("space_id", "page", "method", "params");
                JSONObject params = a.object("params");
                String url = params.opt("url") instanceof String text ? text : null;
                return reply(manager.cdp(call, a.page(), a.string("method"), url, params.toString()));
            }
            case "browser_release":
                a.only("space_id");
                return ok().put("owner_tabs", manager.release(call));
            case "browser_invite":
                a.only("space_id", "page");
                manager.invite(call, a.page());
                return ok().put("state", State.WAITING.id);
            default:
                throw denied();
        }
    }

    // ---- The owner -----------------------------------------------------------------------------------------

    private JSONObject owner(String action, Args a, long deadline) throws Exception {
        String session = a.string("session", "");
        if (LOCAL.equals(session) || session.startsWith(LOCAL + ":")) throw denied();
        if (action.equals("browser_revoke")) {
            a.only("client_id");
            String client = a.string("client_id", "");
            sessions.revoked(client.isEmpty() ? null : client, a.number("_auth_gen", 0));
            return ok();
        }
        if (!action.startsWith("browser_owner_") && !action.equals("browser_invite_end")) throw denied();
        String id = a.string("space_id", "");
        if (action.equals("browser_owner_status")) {
            a.only("space_id");
            BrowserSpace selected = sessions.find(id);
            JSONObject status = selected == null ? ok() : owner(selected.ownerStatus());
            var personal = sessions.personalSpace.ownerStatus();
            status.put("available", personal.available()).put("used", personal.used());
            if (!personal.available()) status.put("reason", personal.reason());
            if (selected == null) status.put("state", "idle").put("locked", false);
            else {
                status.put("space_id", id).put("name", selected.name());
                if (selected.localOwner()) status.put("local", true);
            }
            JSONArray rows = new JSONArray();
            for (BrowserSpace space : spaces()) {
                var st = space.ownerStatus();
                if (space.id() == null) continue;
                rows.put(new JSONObject().put("space_id", space.id()).put("name", space.name())
                        .put("kind", space == sessions.personalSpace ? "personal" : "agent")
                        .put("client_id", st.client()).put("state", st.state().id)
                        .put("tab_count", st.tabs().size()).put("active_origin", st.origin())
                        .put("waiting", st.state() == State.WAITING).put("local", space.localOwner()));
            }
            return status.put("spaces", rows);
        }
        if (action.equals("browser_owner_begin") && !Prefs.browserEnabled(ctx)) throw BridgeException.notSent("browser_unavailable", "Browser disabled.");
        if (id.isEmpty()) throw invalid("space_id is required.");
        if (id.equals("*") && session.isEmpty() && action.equals("browser_owner_end")) {
            a.only("space_id");
            sessions.endAll(false);
            return owner(sessions.personalSpace.ownerStatus());
        }
        BrowserSpace manager = sessions.find(id);
        if (manager == null) throw BridgeException.notSent("space_lost", "No such browser space.");
        return ownerIn(manager, action, a.withoutSpace(), deadline, session, id);
    }

    private JSONObject ownerIn(BrowserSpace manager, String action, Args a, long deadline, String session, String id) throws Exception {
        switch (action) {
            case "browser_owner_invite": {
                a.only("page");
                String page = a.string("page", "");
                return owner(transition(manager, deadline, () -> {
                    manager.ownerInvite(page);
                    return manager.ownerStatus();
                }));
            }
            case "browser_invite_end":
                a.only();
                return owner(transition(manager, deadline, () -> {
                    manager.inviteEnded();
                    return manager.ownerStatus();
                }));
            case "browser_owner_begin": {
                a.only("session", "page", "space_id", "prepare_token");
                if (session.isEmpty()) throw denied();
                String page = a.string("page", "");
                String task = id;
                String token = a.string("prepare_token", "");
                return owner(transition(manager, deadline, () -> begin(manager, session, page, task, token, deadline)), false).put("space_id", id);
            }
            case "browser_owner_frame": {
                a.only("session", "after", "wait_ms");
                int wait = Math.max(0, Math.min(a.integer("wait_ms", FRAME_WAIT_MS), FRAME_WAIT_MS));
                long until = Math.min(deadline - 500, SystemClock.uptimeMillis() + wait);
                var current = manager.viewerUpdate(session, a.number("after", 0), until);
                OwnerFrame frame = current.frame();
                JSONObject answer = viewerMeta(current.tabsVersion(), current.tabCount(), current.wakeFailed());
                if (current.dialog() != null) answer.put("dialog", current.dialog()).put("dialog_document", current.dialogDocument());
                if (current.sound()) answer.put("sound", true);
                if (current.audio() != null) answer.put("audio", Base64.encodeToString(current.audio(), Base64.NO_WRAP));
                if (current.notice() != null) answer.put("download", current.notice());
                var choice = current.chooser();
                if (choice != null) answer.put("chooser", new JSONObject().put("id", choice.id())
                        .put("document", choice.document()).put("accept", choice.accept()).put("multiple", choice.multiple())
                        .put("max_bytes", choice.maxBytes()).put("max_files", choice.maxFiles()));
                if (frame == null) return answer.put("unchanged", true)
                        .put("page", current.page()).put("origin", current.origin());
                return image(answer.put("id", frame.id()).put("page", frame.page()).put("document", frame.document())
                        .put("origin", frame.origin()), frame.image());
            }
            case "browser_owner_tabs": {
                a.only("session", "offset");
                OwnerStatus current = manager.viewerStatus(session);
                int offset = a.integer("offset", -1);
                if (offset < -1 || offset >= BrowserSessionManager.MAX_TABS) throw invalid("Invalid offset.");
                int size = current.tabs().size();
                // A negative or now stale offset follows the current selection.
                if (offset < 0 || offset >= size) offset = current.selectedIndex() / 200 * 200;
                return viewerMeta(current).put("offset", offset)
                        .put("tabs", tabs(current.tabs().subList(offset, Math.min(size, offset + 200))));
            }
            case "browser_owner_input":
                if (Updater.installing()) {
                    throw BridgeException.notSent(UpdateRules.RUNNING,
                            "DroidPod is installing an update and is about to restart.");
                }
                manager.ownerInput(session, a.page(), a.number("document", -1), a.number("seq", -1), a.input(), deadline);
                return ok();
            case "browser_owner_dialog": {
                if (Updater.installing()) throw BridgeException.notSent(UpdateRules.RUNNING, "An update is running.");
                String op = a.string("op");
                long turn = a.number("takeover", 0), document = a.number("document", 0);
                if (op.equals("sound") || op.equals("mute") || op.equals("pdf") || op.equals("exit_fullscreen")) {
                    a.only("session", "takeover", "page", "document", "op");
                    manager.ownerMedia(session, turn, a.page(), document, op, deadline);
                    return ok();
                }
                if (op.equals("accept")) a.only("session", "takeover", "page", "document", "dialog", "op", "text");
                else a.only("session", "takeover", "page", "document", "dialog", "op");
                var d = manager.ownerDialog(session, turn, a.page(), document, a.string("dialog"), op,
                        a.string("text", ""), deadline);
                if (d == null) return ok();
                return ok().put("detail", new JSONObject().put("kind", d.kind()).put("origin", d.origin())
                        .put("message", d.message()).put("value", d.value()).put("labels", new JSONArray(d.labels()))
                        .put("selected", new JSONArray(d.selected())).put("multiple", d.multiple())
                        .put("min", d.min()).put("max", d.max()).put("step", d.step()));
            }
            case "browser_owner_file": {
                if (Updater.installing()) throw BridgeException.notSent(UpdateRules.RUNNING, "An update is running.");
                String op = a.string("op");
                BrowserSessionManager.FileChunk chunk = null;
                int index = -1;
                switch (op) {
                    case "chunk" -> {
                        a.only("session", "takeover", "page", "document", "chooser", "op", "index", "offset", "name", "size", "data");
                        index = a.integer("index", -1);
                        chunk = a.chunk();
                    }
                    case "select" -> {
                        a.only("session", "takeover", "page", "document", "chooser", "op", "count");
                        index = a.integer("count", -1);
                    }
                    case "cancel" -> a.only("session", "takeover", "page", "document", "chooser", "op");
                    default -> throw invalid("Invalid file operation.");
                }
                manager.ownerFile(session, a.number("takeover", 0), a.page(), a.number("document", -1),
                        a.string("chooser"), op, index, chunk, deadline);
                return ok();
            }
            case "browser_owner_tab":
                return owner(tab(manager, session, a, deadline), false);
            case "browser_owner_disconnect": {
                a.only("session", "takeover");
                long claimed = a.number("takeover", 0);
                return owner(transition(manager, deadline, () -> {
                    turn(manager, session, claimed);
                    manager.ownerDisconnect(session);
                    return manager.ownerStatus();
                }));
            }
            case "browser_owner_return": {
                a.only("session", "page", "takeover");
                String page = a.page();
                long claimed = a.number("takeover", 0);
                return owner(transition(manager, deadline, () -> {
                    long turn = turn(manager, session, claimed);
                    return manager.ownerReturn(session, page, turn, deadline);
                }));
            }
            case "browser_owner_end": {
                a.only("session", "takeover");
                long claimed = a.number("takeover", 0);
                return owner(transition(manager, deadline, () -> {
                    if (session.isEmpty()) {
                        if (manager.localOwner()) throw denied();
                        return manager.ownerEnd("", 0);
                    }
                    long turn = turn(manager, session, claimed);
                    return manager.ownerEnd(session, turn);
                }));
            }
            default:
                throw denied();
        }
    }

    /** Whatever an agent is doing ends first, then nothing new starts, then the owner looks. */
    private OwnerStatus begin(BrowserSpace manager, String session, String page, String task, String token, long deadline)
            throws BridgeException, BrowserException {
        if (LOCAL.equals(session) && token.isEmpty() && task.isEmpty()) {
            if (manager != sessions.personalSpace) throw denied();
            return manager.startLocal(turns.incrementAndGet(), deadline);
        }
        Prepared ready = manager.ownerPrepare(session, page, task, token, deadline);
        return manager.ownerBegin(session, page, ready, turns.incrementAndGet(), deadline);
    }

    /** The turn that a connection has, which has to be the one it names when it names one. */
    private long turn(BrowserSpace manager, String session, long claimed) throws BridgeException, BrowserException {
        long turn = manager.takeover(session);
        if (claimed != 0 && claimed != turn) throw denied();
        return turn;
    }

    private OwnerStatus tab(BrowserSpace manager, String session, Args a, long deadline) throws Exception {
        String op = a.string("op");
        switch (op) {
            case "select":
                a.only("session", "op", "page");
                return manager.ownerSelect(session, a.page(), deadline);
            case "open":
                a.only("session", "op", "url", "mode");
                return manager.ownerOpen(session, a.string("url"), a.mode(Mode.MOBILE), deadline);
            case "goto":
                a.only("session", "op", "page", "url");
                return manager.ownerGoTo(session, a.page(), a.string("url"), deadline);
            case "back":
                a.only("session", "op", "page");
                return manager.ownerBack(session, a.page(), deadline);
            case "reload":
                a.only("session", "op", "page");
                return manager.ownerReload(session, a.page(), deadline);
            case "resize":
                a.only("session", "op", "page", "mode");
                return manager.ownerResize(session, a.page(), a.mode(null), deadline);
            case "close":
                a.only("session", "op", "page");
                return manager.ownerClose(session, a.page(), deadline);
            default:
                throw invalid("Unknown op.");
        }
    }

    private static BridgeException denied() {
        return BridgeException.guarded("owner_control", "This caller may not do that.");
    }

    private static BridgeException invalid(String message) {
        return BridgeException.guarded("invalid_args", message);
    }

    // ---- Answers ------------------------------------------------------------------------------------------------

    private static JSONObject ok() throws JSONException {
        return new JSONObject().put("ok", true);
    }

    private JSONObject status(BrowserSessionManager.Inventory s) throws JSONException {
        JSONArray rows = new JSONArray();
        for (Summary item : s.spaces()) rows.put(summary(item));
        JSONObject o = ok().put("available", s.available()).put("spaces", rows)
                .put("max_spaces", BrowserSessionManager.MAX_SPACES).put("active_spaces_count", s.count());
        if (!s.available()) o.put("reason", s.reason());
        return o;
    }

    private static JSONObject summary(Summary s) throws JSONException {
        JSONObject o = new JSONObject().put("space_id", s.task()).put("state", s.state().id).put("tabs", tabs(s.tabs()));
        o.put("busy", s.busy());
        if (!s.name().isEmpty()) o.put("name", s.name());
        if (!s.page().isEmpty()) o.put("page", s.page());
        if (s.tabCount() > s.tabs().size()) o.put("tab_count", s.tabCount());
        if (!s.newPages().isEmpty()) o.put("newPages", new JSONArray(s.newPages()));
        if (s.blockedPopups() > 0) o.put("blockedPopups", s.blockedPopups());
        if (s.returnedPage() != null) o.put("returnedPage", s.returnedPage()).put("snapshot_required", true);
        return o;
    }

    private static JSONArray tabs(List<TabInfo> tabs) throws JSONException {
        JSONArray out = new JSONArray();
        for (TabInfo tab : tabs) {
            JSONObject o = new JSONObject().put("label", tab.label()).put("openedBy", tab.openedBy().id);
            if (!tab.title().isEmpty()) o.put("title", tab.title());
            if (tab.opener() != null) o.put("opener", tab.opener());
            out.put(o);
        }
        return out;
    }

    private static JSONObject nodes(PageView view) throws JSONException {
        JSONArray nodes = new JSONArray();
        for (SeenNode node : view.nodes()) {
            JSONObject o = new JSONObject().put("role", node.role()).put("name", node.name());
            if (node.ref() != null) o.put("ref", node.ref());
            o.put("checked", node.checked()).put("disabled", node.disabled())
                    .put("href", node.href()).put("value", node.value());
            nodes.put(o);
        }
        JSONObject answer = ok().put("page", view.page()).put("nodes", nodes).put("truncated", view.truncated());
        if (view.location() != null) answer.put("url", view.location().url()).put("title", view.location().title());
        return answer;
    }

    private static JSONObject receipt(Receipt r) throws JSONException {
        JSONObject o = ok().put("popups", tabs(r.popups()));
        if (r.blockedPopups() > 0) o.put("blockedPopups", r.blockedPopups());
        return o;
    }

    /**
     * What a script or a DevTools method came to. A failure of its own is an
     * answer to an input that was delivered, and its text is for the agent alone.
     */
    private static JSONObject reply(Reply r) throws JSONException {
        if (!r.error().isEmpty()) return new JSONObject().put("error_code", r.error()).put("error", r.message());
        JSONObject o = ok();
        if (r.json() != null) o.put("json", r.json());
        return o;
    }

    private static JSONObject image(JSONObject o, ManagedBrowserEngine.Frame image) throws JSONException {
        return o.put("mime_type", image.mimeType()).put("base64", Base64.encodeToString(image.bytes(), Base64.NO_WRAP))
                .put("image_width", image.width()).put("image_height", image.height());
    }

    private static JSONObject viewerMeta(OwnerStatus s) throws JSONException {
        return viewerMeta(s.tabsVersion(), s.tabs().size(), s.wakeFailed());
    }

    private static JSONObject viewerMeta(long version, int count, boolean failed) throws JSONException {
        JSONObject o = ok().put("tabs_version", version).put("tab_count", count);
        if (failed) o.put("wake_failed", true);
        return o;
    }

    private static JSONObject owner(OwnerStatus s) throws JSONException {
        return owner(s, true);
    }

    private static JSONObject owner(OwnerStatus s, boolean inventory) throws JSONException {
        JSONObject o = inventory ? ok().put("tabs", tabs(s.tabs())) : viewerMeta(s);
        o.put("available", s.available()).put("state", s.state().id).put("client_id", s.client())
                .put("locked", s.locked()).put("used", s.used());
        if (!s.available()) o.put("reason", s.reason());
        if (!s.task().isEmpty()) o.put("space_id", s.task());
        if (!s.page().isEmpty()) o.put("page", s.page()).put("origin", s.origin());
        if (!s.prepare().isEmpty()) o.put("prepare_token", s.prepare());
        if (s.takeover() != 0) o.put("takeover", s.takeover());
        return o;
    }

    // ---- Arguments -------------------------------------------------------------------------------------------------

    /** Reads arguments strictly: a wrong type or an unknown name is an error, not a default. */
    private static final class Args {
        private final JSONObject p;

        Args(JSONObject p) {
            this.p = p;
        }

        Args withoutSpace() throws JSONException {
            JSONObject copy = new JSONObject();
            for (Iterator<String> it = p.keys(); it.hasNext();) {
                String key = it.next();
                if (!key.equals("space_id")) copy.put(key, p.get(key));
            }
            return new Args(copy);
        }

        void only(String... names) throws BridgeException {
            List<String> known = List.of(names);
            for (Iterator<String> it = p.keys(); it.hasNext(); ) {
                String key = it.next();
                // Never the name itself, which the caller chose.
                if (!known.contains(key) && !key.equals(RpcDispatcher.PARAM_CALLER_ID) && !key.equals("_auth_gen")) throw invalid("Unknown argument.");
            }
        }

        String string(String key, String none) throws BridgeException {
            if (!p.has(key)) return none;
            if (!(p.opt(key) instanceof String value)) throw invalid(key + " must be a string.");
            return value;
        }

        String string(String key) throws BridgeException {
            String value = string(key, "");
            if (value.isEmpty()) throw invalid(key + " is required.");
            return value;
        }

        BrowserSessionManager.FileChunk chunk() throws BridgeException {
            String data = string("data", null);
            if (data == null) throw invalid("Missing file chunk.");
            try {
                return new BrowserSessionManager.FileChunk(integer("offset", -1), string("name"),
                        integer("size", -1), java.util.Base64.getUrlDecoder().decode(data));
            } catch (IllegalArgumentException e) {
                throw invalid("Invalid file chunk.");
            }
        }

        String text() throws BridgeException {
            if (!p.has("text")) throw invalid("text is required.");
            return string("text", "");
        }

        OwnerInput.Key webKey() throws BridgeException {
            return switch (string("key")) {
                case "Enter" -> OwnerInput.Key.ENTER;
                case "Tab" -> OwnerInput.Key.TAB;
                case "Escape" -> OwnerInput.Key.ESCAPE;
                case "Backspace" -> OwnerInput.Key.BACKSPACE;
                case "Delete" -> OwnerInput.Key.DELETE;
                case "ArrowUp" -> OwnerInput.Key.UP;
                case "ArrowDown" -> OwnerInput.Key.DOWN;
                case "ArrowLeft" -> OwnerInput.Key.LEFT;
                case "ArrowRight" -> OwnerInput.Key.RIGHT;
                case "Home" -> OwnerInput.Key.HOME;
                case "End" -> OwnerInput.Key.END;
                case "PageUp" -> OwnerInput.Key.PAGE_UP;
                case "PageDown" -> OwnerInput.Key.PAGE_DOWN;
                case "Space" -> OwnerInput.Key.SPACE;
                default -> throw invalid("Unknown WebKey.");
            };
        }

        String page() throws BridgeException {
            return string("page");
        }

        /** Any value as JSON, or null when there is none. */
        String json(String key) {
            if (!p.has(key)) return null;
            String list = new JSONArray().put(p.opt(key)).toString();
            return list.substring(1, list.length() - 1);
        }

        JSONObject object(String key) throws BridgeException {
            if (!p.has(key)) return new JSONObject();
            if (!(p.opt(key) instanceof JSONObject value)) throw invalid(key + " must be an object.");
            return value;
        }

        boolean flag(String key) throws BridgeException {
            if (!p.has(key)) return false;
            if (!(p.opt(key) instanceof Boolean value)) throw invalid(key + " must be true or false.");
            return value;
        }

        long number(String key, long none) throws BridgeException {
            if (!p.has(key)) return none;
            if (!(p.opt(key) instanceof Number value) || value.doubleValue() != value.longValue()) {
                throw invalid(key + " must be a whole number.");
            }
            return value.longValue();
        }

        int integer(String key, int none) throws BridgeException {
            long value = number(key, none);
            if (value != (int) value) throw invalid(key + " is out of range.");
            return (int) value;
        }

        float real(String key) throws BridgeException {
            if (!(p.opt(key) instanceof Number value) || !Float.isFinite(value.floatValue())) {
                throw invalid(key + " must be a number.");
            }
            return value.floatValue();
        }

        Mode mode(Mode none) throws BridgeException {
            if (!p.has("mode") && none != null) return none;
            Mode mode = Mode.of(string("mode"));
            if (mode == null) throw invalid("mode is desktop or mobile.");
            return mode;
        }

        /** {@code "@5"}, {@code {ref}}, {@code {role, name}} or {@code {css}}. */
        Target target(boolean required) throws BridgeException {
            Object value = p.opt("target");
            if (value == null && !required) return null;
            if (value instanceof String ref) return Target.ref(ref);
            if (value instanceof JSONObject o) {
                // The RPC envelope's metadata exceptions in only() never apply to a target.
                if (o.has(RpcDispatcher.PARAM_CALLER_ID) || o.has("_auth_gen")) throw invalid("Unknown target key.");
                Args t = new Args(o);
                if (o.has("ref")) {
                    t.only("ref");
                    return Target.ref(t.string("ref"));
                }
                if (o.has("css")) {
                    t.only("css");
                    return Target.css(t.string("css"));
                }
                t.only("role", "name");
                return Target.named(t.string("role"), t.string("name"));
            }
            throw invalid("Use one target: \"@5\", {ref:\"@5\"}, {role, name} or {css}.");
        }

        OwnerInput input() throws BridgeException {
            String kind = string("kind");
            switch (kind) {
                case "touch":
                    only("session", "page", "document", "seq", "kind", "phase", "x", "y", "pointer");
                    int pointer = integer("pointer", 0);
                    if (pointer < 0 || pointer > 9) throw invalid("pointer is out of range.");
                    return OwnerInput.touch(phase(), real("x"), real("y"), pointer);
                case "context":
                    only("session", "page", "document", "seq", "kind", "x", "y");
                    return OwnerInput.context(real("x"), real("y"));
                case "mouse":
                    only("session", "page", "document", "seq", "kind", "phase", "x", "y");
                    return OwnerInput.mouse(phase(), real("x"), real("y"));
                case "wheel":
                    only("session", "page", "document", "seq", "kind", "x", "y", "dx", "dy");
                    return OwnerInput.wheel(real("x"), real("y"), real("dx"), real("dy"));
                case "key":
                    only("session", "page", "document", "seq", "kind", "key");
                    try {
                        return OwnerInput.key(OwnerInput.Key.valueOf(string("key").toUpperCase(java.util.Locale.ROOT)));
                    } catch (IllegalArgumentException e) {
                        throw invalid("Unknown key.");
                    }
                case "compose":
                    only("session", "page", "document", "seq", "kind", "text");
                    return OwnerInput.compose(text());
                case "commit":
                    only("session", "page", "document", "seq", "kind", "text");
                    return OwnerInput.commit(text());
                case "finish_composing":
                case "cancel_composing":
                    only("session", "page", "document", "seq", "kind");
                    return OwnerInput.endComposing(kind.equals("finish_composing"));
                default:
                    throw invalid("Unknown kind of input.");
            }
        }

        private OwnerInput.Phase phase() throws BridgeException {
            switch (string("phase")) {
                case "down":
                    return OwnerInput.Phase.DOWN;
                case "move":
                    return OwnerInput.Phase.MOVE;
                case "up":
                    return OwnerInput.Phase.UP;
                case "cancel":
                    return OwnerInput.Phase.CANCEL;
                default:
                    throw invalid("phase is down, move, up or cancel.");
            }
        }
    }
}
