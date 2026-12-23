package me.hyunseob.droidpod;

import android.content.Context;
import android.content.MutableContextWrapper;
import android.graphics.Bitmap;
import android.net.http.SslError;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * phone_web: web pages read as text in a WebView that is on no screen, one per
 * client. It needs neither the screen nor the accessibility service, so it
 * works while the owner or another client uses the phone. All traffic goes
 * through {@link WebGate}; without it no page is opened.
 */
final class WebPages {
    private static final String TAG = "DroidPod";
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 4000;
    /** Characters of page text in one answer. */
    static final int PART = 6000;
    private static final int MAX_TABS = 4;
    private static final long IDLE_MS = 10 * 60000L;
    /** The owner may be away from the phone. */
    private static final long OWNER_MS = 2 * 60 * 60000L;
    private static final String KEY_SITES = "web_logins";
    private static final String BOUNDARY = "org.chromium.support_lib_boundary.";
    /**
     * Runs in every frame before the page does. Peer connections send UDP past
     * the proxy, also to the home network, and reading a page never needs them.
     * An empty frame that a page adds and reaches by number runs no start script,
     * so a page set on it can still send such a packet; it cannot read or open
     * anything with it.
     */
    private static final String NO_PEERS = "(function(){function cut(w){try{['RTCPeerConnection','webkitRTCPeerConnection','RTCIceTransport']"
            + ".forEach(function(k){delete w[k]})}catch(e){}return w}cut(window);"
            + "['HTMLIFrameElement','HTMLObjectElement','HTMLFrameElement'].forEach(function(t){var p=window[t]&&window[t].prototype;if(!p)return;"
            + "['contentWindow','contentDocument'].forEach(function(k){var d=Object.getOwnPropertyDescriptor(p,k);if(!d)return;var g=d.get;"
            + "Object.defineProperty(p,k,{configurable:false,enumerable:true,get:function(){var r=g.call(this);if(r)cut(k==='contentWindow'?r:r.defaultView);return r}})})})})()";
    private static final Set<String> KEYS = new HashSet<>(Arrays.asList(
            "action", "query", "url", "result", "text", "field", "submit", "confirm", "find", "part"));

    /** One client's page. Touched on the main thread, or by the one call that holds {@link #busy}. */
    static final class Tab {
        final ReentrantLock busy = new ReentrantLock();
        final String client;
        String clientName = "";
        WebView view;
        MutableContextWrapper context;
        /** What the client last asked to open; empty after a tap, which can lead anywhere. */
        String asked = "";
        String url = "";
        String title = "";
        String text = "";
        String facts = "";
        int left;
        boolean login;
        final List<String> results = new ArrayList<>();
        final Set<String> forget = new TreeSet<>();
        /** Sites the owner came through on the way, such as a separate login page. */
        final Set<String> visited = new TreeSet<>();
        long used = SystemClock.elapsedRealtime();
        volatile long lastRequest;
        volatile int started;
        volatile String failure;
        volatile boolean gone;
        /** The page is waiting for the owner, or in front of them, and out of the client's reach. */
        volatile boolean withOwner;
        /** On the owner's screen right now. */
        volatile boolean shown;
        /** Told the address when the page in front of the owner moves on. */
        java.util.function.Consumer<String> addressChanged;

        Tab(String client) {
            this.client = client;
        }
    }

    private static WebPages instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Tab> tabs = new LinkedHashMap<>();
    private final Object making = new Object();
    private final Runnable idle = this::closeIdle;
    private WebGate gate;
    private InvocationHandler factory;
    private String script;

    private WebPages(Context app) {
        this.app = app;
    }

    static synchronized WebPages get(Context ctx) {
        if (instance == null) instance = new WebPages(ctx.getApplicationContext());
        return instance;
    }

    /** Drops one client's page, or every page when client is null: revoked, paused or shutting down. */
    static void drop(String client) {
        WebPages p;
        synchronized (WebPages.class) {
            p = instance;
        }
        if (p == null) return;
        List<Tab> gone = new ArrayList<>();
        synchronized (p.tabs) {
            for (Tab t : p.tabs.values()) if (client == null || client.equals(t.client)) gone.add(t);
            p.tabs.values().removeAll(gone);
        }
        for (Tab t : gone) p.destroy(t);
    }

    // ---- Calls ---------------------------------------------------------------------

    JSONObject run(JSONObject p, String client, String clientName, long deadline) throws Exception {
        PhoneAccessibilityService.validateOptions(p, KEYS, true, "phone_web", null);
        String action = p.optString("action");
        if ("close".equals(action)) {
            drop(client);
            return new JSONObject().put("closed", true);
        }
        boolean opens = "open".equals(action) || "search".equals(action);
        Tab t = tab(client, opens);
        if (t == null) throw BridgeException.notSent("no_page", "No page is open for this client.");
        if (!t.busy.tryLock()) throw BridgeException.notSent("busy", "This client's page is still working on another call.");
        try {
            // Moving on withdraws a request nobody answered; the page an owner is on stays theirs.
            if (t.withOwner && opens) WebActivity.withdraw(app, t);
            if (t.withOwner) throw BridgeException.notSent("waiting_for_owner", "The page is with the owner on the phone.");
            t.clientName = WebText.name(clientName);
            t.used = SystemClock.elapsedRealtime();
            t.failure = null;
            switch (action) {
                case "search":
                    return search(t, p.getString("query"), deadline);
                case "open":
                    return answer(t, load(t, link(t, p), deadline).put("outcome", BridgeException.SENT), p);
                case "read":
                    if (!p.has("part")) read(t, deadline, 6000);
                    return answer(t, new JSONObject(), p);
                case "back":
                    InputPauseGuard.beforeInput(app);
                    onMain(() -> {
                        if (t.view != null) t.view.goBack();
                        return null;
                    });
                    SystemClock.sleep(400);
                    read(t, deadline, 9000);
                    return answer(t, new JSONObject().put("outcome", BridgeException.SENT), p);
                case "tap":
                case "type":
                    return act(t, action, p, deadline);
                case "hand_over":
                    if (!WebActivity.canInvite(app)) {
                        throw BridgeException.notSent("notifications_off", "Notifications of DroidPod are turned off on the phone.");
                    }
                    t.withOwner = true;
                    WebActivity.invite(app, t);
                    return new JSONObject().put("outcome", BridgeException.SENT).put("waiting_for_owner", true).put("url", t.url);
                default:
                    throw BridgeException.notSent("invalid_args", "Unknown action.");
            }
        } finally {
            t.used = SystemClock.elapsedRealtime();
            t.busy.unlock();
        }
    }

    private String link(Tab t, JSONObject p) throws BridgeException {
        if (p.has("result")) {
            int n = p.optInt("result");
            if (n < 1 || n > t.results.size()) throw BridgeException.notSent("no_match", "There is no search result " + n + ".");
            return t.results.get(n - 1);
        }
        String u = p.optString("url").trim();
        return u.contains("://") ? u : "https://" + u;
    }

    private JSONObject load(Tab t, String url, long deadline) throws Exception {
        if (WebGate.openable(url, BridgeState.get().mcpUrl) == null) {
            throw BridgeException.notSent("address_not_allowed", "Only http and https pages of public sites can be opened.");
        }
        InputPauseGuard.beforeInput(app);
        t.asked = url;
        int was = t.started;
        t.lastRequest = SystemClock.elapsedRealtime();
        onMain(() -> {
            if (t.view != null) t.view.loadUrl(url);
            return null;
        });
        for (int i = 0; i < 100 && t.started == was && t.failure == null; i++) pause(t, 50, deadline);
        read(t, deadline, 12000);
        return new JSONObject();
    }

    private JSONObject search(Tab t, String query, long deadline) throws Exception {
        String q = URLEncoder.encode(query, "UTF-8");
        BridgeException failed = null;
        for (String engine : new String[] {"https://www.google.com/search?q=", "https://www.bing.com/search?q="}) {
            try {
                load(t, engine + q, deadline);
            } catch (BridgeException e) {
                if (!"load_failed".equals(e.code)) throw e;
                failed = e;
                continue;
            }
            JSONObject r = js(t, new JSONObject().put("op", "results"), deadline);
            JSONArray list = r.optJSONArray("results");
            if (list == null || list.length() == 0) continue;
            t.results.clear();
            StringBuilder page = new StringBuilder(r.optString("text")).append("\n\nresults:");
            for (int i = 0; i < list.length(); i++) {
                JSONObject x = list.getJSONObject(i);
                t.results.add(x.getString("url"));
                page.append('\n').append(i + 1).append(". ").append(x.optString("title")).append("\n   ").append(x.optString("text"));
            }
            return new JSONObject().put("outcome", BridgeException.SENT).put("results", list.length()).put("page", page.toString());
        }
        if (failed != null) throw failed;
        return answer(t, new JSONObject().put("outcome", BridgeException.SENT), new JSONObject());
    }

    private JSONObject act(Tab t, String action, JSONObject p, long deadline) throws Exception {
        InputPauseGuard.beforeInput(app);
        JSONObject ask = new JSONObject().put("op", action).put("text", p.optString("text"))
                .put("field", p.optString("field")).put("confirm", p.optBoolean("confirm")).put("submit", p.optBoolean("submit"));
        JSONObject x;
        try {
            x = js(t, ask, deadline);
        } catch (BridgeException e) {
            throw BridgeException.unknown(e.code, "The page did not say whether it took the input.");
        }
        switch (x.optString("error")) {
            case "":
                break;
            case "no_match": {
                BridgeException e = BridgeException.notSent("no_match", "type".equals(action)
                        ? "No field or choice with these words." : "Nothing with these words can be tapped.");
                if (x.has("fields")) e.put("fields", x.get("fields"));
                throw e;
            }
            case "confirm_required":
                throw BridgeException.notSent("confirm_required", "This may buy, send, book or delete something.").put("control", x.optString("what"));
            case "owner_only":
                throw BridgeException.notSent("owner_only", "Passwords, codes and card numbers are typed by the owner only.");
            default:
                throw BridgeException.notSent("page_failed", "The page could not be used.");
        }
        if (p.optBoolean("submit")) {
            onMain(() -> {
                for (int k : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) if (t.view != null) t.view.dispatchKeyEvent(new KeyEvent(k, KeyEvent.KEYCODE_ENTER));
                return null;
            });
        }
        JSONObject out = new JSONObject().put("outcome", BridgeException.SENT);
        t.lastRequest = SystemClock.elapsedRealtime();
        try {
            SystemClock.sleep(400);
            read(t, deadline, 9000);
        } catch (BridgeException e) {
            // The tap went out; only what it led to could not be read.
            return out.put("error_code", e.code).put("error", e.getMessage());
        }
        return answer(t, out, p);
    }

    /** The page as the client gets it: a part of the text, or only the lines around the words in find. */
    private static JSONObject answer(Tab t, JSONObject out, JSONObject p) throws Exception {
        out.put("url", t.url.length() > 300 ? t.url.substring(0, 300) + "…" : t.url).put("title", t.title);
        if (t.login) out.put("login_form", true);
        String find = p.optString("find").trim();
        if (!find.isEmpty()) {
            String around = WebText.around(t.text, find, PART);
            return out.put("found", !around.isEmpty()).put("page", around);
        }
        List<String> parts = WebText.parts(t.text, PART);
        int part = Math.max(1, p.optInt("part", 1));
        if (part > parts.size()) throw BridgeException.notSent("invalid_args", "The page has " + parts.size() + " parts.");
        if (parts.size() > 1) out.put("part", part).put("parts", parts.size());
        if (part == 1 && !t.facts.isEmpty()) out.put("facts", t.facts);
        if (part == 1 && t.left > 0) out.put("menu_lines_left_out", t.left);
        return out.put("page", parts.get(part - 1));
    }

    // ---- Reading ---------------------------------------------------------------------

    private void read(Tab t, long deadline, long max) throws Exception {
        settle(t, deadline, max);
        if (t.failure != null) throw failed(t);
        JSONObject r = js(t, new JSONObject().put("op", "read"), deadline);
        t.url = r.optString("url");
        if (t.url.startsWith("chrome-error:")) t.failure = "The page did not load.";
        if (t.failure != null) throw failed(t);
        t.title = r.optString("title");
        t.text = r.optString("text");
        t.facts = r.optString("facts");
        t.left = r.optInt("left");
        t.login = r.optBoolean("login");
    }

    private BridgeException failed(Tab t) {
        return gate.refused(SafeUrls.hostOf(t.asked))
                ? BridgeException.notSent("address_not_allowed", "Only http and https pages of public sites can be opened.")
                : BridgeException.notSent("load_failed", t.failure);
    }

    /** Until the text stands still and nothing new is requested. */
    private void settle(Tab t, long deadline, long max) throws Exception {
        long began = SystemClock.elapsedRealtime();
        int old = -2;
        int same = 0;
        JSONObject ask = new JSONObject().put("op", "size");
        while (SystemClock.elapsedRealtime() - began < max && SystemClock.uptimeMillis() < deadline - 3000) {
            pause(t, 200, deadline);
            if (t.failure != null) return;
            JSONObject z = js(t, ask, deadline);
            if (z.optBoolean("checking")) {
                // "Checking your browser" pages move on by themselves, or stay for the owner.
                max = Math.max(max, 20000);
                same = 0;
                continue;
            }
            int n = z.optInt("n", -1);
            boolean loading = z.optBoolean("loading");
            same = n > 0 && Math.abs(n - old) <= n / 100 ? same + 1 : 0;
            old = n;
            long quiet = SystemClock.elapsedRealtime() - t.lastRequest;
            // Pages with ads never finish loading or go quiet: enough text that stands still is a page too.
            if (n > 3000 && same >= 5) return;
            if (loading && SystemClock.elapsedRealtime() - began < 6000) continue;
            if (n > 200 && same >= 3 && (quiet > 700 || same >= 10)) return;
            if (n >= 0 && same >= 12 && quiet > 1500) return;
        }
    }

    private void pause(Tab t, long ms, long deadline) throws Exception {
        SystemClock.sleep(ms);
        check(t, deadline);
    }

    /** Ends a wait early: the owner paused, revoked or wants control, or time is up. */
    private void check(Tab t, long deadline) throws BridgeException {
        if (InputPauseGuard.blocked(app)) throw BridgeException.guarded("paused", "DroidPod was paused on the phone.");
        if (TakeControl.wanted()) throw BridgeException.guarded("owner_control", "The owner is taking control.");
        if (t.gone) throw BridgeException.notSent("page_closed", "The page was closed.");
        if (SystemClock.uptimeMillis() > deadline) throw BridgeException.notSent("page_timeout", "The page did not answer in time.");
    }

    private JSONObject js(Tab t, JSONObject ask, long deadline) throws Exception {
        ArrayBlockingQueue<String> answer = new ArrayBlockingQueue<>(1);
        String code = script() + "(" + ask + ")";
        main.post(() -> {
            try {
                if (t.view != null) t.view.evaluateJavascript(code, v -> answer.offer(v == null ? "null" : v));
            } catch (RuntimeException e) {
                answer.offer("null");
            }
        });
        String v;
        // A heavy page can stand still for seconds before it runs anything.
        while ((v = answer.poll(200, TimeUnit.MILLISECONDS)) == null) check(t, deadline);
        Object o = new JSONTokener(v).nextValue();
        return o instanceof String ? new JSONObject((String) o) : new JSONObject();
    }

    private synchronized String script() throws Exception {
        if (script == null) {
            try (InputStream in = app.getResources().openRawResource(R.raw.web_page)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                script = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            }
        }
        return script;
    }

    // ---- Tabs ------------------------------------------------------------------------

    private <T> T onMain(Callable<T> c) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) return c.call();
        FutureTask<T> f = new FutureTask<>(c);
        main.post(f);
        try {
            return f.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BridgeException) throw (BridgeException) e.getCause();
            throw e;
        }
    }

    private Tab tab(String client, boolean create) throws Exception {
        Tab t = tabOf(client);
        if (t != null || !create) return t;
        // Never wait for the main thread while holding the lock of tabs: pausing takes it there.
        synchronized (making) {
            t = tabOf(client);
            if (t != null) return t;
            openGate();
            Tab oldest = null;
            synchronized (tabs) {
                if (tabs.size() >= MAX_TABS) {
                    for (Tab x : tabs.values()) if (!x.withOwner && !x.busy.isLocked() && (oldest == null || x.used < oldest.used)) oldest = x;
                    if (oldest == null) throw BridgeException.notSent("busy", "Too many pages are open.");
                    tabs.remove(oldest.client);
                }
            }
            if (oldest != null) destroy(oldest);
            Tab made = new Tab(client);
            onMain(() -> {
                build(made);
                return null;
            });
            synchronized (tabs) {
                tabs.put(client, made);
            }
            main.removeCallbacks(idle);
            main.postDelayed(idle, 60000);
            return made;
        }
    }

    private Tab tabOf(String client) {
        synchronized (tabs) {
            Tab t = tabs.get(client);
            return t == null || t.gone ? null : t;
        }
    }

    /**
     * Sends every WebView of this app through the gate. The call is what
     * androidx.webkit's ProxyController makes; doing it here saves the library.
     */
    private void openGate() throws Exception {
        if (gate != null) return;
        WebGate g = new WebGate(() -> BridgeState.get().mcpUrl);
        CountDownLatch set = new CountDownLatch(1);
        try {
            onMain(() -> {
                ClassLoader l = WebView.getWebViewClassLoader();
                factory = (InvocationHandler) Class.forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false, l)
                        .getDeclaredMethod("createWebViewProviderFactory").invoke(null);
                InvocationHandler proxy = (InvocationHandler) invoke(factory, Class.forName(BOUNDARY + "WebViewProviderFactoryBoundaryInterface", false, l)
                        .getMethod("getProxyController"));
                // "<-loopback>" takes back the built-in exception for localhost.
                invoke(proxy, Class.forName(BOUNDARY + "ProxyControllerBoundaryInterface", false, l)
                                .getMethod("setProxyOverride", String[][].class, String[].class, Runnable.class, Executor.class),
                        new String[][] {{"*", "127.0.0.1:" + g.port()}}, new String[] {"<-loopback>"}, (Runnable) set::countDown, (Executor) Runnable::run);
                return null;
            });
            if (!set.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("no answer");
        } catch (Exception e) {
            g.close();
            Log.w(TAG, "phone_web: this WebView takes no proxy: " + e.getClass().getSimpleName());
            throw tooOld();
        }
        gate = g;
    }

    private static BridgeException tooOld() {
        return BridgeException.notSent("unsupported", "Android System WebView on this phone is too old for phone_web.");
    }

    private static Object invoke(InvocationHandler h, java.lang.reflect.Method m, Object... args) throws Exception {
        try {
            return h.invoke(null, m, args);
        } catch (Exception e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    private void build(Tab t) throws Exception {
        t.context = new MutableContextWrapper(app);
        WebView v = new WebView(t.context);
        try {
            ClassLoader l = WebView.getWebViewClassLoader();
            InvocationHandler web = (InvocationHandler) invoke(factory, Class.forName(BOUNDARY + "WebViewProviderFactoryBoundaryInterface", false, l)
                    .getMethod("createWebView", WebView.class), v);
            invoke(web, Class.forName(BOUNDARY + "WebViewProviderBoundaryInterface", false, l)
                    .getMethod("addDocumentStartJavaScript", String.class, String[].class), NO_PEERS, new String[] {"*"});
        } catch (Exception e) {
            v.destroy();
            Log.w(TAG, "phone_web: this WebView takes no start script: " + e.getClass().getSimpleName());
            throw tooOld();
        }
        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadsImagesAutomatically(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setGeolocationEnabled(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        v.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView w, String u, String m, JsResult r) {
                if (t.shown) return false; // the owner answers it
                r.confirm();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView w, String u, String m, JsResult r) {
                if (t.shown) return false; // the owner answers it
                r.cancel();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView w, String u, String m, String d, JsPromptResult r) {
                if (t.shown) return false; // the owner answers it
                r.cancel();
                return true;
            }

            @Override
            public boolean onJsBeforeUnload(WebView w, String u, String m, JsResult r) {
                r.confirm();
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest r) {
                r.deny();
            }
        });
        v.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView w, WebResourceRequest r) {
                // Stay on the web: no other app is started from a page.
                return WebGate.openable(r.getUrl().toString(), BridgeState.get().mcpUrl) == null;
            }

            @Override
            public void onPageStarted(WebView w, String u, Bitmap icon) {
                t.started++;
                String host = SafeUrls.hostOf(u);
                if (t.shown && !host.isEmpty()) t.visited.add(host);
                if (t.addressChanged != null) t.addressChanged.accept(w.getUrl());
            }

            @Override
            public void doUpdateVisitedHistory(WebView w, String u, boolean reload) {
                if (t.addressChanged != null) t.addressChanged.accept(w.getUrl());
            }

            @Override
            public void onLoadResource(WebView w, String u) {
                t.lastRequest = SystemClock.elapsedRealtime();
            }

            @Override
            public void onReceivedError(WebView w, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) t.failure = "The page did not load: " + e.getDescription();
            }

            @Override
            public void onReceivedSslError(WebView w, SslErrorHandler h, SslError e) {
                h.cancel();
                if (e.getUrl() != null && e.getUrl().equals(w.getUrl())) t.failure = "The site's certificate is not valid.";
            }

            @Override
            public boolean onRenderProcessGone(WebView w, RenderProcessGoneDetail d) {
                t.gone = true;
                destroy(t);
                return true;
            }
        });
        t.view = v;
        hide(t);
    }

    /** Lays the page out as if it were on a tall screen, since it is on none. */
    static void hide(Tab t) {
        t.view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        t.view.layout(0, 0, WIDTH, HEIGHT);
        t.view.onResume();
    }

    private void closeIdle() {
        List<Tab> old = new ArrayList<>();
        synchronized (tabs) {
            for (Tab t : tabs.values()) if (!t.busy.isLocked() && !t.shown && SystemClock.elapsedRealtime() - t.used > (t.withOwner ? OWNER_MS : IDLE_MS)) old.add(t);
            tabs.values().removeAll(old);
            if (!tabs.isEmpty()) main.postDelayed(idle, 60000);
        }
        for (Tab t : old) destroy(t);
    }

    private void destroy(Tab t) {
        t.gone = true;
        main.post(() -> {
            WebActivity.closeFor(app, t);
            // Where the owner went without tapping Done, nothing was agreed to be kept.
            t.visited.removeAll(sites(app));
            t.forget.addAll(t.visited);
            for (String host : t.forget) signOut(app, host);
            t.forget.clear();
            if (t.view != null) t.view.destroy();
            t.view = null;
        });
    }

    // ---- What the owner decided about logins --------------------------------------------

    /** The owner is done with the page and gives it back. */
    void handBack(Tab t, boolean stay) {
        String host = SafeUrls.hostOf(t.view == null ? "" : t.view.getUrl());
        if (!host.isEmpty()) t.visited.add(host);
        Set<String> sites = sites(app);
        if (stay ? sites.addAll(t.visited) : sites.removeAll(t.visited)) save(app, sites);
        if (stay) t.forget.removeAll(t.visited); else t.forget.addAll(t.visited);
        t.visited.clear();
        CookieManager.getInstance().flush();
        t.used = SystemClock.elapsedRealtime();
        t.withOwner = false;
    }

    static Set<String> sites(Context ctx) {
        return new TreeSet<>(ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).getStringSet(KEY_SITES, new HashSet<>()));
    }

    private static void save(Context ctx, Set<String> sites) {
        ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_SITES, sites).apply();
    }

    /** Removes the cookies and storage of a site and of the domains above it. A cookie bound to one path of a site stays; logins are not kept in those. */
    static void signOut(Context ctx, String host) {
        CookieManager cm = CookieManager.getInstance();
        String domain = host;
        while (domain.indexOf('.') > 0) {
            String cookies = cm.getCookie("https://" + domain + "/");
            if (cookies != null) {
                for (String c : cookies.split(";")) {
                    String name = c.split("=", 2)[0].trim();
                    String end = "=; Max-Age=0; Path=/; Secure";
                    cm.setCookie("https://" + domain + "/", name + end);
                    cm.setCookie("https://" + domain + "/", name + end + "; Domain=" + domain);
                }
            }
            domain = domain.substring(domain.indexOf('.') + 1);
        }
        WebStorage.getInstance().deleteOrigin("https://" + host);
        cm.flush();
        Set<String> sites = sites(ctx);
        if (sites.remove(host)) save(ctx, sites);
    }

    static void signOutAll(Context ctx) {
        CookieManager.getInstance().removeAllCookies(null);
        CookieManager.getInstance().flush();
        WebStorage.getInstance().deleteAllData();
        save(ctx, new HashSet<>());
    }
}
