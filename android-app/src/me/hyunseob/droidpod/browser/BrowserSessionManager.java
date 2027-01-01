package me.hyunseob.droidpod.browser;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.TreeMap;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Frame;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Locator;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Node;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Presentation;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Snapshot;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.SurfaceHost;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Tab;

/** One profile, a shared renderer pool and independent Space operations.
 * Lock order is spaceOps, poolLock, then the manager monitor. Callbacks never
 * wait for an operation. Engine I/O runs outside the state monitor. */
public final class BrowserSessionManager {
    public static final int MAX_TABS = 10_000;
    static final int MAX_LIVE_TABS = 4;
    static final int MAX_NAV_STATE = 64 * 1024;
    static final int MAX_NAV_BYTES = 8 * 1024 * 1024;
    static final int MAX_POPUPS_PER_BURST = 3;
    static final int MAX_AUTO_PER_OPENER = 8;
    static final int MAX_AUTO_POPUPS = 32;
    static final long WAKE_MS = 7000;
    private static final long POPUP_WINDOW_MS = 5000;
    public static final int SUMMARY_TABS = 50;
    /** Reserved for the non-exported activity. Never accepted from an RPC. */
    public static final String LOCAL = "local-phone";
    static final int MAX_NODES = 400;
    static final int MAX_MATCHES = 50;
    /** Enough to say that a target is not the only one. */
    private static final int MAX_RIVALS = 10;
    public static final int MAX_TEXT = 10_000;
    private static final int MAX_REFS = 4000;
    /** In bytes, for a script, its argument and the parameters of a DevTools method, each. */
    static final int MAX_SCRIPT = 64 * 1024;
    static final int MAX_SCRIPT_RESULT = 64 * 1024;
    static final int MAX_CDP_RESULT = 256 * 1024;
    private static final long POLL_MS = 200;
    /** How long an input waits for the windows it opens; later ones are found with tabs(). */
    private static final long POPUP_MS = 250;
    private static final String PROFILE = "managed-";
    /** The reason of an unavailable browser that the phone's owner has switched off. */
    public static final String DISABLED = "disabled_by_owner";

    public enum State {
        /** No Space. */
        IDLE("idle"),
        /** An agent's Space; the agent may use it. */
        READY("ready"),
        /** The owner was asked to take over. The agent stopped; the phone's own tools go on. */
        WAITING("waiting_for_owner"),
        OWNER("owner_active"),
        /** The owner had control and lost the connection. Nobody controls this Space. */
        DISCONNECTED("owner_disconnected"),
        /** The agent is done; tabs the owner opened are still there for the owner to decide on. */
        OWNER_TABS("owner_tabs");

        public final String id;

        State(String id) {
            this.id = id;
        }
    }

    public enum OpenedBy {
        AGENT, OWNER, SITE;

        public final String id = name().toLowerCase(java.util.Locale.ROOT);
    }

    /** Tabs, hold tokens and Space identities expire with the process. */
    public record Saved(int generation, boolean used) {
        public static final Saved NEW = new Saved(1, false);

        String profile() {
            return PROFILE + generation;
        }
    }

    /** What the manager needs from the app. Called from any thread. */
    public interface Host {
        /** Milliseconds on a clock that never goes back. */
        long now();

        boolean paused();

        /** The phone's owner has switched the managed browser off. */
        boolean disabled();

        /** Whether an address is on DroidPod's own host. */
        boolean isOwnHost(String url);

        boolean sensitiveGuardEnabled();

        String pasteText(long deadline) throws BrowserException;

        default AgentFile sharedFile(String path) throws BrowserException { throw BrowserUpload.invalid(); }
        default void saveDownload(File file, String path, ManagedBrowserEngine.Op op) throws BrowserException {
            throw BrowserUpload.invalid();
        }
        default AgentFile agentFile(String client, String id) { return null; }
        default File uploadRoot() { return null; }
        default String uploadUri(File file) throws BrowserException { throw BrowserUpload.storage(); }

        Saved load();

        /** False when it could not be written. */
        boolean save(Saved saved);

        default void schedule(Runnable work, long delayMs) {}

        default void background(Runnable work) { new Thread(work, "DroidPod-browser").start(); }

        /** Display notifications only. The host must not call back while the monitor is held. */
        default void taskChanged(String task) {}
        default void watchChanged() {}

        default void pointer(String space, String page, long document, int x, int y, int scroll) {}
    }

    /** An agent's call. {@code stopped} says that a pause since its arrival has ended it. */
    public record Call(String client, String task, long deadline, BooleanSupplier stopped, long authGen) {
        public Call(String client, String task, long deadline, BooleanSupplier stopped) {
            this(client, task, deadline, stopped, 1);
        }
    }

    /** Names one element: a reference from a snapshot, a role with a name, or a CSS selector. */
    public record Target(String ref, String role, String name, String css) {
        public static Target ref(String ref) {
            return new Target(ref, null, null, null);
        }

        public static Target named(String role, String name) {
            return new Target(null, role, name, null);
        }

        public static Target css(String css) {
            return new Target(null, null, null, css);
        }
    }

    public record TabInfo(String label, OpenedBy openedBy, String opener, String title, boolean agentUsed, boolean sleeping) {
    }

    /** What an agent is told about its Space beside every result. */
    public record Summary(String task, State state, List<TabInfo> tabs, List<String> newPages, int blockedPopups,
            String returnedPage, int tabCount, String name, String page, boolean busy) {
    }

    public record SeenNode(String role, String name, String ref, Boolean checked, Boolean disabled,
                           String href, String value) {
        public SeenNode(String role, String name, String ref) {
            this(role, name, ref, null, null, null, null);
        }
    }

    public record Location(String url, String title) {}

    public record PageView(String page, List<SeenNode> nodes, boolean truncated, Location location) {
    }

    /** What an input led to at once. {@code moved} is only meaningful for scrolling. */
    public record Receipt(List<TabInfo> popups, int blockedPopups, boolean moved) {
    }

    /** What the browser is to one client, with no more about a Space than the client may know. */
    public record Status(boolean available, String reason, boolean busy, State state,
            Summary task) {
    }

    /**
     * What the owner sees of the Space. {@code origin} belongs to the page in
     * view. {@code prepare} is what {@link BrowserSpace#ownerPrepare} takes to act on exactly
     * this Space and turn, and {@code takeover} the number of the owner's turn, 0
     * when the owner has none.
     */
    public record OwnerStatus(boolean available, String reason, State state, String client, String task,
            boolean locked, boolean used, String page, String origin, List<TabInfo> tabs, String prepare,
            long takeover, long tabsVersion, int selectedIndex, boolean wakeFailed) {
    }

    /** That the agent was stopped for one owner connection, for {@link BrowserSpace#ownerBegin} right after. */
    public record Prepared(String session, long epoch) {
    }

    /** One picture for the owner. {@code document} ties input to the page it shows. */
    public record OwnerFrame(long id, String page, long document, String origin, Frame image) {
    }

    private static final class Page {
        BrowserSpace space;
        final String label;
        final OpenedBy openedBy;
        final String opener;
        Tab tab; // null while asleep
        String sleepingUrl = "", title = "";
        boolean addressTooLong;
        boolean wakeFailed;
        boolean automatic;
        int automaticChildren;
        final ArrayDeque<Long> popups = new ArrayDeque<>();
        Mode mode;
        byte[] navState;
        long lastUsed;
        int row;
        /** A replacement can be parked while Chromium still shows its bootstrap document. */
        String pendingUrl;
        /** A site's request says nothing about the document in the popup. Restore only. */
        String requestedPopupUrl;
        /** Changes with every document, size and owner; references and owner input are tied to it. */
        long document;
        /** The first of them that belongs to the document last loaded; later ones are the page's own changes. */
        long loaded;
        // A change of owner invalidates inputs but does not change the picture.
        long content;
        // Includes same-document changes and resize, but stays stable across ownership alone.
        long revision;
        long snapshot;
        /** After the owner's turn, the agent has to look before it acts. */
        boolean unseen;
        /** Stays with the tab across owner turns and release, regardless of who opened it. */
        boolean agentUsed;
        boolean ownerTab;
        boolean crashed;

        Page(String label, OpenedBy openedBy, String opener, Tab tab, long document) {
            this.label = label;
            this.openedBy = openedBy;
            agentUsed = openedBy == OpenedBy.AGENT;
            ownerTab = openedBy == OpenedBy.OWNER;
            this.opener = opener;
            this.tab = tab;
            this.document = document;
            revision = content = loaded = document;
        }

        TabInfo info() {
            return new TabInfo(label, openedBy, opener, "", agentUsed, tab == null);
        }

        String title() {
            if (tab == null) return title;
            String value = tab.title();
            if (value.length() <= 32) return value;
            int end = value.offsetByCodePoints(0, Math.min(32, value.codePointCount(0, value.length())));
            return value.substring(0, end);
        }
        Mode mode() { return tab == null ? mode : tab.mode(); }
        boolean surface() { return tab != null && tab.surface(); }

        String committedUrl() {
            String current = tab == null ? sleepingUrl : tab.url();
            return BrowserSpace.blank(current) ? "" : current;
        }

        String restoreUrl() {
            String current = committedUrl();
            if (!current.isEmpty()) return current;
            if (requestedPopupUrl != null) return requestedPopupUrl;
            return pendingUrl == null ? "" : pendingUrl;
        }

        void clearPending() {
            pendingUrl = requestedPopupUrl = null;
        }

        void install(Tab next, String target) {
            tab = next;
            sleepingUrl = "";
            if (target == null || BrowserSpace.blank(target) || !BrowserSpace.blank(next.url())) clearPending();
            else if (!target.equals(requestedPopupUrl)) {
                requestedPopupUrl = null;
                pendingUrl = target;
            }
        }

        Location location() throws BrowserException {
            String url = tab.url();
            if (url.length() > BrowserUrls.MAX_LENGTH) {
                throw BrowserException.failed("output_too_large", "The final URL is too long.");
            }
            return new Location(url, tab.title());
        }
    }

    private record Ref(Page page, long document, long snapshot, Node node) {
    }

    /** What a picture is of, noted when its pixels were taken and not when it is ready. */
    private record Capture(Page page, long document, long turn, String origin) {
    }

    /** Asked with the monitor held, when an input is about to go out. */
    private interface Guard {
        void check() throws BrowserException;
    }

    private final ManagedBrowserEngine engine;
    private final Host host;
    private final SecureRandom random = new SecureRandom();
    // Everything below is guarded by this object's monitor.
    private Saved saved;
    private long authGen = 1;
    private final java.util.Set<String> revokedClients = new java.util.HashSet<>();
    /** Each child inherits a fresh generation, even after a Go-only restart. */
    public synchronized long nextGeneration() {
        revokedClients.clear();
        return ++authGen;
    }

    public BrowserSessionManager(ManagedBrowserEngine engine, Host host) {
        this(engine, host, MAX_LIVE_TABS, MAX_NAV_BYTES);
    }

    BrowserSessionManager(ManagedBrowserEngine engine, Host host, int liveLimit, int historyLimit) {
        if (liveLimit < 2 || historyLimit < 0) throw new IllegalArgumentException();
        this.liveLimit = liveLimit;
        this.historyLimit = historyLimit;
        this.engine = Objects.requireNonNull(engine);
        this.host = Objects.requireNonNull(host);
        saved = host.load();
        personalSpace = new BrowserSpace();
    }

    /** The Space and new page selected by {@link BrowserSpace#open}. */
    public record Opened(String task, String page) {
    }

    /** Phone-only metadata. Unlike an agent observation, this consumes nothing and renews no lease. */
    public record LocalView(OwnerStatus status, boolean localOwner, boolean returning, String page,
                            long document, long loaded, long revision, String url, Mode mode, boolean live,
                            boolean surface, boolean back, boolean forward, int progress, boolean agentUsed) {
        public boolean controlling() { return localOwner && !returning; }
        @Override public String toString() { return "LocalView[" + status.state() + "]"; }
    }

    public static String localSession(long number) {
        return LOCAL + ":" + number;
    }

    /** No history, title, requested popup URL, owner operation or wake-up in a floating watch. */
    public record Preview(String page, long document, Mode mode, String origin, boolean sleeping) {
        @Override public String toString() { return "Preview"; }
    }

    public synchronized boolean clientActive(String client, long generation) {
        return !client.isEmpty() && generation == authGen && !revokedClients.contains(client);
    }

    /** A files handle with a lightweight authorization check for the instant of selection. */
    public interface Source { InputStream open() throws IOException; }

    public record AgentFile(String name, long size, Source source, BooleanSupplier current) {
        public AgentFile(String name, byte[] bytes, BooleanSupplier current) {
            this(name, bytes.length, () -> new ByteArrayInputStream(bytes), current);
        }
    }

    public record DownloadInfo(String id, String name, long bytes, String status) {}
    public record FilePrompt(String id, long document, String accept, boolean multiple, int maxBytes, int maxFiles) {}
    public record FileChunk(int offset, String name, int size, byte[] data) {}

    public record ViewerUpdate(OwnerFrame frame, String page, String origin, long tabsVersion, int tabCount,
                               boolean wakeFailed, FilePrompt chooser, String dialog, long dialogDocument,
                               boolean sound, byte[] audio, String notice) {}

    private final int liveLimit, historyLimit;
    private final LinkedHashSet<Page> histories = new LinkedHashSet<>();
    private int historyBytes;
    private long sequence, activitySequence;
    /** Cannot be guessed. */
    private String token() {
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static BrowserException notInControl() {
        return BrowserException.notSent("owner_control", "This viewer has no control.");
    }

    private static BrowserException noTask() {
        return BrowserException.notSent("space_lost", "There is no such browser space. It may have ended.");
    }

    private static BrowserException locked() {
        return BrowserException.notSent("owner_control", "The owner has control.");
    }

    private static BrowserException unavailable(String reason) {
        return BrowserException.notSent("browser_unavailable", switch (reason) {
            case DISABLED -> "The owner has switched the managed browser off on the phone. The phone's own browsers still work.";
            case "android_version" ->
                    "The managed browser needs Android 10 or newer. The phone's own browsers still work.";
            default -> "The managed browser cannot run on this phone. The phone's own browsers still work.";
        });
    }

    private static BrowserException notSaved() {
        return BrowserException.failed("storage_error", "The browser's state could not be saved.");
    }

    private static BrowserException busy(String message) {
        return BrowserException.notSent("busy", message);
    }

    private static BrowserException tabLimit() {
        return BrowserException.notSent("tab_limit",
                "All spaces together can have up to " + MAX_TABS + " tabs, windows opened by sites included.");
    }

    private static BrowserException paused() {
        return BrowserException.notSent("paused", "DroidPod is paused on the phone.");
    }

    /** What the owner chose comes first: it is the one thing the owner can change. */
    private ManagedBrowserEngine.Availability availability() {
        ManagedBrowserEngine.Availability able = engine.availability();
        return able.available() && host.disabled() ? new ManagedBrowserEngine.Availability(false, DISABLED) : able;
    }

    private void store(Saved next) throws BrowserException {
        if (!host.save(next)) throw notSaved();
        saved = next;
    }


    public static final int MAX_SPACES = 16;
    public static final String PERSONAL = "personal";
    public final BrowserSpace personalSpace;
    private final Map<String, BrowserSpace> spaces = new LinkedHashMap<>();
    private final ReentrantLock poolLock = new ReentrantLock(true);
    private int reserved;
    private long globalEpoch;
    private boolean clearing;

    public synchronized List<BrowserSpace> all() {
        List<BrowserSpace> list = new ArrayList<>(spaces.size() + 1);
        list.add(personalSpace);
        list.addAll(spaces.values());
        return list;
    }

    public synchronized BrowserSpace find(String id) {
        return PERSONAL.equals(id) ? personalSpace : spaces.get(id);
    }

    public synchronized BrowserSpace agent(Call call, boolean opening) throws BrowserException {
        if (host.disabled()) throw unavailable(DISABLED);
        if (opening && call.task().isEmpty()) return new BrowserSpace();
        BrowserSpace space = spaces.get(call.task());
        if (space == null || call.client().isEmpty() || !call.client().equals(space.taskClient)) throw noTask();
        return space;
    }

    public record Binding(Summary space, boolean created) {}
    public record Inventory(boolean available, String reason, int count, List<Summary> spaces) {}

    public Inventory inventory(String client) {
        var a = availability();
        synchronized (this) {
            List<Summary> list = new ArrayList<>();
            for (BrowserSpace space : spaces.values()) {
                if (!space.starting && !client.isEmpty() && client.equals(space.taskClient)) list.add(space.summary(false));
            }
            return new Inventory(a.available(), a.reason(), spaces.size(), list);
        }
    }

    private static void checkName(String name) throws BrowserException {
        if (name.isBlank() || name.codePointCount(0, name.length()) > 64
                || name.matches("(?is).*(?:[a-z][a-z0-9+.\\-]*://|(?:data|javascript|file|mailto|tel|about):).*")
                || name.codePoints().anyMatch(c -> switch (Character.getType(c)) {
                    case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                            Character.UNASSIGNED, Character.SURROGATE, Character.PRIVATE_USE -> true;
                    case Character.SPACE_SEPARATOR -> c != 32;
                    default -> false;
                })) throw BrowserException.notSent("invalid_args", "Use a printable name of 1–64 characters without URLs.");
    }

    private BrowserSpace named(String client, String name) {
        for (BrowserSpace s : spaces.values()) if (client.equals(s.taskClient) && name.equals(s.name)) return s;
        return null;
    }

    public Binding useOrCreate(Call call, String name) throws BrowserException {
        checkName(name);
        var a = availability();
        if (!a.available()) throw unavailable(a.reason());
        synchronized (this) {
            authorize(call);
            BrowserSpace s = named(call.client(), name);
            boolean created = s == null;
            if (created) {
                s = new BrowserSpace();
                s.start(call);
                s.name = name;
            } else {
                if (s.state != State.READY) throw locked();
                if (s.spaceOps.isLocked()) throw busy("The space is in use.");
                s.active();
            }
            return new Binding(s.summary(false), created);
        }
    }

    private void authorize(Call call) throws BrowserException {
        if (host.paused() || call.stopped().getAsBoolean()) throw paused();
        if (host.disabled()) throw unavailable(DISABLED);
        if (clearing) throw busy("Clearing site data.");
        if (call.client().isEmpty() || call.authGen() != authGen || revokedClients.contains(call.client())) throw noTask();
    }

    private int totalTabs() {
        int count = 0;
        for (BrowserSpace s : all()) count += s.pages.size() + s.opening;
        return count;
    }

    private int liveCount() {
        int count = reserved + personalSpace.live.size();
        for (BrowserSpace s : spaces.values()) count += s.live.size();
        return count;
    }

    public synchronized void syncPreviewTask() {
        BrowserSpace best = null;
        for (BrowserSpace s : spaces.values()) {
            if (s.state != State.READY && s.state != State.WAITING || s.taskClient.isEmpty()) continue;
            if (best == null || s.state == State.WAITING && best.state != State.WAITING
                    || best.state == s.state && s.activityOrder > best.activityOrder) best = s;
        }
        host.taskChanged(best == null ? "" : best.task);
    }

    public void freeze() {
        List<Tab> stopping = new ArrayList<>();
        synchronized (this) {
            globalEpoch++;
            for (BrowserSpace s : all()) {
                s.epoch++;
                s.discardFiles(null);
                if (s.state == State.OWNER) s.freezeOwner();
                stopping.addAll(s.allTabs());
            }
            notifyAll();
        }
        BrowserSpace.stop(stopping);
    }

    public void revoked(String client) { revoked(client, 0); }

    public void revoked(String client, long generation) {
        List<Page> closed = new ArrayList<>();
        synchronized (this) {
            if (generation > 0 && (generation < authGen || client == null && generation == authGen)) return;
            if (client == null) {
                globalEpoch++;
                if (generation > authGen) authGen = generation;
                revokedClients.clear();
                personalSpace.epoch++;
                personalSpace.discardFiles(null);
                if (personalSpace.state == State.OWNER) personalSpace.freezeOwner();
            } else revokedClients.add(client);
            for (BrowserSpace s : new ArrayList<>(spaces.values())) {
                if (client != null && !client.equals(s.creator)) continue;
                s.epoch++;
                closed.addAll(s.pages.values());
                s.finish();
            }
            notifyAll();
        }
        BrowserSpace.close(closed);
    }

    public void endAll(boolean clear) throws BrowserException {
        List<Page> closed = new ArrayList<>();
        synchronized (this) {
            if (clearing) throw busy("Clearing site data.");
            clearing = true;
            globalEpoch++;
            for (BrowserSpace s : all()) {
                s.epoch++;
                closed.addAll(s.pages.values());
                s.finish();
            }
        }
        try {
            BrowserSpace.close(closed);
            if (clear) personalSpace.clearProfile();
        } finally {
            synchronized (this) { clearing = false; }
        }
    }

    public final class BrowserSpace {
        BrowserSpace() {}
        private String name = "", creator = "";
        private boolean starting;
        public final ReentrantLock transitions = new ReentrantLock(true);

        public String name() { synchronized (BrowserSessionManager.this) { return name; } }
        public String id() { synchronized (BrowserSessionManager.this) { return this == personalSpace ? PERSONAL : task; } }

        public Summary rename(Call call, String next) throws BrowserException {
            checkName(next);
            synchronized (BrowserSessionManager.this) {
                requireTask(call);
                BrowserSpace other = named(call.client(), next);
                if (other != null && other != this) throw BrowserException.notSent("space_name_taken", "Choose another name.");
                name = next;
                return summary(false);
            }
        }

        private void start(Call call) throws BrowserException {
            authorize(call);
            if (state != State.IDLE || this == personalSpace) throw busy("Space already active.");
            if (spaces.size() >= MAX_SPACES) throw BrowserException.notSent("space_limit", "End an unused browser space.");
            if (!saved.used()) store(new Saved(saved.generation(), true));
            taskClient = creator = call.client();
            do { task = "s" + new java.math.BigInteger(128, random).toString(36); } while (spaces.containsKey(task));
            spaces.put(task, this);
            prepare = token();
            state = State.READY;
            active();
            lastLabel = lastRef = 0;
            returnedPage = null;
        }

        private interface Work<T> {
            T run(Ticket ticket) throws BrowserException;
        }

        private interface PageWork<T> {
            T run(Page page, Ticket ticket) throws BrowserException;
        }

        /** One operation, from its start until its result is handed over. */
        private final class Ticket implements ManagedBrowserEngine.Op {
            private final long began;
            private final long generation;
            private final long deadline;
            private final BooleanSupplier stopped;
            /** What the operation is about still has to be there. Set by the operation's own thread before it acts. */
            private volatile Guard guard = () -> { };
            private volatile boolean committed;

            Ticket(long began, long deadline, BooleanSupplier stopped) {
                this.began = began;
                synchronized (BrowserSessionManager.this) { generation = globalEpoch; }
                this.deadline = deadline;
                this.stopped = stopped;
            }

            @Override
            public long deadline() {
                return deadline;
            }

            @Override
            public void check() throws BrowserException {
                stillWanted();
                if (host.now() >= deadline) {
                    throw BrowserException.failed("deadline_exceeded", "The browser did not finish in time.");
                }
            }

            void stillWanted() throws BrowserException {
                if (stopped.getAsBoolean() || host.paused()) throw paused();
                synchronized (BrowserSessionManager.this) {
                    if (generation != globalEpoch || began != epoch) throw interrupted();
                }
            }

            /**
             * On the engine's thread, where documents change as well: what holds
             * here still holds when the input goes out right after.
             */
            @Override
            public void commit() throws BrowserException {
                check();
                synchronized (BrowserSessionManager.this) {
                    if (generation != globalEpoch || began != epoch) throw interrupted();
                    guard.check();
                }
                committed = true;
            }

            /** From here on the operation is about one document, and fails once the page shows another. */
            void bind(Page page, long document) {
                guard = () -> {
                    if (page.document != document) throw staleRef("The page has changed. Take a new snapshot.");
                };
            }

            /** For what was read rather than sent: whether it still is of the document it was asked for. */
            void stillBound() throws BrowserException {
                synchronized (BrowserSessionManager.this) {
                    guard.check();
                }
            }
        }

        private final ReentrantLock spaceOps = new ReentrantLock(true);

        private static final long IDLE_MS = 10 * 60_000L;
        private long lastActivity;
        private long activityOrder;
        private boolean timerPending;

        private void active() {
            lastActivity = host.now();
            activityOrder = ++activitySequence;
            syncPreviewTask();
            scheduleExpiry(IDLE_MS);
        }

        private void scheduleExpiry(long delay) {
            if (timerPending) return;
            timerPending = true;
            host.schedule(this::expireIdle, delay);
        }

        public void expireIdle() {
            List<Page> closed;
            synchronized (BrowserSessionManager.this) {
                timerPending = false;
                if (state != State.READY || held()) return;
                long left = IDLE_MS - (host.now() - lastActivity);
                if (left > 0 || spaceOps.isLocked()) {
                    scheduleExpiry(Math.max(1000, left));
                    return;
                }
                closed = new ArrayList<>(pages.values());
                epoch++;
                finish();
            }
            close(closed);
        }

        private String taskClient = "";
        private State state = State.IDLE;
        private boolean localWait;
        /** Stable until this Space ends, including any retained owner tabs. */
        private String task;
        private final Map<String, Page> pages = new LinkedHashMap<>();
        private final LinkedHashSet<Page> live = new LinkedHashSet<>();
        private final TreeMap<Long, Page> recent = new TreeMap<>();
        private int automaticPopups;
        private long tabsVersion = 1;
        private boolean trimPending, trimming;
        private Page executing;
        private List<TabInfo> ownerList;
        /** Renderer reservations, including replacements, that popups must not take. */
        private int opening;
        private int lastLabel;
        private int lastRef;
        private long lastDocument;
        private final Map<Integer, Ref> refs = new LinkedHashMap<>();
        private final List<String> newPages = new ArrayList<>();
        private long nextPopupHint;
        private int blockedPopups;
        // Unlike the summary counter, a concurrent status read cannot reset this one.
        private int totalBlockedPopups;
        private String returnedPage;
        private long epoch;
        /** The one owner connection that may look and act, or empty. */
        private String viewer = "";
        /** The number the app gave the owner's turn, or 0. */
        private long takeover;
        /** Counts the owner's turns, so that a picture of an earlier one is never shown in the next. */
        private long turn;
        /** Names the Space and turn as they are now, or empty. Whoever begins with an older one is refused. */
        private String prepare = "";
        private Page viewed;
        private Page watched;
        private Presentation presentation;
        // Only the pending Android document result may outlive onPause, never page UI or input.
        private Presentation fileReturn;
        private long returning;
        private Page displayed;
        private Tab displayedSource;
        private long displayedDocument;
        private ManagedBrowserEngine.LocalFrameListener display;
        /** Serializes off-screen frame-listener transitions across engine and RPC threads. Lock order: frameLock -> this. */
        private final Object frameLock = new Object();
        private OwnerFrame frame;
        private long lastFrame;
        /** The owner's last input. One that arrives late or twice is dropped, never delivered. */
        private long lastInput;

        private record PendingDialog(Page page, Tab tab, long document, String id, BrowserDialog detail,
                                     ManagedBrowserEngine.DialogAnswer answer) {}
        private PendingDialog dialog;
        private ViewerAudio audio;
        private Tab sounding;
        private String downloadNotice;

        private boolean remote(Tab tab) {
            return state == State.OWNER && !localOwner() && takeover != 0 && returning == 0
                    && viewed != null && viewed.tab == tab && tab != null && !tab.surface()
                    && !viewed.crashed && !tab.closed() && !host.paused() && !host.disabled()
                    && !BrowserUrls.origin(viewed.committedUrl()).isEmpty()
                    && refusal(viewed.committedUrl(), true) == null;
        }

        private boolean offerDialog(Tab tab, BrowserDialog detail, ManagedBrowserEngine.DialogAnswer answer) {
            synchronized (BrowserSessionManager.this) {
                if (!remote(tab) || choice != null || dialog != null || !detail.bounded()) return false;
                String id = token();
                dialog = new PendingDialog(viewed, tab, viewed.document, id, detail, answer);
                host.schedule(() -> {
                    synchronized (BrowserSessionManager.this) {
                        if (dialog != null && dialog.id.equals(id)) cancelDialog();
                    }
                }, FILE_IDLE_MS);
                return true;
            }
        }

        private void cancelDialog() {
            PendingDialog old = dialog;
            dialog = null;
            if (old != null) old.answer.cancel();
        }

        private void clearViewerControls() {
            cancelChoice();
            cancelDialog();
            downloadNotice = null;
            if (sounding != null) sounding.stopViewerAudio();
            sounding = null;
            audio = null;
        }

        /** Only an authenticated remote viewer can fetch page text or answer this single-use prompt. */
        public BrowserDialog ownerDialog(String session, long turn, String label, long document, String id,
                                         String action, String text, long deadline) throws BrowserException {
            return owner(session, deadline, ticket -> {
                PendingDialog pending;
                synchronized (BrowserSessionManager.this) {
                    requireTurn(session, turn);
                    pending = dialog;
                    if (turn == 0 || pending == null || !pending.id.equals(id) || !pending.page.label.equals(label)
                            || document != pending.document || !remote(pending.tab)) throw staleChoice();
                    if (action.equals("show")) return pending.detail;
                    if (!(action.equals("cancel") || action.equals("accept") && pending.detail.valid(text))) {
                        throw BrowserException.notSent("invalid_args", "Invalid response to browser prompt.");
                    }
                    ticket.guard = () -> {
                        requireTurn(session, turn);
                        if (dialog != pending || !remote(pending.tab) || viewed.document != document) throw staleChoice();
                        dialog = null;
                    };
                }
                pending.answer.respond(action.equals("accept") ? text : null, ticket);
                return null;
            });
        }

        public void ownerMedia(String session, long turn, String label, long document, String action, long deadline)
                throws BrowserException {
            owner(session, deadline, ticket -> {
                Tab tab;
                ViewerAudio next = action.equals("sound") ? new ViewerAudio() : null;
                synchronized (BrowserSessionManager.this) {
                    requireTurn(session, turn);
                    if (turn == 0 || viewed == null || !viewed.label.equals(label) || !remote(viewed.tab)
                            || document != viewed.document) throw staleChoice();
                    tab = viewed.tab;
                    ticket.guard = () -> {
                        requireTurn(session, turn);
                        if (!remote(tab) || viewed.document != document) throw staleChoice();
                        if (next != null || action.equals("mute")) {
                            audio = next;
                            sounding = next == null ? null : tab;
                        }
                    };
                }
                tab.viewerMedia(action, next, ticket);
                return null;
            });
        }

        private record Choice(FilePrompt prompt, Page page, Tab tab, ManagedBrowserEngine.FileChoice answer,
                              BrowserUpload upload) {}
        private record Selected(Page page, BrowserUpload upload, int count) {}
        private final List<Selected> selectedFiles = new ArrayList<>();
        private Choice choice;
        private long choiceExpiry;
        private static final long FILE_IDLE_MS = 5 * 60_000;

        // A chooser belongs only to the visible off-screen document of a remote owner.
        private boolean offerFiles(Tab tab, List<String> accept, boolean multiple,
                                                ManagedBrowserEngine.FileChoice answer) {
            synchronized (BrowserSessionManager.this) {
                if (!remote(tab) || choice != null || dialog != null) return false;
                int bytes = BrowserUpload.MAX_BYTES, count = BrowserUpload.MAX_FILES;
                for (Selected kept : selectedFiles) {
                    bytes -= kept.upload.total;
                    count -= kept.count;
                }
                String id = token();
                String types = accept.stream().limit(32)
                        .filter(t -> t != null && t.length() <= 80 && t.matches("[a-zA-Z0-9./*+_-]+"))
                        .collect(java.util.stream.Collectors.joining(","));
                FilePrompt prompt = new FilePrompt(id, viewed.document, types, multiple, bytes, multiple ? count : Math.min(count, 1));
                choice = new Choice(prompt, viewed, tab, answer, new BrowserUpload());
                choiceExpiry = host.now() + FILE_IDLE_MS;
                host.schedule(() -> expireChoice(id), FILE_IDLE_MS);
                return true;
            }
        }

        private void expireChoice(String id) {
            synchronized (BrowserSessionManager.this) {
                if (choice == null || !choice.prompt.id.equals(id)) return;
                long left = choiceExpiry - host.now();
                if (left > 0) host.schedule(() -> expireChoice(id), left);
                else cancelChoice();
            }
        }

        private void cancelChoice() {
            Choice old = choice;
            choice = null;
            if (old == null) return;
            old.answer.cancel();
            host.background(old.upload::discard);
        }

        private void discardFiles(Page page) {
            if (page == null || page == viewed) clearViewerControls();
            if (downloads.isEmpty() && staged.isEmpty() && selectedFiles.isEmpty()) return;
            List<BrowserUpload> expired = new ArrayList<>();
            if (page == null) {
                for (Transfer transfer : downloads.values()) {
                    transfer.cancelEngine();
                    expired.add(transfer.upload);
                }
                downloads.clear();
                for (Stage item : staged.values()) expired.add(item.upload);
                staged.clear();
            }
            selectedFiles.removeIf(kept -> (page == null || page == kept.page) && expired.add(kept.upload));
            if (!expired.isEmpty()) host.background(() -> expired.forEach(BrowserUpload::discard));
        }

        /** A chunk appends only. A separate explicit commit is the only operation that delivers files. */
        public void ownerFile(String session, long turn, String label, long document, String id, String op,
                              int index, FileChunk chunk, long deadline) throws BrowserException {
            owner(session, deadline, ticket -> {
                Choice pending;
                synchronized (BrowserSessionManager.this) {
                    requireTurn(session, turn);
                    pending = choice;
                    if (pending == null || !pending.prompt.id.equals(id) || turn == 0 || localOwner()
                            || !pending.page.label.equals(label) || pending.prompt.document != document) throw staleChoice();
                    if ("cancel".equals(op)) {
                        cancelChoice();
                        return null;
                    }
                    ticket.guard = () -> {
                        requireTurn(session, turn);
                        if (pending != choice || viewed != pending.page || viewed.document != document
                                || viewed.tab != pending.tab || pending.tab.closed() || host.disabled()
                                || refusal(viewed.committedUrl(), true) != null
                                || host.now() >= choiceExpiry) throw staleChoice();
                    };
                    ticket.stillBound();
                    choiceExpiry = host.now() + FILE_IDLE_MS;
                }
                try {
                    if ("chunk".equals(op) && chunk != null) {
                        pending.upload.append(host.uploadRoot(), index, chunk.offset, chunk.name, chunk.size, chunk.data,
                                pending.prompt.maxBytes, pending.prompt.maxFiles);
                        ticket.stillBound();
                    } else if ("select".equals(op)) {
                        List<File> files = pending.upload.complete(index);
                        String[] uris = new String[files.size()];
                        for (int i = 0; i < files.size(); i++) uris[i] = host.uploadUri(files.get(i));
                        Guard current = ticket.guard;
                        ticket.guard = () -> {
                            current.check();
                            choice = null;
                            // Chromium can read the bytes well after the chooser returns.
                            selectedFiles.add(new Selected(pending.page, pending.upload, files.size()));
                        };
                        pending.answer.select(uris, ticket);
                    } else throw BrowserUpload.invalid();
                } catch (BrowserException | RuntimeException e) {
                    synchronized (BrowserSessionManager.this) {
                        if (choice == pending) cancelChoice();
                    }
                    throw e;
                }
                return null;
            });
        }

        private static BrowserException staleChoice() {
            return BrowserException.notSent("stale_input", "This browser request is no longer current.");
        }

        private enum PageChange { ADDRESS, VIEWPORT, DOCUMENT }

        private final ManagedBrowserEngine.TabListener tabListener = new ManagedBrowserEngine.TabListener() {
            @Override public boolean onDialog(Tab tab, BrowserDialog detail, ManagedBrowserEngine.DialogAnswer answer) {
                return offerDialog(tab, detail, answer);
            }

            @Override public long remoteTurn(Tab tab) {
                synchronized (BrowserSessionManager.this) { return remote(tab) ? takeover : 0; }
            }

            @Override public ManagedBrowserEngine.Download agentDownload(Tab tab, String suggested, long total, Runnable cancel) {
                return startDownload(tab, suggested, total, cancel);
            }

            @Override public void onDownload(Tab tab, long turn, boolean saved) {
                synchronized (BrowserSessionManager.this) {
                    if (remote(tab) && turn == takeover) downloadNotice = saved ? "saved" : "failed";
                }
            }

            @Override
            public boolean onFileChoice(Tab tab, List<String> accept, boolean multiple, ManagedBrowserEngine.FileChoice answer) {
                return offerFiles(tab, accept, multiple, answer);
            }

            @Override
            public void onDocument(Tab tab, boolean loaded) {
                update(tab, loaded ? PageChange.DOCUMENT : PageChange.ADDRESS);
            }

            @Override public void onResize(Tab tab) {
                update(tab, PageChange.VIEWPORT);
            }

            private void update(Tab tab, PageChange change) {
                Page shown;
                synchronized (BrowserSessionManager.this) {
                    Page page = pageOf(tab);
                    if (page == null) return;
                    if (!blank(tab.url())) page.clearPending();
                    changed(page, change);
                    shown = state == State.OWNER && page == viewed ? page : null;
                }
                // The last picture was of what is gone, and there may be nothing new to draw.
                if (shown != null) show(null, shown);
            }

            @Override
            public void onPointer(Tab tab, int x, int y, int scroll) {
                synchronized (BrowserSessionManager.this) {
                    Page p = pageOf(tab);
                    if (p != null && p == localPage() && state == State.READY && display != null
                            && !host.paused() && !host.disabled()) host.pointer(task, p.label, p.document, x, y, scroll);
                }
            }

            @Override
            public boolean onPopup(Tab opener, Tab popup, String target, boolean gesture) {
                return addPopup(opener, popup, target, gesture);
            }

            @Override
            public void onClosed(Tab tab) {
                Page next = null;
                synchronized (BrowserSessionManager.this) {
                    Page page = pageOf(tab);
                    if (page == null) return;
                    boolean shown = state == State.OWNER && page == viewed;
                    forget(page);
                    if (shown) {
                        // A sign-in window that is done leads back to the page that opened it.
                        next = page.opener == null ? null : pages.get(page.opener);
                        if (next == null) next = preferredPage();
                        viewed = next;
                        if (next != null) used(next);
                    }
                }
                if (next != null) showSelection(null, next);
            }

            @Override
            public void onCrashed(Tab tab) {
                synchronized (BrowserSessionManager.this) {
                    Page page = pageOf(tab);
                    if (page == null) return;
                    changed(page, PageChange.DOCUMENT);
                    page.crashed = true;
                }
            }
        };

        // ---- The agent's side ------------------------------------------------------------

        public Status status(String client) {
            ManagedBrowserEngine.Availability a = availability();
            synchronized (BrowserSessionManager.this) {
                boolean mine = !client.isEmpty() && client.equals(taskClient);
                // While the owner has control, or is about to, a client learns only that.
                Summary summary = mine && state == State.READY ? takeSummary() : null;
                return new Status(a.available(), a.reason(), !mine && state != State.IDLE, state, summary);
            }
        }

        /** The Space beside a result; pages are reported as new once. */
        public Summary summary(Call call) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                requireTask(call);
                return takeSummary();
            }
        }

        private Summary takeSummary() { return summary(true); }

        private Summary summary(boolean consume) {
            Page current = localPage();
            if (state != State.READY) return new Summary(task, state, List.of(), List.of(), 0, null, 0, name, "", false);
            List<TabInfo> tabs;
            if (pages.size() <= SUMMARY_TABS) tabs = tabInfos();
            else {
                List<TabInfo> selected = new ArrayList<>(SUMMARY_TABS);
                Page active = localPage();
                selected.add(active.info());
                for (Page page : recent.descendingMap().values()) {
                    if (page != active) selected.add(page.info());
                    if (selected.size() == SUMMARY_TABS) break;
                }
                tabs = List.copyOf(selected);
            }
            Summary s = new Summary(task, state, tabs, List.copyOf(newPages), blockedPopups, returnedPage, pages.size(),
                    name, current == null ? "" : current.label, spaceOps.isLocked());
            if (consume) {
                newPages.clear();
                blockedPopups = 0;
            }
            return s;
        }

        private List<TabInfo> tabInfos() {
            List<TabInfo> out = new ArrayList<>(pages.size());
            for (Page page : pages.values()) out.add(page.info());
            return Collections.unmodifiableList(out);
        }

        /** Opens a page in a new tab, and starts the Space when {@code call} names none. */
        public Opened open(Call call, String url, Mode mode) throws BrowserException {
            BrowserUrls.requireOpenable(url, host::isOwnHost);
            requireAvailable();
            if (call.stopped().getAsBoolean() || host.paused()) throw paused();
            lockOps(0);
            try {
                Ticket ticket;
                String profile;
                String id;
                boolean starts = call.task().isEmpty();
                synchronized (BrowserSessionManager.this) {
                    // Again, now that nothing else can start: it may have been switched off while waiting.
                    if (host.disabled()) throw unavailable(DISABLED);
                    if (call.client().isEmpty()) throw noTask();
                    if (held()) throw locked();
                    if (starts) {
                        if (totalTabs() >= MAX_TABS) throw tabLimit();
                        start(call);
                        starting = true;
                    } else {
                        requireTask(call);
                        if (totalTabs() >= MAX_TABS) throw tabLimit();
                    }
                    opening++;
                    id = task;
                    profile = saved.profile();
                    ticket = new Ticket(epoch, call.deadline(), call.stopped());
                }
                Tab tab = null;
                Page page = null;
                try {
                    startProfile(profile, ticket);
                    ticket.check();
                    reserve(ticket, null, false);
                    boolean slotReserved = true;
                    try {
                        tab = engine.openTab(profile, mode, tabListener, ticket);
                        synchronized (BrowserSessionManager.this) {
                            if (ticket.began != epoch) throw interrupted();
                            page = add(tab, OpenedBy.AGENT, null);
                            reserved--;
                            slotReserved = false;
                            executing = watched = page;
                            host.watchChanged();
                            opening--;
                        }
                    } finally { if (slotReserved) unreserve(); }
                    tab.load(url, ticket);
                    ticket.stillWanted();
                    synchronized (BrowserSessionManager.this) {
                        starting = false;
                        return new Opened(id, page.label);
                    }
                } catch (BrowserException | RuntimeException e) {
                    synchronized (BrowserSessionManager.this) {
                        if (page == null) opening--;
                        else forget(page);
                        // Nobody was told of the Space yet, so nobody could end it.
                        if (starts && id.equals(task) && pages.isEmpty()) finish();
                    }
                    if (tab != null) tab.close();
                    throw e;
                }
            } finally {
                unlockOps();
            }
        }

        /** A live run is using another target. Do not consume the next popup receipt. */
        public void touch(Call call) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                requireTask(call);
            }
        }

        public List<TabInfo> tabs(Call call) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                requireTask(call);
                return tabInfos();
            }
        }

        public Location goTo(Call call, String label, String url) throws BrowserException {
            BrowserUrls.requireOpenable(url, host::isOwnHost);
            return usePage(call, label, Access.GOTO, url, (page, ticket) -> {
                invalidateBeforeNavigation(page);
                page.tab.load(url, ticket);
                return page.location();
            });
        }

        public void back(Call call, String label) throws BrowserException {
            act(call, label, (page, ticket) -> {
                invalidateBeforeNavigation(page);
                page.tab.back(ticket);
                return null;
            });
        }

        public void reload(Call call, String label) throws BrowserException {
            act(call, label, (page, ticket) -> {
                invalidateBeforeNavigation(page);
                page.tab.reload(ticket);
                return null;
            });
        }

        /** Gives the page the other size. What was seen of it before no longer counts. */
        public void resize(Call call, String label, Mode mode) throws BrowserException {
            act(call, label, (page, ticket) -> {
                invalidateBeforeNavigation(page);
                page.tab.resize(mode, ticket);
                return null;
            });
        }

        /** Closes a tab of the agent's or the site's. A tab the owner opened is the owner's to close. */
        public void close(Call call, String label) throws BrowserException {
            agent(call, ticket -> {
                Page page;
                synchronized (BrowserSessionManager.this) {
                    page = page(label);
                    if (page.unseen && page.tab != null && !page.crashed) throw snapshotRequired();
                    if (page.ownerTab) {
                        throw BrowserException.notSent("owner_tab", "The owner opened this tab; only the owner closes it.");
                    }
                    ticket.stillWanted();
                    forget(page);
                }
                if (page.tab != null) page.tab.close();
                return null;
            });
        }

        /** What a page shows. Its references replace every earlier one of this page. */
        public PageView snapshot(Call call, String label) throws BrowserException {
            return onPage(call, label, (page, ticket) -> {
                for (int attempt = 0; ; attempt++) {
                    long document = document(page);
                    Snapshot seen = page.tab.snapshot(MAX_NODES, ticket);
                    synchronized (BrowserSessionManager.this) {
                        ticket.stillWanted();
                        if (page.document == document) {
                            page.snapshot++;
                            page.unseen = false;
                            if (page.label.equals(returnedPage)) returnedPage = null;
                            refs.values().removeIf(ref -> ref.page == page);
                            return new PageView(page.label, remember(page, seen.nodes()), seen.truncated(), page.location());
                        }
                    }
                    if (attempt == 2) throw pageChanged();
                }
            });
        }

        /** The elements that match, with references that stay good as long as the page's newest snapshot. */
        public PageView find(Call call, String label, Target target) throws BrowserException {
            return onPage(call, label, (page, ticket) -> {
                long document = document(page);
                List<Node> nodes;
                if (target.ref() != null) {
                    Node node = resolve(page, target, ticket);
                    nodes = page.tab.present(node, ticket) ? List.of(node) : List.of();
                    ticket.stillBound();
                } else {
                    nodes = page.tab.find(locator(target), MAX_MATCHES + 1, ticket);
                }
                boolean more = nodes.size() > MAX_MATCHES;
                synchronized (BrowserSessionManager.this) {
                    ticket.stillWanted();
                    if (page.document != document) throw pageChanged();
                    List<Node> kept = more ? nodes.subList(0, MAX_MATCHES) : nodes;
                    return new PageView(page.label, remember(page, kept), more, null);
                }
            });
        }

        public String readField(Call call, String label, Target target) throws BrowserException {
            return onPage(call, label, (page, ticket) -> {
                String value = page.tab.readField(resolve(page, target, ticket), ticket);
                // Another document's elements may go by the numbers of this one's.
                ticket.stillBound();
                return value;
            });
        }

        public Receipt click(Call call, String label, Target target) throws BrowserException {
            return input(call, label, (page, ticket) -> {
                page.tab.click(resolve(page, target, ticket), ticket);
                return true;
            }, true);
        }

        public Receipt type(Call call, String label, Target target, String text) throws BrowserException {
            return type(call, label, target, text, false);
        }

        private final Map<String, Transfer> downloads = new LinkedHashMap<>();

        // All metadata is guarded by the session monitor. Never publish agent downloads to MediaStore.
        private final class Transfer implements ManagedBrowserEngine.Download {
            final String id = "download_" + token();
            final String name;
            final BrowserUpload upload = new BrowserUpload();
            Tab source;
            Runnable cancel;
            File file;
            long bytes, reserved;
            String status = "in_progress";

            Transfer(Tab source, String name, Runnable cancel) {
                this.source = source;
                this.name = name;
                this.cancel = cancel;
            }

            @Override public File file() { return file; }

            @Override public boolean progress(long received) {
                synchronized (BrowserSessionManager.this) {
                    if (downloads.get(id) != this || cancel == null) return false;
                    if (host.paused() || host.disabled() || received < 0 || received > availableBytes() + reserved) {
                        discard();
                        return false;
                    }
                    bytes = received;
                    reserved = Math.max(reserved, received);
                    return true;
                }
            }

            @Override public void finish(boolean complete, long received) {
                boolean valid = complete && upload.downloaded(received);
                synchronized (BrowserSessionManager.this) {
                    if (downloads.get(id) != this || cancel == null) return;
                    if (valid && progress(received)) {
                        reserved = received;
                        status = "completed";
                        source = null;
                        cancel = null;
                    } else if (cancel != null) {
                        cancel = null;
                        discard();
                    }
                }
            }

            void cancelEngine() {
                source = null;
                if (cancel != null) cancel.run(); // posts to the engine thread
                cancel = null;
            }

            void discard() {
                cancelEngine();
                reserved = 0;
                status = "failed";
                host.background(upload::discard);
            }
        }

        private Transfer startDownload(Tab tab, String suggested, long total, Runnable cancel) {
            Transfer item;
            long expected = Math.max(0, total);
            synchronized (BrowserSessionManager.this) {
                Page page = pageOf(tab);
                if (state != State.READY || task == null || page == null || tab.closed() || tab.surface()
                        || host.paused() || host.disabled() || revokedClients.contains(taskClient)) return null;
                // A popup attachment consumes the initial request without committing
                // a document. Waking the blank tab must not issue the export again.
                if (blank(tab.url())) page.requestedPopupUrl = null;
                if (downloads.size() == BrowserUpload.MAX_FILES) {
                    for (Iterator<Transfer> it = downloads.values().iterator(); it.hasNext();) {
                        if (it.next().status.equals("failed")) { it.remove(); break; }
                    }
                }
                if (fileCount() >= BrowserUpload.MAX_FILES || downloads.size() >= BrowserUpload.MAX_FILES) return null;
                item = new Transfer(tab, BrowserUpload.downloadName(suggested), cancel);
                downloads.put(item.id, item);
                if (total > availableBytes()) {
                    item.status = "failed";
                    item.source = null;
                    item.cancel = null;
                    return null;
                }
                item.reserved = expected;
            }
            try {
                item.file = item.upload.download(host.uploadRoot(), item.name, expected);
                return item.progress(0) ? item : null;
            } catch (BrowserException failure) {
                item.finish(false, 0);
                return null;
            }
        }

        public List<DownloadInfo> downloads(Call call) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                checkFileCaller(call);
                List<DownloadInfo> result = new ArrayList<>();
                for (Transfer item : downloads.values()) result.add(new DownloadInfo(item.id, item.name, item.bytes, item.status));
                return result;
            }
        }

        private Transfer download(String id, String name) throws BrowserException {
            Transfer found = null;
            if (name == null) {
                found = downloads.get(id);
            } else {
                for (Transfer item : downloads.values()) {
                    if (!name.equals(item.name)) continue;
                    if (found != null) throw BrowserException.notSent("ambiguous_selector", "Several downloads match. Use file_id.");
                    found = item;
                }
            }
            if (found == null || !found.status.equals("completed")) throw missingFile();
            return found;
        }

        private static final class Stage {
            final BrowserUpload upload = new BrowserUpload();
            final int size;
            long expires;

            Stage(int size) { this.size = size; }
        }

        // Only this Space's client can stage files. A handoff invalidates all handles.
        private final Map<String, Stage> staged = new LinkedHashMap<>();

        private int fileCount() {
            int count = staged.size();
            for (Selected kept : selectedFiles) count += kept.count;
            for (Transfer item : downloads.values()) if (!item.status.equals("failed")) count++;
            return count;
        }

        private long availableBytes() {
            long bytes = BrowserUpload.MAX_BYTES;
            for (Transfer item : downloads.values()) bytes -= item.reserved;
            for (Selected kept : selectedFiles) bytes -= kept.upload.total;
            for (Stage item : staged.values()) bytes -= item.size;
            return bytes;
        }

        private void reserveFile(int size) throws BrowserException {
            if (size < 0 || size > availableBytes() || fileCount() >= BrowserUpload.MAX_FILES) {
                throw BrowserException.notSent("file_too_large", "The browser file limit would be exceeded.");
            }
        }

        private void expireStage(String id, Stage item) {
            synchronized (BrowserSessionManager.this) {
                if (staged.get(id) != item) return;
                long left = item.expires - host.now();
                if (left > 0) host.schedule(() -> expireStage(id, item), left);
                else dropStage(id);
            }
        }

        private void dropStage(String id) {
            Stage item = staged.remove(id);
            if (item != null) host.background(item.upload::discard);
        }

        private void checkFileCaller(Call call) throws BrowserException {
            requireTask(call);
            if (call.authGen() != authGen || revokedClients.contains(call.client())) throw noTask();
        }

        private static BrowserException missingFile() {
            return BrowserException.notSent("file_id_not_found", "Choose a completed download in this Space or a live file handle for this client.");
        }

        public void stage(Call call, String id, FileChunk chunk) throws BrowserException {
            if (!id.matches("upload_[a-zA-Z0-9_-]{32}")) throw BrowserUpload.invalid();
            if (chunk == null) {
                // A renderer operation may have refused the preceding chunk as busy.
                // Cancellation only removes this reservation. Upload rechecks it at commit.
                synchronized (BrowserSessionManager.this) {
                    checkFileCaller(call);
                    new Ticket(epoch, call.deadline(), call.stopped()).check();
                    dropStage(id);
                }
                return;
            }
            agent(call, ticket -> {
                Stage item;
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    checkFileCaller(call);
                    if (chunk.offset == 0) {
                        if (chunk.size <= 0 || staged.containsKey(id)) throw BrowserUpload.invalid();
                        reserveFile(chunk.size);
                        item = new Stage(chunk.size);
                        item.expires = host.now() + FILE_IDLE_MS;
                        staged.put(id, item);
                        host.schedule(() -> expireStage(id, item), FILE_IDLE_MS);
                    } else {
                        item = staged.get(id);
                        if (item == null || host.now() >= item.expires) throw missingFile();
                        item.expires = host.now() + FILE_IDLE_MS;
                    }
                }
                try {
                    item.upload.append(host.uploadRoot(), 0, chunk.offset, chunk.name, chunk.size, chunk.data, item.size, 1);
                    synchronized (BrowserSessionManager.this) {
                        ticket.check();
                        checkFileCaller(call);
                        if (staged.get(id) != item) throw missingFile();
                    }
                } catch (BrowserException | RuntimeException e) {
                    synchronized (BrowserSessionManager.this) {
                        if (staged.get(id) == item) dropStage(id);
                    }
                    throw e;
                }
                return null;
            });
        }

        public void saveDownload(Call call, String id, String path) throws BrowserException {
            agent(call, ticket -> {
                Transfer transfer;
                synchronized (BrowserSessionManager.this) {
                    checkFileCaller(call);
                    transfer = download(id, null);
                    ticket.guard = () -> {
                        checkFileCaller(call);
                        if (download(id, null) != transfer) throw missingFile();
                    };
                }
                host.saveDownload(transfer.upload.complete(1).get(0), path, ticket);
                return null;
            });
        }

        public Receipt upload(Call call, String label, Target target, String id) throws BrowserException {
            return upload(call, label, target, id, null);
        }

        public Receipt upload(Call call, String label, Target target, String id, String name) throws BrowserException {
            return upload(call, label, target, id, name, null);
        }

        public Receipt upload(Call call, String label, Target target, String id, String name, String path) throws BrowserException {
            if ((id != null ? 1 : 0) + (name != null ? 1 : 0) + (path != null ? 1 : 0) != 1 || name != null && !BrowserUpload.downloadName(name).equals(name)
                    || id != null && (id.length() > 128 || !id.matches("(file|inbox|upload|download)_[a-zA-Z0-9_-]+"))) {
                throw BrowserUpload.invalid();
            }
            return input(call, label, (page, ticket) -> {
                // File inputs are commonly hidden behind a styled button. CSS targets
                // use the driver's file-specific lookup, including hidden inputs.
                Node node = target.css() == null ? resolve(page, target, ticket) : null;
                if (node == null) ticket.bind(page, document(page));
                boolean fromFiles = id != null && (id.startsWith("file_") || id.startsWith("inbox_"));
                synchronized (BrowserSessionManager.this) { checkFileCaller(call); }
                AgentFile source = path != null ? host.sharedFile(path) : fromFiles ? host.agentFile(call.client(), id) : null;
                String key = source == null ? id : "copy_" + token();
                if (fromFiles && source == null) throw missingFile();
                Transfer transfer;
                Stage item;
                BrowserUpload upload;
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    checkFileCaller(call);
                    transfer = (name != null || id != null && id.startsWith("download_")) ? download(id, name) : null;
                    if (transfer != null) {
                        item = null;
                        upload = transfer.upload;
                    } else {
                        if (source != null) {
                            reserveFile((int) Math.min(source.size, Integer.MAX_VALUE));
                            item = new Stage((int) source.size);
                            staged.put(key, item); // include the pending copy in the concurrent download budget
                        } else {
                            item = staged.get(id);
                            if (item == null || host.now() >= item.expires) throw missingFile();
                        }
                        upload = item.upload;
                    }
                }
                try {
                    if (source != null) {
                        try (DataInputStream in = new DataInputStream(source.source.open())) {
                            int at = 0;
                            do {
                                ticket.check();
                                if (path != null && !source.current.getAsBoolean()) throw missingFile();
                                byte[] part = new byte[Math.min(item.size - at, BrowserUpload.CHUNK)];
                                in.readFully(part);
                                upload.append(host.uploadRoot(), 0, at, source.name, item.size, part, item.size, 1);
                                at += part.length;
                            } while (at < item.size);
                            if (in.read() != -1) throw BrowserUpload.storage();
                        } catch (IOException | SecurityException failure) {
                            throw BrowserUpload.storage();
                        }
                    }
                    File file = upload.complete(1).get(0);
                    Guard bound = ticket.guard;
                    ticket.guard = () -> {
                        bound.check();
                        checkFileCaller(call);
                        String url = page.tab.url();
                        String denied = refusal(url, true);
                        if (denied != null) throw BrowserUrls.refused(denied);
                        if (BrowserUrls.origin(url).isEmpty()) throw BrowserUrls.refused("blocked_scheme");
                        if (transfer != null) {
                            if (download(id, name) != transfer) throw missingFile();
                            return; // remains available to this task across document changes
                        }
                        if (staged.get(key) != item || (source == null ? host.now() >= item.expires
                                : !source.current.getAsBoolean())) throw missingFile();
                        staged.remove(key);
                        selectedFiles.add(new Selected(page, upload, 1));
                    };
                    page.tab.upload(node, target.css(), file, ticket);
                    return true;
                } finally {
                    if (source != null && !ticket.committed) {
                        synchronized (BrowserSessionManager.this) { staged.remove(key, item); }
                        upload.discard();
                    }
                }
            }, true);
        }

        public Receipt paste(Call call, String label, Target target) throws BrowserException {
            return input(call, label, (page, ticket) -> {
                Node node = target == null ? null : resolve(page, target, ticket);
                if (node == null) ticket.bind(page, document(page));
                boolean guarded = host.sensitiveGuardEnabled();
                Guard bound = ticket.guard;
                // The focused clipboard activity can outlive a navigation or a change of policy.
                ticket.guard = () -> {
                    bound.check();
                    String url = page.tab.url();
                    String denied = refusal(url, true);
                    if (denied != null) throw BrowserUrls.refused(denied);
                    if (BrowserUrls.origin(url).isEmpty()) throw BrowserUrls.refused("blocked_scheme");
                    if (call.authGen() != authGen || revokedClients.contains(call.client())) throw noTask();
                    if (guarded != host.sensitiveGuardEnabled()) {
                        throw BrowserException.notSent("clipboard_protected", "The clipboard policy changed.");
                    }
                };
                ticket.stillBound();
                page.tab.paste(node, () -> {
                    ticket.check();
                    ticket.stillBound();
                    return host.pasteText(ticket.deadline());
                }, guarded, ticket);
                return true;
            }, true);
        }

        public Receipt press(Call call, String label, OwnerInput.Key key) throws BrowserException {
            return input(call, label, (page, ticket) -> {
                ticket.bind(page, document(page));
                page.tab.press(key, ticket);
                return true;
            }, true);
        }

        public Receipt type(Call call, String label, Target target, String text, boolean submit) throws BrowserException {
            if (text == null || text.length() > MAX_TEXT) {
                throw BrowserException.notSent("invalid_args", "text is required, up to " + MAX_TEXT + " characters.");
            }
            return input(call, label, (page, ticket) -> {
                page.tab.type(resolve(page, target, ticket), text, submit, ticket);
                if (submit) page.tab.press(OwnerInput.Key.ENTER, ticket);
                return true;
            }, true);
        }

        /** Scrolls the page, or what scrolls around {@code target} when it is not null. */
        public Receipt scroll(Call call, String label, boolean down, Target target) throws BrowserException {
            return input(call, label, (page, ticket) -> {
                Node inside = null;
                if (target != null) inside = resolve(page, target, ticket);
                else ticket.bind(page, document(page));
                return page.tab.scroll(down, inside, ticket);
            }, false);
        }

        /** Waits until something is, or is no longer, on the page. */
        public void waitFor(Call call, String label, Target target, boolean visible, long timeoutMs)
                throws BrowserException {
            onPage(call, label, (page, ticket) -> {
                long until = Math.min(host.now() + timeoutMs, ticket.deadline());
                while (true) {
                    try {
                        boolean there = target.ref() != null
                                ? page.tab.present(resolve(page, target, ticket), ticket)
                                : !page.tab.find(locator(target), 1, ticket).isEmpty();
                        if (there == visible) return null;
                    } catch (BrowserException e) {
                        // What is waited for is often on the next page, and this one is just leaving.
                        if (!e.code.equals("page_changed")) throw e;
                    }
                    long left = until - host.now();
                    if (left <= 0) {
                        throw BrowserException.failed("wait_timeout", visible
                                ? "The element did not appear in time." : "The element did not go away in time.");
                    }
                    pause(Math.min(left, POLL_MS));
                    ticket.stillWanted();
                }
            });
        }

        /** Refused with {@code sensitive_field} while the page asks for a password, a code or a card. */
        public Frame screenshot(Call call, String label, boolean png) throws BrowserException {
            return onPage(call, label, (page, ticket) -> {
                ticket.bind(page, document(page));
                Frame image = page.tab.screenshot(png, ticket);
                // The engine looked for such fields in this document, not in one that came meanwhile.
                try {
                    ticket.stillBound();
                } catch (BrowserException e) {
                    throw pageChanged();
                }
                return image;
            });
        }

        /**
         * Runs a script of the agent's in the page, as the page's own scripts run.
         * It may do whatever they can, so it counts as an input. {@code arg} is JSON,
         * or null for none.
         */
        public Reply evaluate(Call call, String label, String script, String arg) throws BrowserException {
            if (script == null || script.isBlank()) throw BrowserException.notSent("invalid_args", "script is required.");
            requireSize("script", script);
            requireSize("arg", arg);
            return run(call, label, null, (page, ticket) -> page.tab.evaluate(script, arg, MAX_SCRIPT_RESULT, ticket));
        }

        /**
         * Calls a DevTools method on the page. {@code params} is a JSON object, and
         * {@code url} its member of this name, or null: {@link DevToolsRules} checks it.
         */
        public Reply cdp(Call call, String label, String method, String url, String params) throws BrowserException {
            DevToolsRules.requireAllowed(method, url, host::isOwnHost);
            requireSize("params", params);
            return run(call, label, method.equals("Page.navigate") ? url : null,
                    (page, ticket) -> page.tab.cdp(method, params, MAX_CDP_RESULT, ticket));
        }

        private static void requireSize(String name, String text) throws BrowserException {
            // Counted only when it is not far too long already.
            if (text != null && (text.length() > MAX_SCRIPT
                    || text.getBytes(StandardCharsets.UTF_8).length > MAX_SCRIPT)) {
                throw BrowserException.notSent("invalid_args", name + " is up to " + MAX_SCRIPT / 1024 + " KiB.");
            }
        }

        private Reply run(Call call, String label, String destination, PageWork<Reply> work) throws BrowserException {
            return usePage(call, label, Access.INPUT, destination, (page, ticket) -> {
                synchronized (BrowserSessionManager.this) {
                    if (page.crashed) throw crashed();
                }
                return work.run(page, ticket);
            });
        }

        /**
         * Ends the agent's Space: its tabs and the windows sites opened are closed.
         * Tabs the owner opened stay, and the profile with them, until the owner decides.
         *
         * @return how many tabs of the owner's are left
         */
        public int release(Call call) throws BrowserException {
            List<Page> closed;
            int left;
            synchronized (BrowserSessionManager.this) {
                requireTask(call);
                closed = endAgentWork();
                left = pages.size();
            }
            close(closed);
            return left;
        }

        /**
         * The agent asked for the owner, or the owner is about to take over. The
         * Space stops at once; the phone's own tools are not affected.
         */
        public void invite(Call call, String label) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                requireTask(call);
                page(label);
                suspend(label, false);
            }
        }

        // ---- The owner's side --------------------------------------------------------------
        // The caller has made sure that this is the owner.

        private void invalidateTabs() {
            if (ownerList != null) tabsVersion++;
            ownerList = null;
        }

        // Only a live renderer can change a title between inventory reads.
        // Coalesce changes until the next read, even if the page animates its title.
        private void checkTitles() {
            if (ownerList != null) {
                for (Page page : live) {
                    TabInfo row = ownerList.get(page.row);
                    if (!row.title().equals(page.title()) || row.agentUsed() != page.agentUsed) {
                        invalidateTabs();
                        break;
                    }
                }
            }
        }

        public OwnerStatus ownerStatus() {
            synchronized (BrowserSessionManager.this) {
                ManagedBrowserEngine.Availability a = availability();
                Page selected = localPage();
                checkTitles();
                if (ownerList == null) {
                    List<TabInfo> rows = new ArrayList<>(pages.size());
                    for (Page page : pages.values()) {
                        page.row = rows.size();
                        rows.add(new TabInfo(page.label, page.openedBy, page.opener, page.title(), page.agentUsed, page.tab == null));
                    }
                    ownerList = Collections.unmodifiableList(rows);
                }
                return new OwnerStatus(a.available(), a.reason(), state, taskClient, task == null ? "" : task,
                        held(), saved.used(), selected == null ? "" : selected.label,
                        selected == null ? "" : BrowserUrls.origin(selected.committedUrl()), ownerList, prepare, takeover,
                        tabsVersion, selected == null ? 0 : selected.row, selected != null && selected.wakeFailed);
            }
        }

        public OwnerStatus viewerStatus(String session) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                requireViewer(session);
                return ownerStatus();
            }
        }

        public boolean localOwner() {
            synchronized (BrowserSessionManager.this) {
                return viewer.startsWith(LOCAL + ":");
            }
        }

        private Page localPage() {
            if (viewed != null) return viewed;
            if (watched != null) return watched;
            return preferredPage();
        }

        public LocalView localView() {
            synchronized (BrowserSessionManager.this) {
                Page p = localPage();
                Tab current = p == null ? null : p.tab;
                return new LocalView(ownerStatus(), localOwner(), returning != 0, p == null ? "" : p.label,
                        p == null ? 0 : p.document, p == null ? 0 : p.content,
                        p == null ? 0 : p.revision, p == null ? "" : p.committedUrl(),
                        p == null ? Mode.MOBILE : p.mode(), current != null && !current.parked(),
                        current != null && current.surface() && !current.parked(),
                        current != null && current.canGoBack(), current != null && current.canGoForward(),
                        p == null ? 100 : current == null ? 1 : current.progress(), p != null && p.agentUsed);
            }
        }

        public void configureSurfaces() {
            synchronized (BrowserSessionManager.this) {
                for (Page page : live) if (page.surface() && !page.tab.parked()) page.tab.configurationChanged();
            }
        }

        public void printPage(LocalView seen) {
            synchronized (BrowserSessionManager.this) {
                if (presentation != null && accepts(presentation, false) && presentation.host().active()
                        && seen.document() == presentation.document() && viewed.label.equals(seen.page())) {
                    presentation.tab().printPage();
                }
            }
        }

        public boolean canCapture(Presentation token) {
            synchronized (BrowserSessionManager.this) {
                return solo() && accepts(token, false) && token.tab().surface() && !viewed.agentUsed
                        && token.host().active();
            }
        }

        public void surfaceAction(LocalView seen, boolean fullscreen) {
            synchronized (BrowserSessionManager.this) {
                if (!localOwner() || returning != 0 || host.paused() || host.disabled() || takeover != seen.status().takeover()
                        || viewed == null || !viewed.label.equals(seen.page()) || viewed.tab == null || viewed.tab.parked()
                        || fullscreen && !viewed.surface()) return;
                if (fullscreen) viewed.tab.exitFullscreen();
                else viewed.tab.stop();
            }
        }

        /** Titles and origins in this list are only for the phone's private sheet. */
        public String tabOrigin(String label) {
            synchronized (BrowserSessionManager.this) {
                Page page = pages.get(label);
                return page == null ? "" : BrowserUrls.origin(page.committedUrl());
            }
        }

        private boolean current(Tab tab, long turn, long document) {
            return localOwner() && returning == 0 && !host.paused() && !host.disabled() && takeover == turn
                    && viewed != null && viewed.tab == tab && tab != null && !tab.parked() && !tab.closed()
                    && viewed.document == document;
        }

        public Object present(SurfaceHost surface, LocalView seen) {
            synchronized (BrowserSessionManager.this) {
                if (!surface.active() || viewed == null || !viewed.label.equals(seen.page())
                        || !current(viewed.tab, seen.status().takeover(), seen.document())) return null;
                if (presentation != null && (presentation.tab() != viewed.tab || presentation.host() != surface)) unpresent();
                fileReturn = null;
                if (presentation == null || presentation.document() != viewed.document) {
                    presentation = new Presentation(surface, viewed.tab, takeover, viewed.document, viewed.tab.editorFocus());
                }
                return viewed.tab.present(presentation);
            }
        }

        public Presentation presentation(SurfaceHost surface, LocalView seen) {
            synchronized (BrowserSessionManager.this) {
                return presentation != null && presentation.host() == surface && viewed != null
                        && viewed.label.equals(seen.page()) && presentation.document() == seen.document()
                        && current(presentation.tab(), seen.status().takeover(), seen.document()) ? presentation : null;
            }
        }

        public boolean accepts(Presentation token, boolean file) {
            synchronized (BrowserSessionManager.this) {
                return token != null && (token == presentation || file && token == fileReturn)
                        && current(token.tab(), token.turn(), token.document());
            }
        }

        public void resetInput(Presentation token) {
            synchronized (BrowserSessionManager.this) {
                if (accepts(token, false) && token.host().active()) token.tab().resetInput();
            }
        }

        private void unpresent() {
            Presentation old = presentation;
            presentation = fileReturn = null;
            if (old != null) old.tab().hide(old.host(), false);
        }

        public void hide(SurfaceHost host, boolean destroy) { hide(host, destroy, null); }

        public void hide(SurfaceHost host, boolean destroy, Presentation picker) {
            List<Tab> tabs;
            synchronized (BrowserSessionManager.this) {
                if (fileReturn != null && fileReturn.host() == host) fileReturn = null;
                if (presentation != null && presentation.host() == host) {
                    if (!destroy && picker == presentation) fileReturn = picker;
                    presentation = null;
                }
                tabs = allTabs();
            }
            for (Tab tab : tabs) tab.hide(host, destroy);
        }

        /** A live page keeps its renderer. Only sleeping or parked pages need a choice. */
        public void ensureLocal(long number, String label, SurfaceHost surface, long deadline) throws BrowserException {
            owner(localSession(number), deadline, ticket -> {
                Page page;
                boolean parked, nativeTab;
                synchronized (BrowserSessionManager.this) {
                    page = page(label);
                    if (page != viewed || !surface.active()) throw notInControl();
                    parked = page.tab != null;
                    if (parked && !page.tab.parked()) return null;
                    nativeTab = page.ownerTab || task == null;
                }
                if (parked) replace(page, surface, ticket, false);
                else ensureAwake(page, nativeTab ? surface : null, ticket);
                return null;
            });
        }

        /** Only change the renderer. Identity, opener, trust history and the Space hold survive the change. */
        public void mount(long number, String label, SurfaceHost surface, long deadline) throws BrowserException {
            owner(localSession(number), deadline, ticket -> {
                Page page;
                synchronized (BrowserSessionManager.this) {
                    page = page(label);
                    if (page != viewed || !surface.active()) throw notInControl();
                    if (page.surface() && !page.tab.parked()) return null;
                }
                if (page.tab == null) ensureAwake(page, surface, ticket);
                else replace(page, surface, ticket, false);
                return null;
            });
        }

        /** Restore the selected page first. A background navigation error can stay in its
         * own off-screen tab, but no native renderer may survive a successful return. */
        public void prepareReturn(long number, String label, long deadline) throws BrowserException {
            lockOps(Math.max(0, deadline - host.now()));
            try {
                Page selected;
                Ticket ticket;
                synchronized (BrowserSessionManager.this) {
                    requireTurn(localSession(number), number);
                    if (returning != 0) throw notInControl();
                    if (taskClient.isEmpty()) throw BrowserException.notSent("no_agent", "No Space to return.");
                    selected = page(label);
                    if (selected != viewed) throw pageChanged();
                    ticket = new Ticket(epoch, deadline, () -> false);
                    returning = number;
                }
                try {
                    synchronized (BrowserSessionManager.this) {
                        ticket.check();
                        display(null);
                        unpresent();
                    }
                    offscreen(ticket, selected);
                    ticket.check();
                } catch (BrowserException | RuntimeException failure) {
                    cancelReturn(number);
                    throw failure;
                }
            } finally {
                unlockOps();
            }
        }

        public void cancelReturn(long number) {
            synchronized (BrowserSessionManager.this) {
                if (returning == number) returning = 0;
            }
        }

        private void offscreen(Ticket ticket, Page returning) throws BrowserException {
            List<Page> restoring;
            synchronized (BrowserSessionManager.this) { restoring = new ArrayList<>(live); }
            if (returning != null) restoreOffscreen(returning, ticket, false);
            for (Page page : restoring) {
                if (page != returning && (returning != null || page.surface())) {
                    restoreOffscreen(page, ticket, returning != null);
                }
            }
            synchronized (BrowserSessionManager.this) {
                for (Page page : live) if (page.surface()) throw pageChanged();
            }
        }

        private String refusedAddress(Page page) {
            String url = page.restoreUrl();
            return blank(url) ? null : refusal(url, true);
        }

        private void restoreOffscreen(Page page, Ticket ticket, boolean background) throws BrowserException {
            synchronized (BrowserSessionManager.this) { executing = page; }
            Tab current;
            synchronized (BrowserSessionManager.this) { current = page.tab; }
            if (current == null) return;
            if (!current.surface()) {
                current.flush(ticket);
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    if (pageOf(current) != page) throw pageChanged();
                    String code = refusedAddress(page);
                    if (code == null) return;
                    if (!background) throw BrowserUrls.refused(code);
                    // A refused background document must not displace a safe live tab.
                    if (liveCount() >= liveLimit) {
                        detachRenderer(page, null);
                        page.sleepingUrl = page.title = "";
                        page.clearPending();
                        page.addressTooLong = false;
                        current.close();
                        return;
                    }
                }
            }
            replace(page, null, ticket, background);
        }

        private static boolean blank(String url) {
            return url.isEmpty() || url.equals("about:blank") || url.startsWith("about:blank#");
        }

        private void replace(Page page, SurfaceHost surface, Ticket ticket, boolean background) throws BrowserException {
            Tab old;
            synchronized (BrowserSessionManager.this) {
                if (page.tab == null) return;
                executing = page;
                old = page.tab;
            }
            String profile;
            synchronized (BrowserSessionManager.this) { profile = saved.profile(); }
            old.flush(ticket);
            String url;
            synchronized (BrowserSessionManager.this) { url = page.restoreUrl(); }
            // Chromium can redirect beyond the typed-address limit. Never load a refused URL,
            // even as a retry. A blocked background tab keeps its label with a blank renderer.
            String code = blank(url) ? null : refusal(url, true);
            if (code != null && !background) throw BrowserUrls.refused(code);
            boolean navigate = code == null && !blank(url);
            boolean reuseSlot;
            synchronized (BrowserSessionManager.this) {
                ticket.check();
                if (pageOf(old) != page || !url.equals(page.restoreUrl())) throw pageChanged();
                // In a full hybrid pool, parking the outgoing surface preserves all live
                // off-screen documents. A failed conversion can still remount its URL.
                reuseSlot = old.parked() || surface == null && old.surface() && liveCount() >= liveLimit
                        && live.stream().anyMatch(p -> !p.surface());
                if (reuseSlot) old.close();
                else opening++;
            }
            try {
                if (!reuseSlot) reserve(ticket, page, false);
                try { swap(page, surface, ticket, background, old, profile, url, navigate); }
                finally { if (!reuseSlot) unreserve(); }
            } finally {
                if (!reuseSlot) synchronized (BrowserSessionManager.this) { opening--; }
            }
        }

        private void swap(Page page, SurfaceHost surface, Ticket ticket, boolean background, Tab old,
                String profile, String url, boolean navigate) throws BrowserException {
            Tab next = surface == null ? engine.openTab(profile, old.mode(), tabListener, ticket)
                    : engine.openSurface(surface, profile, old.mode(), tabListener, ticket);
            boolean installed = false;
            try {
                // Before returning, wait for the new document. No click or stale callback can
                // transfer a different URL or the tab of a newer turn.
                if (surface == null && navigate) loadOffscreen(next, url, ticket, background);
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    if (pageOf(old) != page || !url.equals(page.restoreUrl())
                            || surface != null && (!surface.active() || viewed != page)) throw pageChanged();
                    page.install(next, navigate ? url : null);
                    installed = true;
                    changed(page, PageChange.DOCUMENT);
                }
                old.close();
                // Surface creation needs its Android view attached during the initial load.
                if (surface != null && navigate) {
                    try {
                        next.load(url, ticket);
                    } catch (BrowserException failure) {
                        // Park a failed bootstrap so the viewer can retry with the same target.
                        synchronized (BrowserSessionManager.this) {
                            if (page.tab == next && blank(next.url())) next.close();
                        }
                        throw failure;
                    }
                }
                if (surface == null) next.flush(ticket); // main-thread barrier after native teardown
            } finally {
                if (!installed) next.close();
            }
        }

        private void loadOffscreen(Tab next, String url, Ticket ticket, boolean background) throws BrowserException {
            if (!background) {
                next.load(url, ticket);
                if (blank(next.url())) {
                    throw BrowserException.failed("navigation_timeout", "The page did not load in time.");
                }
                return;
            }
            // Reserve time for teardown and the hold transition, even if the site never replies.
            long until = Math.min(ticket.deadline() - 1000, host.now() + 5000);
            try {
                next.load(url, new Ticket(ticket.began, until, ticket.stopped));
            } catch (BrowserException failure) {
                ticket.check(); // Pause, revocation and the actual return deadline still win.
                if (failure.code.equals("request_cancelled")) throw failure;
            }
        }

        public Preview preview(String id, ManagedBrowserEngine.LocalFrameListener listener) {
            synchronized (BrowserSessionManager.this) {
                if (!id.equals(task) || state != State.READY && state != State.WAITING
                        || held() || host.paused() || host.disabled()) return null;
                Page p = localPage();
                boolean sleeping = p == null || p.tab == null || p.crashed;
                if (listener != null) {
                    if (sleeping) detach(listener);
                    else display(listener, true);
                }
                return p == null ? new Preview("", 0, Mode.MOBILE, "", true)
                        : new Preview(p.label, p.document, p.mode(), BrowserUrls.origin(p.committedUrl()), sleeping);
            }
        }

        /** Called on the UI thread. A listener is valid for exactly one page and document. */
        public LocalView watch(ManagedBrowserEngine.LocalFrameListener next) {
            synchronized (BrowserSessionManager.this) {
                Page selected = localPage();
                display(returning != 0 || selected == null || selected.surface() ? null : next);
                return localView();
            }
        }

        private void display(ManagedBrowserEngine.LocalFrameListener next) {
            display(next, false);
        }

        private void display(ManagedBrowserEngine.LocalFrameListener next, boolean preview) {
            Page selected = next == null ? null : localPage();
            Tab source = selected == null ? null : selected.tab;
            // Reattaching a preview requests a repaint, even on an otherwise static page.
            if (!preview && display == next && displayedSource == source
                    && (source == null || displayedDocument == selected.document)) return;
            // A sleeping or replaced page has already lost its old renderer.
            if (displayedSource != null && displayedSource != source) displayedSource.setLocalListener(null);
            display = next;
            displayedSource = source;
            // Only the explicit viewer pins a renderer. A background preview cannot affect eviction.
            displayed = preview || source == null ? null : selected;
            BrowserSessionManager.this.notifyAll();
            if (source == null) return;
            long document = displayedDocument = selected.document;
            long revision = selected.revision;
            boolean interactive = !preview && localOwner();
            source.setLocalListener(new ManagedBrowserEngine.LocalFrameListener() {
                private boolean current() {
                    synchronized (BrowserSessionManager.this) {
                        return display == next && selected == localPage() && selected.tab == source
                                && selected.document == document
                                && (!preview || state == State.READY || state == State.WAITING)
                                && !host.paused() && !host.disabled();
                    }
                }

                @Override public void pixels(int w, int h, java.nio.ByteBuffer pixels) {
                    if (current()) next.pixels(w, h, pixels, revision);
                }

                @Override public void keyboard(ManagedBrowserEngine.TextInput mode, long focus, boolean show) {
                    if (interactive && current() && localOwner()) next.keyboard(mode, focus, show);
                }
            }, interactive);
        }

        public void detach(ManagedBrowserEngine.LocalFrameListener previous) {
            synchronized (BrowserSessionManager.this) {
                if (display == previous) display(null);
            }
        }

        /** The number of the owner's turn, for the connection that has it. */
        public long takeover(String session) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                requireViewer(session);
                return takeover;
            }
        }

        /** Stops the agent's work before the owner has confirmed. */
        public void ownerInvite(String label) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                if (state != State.READY && state != State.OWNER_TABS) throw noTask();
                if (!label.isEmpty()) page(label);
                suspend(label.isEmpty() ? null : label, false);
            }
        }

        /** The invitation was declined or has expired: the agent's work is over, nobody gained anything. */
        public void inviteEnded() throws BrowserException {
            List<Page> closed;
            synchronized (BrowserSessionManager.this) {
                if (state != State.WAITING) throw noTask();
                closed = endAgentWork();
            }
            close(closed);
        }

        /**
         * Stops every operation of the agent's and keeps new ones out, before the
         * owner's first look. Returns when nothing is in flight any more, neither a
         * call nor what one set off in a page, or fails and leaves the agent stopped.
         *
         * <p>{@code expected} and {@code token} are what the owner was shown: the
         * Space and {@link OwnerStatus#prepare}, each empty when the caller has none.
         * Neither one that is over, nor another viewer's turn, nor a page that is not
         * there stops the agent: all of that is checked first.
         */
        public Prepared ownerPrepare(String session, String label, String expected, String token, long deadline)
                throws BrowserException {
            if (session.isEmpty()) throw notInControl();
            List<Tab> stopping;
            Prepared prepared;
            synchronized (BrowserSessionManager.this) {
                requireClaimable(session);
                if (!expected.isEmpty() && !expected.equals(id())) throw noTask();
                if (!token.isEmpty() && !token.equals(prepare)) {
                    throw BrowserException.notSent("stale_input", "The browser space has changed since. Look at it again.");
                }
                if (!label.isEmpty()) page(label);
                if (state == State.READY) suspend(null, LOCAL.equals(session));
                else epoch++;
                BrowserSessionManager.this.notifyAll();
                stopping = allTabs();
                prepared = new Prepared(session, epoch);
            }
            stop(stopping);
            lockOps(Math.max(0, deadline - host.now()));
            try {
                Ticket ticket = new Ticket(prepared.epoch(), deadline, () -> false);
                for (Tab tab : stopping) {
                    ticket.check();
                    tab.drain(ticket);
                }
                if (!LOCAL.equals(session)) {
                    // A disconnected local viewer already closed its native surfaces.
                    // Do not reload an entire parked pool on the claim deadline.
                    synchronized (BrowserSessionManager.this) {
                        ticket.check();
                        for (Page page : new ArrayList<>(live)) {
                            if (page.tab.parked()) detachRenderer(page, null);
                        }
                    }
                    offscreen(ticket, null);
                }
            } finally {
                unlockOps();
            }
            return prepared;
        }

        /** Only unwind the pause we started. An existing invitation still belongs to its sender. */
        public void cancelLocalPrepare(OwnerStatus seen) {
            synchronized (BrowserSessionManager.this) {
                if (!localWait || state != State.WAITING || seen.state() != State.READY || !prepare.equals(seen.prepare())
                        || !viewer.isEmpty() || held()) return;
                localWait = false;
                epoch++;
                for (Page page : pages.values()) page.unseen = true;
                state = State.READY;
                active();
                BrowserSessionManager.this.notifyAll();
            }
        }

        private void requireClaimable(String session) throws BrowserException {
            if (host.paused()) throw paused();
            if (host.disabled()) throw unavailable(DISABLED);
            if (state == State.IDLE && this != personalSpace) throw noTask();
            if (state == State.OWNER && !session.equals(viewer)) {
                throw BrowserException.notSent("owner_control",
                        "Another viewer has control. It has to be disconnected or ended first.");
            }
        }

        /**
         * Gives one owner connection control, or gives it back after a lost
         * connection. The owner keeps this Space until explicit Return or End.
         * Process death retires every live Space and leaves the profile intact.
         *
         * <p>{@code number} names the turn from now on. Nothing may have happened
         * since {@code prepared}, so the Space is the one that was checked there.
         */
        public OwnerStatus ownerBegin(String session, String label, Prepared prepared, long number, long deadline)
                throws BrowserException {
            return beginOwner(session, label, prepared, number, deadline, false);
        }

        /** A local owner can start from idle without inventing an agent, client or return address. */
        public OwnerStatus startLocal(long number, long deadline) throws BrowserException {
            return beginOwner(LOCAL, "", null, number, deadline, true);
        }

        private OwnerStatus beginOwner(String session, String label, Prepared prepared, long number, long deadline,
                                       boolean idle) throws BrowserException {
            lockOps(Math.max(0, deadline - host.now()));
            try {
                Page before;
                Page next;
                synchronized (BrowserSessionManager.this) {
                    if (clearing) throw busy("Clearing site data.");
                    if (idle) {
                        requireAvailable();
                        if (host.paused()) throw paused();
                        if (state != State.IDLE || held()) throw notInControl();
                        lastLabel = 0;
                    } else requireClaimable(session);
                    if (!idle && (!session.equals(prepared.session()) || prepared.epoch() != epoch)) {
                        throw BrowserException.notSent("stale_input", "The browser space has changed. Try again.");
                    }
                    if (label.isEmpty()) next = localPage();
                    else next = page(label);
                    if (!held()) {
                        // Solo browsing has no agent to interrupt or resume after a restart.
                        if (!saved.used()) store(new Saved(saved.generation(), true));
                    }
                    before = viewed;
                    discardFiles(null);
                    epoch++;
                    turn++;
                    refs.clear();
                    for (Page page : pages.values()) changeOwner(page);
                    state = State.OWNER;
                    syncPreviewTask();
                    // Even a navigation queued in an earlier Activity must fail on a later turn.
                    viewer = LOCAL.equals(session) ? localSession(number) : session;
                    if (localOwner()) display(null);
                    takeover = number;
                    prepare = token();
                    lastInput = 0;
                    viewed = next;
                    if (next != null) used(next);
                    frame = null;
                    BrowserSessionManager.this.notifyAll();
                }
                // Bind consent to the selected origin before any restore or redirect.
                // A network failure must never turn a valid claim into an invitation abort.
                OwnerStatus claimed = ownerStatus();
                showSelection(before, next);
                return claimed;
            } finally {
                unlockOps();
            }
        }

        public ViewerUpdate viewerUpdate(String session, long after, long deadline) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                OwnerFrame latest = ownerFrame(session, after, deadline);
                checkTitles();
                String notice = downloadNotice;
                downloadNotice = null;
                return new ViewerUpdate(latest, viewed == null ? "" : viewed.label,
                        viewed == null ? "" : BrowserUrls.origin(viewed.committedUrl()), tabsVersion, pages.size(),
                        viewed != null && viewed.wakeFailed, choice == null ? null : choice.prompt,
                        dialog == null ? null : dialog.id, dialog == null ? 0 : dialog.document,
                        audio != null, audio == null ? null : audio.drain(), notice);
            }
        }

        /** The newest picture after {@code after}, or null when none came before the deadline. */
        public OwnerFrame ownerFrame(String session, long after, long deadline) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                while (true) {
                    requireViewer(session);
                    if (frame != null && frame.id() > after) return frame;
                    long left = deadline - host.now();
                    if (left <= 0) return null;
                    pause(left);
                }
            }
        }

        /**
         * Delivers one input of the owner's to the page and document it was meant
         * for. {@code number} has to grow with every input of a connection.
         */
        public void ownerInput(String session, String label, long document, long number, OwnerInput input, long deadline)
                throws BrowserException {
            ownerInput(session, label, document, number, input, deadline, () -> true);
        }

        public void ownerInput(String session, String label, long document, long number, OwnerInput input, long deadline,
                               BooleanSupplier active) throws BrowserException {
            if (input.text() != null && input.text().length() > MAX_TEXT) {
                throw BrowserException.notSent("invalid_args", "The text is too long.");
            }
            owner(session, deadline, ticket -> {
                final Page page;
                synchronized (BrowserSessionManager.this) {
                    requireViewer(session);
                    if (number <= lastInput) throw BrowserException.notSent("stale_input", "Already used.");
                    lastInput = number;
                    // A popup that closed itself before the viewer saw the next frame is stale, not fatal.
                    page = pages.get(label);
                    if (page == null) {
                        throw BrowserException.notSent("stale_input", "The page has changed; look at it again.");
                    }
                    Guard current = () -> {
                        requireViewer(session);
                        // A remote editor can retain focus across an address change. Local
                        // input also requires the exact document presented on the phone.
                        boolean stale = input.pointed() ? document != page.document
                                : document < page.loaded || document > page.document;
                        if (page != viewed || stale || !active.getAsBoolean()
                                || localOwner() && (presentation == null || presentation.document() != document
                                || page.surface() || !presentation.host().active() || !accepts(presentation, false))) {
                            throw BrowserException.notSent("stale_input", "The page has changed; look at it again.");
                        }
                    };
                    current.check();
                    ticket.guard = current;
                }
                try {
                    ensureAwake(page, null, ticket);
                    ticket.stillBound();
                    page.tab.input(input, ticket);
                } catch (BrowserException e) {
                    if (e.outcome == BrowserException.Outcome.NOT_SENT
                            && ("page_not_found".equals(e.code) || "page_closed".equals(e.code))) {
                        throw BrowserException.notSent("stale_input", "The page has changed; look at it again.");
                    }
                    throw e;
                }
                return null;
            });
        }

        /** Shows the owner another tab of the Space. */
        public OwnerStatus ownerSelect(String session, String label, long deadline) throws BrowserException {
            return owner(session, deadline, ticket -> {
                Page before;
                Page next;
                synchronized (BrowserSessionManager.this) {
                    requireViewer(session);
                    next = page(label);
                }
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    if (page(label) != next) throw pageChanged();
                    before = viewed;
                    if (before != next) {
                        clearViewerControls();
                        unpresent();
                    }
                    viewed = next;
                    used(next);
                    frame = null;
                }
                showSelection(before, next);
                return ownerStatus();
            });
        }

        /** Addresses supplied by the caller, before any redirects. */
        public void checkAddress(String url) throws BrowserException {
            BrowserUrls.requireOpenable(url, host::isOwnHost);
        }

        /** Opens a tab that is the owner's: no agent can close it. */
        public OwnerStatus ownerOpen(String session, String url, Mode mode, long deadline) throws BrowserException {
            checkAddress(url);
            return openOwnerTab(session, url, mode, null, deadline);
        }

        public OwnerStatus localBlank(long number, SurfaceHost host, long deadline) throws BrowserException {
            return openOwnerTab(localSession(number), null, Mode.MOBILE, host, deadline);
        }

        private OwnerStatus openOwnerTab(String session, String url, Mode mode, SurfaceHost surface, long deadline)
                throws BrowserException {
            return owner(session, deadline, ticket -> {
                String profile;
                synchronized (BrowserSessionManager.this) {
                    requireViewer(session);
                    if (totalTabs() >= MAX_TABS) throw tabLimit();
                    opening++;
                    profile = saved.profile();
                }
                Page before;
                Page page = null;
                Tab tab = null;
                try {
                    startProfile(profile, ticket);
                    reserve(ticket, null, false);
                    boolean slotReserved = true;
                    try {
                        tab = surface == null ? engine.openTab(profile, mode, tabListener, ticket)
                                : engine.openSurface(surface, profile, mode, tabListener, ticket);
                        synchronized (BrowserSessionManager.this) {
                            if (ticket.began != epoch || surface != null && !surface.active()) throw interrupted();
                            // In one step: a window a site opens in between would take the place that was kept.
                            opening--;
                            page = add(tab, OpenedBy.OWNER, null);
                            reserved--;
                            slotReserved = false;
                            before = viewed;
                            unpresent();
                            clearViewerControls();
                        executing = viewed = page;
                            frame = null;
                        }
                    } finally { if (slotReserved) unreserve(); }
                } catch (BrowserException | RuntimeException e) {
                    synchronized (BrowserSessionManager.this) {
                        if (page == null) opening--;
                    }
                    if (tab != null) tab.close();
                    throw e;
                }
                show(before, page);
                if (url != null) tab.load(url, ticket);
                return ownerStatus();
            });
        }

        public OwnerStatus ownerGoTo(String session, String label, String url, long deadline) throws BrowserException {
            BrowserUrls.requireOpenable(url, host::isOwnHost);
            return ownerNavigate(session, label, deadline, url, (page, ticket) -> {
                page.tab.load(url, ticket);
                return null;
            });
        }

        public OwnerStatus ownerBack(String session, String label, long deadline) throws BrowserException {
            return ownerNavigate(session, label, deadline, (page, ticket) -> {
                page.tab.back(ticket);
                return null;
            });
        }

        public OwnerStatus localForward(long number, String label, long deadline) throws BrowserException {
            return ownerNavigate(localSession(number), label, deadline, (page, ticket) -> {
                page.tab.forward(ticket);
                return null;
            });
        }

        public OwnerStatus ownerReload(String session, String label, long deadline) throws BrowserException {
            return owner(session, deadline, ticket -> {
                Page page;
                boolean retry;
                synchronized (BrowserSessionManager.this) {
                    page = page(label);
                    retry = page.tab == null && page == viewed && !localOwner();
                }
                if (retry) {
                    showSelection(null, page);
                    return ownerStatus();
                }
                ensureAwake(page, null, ticket);
                invalidateBeforeNavigation(page);
                page.tab.reload(ticket);
                return ownerStatus();
            });
        }

        public OwnerStatus ownerResize(String session, String label, Mode mode, long deadline) throws BrowserException {
            return ownerNavigate(session, label, deadline, (page, ticket) -> {
                page.tab.resize(mode, ticket);
                return null;
            });
        }

        private OwnerStatus ownerNavigate(String session, String label, long deadline, PageWork<Void> work)
                throws BrowserException {
            return ownerNavigate(session, label, deadline, null, work);
        }

        private OwnerStatus ownerNavigate(String session, String label, long deadline, String destination,
                                          PageWork<Void> work) throws BrowserException {
            return owner(session, deadline, ticket -> {
                Page page;
                synchronized (BrowserSessionManager.this) {
                    requireViewer(session);
                    page = page(label);
                }
                ensureAwake(page, null, ticket, destination);
                invalidateBeforeNavigation(page);
                work.run(page, ticket);
                return ownerStatus();
            });
        }

        /** Closes any tab. */
        public OwnerStatus ownerClose(String session, String label, long deadline) throws BrowserException {
            return owner(session, deadline, ticket -> {
                Page page;
                Page next = null;
                synchronized (BrowserSessionManager.this) {
                    requireViewer(session);
                    page = page(label);
                    boolean shown = page == viewed;
                    forget(page);
                    if (shown && !pages.isEmpty()) {
                        next = page.opener == null ? null : pages.get(page.opener);
                        if (next == null) next = preferredPage();
                        viewed = next;
                        if (next != null) used(next);
                    }
                }
                if (page.tab != null) page.tab.close();
                if (next != null) showSelection(null, next);
                return ownerStatus();
            });
        }

        /** The owner's connection is gone. Nobody controls this Space until the owner comes back or ends the Space. */
        public void ownerDisconnect(String session) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                requireViewer(session);
                freezeOwner();
            }
        }

        /**
         * Gives the Space back to the client it was taken from, which has to look
         * before it acts. {@code number} is the turn's, or 0 for whatever turn the
         * connection has.
         */
        public OwnerStatus ownerReturn(String session, String label, long number, long deadline) throws BrowserException {
            lockOps(Math.max(0, deadline - host.now()));
            try {
                Page shown, page;
                Ticket ticket;
                synchronized (BrowserSessionManager.this) {
                    requireTurn(session, number);
                    if (task == null || taskClient.isEmpty()) {
                        throw BrowserException.notSent("no_agent", "The client's Space has ended; it cannot be returned.");
                    }
                    page = page(label);
                    if (localOwner() && page != viewed) throw pageChanged();
                    ticket = new Ticket(epoch, deadline, () -> false);
                }
                // A remote owner can explicitly return a failed or still sleeping
                // page. Its next agent observation still has to pass the wake policy.
                if (localOwner()) ensureAwake(page, null, ticket);
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    requireTurn(session, number);
                    if (task == null || page(label) != page || localOwner() && page != viewed) throw pageChanged();
                    for (Page each : live) {
                        if (each.surface()) throw pageChanged();
                        // A redirect or a popup can land between preparation and releasing the hold.
                        if (localOwner()) {
                            String code = refusedAddress(each);
                            if (code != null) throw BrowserUrls.refused(code);
                        }
                    }

                    epoch++;
                    refs.clear();
                    for (Page each : pages.values()) {
                        changeOwner(each);
                        each.unseen = true;
                    }
                    shown = viewed;
                    viewed = null;
                    leaveOwner();
                    state = State.READY;
                    active();
                    returnedPage = page.label;
                    watched = page;
                    BrowserSessionManager.this.notifyAll();
                }
                show(shown, null);
                return ownerStatus();
            } finally {
                if (session.equals(localSession(number))) cancelReturn(number);
                unlockOps();
            }
        }

        /** A watch sheet can end only the exact unclaimed Space it displayed. */
        public OwnerStatus endWatching(OwnerStatus seen) throws BrowserException {
            List<Page> closed;
            synchronized (BrowserSessionManager.this) {
                if (state != seen.state() || (state != State.READY && state != State.WAITING) || held()
                        || !seen.task().equals(task) || !seen.prepare().equals(prepare)) throw notInControl();
                epoch++;
                closed = new ArrayList<>(pages.values());
                finish();
            }
            close(closed);
            return ownerStatus();
        }

        /** End only this turn, or recover locally without a viewer. Never resume the old Space. */
        public OwnerStatus ownerEnd(String session, long number) throws BrowserException {
            List<Page> closed;
            synchronized (BrowserSessionManager.this) {
                if (!session.isEmpty()) requireTurn(session, number);

                epoch++;
                closed = new ArrayList<>(pages.values());
                finish();
            }
            close(closed);
            return ownerStatus();
        }

        /** Switch to a fresh profile and discard the previous site data. */
        public OwnerStatus clearProfile() throws BrowserException {
            String old;
            synchronized (BrowserSessionManager.this) {
                if (state != State.IDLE || !spaces.isEmpty() || personalSpace.state != State.IDLE) throw busy("End the browser spaces first.");
                old = saved.profile();
                // A new name, not the old one emptied: the engine keeps files of a
                // profile it has used open for as long as it runs.
                store(new Saved(saved.generation() + 1, false));
            }
            poolLock.lock();
            try { engine.deleteProfile(old); }
            finally { poolLock.unlock(); }
            return ownerStatus();
        }

        // ---- What ends a turn from outside ----------------------------------------------------

        /**
         * Pause, a revocation or the end of the service: whatever is in flight is
         * over, in the pages too, and an owner's connection has to be made again.
         * Does not block.
         */
        public void freeze() {
            List<Tab> stopping;
            synchronized (BrowserSessionManager.this) {
                epoch++;
                discardFiles(null);
                if (state == State.OWNER) freezeOwner();
                BrowserSessionManager.this.notifyAll();
                stopping = allTabs();
            }
            stop(stopping);
        }

        /** Ends what the agent is just doing, not its Space. An owner's connection is left alone. Does not block. */
        public void interruptAgent() {
            List<Tab> stopping;
            synchronized (BrowserSessionManager.this) {
                if (state != State.READY) return;
                epoch++;
                BrowserSessionManager.this.notifyAll();
                stopping = allTabs();
            }
            stop(stopping);
        }

        /** DroidPod stops, and with it what an agent was doing. What the owner has open stays as long as the app runs. */
        public void stopped() {
            freeze();
            List<Page> closed;
            synchronized (BrowserSessionManager.this) {
                if (state != State.READY && state != State.WAITING) return;
                closed = endAgentWork();
            }
            close(closed);
        }

        // ---- Shared by both sides ----------------------------------------------------------------

        private <T> T agent(Call call, Work<T> work) throws BrowserException {
            Ticket ticket;
            synchronized (BrowserSessionManager.this) {
                requireTask(call);
                ticket = new Ticket(epoch, call.deadline(), call.stopped());
            }
            lockOps(0);
            try {
                ticket.check();
                return finished(ticket, work);
            } finally {
                unlockOps();
            }
        }

        private <T> T owner(String session, long deadline, Work<T> work) throws BrowserException {
            Ticket ticket;
            synchronized (BrowserSessionManager.this) {
                requireViewer(session);
                if (returning != 0) throw notInControl();
                ticket = new Ticket(epoch, deadline, () -> false);
            }
            lockOps(Math.max(0, deadline - host.now()));
            try {
                ticket.check();
                synchronized (BrowserSessionManager.this) {
                    if (returning != 0) throw notInControl();
                }
                return finished(ticket, work);
            } finally {
                unlockOps();
            }
        }

        /** Hands over a result only if the caller may still have it, and never calls a sent input unsent. */
        private <T> T finished(Ticket ticket, Work<T> work) throws BrowserException {
            try {
                T result = work.run(ticket);
                ticket.stillWanted();
                return result;
            } catch (BrowserException e) {
                if (!ticket.committed || e.outcome == BrowserException.Outcome.UNKNOWN) throw e;
                throw BrowserException.unknown(e.code, "The input may have reached the page. Look before trying again.");
            }
        }

        private <T> T onPage(Call call, String label, PageWork<T> work) throws BrowserException {
            return usePage(call, label, Access.READ, null, work);
        }

        /** Anything that changes a page: not before the agent has seen what the owner left. */
        private <T> T act(Call call, String label, PageWork<T> work) throws BrowserException {
            return usePage(call, label, Access.INPUT, null, work);
        }

        private enum Access { READ, INPUT, GOTO }

        private <T> T usePage(Call call, String label, Access access, String destination, PageWork<T> work)
                throws BrowserException {
            return agent(call, ticket -> {
                Page page;
                synchronized (BrowserSessionManager.this) {
                    page = page(label);
                    if (access == Access.READ && page.crashed) throw crashed();
                    // A sleeping tab can be replaced without loading what the owner left.
                    // DevTools still requires a snapshot, even for Page.navigate.
                    if (access != Access.READ && page.unseen && !page.crashed
                            && !(access == Access.GOTO && page.tab == null)) throw snapshotRequired();
                    if (!page.agentUsed) {
                        page.agentUsed = true;
                        invalidateTabs();
                    }
                }
                ensureAwake(page, null, ticket, destination);
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    if (pages.get(label) != page) throw pageChanged();
                    if (watched != page) {
                        watched = page;
                        host.watchChanged();
                    }
                }
                return work.run(page, ticket);
            });
        }

        private Receipt input(Call call, String label, PageWork<Boolean> work, boolean mayOpen) throws BrowserException {
            return act(call, label, (page, ticket) -> {
                int before;
                int blocked;
                synchronized (BrowserSessionManager.this) {
                    if (page.crashed) throw crashed();
                    before = lastLabel;
                    blocked = totalBlockedPopups;
                }
                boolean moved = work.run(page, ticket);
                long until = Math.min(host.now() + POPUP_MS, ticket.deadline());
                synchronized (BrowserSessionManager.this) {
                    while (true) {
                        List<TabInfo> popups = new ArrayList<>();
                        for (Page each : pages.values()) {
                            if (number(each.label) > before && page.label.equals(each.opener)) popups.add(each.info());
                        }
                        int refused = totalBlockedPopups - blocked;
                        long left = until - host.now();
                        if (!mayOpen || left <= 0) {
                            return new Receipt(popups, Math.max(0, refused), moved);
                        }
                        pause(left);
                        ticket.stillWanted();
                    }
                }
            });
        }

        /**
         * The one element a target names, as it was seen. The engine checks that it
         * still is; the operation is bound to the document it is in.
         */
        private Node resolve(Page page, Target target, Ticket ticket) throws BrowserException {
            if (target.ref() != null) {
                synchronized (BrowserSessionManager.this) {
                    Ref ref = refs.get(refNumber(target.ref()));
                    if (ref == null || ref.page != page || ref.document != page.document
                            || ref.snapshot != page.snapshot) {
                        throw staleRef("This reference is not from the page's newest snapshot. Take a new one.");
                    }
                    // The page may show another document before the input goes out.
                    ticket.bind(page, ref.document);
                    return ref.node;
                }
            }
            long document = document(page);
            ticket.bind(page, document);
            List<Node> found = page.tab.find(locator(target), MAX_RIVALS, ticket);
            if (found.isEmpty()) throw BrowserException.notSent("no_match", "No visible element matches.");
            if (found.size() > 1) {
                throw BrowserException.notSent("ambiguous_selector", found.size() == MAX_RIVALS
                        ? "At least " + MAX_RIVALS + " elements match. Name one of them."
                        : found.size() + " elements match. Name one of them.");
            }
            if (document(page) != document) throw pageChanged();
            return found.get(0);
        }

        private static Locator locator(Target target) {
            return new Locator(target.role(), target.name(), target.css());
        }

        private List<SeenNode> remember(Page page, List<Node> nodes) {
            List<SeenNode> out = new ArrayList<>(nodes.size());
            for (Node node : nodes) {
                String name = null;
                if (node.handle() != null) {
                    refs.put(++lastRef, new Ref(page, page.document, page.snapshot, node));
                    name = "@" + lastRef;
                }
                out.add(new SeenNode(node.role(), node.name(), name, node.checked(), node.disabled(), node.href(), node.value()));
            }
            // Only find() can add up to this many; the oldest go first.
            Iterator<Integer> oldest = refs.keySet().iterator();
            for (int over = refs.size() - MAX_REFS; over > 0; over--) {
                oldest.next();
                oldest.remove();
            }
            return out;
        }

        private static int refNumber(String ref) throws BrowserException {
            try {
                if (ref.matches("@[1-9][0-9]{0,15}")) {
                    return Integer.parseInt(ref.substring(1));
                }
            } catch (NumberFormatException ignored) {
            }
            throw BrowserException.notSent("invalid_args", "A reference looks like @21.");
        }

        // Switching the active profile and deleting its predecessor share the
        // pool lock with eviction. Never hold it over a navigation or a DOM call.
        private void startProfile(String profile, Ticket ticket) throws BrowserException {
            try {
                if (!poolLock.tryLock(Math.max(0, ticket.deadline() - host.now()), TimeUnit.MILLISECONDS))
                    throw busy("The browser profile is in use.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw interrupted();
            }
            try {
                ticket.check();
                engine.start(profile, this::refusal, ticket);
            } finally {
                poolLock.unlock();
            }
        }

        private String refusal(String url, boolean document) {
            return BrowserUrls.refusal(url, document, host::isOwnHost);
        }

        private void unlockOps() {
            synchronized (BrowserSessionManager.this) {
                executing = null;
                BrowserSessionManager.this.notifyAll();
                spaceOps.unlock();
            }
            resumeTrim();
        }

        private void lockOps(long waitMs) throws BrowserException {
            try {
                if (waitMs <= 0) {
                    synchronized (BrowserSessionManager.this) {
                        if (spaceOps.tryLock()) return;
                        // A memory callback is not another agent operation.
                        if (trimming) waitMs = 3100;
                    }
                }
                if (waitMs > 0 && spaceOps.tryLock(waitMs, TimeUnit.MILLISECONDS)) return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw busy("Another browser call is still running.");
        }

        /** Waits, or until something about the Space changes. */
        private void pause(long ms) throws BrowserException {
            synchronized (BrowserSessionManager.this) {
                try {
                    BrowserSessionManager.this.wait(Math.max(1, ms));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw interrupted();
                }
            }
        }

        private long document(Page page) {
            synchronized (BrowserSessionManager.this) {
                return page.document;
            }
        }

        private void invalidateBeforeNavigation(Page page) {
            synchronized (BrowserSessionManager.this) {
                changed(page, PageChange.VIEWPORT);
            }
        }

        // ---- Renderer lifetime ---------------------------------------------------------------

        private void used(Page page) {
            recent.remove(page.lastUsed);
            recent.put(page.lastUsed = ++sequence, page);
        }

        private void dropHistory(Page page) {
            if (histories.remove(page)) historyBytes -= page.navState.length;
            page.navState = null;
        }

        /** Distance to this opener, bounded even if a malformed chain contains a cycle. */
        private int openerDistance(Page candidate, Page current) {
            for (int depth = 0; current != null && depth < pages.size(); depth++) {
                if (candidate == current) return depth;
                current = pages.get(current.opener);
            }
            return Integer.MAX_VALUE;
        }

        /** Prefer LRU outside every chain. Only a renderer allocation may fall back
         * to the opener furthest from its nearest protected descendant. */
        private Page sleepVictim(Page keep, boolean trim) {
            Page lru = null, ancestor = null;
            int furthest = 0;
            for (BrowserSpace space : all()) for (Page candidate : space.live) {
                Page selected = space.localPage();
                if (candidate == keep || candidate == space.executing || candidate == space.displayed
                        || candidate == space.viewed && (space.presentation != null
                        || space.state == State.OWNER && !space.localOwner())
                        || candidate == selected && trim) continue;
                if (space.downloads.values().stream().anyMatch(item -> item.source == candidate.tab)) continue;
                int distance = Math.min(Math.min(space.openerDistance(candidate, space == this ? keep : null),
                        space.openerDistance(candidate, space.executing)), Math.min(space.openerDistance(candidate, selected),
                        space.openerDistance(candidate, space.displayed)));
                if (distance == Integer.MAX_VALUE) {
                    if (lru == null || lru.space == this && space != this
                            || (lru.space == this) == (space == this) && candidate.lastUsed < lru.lastUsed) lru = candidate;
                } else if (!trim && (ancestor == null || distance > furthest
                        || distance == furthest && candidate.lastUsed < ancestor.lastUsed)) {
                    ancestor = candidate;
                    furthest = distance;
                }
            }
            return lru != null ? lru : ancestor;
        }

        // Reserve a slot across renderer creation and restoration, without keeping
        // the pool lock over a page load. Engine popup callbacks must never wait.
        private void reserve(Ticket ticket, Page keep, boolean popup) throws BrowserException {
            long until = Math.min(ticket.deadline(), host.now() + 2000);
            while (true) {
                try {
                    if (popup ? !poolLock.tryLock() : !poolLock.tryLock(Math.max(0, until - host.now()), TimeUnit.MILLISECONDS))
                        throw busy("All browser renderers are in use.");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw interrupted();
                }
                try {
                    if (sleepExcessTabs(liveLimit - 1, ticket, keep, false)) {
                        synchronized (BrowserSessionManager.this) { reserved++; }
                        return;
                    }
                } finally { poolLock.unlock(); }
                synchronized (BrowserSessionManager.this) {
                    long left = until - host.now();
                    if (popup || left <= 0) throw busy("All browser renderers are in use.");
                    if (liveCount() >= liveLimit && sleepVictim(keep, false) == null) pause(left);
                    if (host.now() >= until && liveCount() >= liveLimit) throw busy("All browser renderers are in use.");
                }
            }
        }

        private void unreserve() {
            synchronized (BrowserSessionManager.this) { reserved--; BrowserSessionManager.this.notifyAll(); }
        }

        /** Capture on the engine thread without holding the monitor. A popup can
         * arrive during a call, so recheck both the victim and document before detaching. */
        private boolean sleepExcessTabs(int target, Ticket ticket, Page keep, boolean trim) throws BrowserException {
            while (true) {
                Page victim;
                Tab old;
                long document;
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    if (liveCount() <= target) return true;
                    victim = sleepVictim(keep, trim);
                    if (victim == null) return false;
                    old = victim.tab;
                    document = victim.document;
                }
                byte[] history;
                try {
                    old.flush(ticket);
                    history = old.parked() ? null : old.serializeNavigationState(ticket);
                } catch (BrowserException failure) {
                    if (!failure.code.equals("page_closed")) throw failure;
                    // Chromium may close a site window before delivering onClosed.
                    // Its late callback is harmless once the tab has been forgotten.
                    victim.space.tabListener.onClosed(old);
                    old.close();
                    continue;
                }
                synchronized (BrowserSessionManager.this) {
                    ticket.check();
                    if (liveCount() <= target) return true;
                    if (victim.space.pageOf(old) != victim || victim.document != document || sleepVictim(keep, trim) != victim) continue;
                    if (old.closed() && !old.parked()) {
                        victim.space.forget(victim);
                        continue;
                    }
                    victim.space.detachRenderer(victim, history);
                }
                old.close();
            }
        }

        /** Keep only checked, bounded restore metadata. The caller holds the monitor. */
        private void detachRenderer(Page victim, byte[] history) {
            Tab old = victim.tab;
            victim.sleepingUrl = victim.committedUrl();
            victim.title = victim.title();
            victim.mode = old.mode();
            live.remove(victim);
            victim.tab = null;
            // Check the saved address itself, including any uncommitted restore
            // target. Never truncate a long redirect into another destination.
            victim.addressTooLong = victim.restoreUrl().length() > BrowserUrls.MAX_LENGTH;
            if (victim.addressTooLong) victim.sleepingUrl = "";
            if (victim.addressTooLong || !victim.sleepingUrl.isEmpty()) victim.clearPending();
            if (!victim.sleepingUrl.isEmpty() && victim.sleepingUrl.equals(old.url())
                    && history != null && history.length > 0
                    && history.length <= Math.min(MAX_NAV_STATE, historyLimit)) {
                while (historyBytes + history.length > historyLimit) dropHistory(histories.iterator().next());
                victim.navState = history;
                histories.add(victim);
                historyBytes += history.length;
            }
            invalidateTabs();
            changed(victim, PageChange.DOCUMENT);
        }

        /** Called off the UI thread. Coalesce pressure while busy or paused. */
        public void trimMemory() {
            synchronized (BrowserSessionManager.this) { trimPending = true; }
            tryTrim();
        }

        public void resumeTrim() {
            synchronized (BrowserSessionManager.this) {
                if (!trimPending || host.paused() || spaceOps.isLocked()) return;
            }
            host.background(this::tryTrim);
        }

        private void tryTrim() {
            Ticket ticket;
            synchronized (BrowserSessionManager.this) {
                if (!trimPending || host.paused() || spaceOps.isHeldByCurrentThread() || !spaceOps.tryLock()) return;
                trimPending = false;
                trimming = true;
                ticket = new Ticket(epoch, host.now() + 3000, () -> false);
            }
            try {
                poolLock.lock();
                try { sleepExcessTabs(1, ticket, null, true); } finally { poolLock.unlock(); }
            } catch (BrowserException ignored) {
                // A pinned opener chain may require more than one live tab.
                synchronized (BrowserSessionManager.this) { if (host.paused()) trimPending = true; }
            } finally {
                synchronized (BrowserSessionManager.this) {
                    trimming = false;
                    spaceOps.unlock();
                }
                resumeTrim();
            }
        }

        private void ensureAwake(Page page, SurfaceHost surface, Ticket ticket) throws BrowserException {
            ensureAwake(page, surface, ticket, null);
        }

        /** An explicit navigation needs a renderer, never a visit to the previous address. */
        private void ensureAwake(Page page, SurfaceHost surface, Ticket ticket, String destination) throws BrowserException {
            String url, profile;
            Mode mode;
            byte[] history;
            synchronized (BrowserSessionManager.this) {
                ticket.check();
                if (page(page.label) != page) throw pageChanged();
                executing = page;
                if (page.tab != null) {
                    used(page);
                    return;
                }
                if (destination == null && page.addressTooLong) throw BrowserUrls.refused("invalid_url");
                url = destination == null ? page.restoreUrl() : "";
                mode = page.mode;
                profile = saved.profile();
                history = page.navState;
                opening++;
                if (surface == null) {
                    ticket = new Ticket(ticket.began, Math.min(ticket.deadline(), host.now() + WAKE_MS), ticket.stopped);
                }
            }
            Tab next = null;
            boolean installed = false;
            try {
                String code = blank(url) ? null : refusal(url, true);
                if (code != null) throw BrowserUrls.refused(code);
                reserve(ticket, page, false);
                boolean slotReserved = true;
                try {
                    next = surface == null ? engine.openTab(profile, mode, tabListener, ticket)
                            : engine.openSurface(surface, profile, mode, tabListener, ticket);
                    if (!blank(url)) {
                        code = refusal(url, true);
                        if (code != null) throw BrowserUrls.refused(code);
                        if (history == null || !next.restoreNavigationState(history, url, ticket)) {
                            ticket.check();
                            if (surface == null) loadOffscreen(next, url, ticket, false);
                            else next.load(url, ticket);
                        }
                    } else if (surface == null && destination == null) {
                        next.ensureOffscreenFrame(ticket);
                    }
                    synchronized (BrowserSessionManager.this) {
                        ticket.check();
                        if (page(page.label) != page || surface != null && (!surface.active() || viewed != page)) {
                            throw pageChanged();
                        }
                        page.install(next, destination != null ? destination : url);
                        page.addressTooLong = page.wakeFailed = false;
                        invalidateTabs();
                        page.title = "";
                        dropHistory(page);
                        live.add(page);
                        reserved--;
                        slotReserved = false;
                        used(page);
                        changed(page, PageChange.DOCUMENT);
                        installed = true;
                    }
                } finally { if (slotReserved) unreserve(); }
            } finally {
                synchronized (BrowserSessionManager.this) { opening--; }
                if (!installed && next != null) next.close();
            }
        }

        private boolean blockPopup(Tab opener) {
            if (opener.surface() && host.now() >= nextPopupHint) {
                nextPopupHint = host.now() + POPUP_WINDOW_MS;
                opener.tabLimit();
            }
            blockedPopups++;
            totalBlockedPopups++;
            BrowserSessionManager.this.notifyAll();
            return false;
        }

        private boolean addPopup(Tab opener, Tab popup, String target, boolean gesture) {
            Page switchedFrom = null, switchedTo = null;
            Page from;
            Ticket ticket;
            synchronized (BrowserSessionManager.this) {
                from = pageOf(opener);
                if (from == null || host.paused() || host.disabled()
                        || popup.surface() && (!localOwner() || opener.parked())) return false;
                long now = host.now();
                while (!from.popups.isEmpty() && now - from.popups.peekFirst() >= POPUP_WINDOW_MS) {
                    from.popups.removeFirst();
                }
                if (totalTabs() >= MAX_TABS || from.popups.size() >= MAX_POPUPS_PER_BURST
                        || !gesture && (from.automaticChildren >= MAX_AUTO_PER_OPENER
                        || automaticPopups >= MAX_AUTO_POPUPS)) return blockPopup(opener);
                from.popups.addLast(now);
                ticket = new Ticket(epoch, now + 1000, () -> false);
                // Reserve both the popup and any renderer already being opened.
                opening++;
            }
            try {
                // The callback already runs on the engine thread. Never wait for spaceOps here.
                reserve(ticket, from, true);
                boolean slotReserved = true;
                try {
                    synchronized (BrowserSessionManager.this) {
                        ticket.check();
                        if (pageOf(opener) != from || liveCount() > liveLimit
                                || !gesture && (from.automaticChildren >= MAX_AUTO_PER_OPENER
                                || automaticPopups >= MAX_AUTO_POPUPS)) return blockPopup(opener);
                        Page child = add(popup, OpenedBy.SITE, from.label);
                        reserved--;
                        slotReserved = false;
                        if (!gesture) {
                            child.automatic = true;
                            from.automaticChildren++;
                            automaticPopups++;
                        }
                        if (target != null && !blank(target) && blank(popup.url())) child.requestedPopupUrl = target;
                        child.agentUsed = from.agentUsed;
                        child.ownerTab = localOwner() && popup.surface();
                        if (viewed == from && (localOwner() || state == State.OWNER && gesture)) {
                            if (localOwner()) {
                                unpresent();
                                viewed = child;
                                used(child);
                                host.watchChanged();
                            } else {
                                // A user-initiated popup (such as OAuth) takes the remote viewer;
                                // automatic background popups stay in the tab list.
                                switchedFrom = from;
                                switchedTo = child;
                                clearViewerControls();
                                viewed = child;
                                used(child);
                                frame = null;
                            }
                        }
                        if (newPages.size() == SUMMARY_TABS) newPages.remove(0);
                        newPages.add(child.label);
                        BrowserSessionManager.this.notifyAll();
                    }
                } finally { if (slotReserved) unreserve(); }
            } catch (BrowserException interrupted) {
                synchronized (BrowserSessionManager.this) { return ticket.began == epoch && blockPopup(opener); }
            } finally {
                synchronized (BrowserSessionManager.this) { opening--; }
            }
            if (switchedFrom != null) show(switchedFrom, switchedTo);
            return true;
        }

        // ---- With the monitor held ---------------------------------------------------------------

        private Page add(Tab tab, OpenedBy openedBy, String opener) {
            Page page = new Page("p" + ++lastLabel, openedBy, opener, tab, ++lastDocument);
            page.space = this;
            pages.put(page.label, page);
            live.add(page);
            used(page);
            invalidateTabs();
            return page;
        }

        private static int number(String label) {
            return Integer.parseInt(label.substring(1));
        }

        private Page pageOf(Tab tab) {
            for (Page page : live) {
                if (page.tab == tab) return page;
            }
            return null;
        }

        private Page page(String label) throws BrowserException {
            Page page = pages.get(label);
            if (page == null) throw BrowserException.notSent("page_not_found", "There is no such page in this Space.");
            return page;
        }

        private Page preferredPage() {
            Page newest = null;
            for (Page p : live) {
                if (newest == null || p.lastUsed > newest.lastUsed) newest = p;
            }
            return newest != null || recent.isEmpty() ? newest : recent.lastEntry().getValue();
        }

        private void changeOwner(Page page) {
            invalidate(page);
            page.loaded = page.document;
        }

        private void changed(Page page, PageChange change) {
            if (change == PageChange.DOCUMENT) discardFiles(page);
            invalidate(page);
            page.revision = page.document;
            if (change != PageChange.ADDRESS) page.content = page.loaded = page.document;
        }

        private void invalidate(Page page) {
            if (page == viewed) clearViewerControls();
            page.document = ++lastDocument;
            page.crashed = false;
            refs.values().removeIf(ref -> ref.page == page);
            if (page == viewed) frame = null;
            if (page == watched || page == viewed) host.watchChanged();
        }

        private List<Tab> allTabs() {
            List<Tab> out = new ArrayList<>(live.size());
            for (Page page : live) out.add(page.tab);
            return out;
        }

        /** The owner's connection has no control from here on. */
        private void leaveOwner() {
            discardFiles(null);
            returning = 0;
            if (localOwner()) display(null);
            unpresent();
            viewer = "";
            takeover = 0;
            frame = null;
            prepare = token();
        }

        private void forget(Page page) {
            if (!pages.remove(page.label, page)) return;
            discardFiles(page);
            if (page == viewed) unpresent();
            if (page.automatic) {
                automaticPopups--;
                Page parent = pages.get(page.opener);
                if (parent != null) parent.automaticChildren--;
            }
            live.remove(page);
            recent.remove(page.lastUsed);
            dropHistory(page);
            invalidateTabs();
            if (watched == page || viewed == page) host.watchChanged();
            if (watched == page) watched = recent.isEmpty() ? null : recent.lastEntry().getValue();
            newPages.remove(page.label);
            refs.values().removeIf(ref -> ref.page == page);
            if (page == viewed) {
                viewed = null;
                frame = null;
            }
            if (page.label.equals(returnedPage)) returnedPage = null;
            if (pages.isEmpty() && (state == State.OWNER_TABS || solo() || localOwner() && taskClient.isEmpty())) finish();
            BrowserSessionManager.this.notifyAll();
        }

        private void suspend(String label, boolean local) {
            discardFiles(null);
            epoch++;
            refs.clear();
            state = State.WAITING;
            activityOrder = ++activitySequence;
            syncPreviewTask();
            host.watchChanged();
            localWait = local;
            if (label != null) viewed = pages.get(label);
            BrowserSessionManager.this.notifyAll();
        }

        /** Takes the agent's and the sites' tabs out of the Space; the caller closes them. */
        private List<Page> endAgentWork() {
            discardFiles(null);
            epoch++;
            List<Page> closed = new ArrayList<>();
            for (Page page : pages.values()) {
                if (!page.ownerTab) closed.add(page);
            }
            for (Page page : closed) forget(page);
            if (pages.isEmpty()) {
                finish();
            } else {
                state = State.OWNER_TABS;
                syncPreviewTask();
                taskClient = "";
                prepare = token();
                refs.clear();
            }
            BrowserSessionManager.this.notifyAll();
            return closed;
        }

        private void finish() {
            state = State.IDLE;
            starting = false;
            display(null);
            spaces.remove(task, this);
            syncPreviewTask();
            task = null;
            taskClient = "";
            pages.clear();
            live.clear();
            recent.clear();
            for (Page p : new ArrayList<>(histories)) if (p.space == this) dropHistory(p);
            automaticPopups = 0;
            trimPending = false;
            nextPopupHint = 0;
            invalidateTabs();
            watched = null;
            refs.clear();
            newPages.clear();
            blockedPopups = 0;
            returnedPage = null;
            leaveOwner();
            prepare = "";
            viewed = null;
            BrowserSessionManager.this.notifyAll();
        }

        private boolean held() {
            return (state == State.OWNER || state == State.DISCONNECTED) && !solo();
        }

        private boolean solo() {
            return localOwner() && task == null;
        }

        private void freezeOwner() {
            unpresent();
            if (solo()) return;
            epoch++;
            state = State.DISCONNECTED;
            for (Page page : live) if (page.surface()) page.tab.close();
            leaveOwner();
            if (viewed != null && viewed.tab != null) viewed.tab.setFrameListener(null);
            BrowserSessionManager.this.notifyAll();
        }

        private void requireTask(Call call) throws BrowserException {
            authorize(call);
            // Whose turn it is comes first, but only for the client whose Space it is.
            boolean mine = !call.client().isEmpty() && call.client().equals(taskClient);
            if (mine && call.task().equals(task) && (state == State.WAITING || state == State.OWNER || state == State.DISCONNECTED)) {
                throw locked();
            }
            if (!mine || task == null || call.task().isEmpty() || !call.task().equals(task)) throw noTask();
            if (starting) throw busy("Browser space is still starting.");
            if (held()) throw locked();
            active();
        }

        private void requireViewer(String session) throws BrowserException {
            if (host.paused()) throw paused();
            if (state != State.OWNER || session.isEmpty() || !session.equals(viewer)) throw notInControl();
        }

        /** The connection in control, in the turn it means. */
        private void requireTurn(String session, long number) throws BrowserException {
            requireViewer(session);
            if (number != 0 && number != takeover) throw notInControl();
        }

        private void requireAvailable() throws BrowserException {
            ManagedBrowserEngine.Availability a = availability();
            if (!a.available()) throw unavailable(a.reason());
        }

        /** Local selections mount in the activity. Remote selections never wait
         * for a network load to complete before handing the owner the controls. */
        private void showSelection(Page before, Page next) {
            show(before, next);
            String session;
            long at;
            synchronized (BrowserSessionManager.this) {
                if (next == null || next != viewed || next.tab != null || localOwner() || state != State.OWNER) return;
                session = viewer;
                at = epoch;
                next.wakeFailed = false;
            }
            host.background(() -> {
                try {
                    owner(session, host.now() + WAKE_MS, ticket -> {
                        synchronized (BrowserSessionManager.this) {
                            if (epoch != at || next != viewed || next.tab != null) return null;
                        }
                        ensureAwake(next, null, ticket);
                        show(null, next);
                        return null;
                    });
                } catch (BrowserException ignored) {
                    synchronized (BrowserSessionManager.this) {
                        if (epoch == at && next == viewed && next.tab == null) {
                            next.wakeFailed = true;
                            BrowserSessionManager.this.notifyAll();
                        }
                    }
                }
            });
        }

        /** Moves the owner's picture from one tab to another. Not with the monitor held: the engine may answer at once. */
        private void show(Page before, Page next) {
            synchronized (frameLock) {
                Tab old, current;
                synchronized (BrowserSessionManager.this) {
                    old = before == null || before == next || before == viewed ? null : before.tab;
                    current = next == null || next != viewed || localOwner() || state != State.OWNER ? null : next.tab;
                }
                if (old != null) old.setFrameListener(null);
                if (current == null) return;
                current.setFrameListener(new ManagedBrowserEngine.FrameListener() {
                    @Override
                    public Object onCapture() {
                        return capture(next, current);
                    }

                    @Override
                    public void onFrame(Object capture, Frame image) {
                        picture((Capture) capture, image);
                    }
                });
                // Re-check after installing so a concurrent freezeOwner() (which runs under
                // the monitor without frameLock) cannot leave a listener on a disconnected tab.
                boolean stillShown;
                synchronized (BrowserSessionManager.this) {
                    stillShown = state == State.OWNER && !localOwner() && next == viewed && next.tab == current;
                }
                if (!stillShown) current.setFrameListener(null);
            }
        }

        private Capture capture(Page page, Tab source) {
            synchronized (BrowserSessionManager.this) {
                if (state != State.OWNER || page != viewed || page.tab != source) return null;
                return new Capture(page, page.document, turn, BrowserUrls.origin(page.tab.url()));
            }
        }

        /** Encoding takes a while. A picture of what was there before says nothing about what is there now. */
        private void picture(Capture of, Frame image) {
            synchronized (BrowserSessionManager.this) {
                if (state != State.OWNER || of.page() != viewed || of.document() != of.page().document || of.turn() != turn
                        || !of.origin().equals(BrowserUrls.origin(of.page().tab.url()))) {
                    return;
                }
                frame = new OwnerFrame(++lastFrame, of.page().label, of.document(), of.origin(), image);
                BrowserSessionManager.this.notifyAll();
            }
        }

        private static void close(List<Page> closed) {
            for (Page page : closed) if (page.tab != null) page.tab.close();
        }

        /** Not with the monitor held, like every other call to the engine. */
        private static void stop(List<Tab> tabs) {
            for (Tab tab : tabs) tab.stop();
        }

        // ---- Refusals ---------------------------------------------------------------------------

        private BrowserException interrupted() {
            synchronized (BrowserSessionManager.this) {
                switch (state) {
                    case WAITING:
                    case OWNER:
                    case DISCONNECTED:
                        return BrowserException.notSent("owner_control", "The owner has control.");
                    default:
                        return BrowserException.notSent("request_cancelled", "The browser space was interrupted.");
                }
            }
        }

        private static BrowserException staleRef(String message) {
            return BrowserException.notSent("stale_ref", message);
        }

        private static BrowserException pageChanged() {
            return BrowserException.failed("page_changed", "The page changed in the meantime. Try again.");
        }

        private static BrowserException crashed() {
            return BrowserException.notSent("page_crashed", "The page stopped working. Reload it or open another address.");
        }

        private static BrowserException snapshotRequired() {
            return BrowserException.notSent("snapshot_required",
                    "The owner has used this page. Take a new snapshot before acting on it.");
        }
    }
}
