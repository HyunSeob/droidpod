package me.hyunseob.droidpod.browser;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import com.cefrium.Cefrium;
import com.cefrium.CefriumBrowser;
import com.cefrium.CefriumChromeClient;
import com.cefrium.CefriumContextMenu;
import com.cefrium.CefriumFileChooserCallback;
import com.cefrium.CefriumFileChooserParams;
import com.cefrium.CefriumJsDialogType;
import com.cefrium.CefriumLoadError;
import com.cefrium.CefriumNavigationClient;
import com.cefrium.CefriumNavigationRequest;
import com.cefrium.CefriumProfile;
import com.cefrium.CefriumRendererTerminationStatus;
import com.cefrium.CefriumResourceInterceptor;
import com.cefrium.CefriumResourceType;
import com.cefrium.CefriumUserAgentMetadata;
import com.cefrium.CefriumWebRtcIpPolicy;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The managed browser on Cefrium, which is Chromium in this app's own process
 * with its renderers in isolated ones. The only class that names it.
 *
 * <p>Every tab is drawn off screen and has no activity, so nothing a page does
 * shows on the phone, wakes it or unlocks it. What would open a dialog of
 * Android's is answered or refused here. The engine is touched on the main
 * thread only, as it requires; callers wait on their own threads.
 *
 * <p>Nothing here logs an address, a page's text or an input, nor an
 * exception's message, which may hold one.
 */
public final class CefriumBrowserEngine implements ManagedBrowserEngine {
    private static final String TAG = "DroidPod";
    private static final String DATA = "browser";
    /** How the engine names the folder of a profile inside its data folder. */
    private static final String PROFILE_FOLDER = "profile-";
    private static final String CHROME = major(Cefrium.CHROMIUM_VERSION);
    /** A page that is still loading after this long can be used as far as it is there. */
    private static final long LOAD_MS = 20_000;
    /** What is left of a call's time to say so. */
    private static final long ANSWER_MS = 1_000;
    /** A page often starts its next load right after the last one. */
    private static final long QUIET_MS = 150;
    /** How long a step in the history may take to show any effect. */
    private static final long NO_EFFECT_MS = 2_000;
    private static final long RESIZE_MS = 2_000;
    private static final long CAPTURE_MS = 5_000;
    private static final long SLICE_MS = 100;
    private static final long FRAME_MS = 66;
    private static final int FRAME_QUALITY = 60;
    private static final int SHOT_QUALITY = 80;
    private static final int ERR_ABORTED = -3;
    /** What the engine answers for a browser that is no longer there. */
    private static final String BROWSER_GONE = "the browser is closed";

    /**
     * What would ask Android to show something: passkeys, payment, contacts,
     * sharing and device choosers. Pages then offer their other ways to sign in.
     */
    private static final String HARDEN = """
            (() => {
              const drop = (o, ...names) => {
                for (const name of names) try { delete o[name]; } catch (e) {}
              };
              drop(Navigator.prototype, 'credentials', 'contacts', 'share', 'canShare', 'bluetooth', 'usb',
                  'hid', 'serial', 'nfc', 'xr', 'presentation');
              drop(globalThis, 'PublicKeyCredential', 'PaymentRequest', 'IdentityCredential', 'DigitalCredential',
                  'NDEFReader', 'documentPictureInPicture', 'PresentationRequest', 'EyeDropper');
            })();
            """;

    private static volatile boolean prepared;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService encoder = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "browser-frames");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<CefriumBrowser, PageTab> tabs = new ConcurrentHashMap<>();
    // Main thread.
    private boolean started;
    private String openProfile = "";
    private volatile boolean broken;
    private volatile UrlPolicy policy = (url, document) -> "blocked_scheme";

    public CefriumBrowserEngine(Context context) {
        app = context.getApplicationContext();
    }

    /**
     * Has to run in {@code Application.onCreate}, before any activity: the
     * engine follows the app's activities from there on. Loads nothing yet.
     */
    public static void prepare(Application application) {
        if (Build.VERSION.SDK_INT < MIN_ANDROID_API) return;
        try {
            Cefrium.setupProcess(application);
            prepared = true;
        } catch (RuntimeException | LinkageError e) {
            // Everything but the managed browser works without it.
            Log.w(TAG, "The browser engine cannot be used: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public Availability availability() {
        if (Build.VERSION.SDK_INT < MIN_ANDROID_API) return new Availability(false, "android_version");
        return prepared && !broken ? Availability.YES : new Availability(false, "engine_failed");
    }

    @Override
    public void start(String profile, UrlPolicy policy, Op op) throws BrowserException {
        this.policy = policy;
        onMain(op, () -> {
            try {
                if (!started) {
                    File data = new File(app.getNoBackupFilesDir(), DATA);
                    deleteOldProfiles(data, profile);
                    Cefrium.setDataDirectory(data);
                    if (!Cefrium.initialize(app)) throw new IllegalStateException();
                    started = true;
                }
                if (!openProfile.equals(profile)) {
                    CefriumProfile files = CefriumProfile.get(profile);
                    files.setResourceInterceptor(new Requests());
                    // The phone's address on its own networks is not the pages' business.
                    files.setWebRtcIpHandlingPolicy(CefriumWebRtcIpPolicy.PUBLIC_INTERFACE_ONLY);
                    openProfile = profile;
                }
                return null;
            } catch (RuntimeException | LinkageError e) {
                broken = !started;
                throw engineFailed(e);
            }
        });
    }

    @Override
    public Tab openTab(String profile, Mode mode, TabListener listener, Op op) throws BrowserException {
        return onMain(op, () -> {
            CefriumBrowser browser = null;
            try {
                browser = new CefriumBrowser(mode.width, mode.height, 1f, CefriumProfile.get(profile));
                PageTab tab = new PageTab(browser, mode, listener);
                tab.configure();
                return tab;
            } catch (RuntimeException | LinkageError e) {
                if (browser != null) {
                    tabs.remove(browser);
                    browser.close();
                }
                throw engineFailed(e);
            }
        });
    }

    private static BrowserException engineFailed(Throwable e) {
        Log.w(TAG, "The browser engine failed: " + e.getClass().getSimpleName());
        return BrowserException.failed("browser_failed", "The browser engine did not start. Restart DroidPod.");
    }

    @Override
    public void deleteProfile(String profile) {
        main.post(() -> {
            try {
                if (!started) {
                    deleteAll(new File(new File(app.getNoBackupFilesDir(), DATA), PROFILE_FOLDER + profile));
                    return;
                }
                if (openProfile.equals(profile)) openProfile = "";
                CefriumProfile files = CefriumProfile.get(profile);
                // The engine keeps the files open until the app ends and deletes
                // them when it starts again, so what is in them goes now.
                files.getCookieManager().removeAllCookies(count -> { });
                files.listSiteData(sites -> {
                    for (CefriumProfile.SiteData each : sites) files.clearSiteData(each.site, null);
                });
                CefriumProfile.delete(profile);
            } catch (RuntimeException e) {
                Log.w(TAG, "Browser data will be deleted at the next start: " + e.getClass().getSimpleName());
            }
        });
    }

    /** A profile that was cleared, or whose clearing did not finish. Nothing has it open yet. */
    private static void deleteOldProfiles(File data, String keep) {
        File[] all = data.listFiles();
        if (all == null) return;
        for (File each : all) {
            String name = each.getName();
            if (name.startsWith(PROFILE_FOLDER) && !name.equals(PROFILE_FOLDER + keep)) deleteAll(each);
        }
    }

    private static void deleteAll(File file) {
        // A link is deleted, never what it leads to.
        if (!java.nio.file.Files.isSymbolicLink(file.toPath())) {
            File[] inside = file.listFiles();
            if (inside != null) for (File each : inside) deleteAll(each);
        }
        file.delete();
    }

    private static String major(String version) {
        int dot = version.indexOf('.');
        return dot < 0 ? version : version.substring(0, dot);
    }

    // ---- Threads ------------------------------------------------------------------------------

    private interface Work<T> {
        T run() throws BrowserException;
    }

    /** Runs work on the engine's thread, unless the operation has ended before its turn. */
    private <T> T onMain(Op op, Work<T> work) throws BrowserException {
        CompletableFuture<T> done = new CompletableFuture<>();
        AtomicBoolean given = new AtomicBoolean();
        main.post(() -> {
            if (!given.compareAndSet(false, true)) return;
            try {
                op.check();
                done.complete(work.run());
            } catch (BrowserException | RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        try {
            return await(done, op, Long.MAX_VALUE);
        } catch (BrowserException e) {
            // Once it has begun, its result decides: a tab it opened must not get lost.
            if (given.compareAndSet(false, true) || done.isCompletedExceptionally()) throw e;
            try {
                return done.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (ExecutionException failed) {
                throw e;
            }
        }
    }

    /** Waits as long as the operation is wanted; null after {@code limitMs}. */
    private static <T> T await(CompletableFuture<T> done, Op op, long limitMs) throws BrowserException {
        long began = SystemClock.uptimeMillis();
        while (true) {
            try {
                return done.get(SLICE_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                op.check();
                if (SystemClock.uptimeMillis() - began >= limitMs) return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw BrowserException.failed("request_cancelled", "The browser call was interrupted.");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof BrowserException known) throw known;
                throw pageClosed();
            }
        }
    }

    private static BrowserException pageClosed() {
        return BrowserException.notSent("page_closed", "The page was closed.");
    }

    // ---- Requests -------------------------------------------------------------------------------

    /** Asked on the network's threads for every request of a page or a service worker. */
    private final class Requests implements CefriumResourceInterceptor {
        @Override
        public boolean shouldBlockRequest(CefriumBrowser.ResourceRequest request) {
            CefriumResourceType type = request.getType();
            boolean document = type == CefriumResourceType.MAIN_FRAME || type == CefriumResourceType.SUB_FRAME;
            return policy.refusal(request.url, document) != null;
        }
    }

    // ---- One tab ----------------------------------------------------------------------------------

    private final class PageTab implements Tab, CefriumNavigationClient, CefriumChromeClient {
        private final CefriumBrowser browser;
        private final TabListener listener;
        private volatile Mode mode;
        private volatile String url = "";
        private volatile boolean closed;
        /** Changes with every document, so that an input for one never lands in the next. */
        private volatile long document;
        /** Its value when a document was last loaded, not just shown differently. */
        private volatile long loaded;

        // What became of the last load, under `load`.
        private final Object load = new Object();
        private boolean began;
        private boolean loading;
        private boolean moved;
        private long quietSince;
        private int error;
        private String refused = "";

        // The owner's picture, on the main thread but for the listener.
        private volatile FrameListener frames;
        private boolean encoding;
        private boolean missed;
        private long lastFrame;
        private boolean pressed;

        PageTab(CefriumBrowser browser, Mode mode, TabListener listener) {
            this.browser = browser;
            this.mode = mode;
            this.listener = listener;
        }

        /** Before the tab loads anything. Main thread. */
        @SuppressWarnings("deprecation")
        void configure() {
            tabs.put(browser, this);
            browser.setNavigationClient(this);
            browser.setChromeClient(this);
            // A window that is not kept would load in this tab without it.
            browser.setPopupHandler((target, gesture) -> true);
            browser.setDownloadClient((from, item, answer) -> {
                refuse("download");
                answer.cancel();
            });
            browser.setResourceInterceptor(new Requests());
            // Without one the engine draws nothing, and a page waits for its next frame forever.
            browser.setRenderHandler(this::paint);
            browser.setAudioMuted(true);
            browser.setMediaPlaybackRequiresUserGesture(true);
            browser.addDocumentStartJavaScript(HARDEN, Set.of("*"));
            introduce(mode);
            browser.setFocus(true);
        }

        /** Says what kind of browser this is: a phone that calls itself one gets the mobile page. */
        private void introduce(Mode mode) {
            boolean desktop = mode == Mode.DESKTOP;
            browser.setUserAgentOverride("Mozilla/5.0 (" + (desktop ? "X11; Linux x86_64" : "Linux; Android 10; K")
                            + ") AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + CHROME + ".0.0.0 "
                            + (desktop ? "" : "Mobile ") + "Safari/537.36",
                    new CefriumUserAgentMetadata.Builder().addBrand("Chromium", CHROME)
                            .setPlatform(desktop ? "Linux" : "Android").setMobile(!desktop).build());
        }

        /** Runs work on this tab's browser, which must not be touched once it is closed. */
        private <T> T use(Op op, Work<T> work) throws BrowserException {
            return onMain(op, () -> {
                if (closed || browser.isClosed()) throw pageClosed();
                return work.run();
            });
        }

        @Override
        public String url() {
            return url;
        }

        // ---- Navigation ----

        @Override
        public void load(String target, Op op) throws BrowserException {
            navigate(op, () -> browser.loadUrl(target), false);
        }

        @Override
        public void back(Op op) throws BrowserException {
            navigate(op, () -> {
                if (!browser.canGoBack()) {
                    throw BrowserException.notSent("no_history", "There is no page to go back to.");
                }
                browser.goBack();
            }, true);
        }

        @Override
        public void reload(Op op) throws BrowserException {
            navigate(op, browser::reload, true);
        }

        private interface Step {
            void run() throws BrowserException;
        }

        /** {@code quiet} steps may end without a load, as within a page's own history. */
        private void navigate(Op op, Step step, boolean quiet) throws BrowserException {
            use(op, () -> {
                synchronized (load) {
                    began = false;
                    moved = false;
                    error = 0;
                    refused = "";
                }
                step.run();
                return null;
            });
            long start = SystemClock.uptimeMillis();
            long limit = Math.min(start + LOAD_MS, op.deadline() - ANSWER_MS);
            while (true) {
                op.check();
                if (closed) throw pageClosed();
                long now = SystemClock.uptimeMillis();
                synchronized (load) {
                    boolean over = began ? !loading && now - quietSince >= QUIET_MS
                            : (moved || quiet) && now - start >= NO_EFFECT_MS;
                    if (!refused.isEmpty() && !loading) throw refusal(refused);
                    if (over && error != 0) {
                        // Chromium's number, never its text, which names the address.
                        throw BrowserException.failed("navigation_failed",
                                "The page did not load (Chromium error " + error + ").");
                    }
                    if (over) return;
                    if (now >= limit) {
                        if (moved) return;
                        throw BrowserException.failed("navigation_timeout", "The page did not answer in time.");
                    }
                    try {
                        load.wait(SLICE_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw BrowserException.failed("request_cancelled", "The browser call was interrupted.");
                    }
                }
            }
        }

        private BrowserException refusal(String code) {
            return code.equals("download")
                    ? BrowserException.failed("unsupported", "The managed browser does not download files.")
                    : BrowserUrls.refused(code);
        }

        private void refuse(String code) {
            synchronized (load) {
                refused = code;
                load.notifyAll();
            }
        }

        @Override
        public boolean onBeforeNavigate(CefriumBrowser from, CefriumNavigationRequest request) {
            String code = policy.refusal(request.getUrl(), true);
            if (code == null) return false;
            if (request.isForMainFrame()) refuse(code);
            return true;
        }

        @Override
        public void onUrlChanged(CefriumBrowser from, String now) {
            String before = url;
            url = now == null ? "" : now;
            synchronized (load) {
                moved = true;
                load.notifyAll();
            }
            // A page may show something else entirely without loading a document.
            if (!withoutFragment(before).equals(withoutFragment(url))) newDocument(false);
        }

        @Override
        public void onLoadStart(CefriumBrowser from, String now) {
            synchronized (load) {
                moved = true;
            }
            newDocument(true);
        }

        private void newDocument(boolean isLoaded) {
            document++;
            if (isLoaded) loaded = document;
            if (!closed) listener.onDocument(this, isLoaded);
        }

        @Override
        public void onLoadingStateChanged(CefriumBrowser from, boolean now, boolean canGoBack, boolean canGoForward) {
            synchronized (load) {
                began |= now;
                loading = now;
                quietSince = SystemClock.uptimeMillis();
                load.notifyAll();
            }
        }

        @Override
        public void onLoadError(CefriumBrowser from, CefriumLoadError failure) {
            synchronized (load) {
                if (failure.getErrorCode() != ERR_ABORTED) error = failure.getErrorCode();
                load.notifyAll();
            }
        }

        @Override
        public void onRenderProcessTerminated(CefriumBrowser from, CefriumRendererTerminationStatus status, int code) {
            loaded = ++document;
            synchronized (load) {
                loading = false;
                load.notifyAll();
            }
            Log.w(TAG, "A browser page's process ended: " + status);
            if (!closed) listener.onCrashed(this);
        }

        // ---- What a page asks for ----

        @Override
        public boolean onCreateWindow(CefriumBrowser from, CefriumBrowser popup, String target, boolean gesture) {
            if (closed) return false;
            if (target != null && !target.isEmpty() && policy.refusal(target, true) != null) return false;
            PageTab tab = new PageTab(popup, mode, listener);
            tab.configure();
            if (listener.onPopup(this, tab)) return true;
            // The engine closes what is not kept.
            tab.closed = true;
            tabs.remove(popup);
            return false;
        }

        @Override
        public void onCloseWindow(CefriumBrowser from, CefriumBrowser popup) {
            PageTab tab = tabs.remove(popup);
            if (tab == null) return;
            tab.ended();
            listener.onClosed(tab);
        }

        /** Nobody is there to answer a page's dialog, and it stops the page until somebody does. */
        @Override
        public boolean onJsDialog(CefriumBrowser from, CefriumJsDialogType type, String message, String text,
                CefriumBrowser.JsDialogCallback answer) {
            answer.continueDialog(type == CefriumJsDialogType.ALERT, "");
            return true;
        }

        @Override
        public boolean onBeforeUnloadDialog(CefriumBrowser from, String message, boolean reload,
                CefriumBrowser.JsDialogCallback answer) {
            answer.continueDialog(true, "");
            return true;
        }

        @Override
        public boolean onShowFileChooser(CefriumBrowser from, CefriumFileChooserParams params,
                CefriumFileChooserCallback answer) {
            answer.cancel();
            return true;
        }

        @Override
        public boolean onContextMenu(CefriumBrowser from, CefriumContextMenu menu) {
            menu.cancel();
            return true;
        }

        // ---- Reading and acting ----

        /** One operation's way to the page. Its inputs go to the document it began with, or nowhere. */
        private final class Visit implements PageDriver.Cdp, PageDriver.Hand {
            private final long seen = document;
            final PageDriver page = new PageDriver(this, this);

            private void commit(Op op) throws BrowserException {
                if (document != seen) {
                    throw BrowserException.notSent("stale_ref", "The page has changed. Take a new snapshot.");
                }
                op.commit();
            }

            @Override
            public String call(String method, String params, boolean commit, Op op) throws BrowserException {
                CompletableFuture<String> answer = new CompletableFuture<>();
                use(op, () -> {
                    if (commit) commit(op);
                    browser.executeDevToolsMethod(method, params, (ok, json) -> {
                        if (!ok && json != null && json.contains(BROWSER_GONE)) lost();
                        answer.complete(ok ? json : null);
                    });
                    return null;
                });
                return awaitPage(answer, op, Long.MAX_VALUE);
            }

            @Override
            public void click(int x, int y, Op op) throws BrowserException {
                use(op, () -> {
                    commit(op);
                    browser.setFocus(true);
                    browser.sendMouseMove(x, y, 0);
                    browser.sendMouseClick(x, y, CefriumBrowser.MOUSE_BUTTON_LEFT, 1, 0);
                    return null;
                });
            }

            @Override
            public void write(String text, Op op) throws BrowserException {
                use(op, () -> {
                    commit(op);
                    browser.setFocus(true);
                    if (text.isEmpty()) press(KeyEvent.KEYCODE_DEL);
                    else browser.imeCommitText(text, 1);
                    return null;
                });
            }
        }

        /** Like {@link #await}, but ends with the tab. */
        private <T> T awaitPage(CompletableFuture<T> answer, Op op, long limitMs) throws BrowserException {
            return await(answer, new Op() {
                @Override
                public long deadline() {
                    return op.deadline();
                }

                @Override
                public void check() throws BrowserException {
                    op.check();
                    if (closed) throw pageClosed();
                }

                @Override
                public void commit() throws BrowserException {
                    op.commit();
                }
            }, limitMs);
        }

        @Override
        public Snapshot snapshot(int maxNodes, Op op) throws BrowserException {
            return new Visit().page.snapshot(mode, maxNodes, op);
        }

        @Override
        public List<Node> find(Locator locator, int limit, Op op) throws BrowserException {
            return new Visit().page.find(locator, limit, op);
        }

        @Override
        public boolean present(Node node, Op op) throws BrowserException {
            return new Visit().page.present(node, op);
        }

        @Override
        public String readField(Node node, Op op) throws BrowserException {
            return new Visit().page.readField(node, op);
        }

        @Override
        public void click(Node node, Op op) throws BrowserException {
            new Visit().page.click(mode, node, op);
        }

        @Override
        public void type(Node node, String text, Op op) throws BrowserException {
            new Visit().page.type(node, text, op);
        }

        @Override
        public boolean scroll(boolean down, Node node, Op op) throws BrowserException {
            return new Visit().page.scroll(down, node, op);
        }

        @Override
        public void resize(Mode next, Op op) throws BrowserException {
            use(op, () -> {
                mode = next;
                introduce(next);
                browser.setSize(next.width, next.height);
                loaded = ++document;
                return null;
            });
            // The page lays itself out again on its own time.
            long until = SystemClock.uptimeMillis() + RESIZE_MS;
            while (!new Visit().page.fits(next, op) && SystemClock.uptimeMillis() < until) SystemClock.sleep(50);
        }

        @Override
        public Frame screenshot(boolean png, Op op) throws BrowserException {
            CompletableFuture<Bitmap> next = new CompletableFuture<>();
            use(op, () -> {
                browser.captureBitmap(next::complete);
                return null;
            });
            Bitmap shot = awaitPage(next, op, CAPTURE_MS);
            if (shot == null) throw BrowserException.failed("screenshot_failed", "The page could not be captured.");
            try {
                return encode(shot, png, SHOT_QUALITY);
            } finally {
                shot.recycle();
            }
        }

        // ---- The owner ----

        @Override
        public void setFrameListener(FrameListener listener) {
            frames = listener;
            main.post(() -> {
                if (pressed && !closed && !browser.isClosed()) browser.sendMouseLeave(0, 0);
                pressed = false;
                if (listener != null) repaint();
            });
        }

        private void repaint() {
            if (!closed && !browser.isClosed() && frames != null) browser.invalidate();
        }

        /** The engine's picture is only there during this call. Main thread. */
        private void paint(int width, int height, ByteBuffer pixels) {
            FrameListener to = frames;
            if (to == null || closed || width <= 0 || height <= 0) return;
            long now = SystemClock.uptimeMillis();
            if (encoding || now - lastFrame < FRAME_MS) {
                // Only the newest counts, and the last one always has to arrive.
                if (!missed && !encoding) main.postDelayed(this::catchUp, FRAME_MS - (now - lastFrame));
                missed = true;
                return;
            }
            Bitmap picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            pixels.rewind();
            picture.copyPixelsFromBuffer(pixels);
            encoding = true;
            lastFrame = now;
            encoder.execute(() -> {
                try {
                    Frame image = encode(picture, false, FRAME_QUALITY);
                    if (frames == to) to.onFrame(image);
                } catch (BrowserException ignored) {
                    // The next one is on its way.
                } finally {
                    picture.recycle();
                    main.post(() -> {
                        encoding = false;
                        catchUp();
                    });
                }
            });
        }

        private void catchUp() {
            if (!missed || encoding) return;
            missed = false;
            repaint();
        }

        @Override
        public void input(OwnerInput input, Op op) throws BrowserException {
            long seen = document;
            use(op, () -> {
                if (input.pointed() ? document != seen : loaded > seen) {
                    throw BrowserException.notSent("stale_input", "The page has changed; look at it again.");
                }
                op.commit();
                browser.setFocus(true);
                deliver(input);
                return null;
            });
        }

        private void deliver(OwnerInput input) throws BrowserException {
            int x = Math.max(0, Math.min(mode.width - 1, Math.round(input.x())));
            int y = Math.max(0, Math.min(mode.height - 1, Math.round(input.y())));
            switch (input.kind()) {
                case TOUCH -> browser.sendTouchEvent(switch (input.phase()) {
                    case DOWN -> 0;
                    case UP -> 1;
                    case MOVE -> 2;
                    case CANCEL -> 3;
                }, x, y, input.pointer());
                case MOUSE -> {
                    switch (input.phase()) {
                        case DOWN -> {
                            browser.sendMouseMove(x, y, 0);
                            browser.sendMouseDown(x, y, CefriumBrowser.MOUSE_BUTTON_LEFT, 0);
                            pressed = true;
                        }
                        case UP -> {
                            browser.sendMouseUp(x, y, CefriumBrowser.MOUSE_BUTTON_LEFT, 0);
                            pressed = false;
                        }
                        case MOVE -> browser.sendMouseMove(x, y, 0);
                        case CANCEL -> {
                            browser.sendMouseLeave(x, y);
                            pressed = false;
                        }
                    }
                }
                // Chromium's own wheel events count up the page, a web page's count down it.
                case WHEEL -> browser.sendMouseWheel(x, y, -Math.round(input.dx()), -Math.round(input.dy()));
                case KEY -> press(code(input.key()));
                case COMPOSE -> browser.imeSetComposition(input.text(), input.text().length(), input.text().length());
                case COMMIT -> browser.imeCommitText(input.text(), 1);
                case FINISH_COMPOSING -> browser.imeFinishComposingText(false);
                case CANCEL_COMPOSING -> browser.imeCancelComposition();
            }
        }

        private void press(int code) {
            long now = SystemClock.uptimeMillis();
            browser.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
            browser.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0));
        }

        // ---- The end ----

        /** A page can close its own tab, and only a call to it that fails tells. Main thread. */
        private void lost() {
            if (closed) return;
            tabs.remove(browser);
            ended();
            listener.onClosed(this);
        }

        private void ended() {
            closed = true;
            frames = null;
            synchronized (load) {
                load.notifyAll();
            }
        }

        @Override
        public void close() {
            ended();
            main.post(() -> {
                tabs.remove(browser);
                if (browser.isClosed()) return;
                // A sign-in the page has just finished has to be there next time.
                browser.flushCookies();
                browser.close();
            });
        }
    }

    private static int code(OwnerInput.Key key) {
        return switch (key) {
            case ENTER -> KeyEvent.KEYCODE_ENTER;
            case TAB -> KeyEvent.KEYCODE_TAB;
            case BACKSPACE -> KeyEvent.KEYCODE_DEL;
            case DELETE -> KeyEvent.KEYCODE_FORWARD_DEL;
            case ESCAPE -> KeyEvent.KEYCODE_ESCAPE;
            case LEFT -> KeyEvent.KEYCODE_DPAD_LEFT;
            case RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT;
            case UP -> KeyEvent.KEYCODE_DPAD_UP;
            case DOWN -> KeyEvent.KEYCODE_DPAD_DOWN;
            case HOME -> KeyEvent.KEYCODE_MOVE_HOME;
            case END -> KeyEvent.KEYCODE_MOVE_END;
            case PAGE_UP -> KeyEvent.KEYCODE_PAGE_UP;
            case PAGE_DOWN -> KeyEvent.KEYCODE_PAGE_DOWN;
            case SPACE -> KeyEvent.KEYCODE_SPACE;
        };
    }

    private static String withoutFragment(String url) {
        int hash = url.indexOf('#');
        return hash < 0 ? url : url.substring(0, hash);
    }

    private static Frame encode(Bitmap picture, boolean png, int quality) throws BrowserException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
        if (!picture.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, quality, out)) {
            throw BrowserException.failed("screenshot_failed", "The page could not be captured.");
        }
        return new Frame(out.toByteArray(), png ? "image/png" : "image/jpeg", picture.getWidth(), picture.getHeight());
    }
}
