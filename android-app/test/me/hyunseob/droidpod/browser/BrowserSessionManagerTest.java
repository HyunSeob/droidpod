package me.hyunseob.droidpod.browser;

import static me.hyunseob.droidpod.Check.eq;
import static me.hyunseob.droidpod.Check.that;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Call;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OpenedBy;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerFrame;
import me.hyunseob.droidpod.browser.BrowserSessionManager.PageView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Receipt;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Saved;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Summary;
import me.hyunseob.droidpod.browser.BrowserSessionManager.TabInfo;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Target;
import me.hyunseob.droidpod.browser.FakeBrowserEngine.FakeTab;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Availability;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Key;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Phase;

/** The browser task and its tabs, with an engine that has no browser. */
public final class BrowserSessionManagerTest {
    private static final String URL = "https://shop.example/orders";
    private static final Target BUY = Target.named("button", "Buy");

    /** What outlives a restart, and the switches a test turns. */
    private static final class World implements BrowserSessionManager.Host {
        Saved saved = Saved.NEW;
        volatile boolean paused;
        boolean full;

        @Override public long now() {
            return System.nanoTime() / 1_000_000;
        }

        @Override public boolean paused() {
            return paused;
        }

        @Override public boolean isOwnHost(String url) {
            return url.contains("//phone.tail1.ts.net");
        }

        @Override public Saved load() {
            return saved;
        }

        @Override public boolean save(Saved next) {
            if (full) return false;
            saved = next;
            return true;
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private final World world = new World();
    private FakeBrowserEngine engine;
    private BrowserSessionManager m;
    private String task = "";

    private BrowserSessionManagerTest() {
        restart();
    }

    /** A new process: only what was saved is left. */
    private void restart() {
        engine = new FakeBrowserEngine();
        m = new BrowserSessionManager(engine, world);
    }

    private long soon() {
        return world.now() + 5_000;
    }

    private Call call(String client, String task) {
        return new Call(client, task, soon(), () -> false);
    }

    private Call call() {
        return call("agent", task);
    }

    private FakeTab open() throws Exception {
        if (task.isEmpty()) {
            m.authorize("agent");
        }
        task = m.open(call(), URL, Mode.DESKTOP).task();
        return engine.last();
    }

    private static BrowserException failure(Step step) {
        try {
            step.run();
            return null;
        } catch (BrowserException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void refused(String code, Step step, String what) {
        BrowserException e = failure(step);
        eq(code, e == null ? "no failure" : e.code, what);
    }

    private static String ref(PageView view, String name) {
        for (BrowserSessionManager.SeenNode node : view.nodes()) {
            if (node.name().equals(name)) return node.ref();
        }
        throw new AssertionError(name);
    }

    private static List<String> labels(List<TabInfo> tabs) {
        return tabs.stream().map(TabInfo::label).toList();
    }

    private State state() {
        return m.ownerStatus().state();
    }

    public static void run() throws Exception {
        new BrowserSessionManagerTest().lifecycle();
        new BrowserSessionManagerTest().otherClients();
        new BrowserSessionManagerTest().threeTabs();
        new BrowserSessionManagerTest().popups();
        new BrowserSessionManagerTest().labels();
        new BrowserSessionManagerTest().references();
        new BrowserSessionManagerTest().targets();
        new BrowserSessionManagerTest().ownerTabs();
        new BrowserSessionManagerTest().takeover();
        new BrowserSessionManagerTest().takeoverDuringAnInput();
        new BrowserSessionManagerTest().invitation();
        new BrowserSessionManagerTest().ownerInput();
        new BrowserSessionManagerTest().ownerPages();
        new BrowserSessionManagerTest().disconnect();
        new BrowserSessionManagerTest().endLocksTheProfile();
        new BrowserSessionManagerTest().crashDuringOwnerControl();
        new BrowserSessionManagerTest().clearing();
        new BrowserSessionManagerTest().unavailable();
        new BrowserSessionManagerTest().addresses();
        new BrowserSessionManagerTest().pause();
        new BrowserSessionManagerTest().failedLoads();
        new BrowserSessionManagerTest().revocation();
        new BrowserSessionManagerTest().fullStorage();
        new BrowserSessionManagerTest().crashedPage();
        new BrowserSessionManagerTest().oneAtATime();
        new BrowserSessionManagerTest().waiting();
        new BrowserSessionManagerTest().stopping();
        urls();
    }

    private void lifecycle() throws Exception {
        that(m.status("agent").available(), "the engine is there");
        refused("browser_not_authorized", () -> m.open(call(), URL, Mode.DESKTOP), "nobody has the browser at first");
        eq(0, engine.starts, "a refusal starts no engine");
        m.authorize("agent");
        that(m.status("agent").authorized(), "the owner's choice counts");
        that(!m.status("other").authorized(), "for that client only");
        eq(0, engine.starts, "nor does an authorization");

        BrowserSessionManager.Opened opened = m.open(call(), URL, Mode.MOBILE);
        task = opened.task();
        eq("p1", opened.page(), "first label");
        that(task.length() >= 10 && !task.equals("t1"), "the task id cannot be guessed");
        eq(Mode.MOBILE, engine.last().mode, "mode");
        eq("managed-1", engine.profiles.get(0), "profile");
        eq(new Summary(task, State.READY, List.of(new TabInfo("p1", OpenedBy.AGENT, null)), List.of(), 0, null),
                m.summary(call()), "summary");
        refused("busy", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "one task at a time");
        eq(task, m.status("agent").task().task(), "a client that lost its task id can ask for it");

        PageView seen = m.snapshot(call(), "p1");
        eq(3, seen.nodes().size(), "nodes");
        eq(null, ref(seen, "Title"), "what cannot be used has no reference");
        that(ref(seen, "Buy").matches("@\\d+"), "a short reference");
        that(m.click(call(), "p1", Target.ref(ref(seen, "Buy"))).popups().isEmpty(), "no popup");
        m.type(call(), "p1", Target.named("textbox", "Search"), "한글");
        eq("한글", m.readField(call(), "p1", Target.named("textbox", "Search")), "read back");
        that(m.scroll(call(), "p1", true, null).moved(), "scrolled");
        that(!m.scroll(call(), "p1", false, null).moved(), "at the end");
        eq("image/png", m.screenshot(call(), "p1", true).mimeType(), "screenshot");
        eq(List.of("load", "click Buy", "type Search", "down", "up"), engine.last().done, "each input once");

        eq(0, m.release(call()), "nothing of the owner's is left");
        that(engine.last().closed, "release closes the tab");
        eq(State.IDLE, state(), "idle");
        String old = task;
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "a released task is gone");
        task = "";
        open();
        that(!task.equals(old), "a new task has a new id");
        refused("task_not_found", () -> m.tabs(call("agent", old)), "and the old id leads nowhere");
        that(!world.saved.locked(), "an ordinary release locks nothing");
    }

    private void otherClients() throws Exception {
        FakeTab tab = open();
        for (Step step : List.<Step>of(() -> m.tabs(call("other", task)), () -> m.snapshot(call("other", task), "p1"),
                () -> m.click(call("other", task), "p1", BUY), () -> m.release(call("other", task)),
                () -> m.tabs(call("", task)), () -> m.tabs(call("agent", "")), () -> m.tabs(call("agent", "t")))) {
            refused("task_not_found", step, "a task id alone gives nothing");
        }
        refused("browser_not_authorized", () -> m.open(call("other", task), URL, Mode.DESKTOP), "nor another tab");
        eq(List.of("load"), tab.done, "nothing reached the page");
        eq(null, m.status("other").task(), "and the status tells nothing");
    }

    private void threeTabs() throws Exception {
        FakeTab first = open();
        open();
        open();
        eq(List.of("p1", "p2", "p3"), labels(m.tabs(call())), "three tabs");
        refused("tab_limit", this::open, "a fourth is refused");
        eq(3, engine.tabs.size(), "and never opened");

        first.after = () -> that(first.popup("https://pay.example/") == null, "a fourth window is not kept");
        Receipt receipt = m.click(call(), "p1", BUY);
        eq(1, receipt.blockedPopups(), "the input tells of the blocked window");
        that(receipt.popups().isEmpty(), "and lists none");
        eq(1, m.summary(call()).blockedPopups(), "so does the task");
        eq(0, m.summary(call()).blockedPopups(), "once");
        eq(3, m.tabs(call()).size(), "still three");
        m.close(call(), "p2");
        that(first.popup("https://pay.example/") != null, "room again");
        eq(List.of("p1", "p3", "p4"), labels(m.tabs(call())), "with a label of its own");
    }

    private void popups() throws Exception {
        FakeTab first = open();
        first.after = () -> first.popup("https://login.example/");
        Receipt receipt = m.click(call(), "p1", BUY);
        TabInfo popup = new TabInfo("p2", OpenedBy.SITE, "p1");
        eq(List.of(popup), receipt.popups(), "the window an input opened");
        eq(List.of("p2"), m.summary(call()).newPages(), "new");
        eq(List.of(), m.summary(call()).newPages(), "only once");
        eq(List.of(new TabInfo("p1", OpenedBy.AGENT, null), popup), m.tabs(call()), "both");
        m.click(call(), "p1", BUY);
        eq(2L, count(first, "click Buy"), "a window does not take over calls to the page");

        engine.last().popup("https://help.example/");
        eq(new TabInfo("p3", OpenedBy.SITE, "p2"), m.tabs(call()).get(2), "a window's window");
        that(m.click(call(), "p1", BUY).popups().isEmpty(), "is not the first page's");
        FakeTab p2 = engine.tabs.get(1);
        p2.listener.onClosed(p2);
        eq(List.of("p1", "p3"), labels(m.tabs(call())), "a window may close itself");
        refused("page_not_found", () -> m.snapshot(call(), "p2"), "and is gone");
        m.release(call());
        that(engine.tabs.get(0).closed && engine.tabs.get(2).closed, "release closes windows too");
        that(first.popup("https://late.example/") == null, "a closed page opens nothing");
    }

    private static long count(FakeTab tab, String what) {
        return tab.done.stream().filter(what::equals).count();
    }

    private void labels() throws Exception {
        open();
        open();
        m.close(call(), "p2");
        that(engine.last().closed, "closed");
        open();
        eq(List.of("p1", "p3"), labels(m.tabs(call())), "a closed label is never used again");
        m.close(call(), "p1");
        m.close(call(), "p3");
        eq(State.READY, state(), "a task without tabs is still a task");
        open();
        eq(List.of("p4"), labels(m.tabs(call())), "not even then");
        for (String label : new String[] {"p1", "p9", "", "P4", "4"}) {
            refused("page_not_found", () -> m.snapshot(call(), label), "no such page: " + label);
        }
    }

    private void references() throws Exception {
        FakeTab tab = open();
        PageView first = m.snapshot(call(), "p1");
        PageView second = m.snapshot(call(), "p1");
        that(!ref(first, "Buy").equals(ref(second, "Buy")), "a reference is never given twice");
        stale(first, "an older snapshot");
        String found = m.find(call(), "p1", BUY).nodes().get(0).ref();
        m.click(call(), "p1", Target.ref(ref(second, "Buy")));
        m.click(call(), "p1", Target.ref(found));
        eq(2L, count(tab, "click Buy"), "finding something keeps the snapshot good");

        PageView seen = m.snapshot(call(), "p1");
        refused("stale_ref", () -> m.click(call(), "p1", Target.ref(found)), "but not the other way round");
        m.goTo(call(), "p1", "https://shop.example/2");
        stale(seen, "after a navigation");
        seen = m.snapshot(call(), "p1");
        m.back(call(), "p1");
        stale(seen, "after going back");
        seen = m.snapshot(call(), "p1");
        m.reload(call(), "p1");
        stale(seen, "after a reload");
        seen = m.snapshot(call(), "p1");
        m.resize(call(), "p1", Mode.MOBILE);
        stale(seen, "after another size");
        seen = m.snapshot(call(), "p1");
        tab.listener.onDocument(tab, true);
        stale(seen, "after the page went elsewhere by itself");
        seen = m.snapshot(call(), "p1");
        tab.listener.onDocument(tab, false);
        stale(seen, "after the page changed its address");

        seen = m.snapshot(call(), "p1");
        tab.nodes.remove(1);
        stale(seen, "after the element is gone");
        open();
        String other = ref(m.snapshot(call(), "p2"), "Buy");
        refused("stale_ref", () -> m.click(call(), "p1", Target.ref(other)), "a reference of another page");
        for (String bad : new String[] {"@", "21", "@x", "@-1", "@99999999999", ""}) {
            refused("invalid_args", () -> m.click(call(), "p1", Target.ref(bad)), "not a reference: " + bad);
        }
        refused("stale_ref", () -> m.click(call(), "p1", Target.ref("@999")), "one that was never given");
        eq(2L, count(tab, "click Buy"), "none of these clicked");

        // The page is replaced while it is being read.
        PageView old = m.snapshot(call(), "p2");
        FakeTab two = engine.last();
        two.before = () -> two.listener.onDocument(two, true);
        PageView fresh = m.snapshot(call(), "p2");
        stale(old, "p2", "read again");
        m.click(call(), "p2", Target.ref(ref(fresh, "Buy")));
    }

    private void stale(PageView seen, String what) {
        stale(seen, "p1", what);
    }

    private void stale(PageView seen, String page, String what) {
        refused("stale_ref", () -> m.click(call(), page, Target.ref(ref(seen, "Buy"))), what);
    }

    private void targets() throws Exception {
        FakeTab tab = open();
        refused("no_match", () -> m.click(call(), "p1", Target.named("button", "Sell")), "nothing matches");
        tab.put("button", "Buy", true);
        refused("ambiguous_selector", () -> m.click(call(), "p1", BUY), "two match by name");
        refused("ambiguous_selector", () -> m.type(call(), "p1", Target.css("button"), "x"), "two match by selector");
        refused("ambiguous_selector", () -> m.readField(call(), "p1", BUY), "reading needs one as well");
        eq(List.of("load"), tab.done, "none was guessed");
        PageView both = m.find(call(), "p1", BUY);
        eq(2, both.nodes().size(), "find lists them");
        m.click(call(), "p1", Target.ref(both.nodes().get(1).ref()));
        eq(1L, count(tab, "click Buy"), "and one can be named");
        for (int i = 0; i < 60; i++) tab.put("link", "More", true);
        PageView many = m.find(call(), "p1", Target.named("link", "More"));
        that(many.truncated() && many.nodes().size() == BrowserSessionManager.MAX_MATCHES, "a long list is cut and says so");
        refused("invalid_args", () -> m.type(call(), "p1", BUY, "x".repeat(10_001)), "too much text");
    }

    private void ownerTabs() throws Exception {
        FakeTab mine = open();
        m.ownerBegin("viewer", "", soon());
        m.ownerOpen("viewer", "https://bank.example/", Mode.MOBILE, soon());
        eq("p2", m.ownerStatus().page(), "the owner's tab is in view");
        m.ownerReturn("viewer", "p1", soon());
        TabInfo owners = new TabInfo("p2", OpenedBy.OWNER, null);
        eq(owners, m.tabs(call()).get(1), "the agent sees whose it is");
        m.snapshot(call(), "p2");
        refused("owner_tab", () -> m.close(call(), "p2"), "an agent cannot close it");
        that(!engine.last().closed, "still open");

        eq(1, m.release(call()), "release leaves it");
        that(mine.closed && !engine.last().closed, "and closes the rest");
        eq(State.OWNER_TABS, state(), "until the owner decides");
        refused("task_not_found", () -> m.snapshot(call(), "p2"), "the agent's task is over");
        refused("busy", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "no new task pushes it aside");
        refused("busy", () -> m.clearProfile(), "nor a cleared profile");
        m.ownerBegin("viewer", "", soon());
        refused("no_agent", () -> m.ownerReturn("viewer", "p2", soon()), "there is nobody to return it to");
        m.ownerClose("viewer", "p2", soon());
        eq(State.OWNER, state(), "the owner still has control");
        m.ownerEnd("viewer", true);
        eq(State.IDLE, state(), "done");
        task = "";
        open();
    }

    private void takeover() throws Exception {
        FakeTab tab = open();
        PageView seen = m.snapshot(call(), "p1");
        tab.picture("before");
        CountDownLatch reading = new CountDownLatch(1);
        AtomicReference<BrowserException> late = new AtomicReference<>();
        tab.before = () -> {
            reading.countDown();
            // Longer than the owner takes to claim control.
            while (state() != State.WAITING) Thread.onSpinWait();
        };
        Thread agent = new Thread(() -> late.set(failure(() -> m.snapshot(call(), "p1"))));
        agent.start();
        that(reading.await(5, TimeUnit.SECONDS), "a call is running");
        eq(State.OWNER, m.ownerBegin("viewer", "", soon()).state(), "the owner has control");
        agent.join(5_000);
        eq("waiting_for_owner", late.get() == null ? "a result" : late.get().code, "its result is not handed over");

        that(world.saved.locked(), "from now on the profile is closed to agents");
        for (Step step : List.<Step>of(() -> m.snapshot(call(), "p1"), () -> m.tabs(call()), () -> m.summary(call()),
                () -> m.find(call(), "p1", BUY), () -> m.readField(call(), "p1", BUY), () -> m.click(call(), "p1", BUY),
                () -> m.type(call(), "p1", BUY, "x"), () -> m.scroll(call(), "p1", true, null),
                () -> m.goTo(call(), "p1", URL), () -> m.close(call(), "p1"), () -> m.screenshot(call(), "p1", false),
                () -> m.waitFor(call(), "p1", BUY, true, 100), () -> m.release(call()), () -> m.invite(call(), "p1"))) {
            refused("owner_control", step, "no agent call works");
        }
        refused("profile_locked", () -> m.open(call(), URL, Mode.DESKTOP), "nor another tab");
        BrowserSessionManager.Status status = m.status("agent");
        that(status.state() == State.OWNER && status.task() == null, "the status names the state and no more");
        eq(List.of("load"), tab.done, "nothing reached the page");

        tab.picture("one");
        OwnerFrame frame = m.ownerFrame("viewer", 0, soon());
        eq("one", new String(frame.image().bytes()), "the first picture is from now, not from before");
        eq("https://shop.example", frame.origin(), "whose page it is");
        eq(null, m.ownerFrame("viewer", frame.id(), world.now() + 50), "nothing newer");
        refused("owner_control", () -> m.ownerFrame("another", 0, soon()), "one viewer only");
        refused("owner_control", () -> m.ownerReturn("another", "p1", soon()), "nobody else returns it");
        refused("page_not_found", () -> m.ownerReturn("viewer", "p7", soon()), "a page has to be named");

        m.ownerReturn("viewer", "p1", soon());
        that(!world.saved.locked(), "returned");
        eq(null, tab.frames, "no more pictures");
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "the viewer is out");
        eq("p1", m.summary(call()).returnedPage(), "the page the owner handed back");
        refused("snapshot_required", () -> m.click(call(), "p1", BUY), "look first");
        refused("snapshot_required", () -> m.goTo(call(), "p1", URL), "before anything");
        stale(m.snapshot(call(), "p1"), seen);
        m.click(call(), "p1", BUY);
        eq(null, m.summary(call()).returnedPage(), "said until it was looked at");
    }

    private void stale(PageView fresh, PageView old) {
        stale(old, "references from before the owner's turn");
        that(!ref(fresh, "Buy").equals(ref(old, "Buy")), "new ones are new");
    }

    private void takeoverDuringAnInput() throws Exception {
        FakeTab tab = open();
        // Claimed right after the click went out: it cannot be called unsent.
        tab.after = () -> {
            try {
                m.ownerInvite("");
            } catch (BrowserException e) {
                throw new AssertionError(e);
            }
        };
        BrowserException e = failure(() -> m.click(call(), "p1", BUY));
        eq(BrowserException.Outcome.UNKNOWN, e.outcome, "the input may have arrived");
        eq("waiting_for_owner", e.code, "and why");
        tab.before = () -> { };
        m.inviteEnded();
        task = "";

        FakeTab next = open();
        next.before = m::freeze;
        e = failure(() -> m.click(call(), "p1", BUY));
        eq(BrowserException.Outcome.NOT_SENT, e.outcome, "stopped before the input went out");
        eq(List.of("load"), next.done, "and nothing did");
    }

    private void invitation() throws Exception {
        open();
        refused("page_not_found", () -> m.invite(call(), "p5"), "a page that is not there");
        m.invite(call(), "p1");
        eq(State.WAITING, state(), "waiting");
        refused("waiting_for_owner", () -> m.snapshot(call(), "p1"), "the agent waits");
        that(!world.saved.locked(), "but nobody has claimed anything");
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "no picture before the owner confirms");
        eq(null, engine.last().frames, "not even drawn");
        m.inviteEnded();
        eq(State.IDLE, state(), "an invitation nobody took ends the task");
        that(engine.last().closed, "with its tabs");
        refused("task_not_found", () -> m.inviteEnded(), "once");
        refused("task_not_found", () -> m.ownerBegin("viewer", "", soon()), "there is nothing left to take over");
        task = "";
        open();
        m.invite(call(), "p1");
        eq("p1", m.ownerBegin("viewer", "", soon()).page(), "the page the agent asked about");
    }

    private void ownerInput() throws Exception {
        FakeTab tab = open();
        m.ownerBegin("viewer", "p1", soon());
        tab.picture("a");
        long document = m.ownerFrame("viewer", 0, soon()).document();
        OwnerInput tap = OwnerInput.touch(Phase.DOWN, 10, 20, 0);
        m.ownerInput("viewer", "p1", document, 1, tap, soon());
        m.ownerInput("viewer", "p1", document, 2, OwnerInput.compose("ㅎ"), soon());
        m.ownerInput("viewer", "p1", document, 3, OwnerInput.commit("한"), soon());
        eq(List.of("load", "owner TOUCH", "owner COMPOSE", "owner COMMIT"), tab.done, "delivered in order");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 3, tap, soon()), "never twice");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 2, tap, soon()), "nor late");
        refused("owner_control", () -> m.ownerInput("other", "p1", document, 4, tap, soon()), "nor from another");

        tab.listener.onDocument(tab, false);
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 5, tap, soon()),
                "a tap is for what was seen");
        m.ownerInput("viewer", "p1", document, 6, OwnerInput.commit("글"), soon());
        tab.listener.onDocument(tab, true);
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 7, OwnerInput.commit("pw"), soon()),
                "typed text never lands in the next page");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document + 99, 8, OwnerInput.key(Key.ENTER), soon()),
                "nor in one that never was");
        tab.picture("b");
        long now = m.ownerFrame("viewer", 0, soon()).document();
        that(now != document, "the picture says which page it is of");
        m.ownerInput("viewer", "p1", now, 9, tap, soon());
        eq(6, tab.done.size(), "each once");

        tab.after = m::freeze;
        BrowserException e = failure(() -> m.ownerInput("viewer", "p1", now, 10, tap, soon()));
        eq(BrowserException.Outcome.UNKNOWN, e.outcome, "interrupted after it was sent");
        eq("OwnerInput[COMMIT]", OwnerInput.commit("secret").toString(), "typed text stays out of logs");
    }

    private void ownerPages() throws Exception {
        FakeTab first = open();
        m.ownerBegin("viewer", "", soon());
        FakeTab popup = first.popup("https://login.example/");
        first.picture("opener");
        m.ownerSelect("viewer", "p2", soon());
        eq(null, first.frames, "one page in view");
        first.picture("unseen");
        popup.picture("popup");
        OwnerFrame frame = m.ownerFrame("viewer", 0, soon());
        eq("p2", frame.page(), "the window");
        eq("https://login.example", frame.origin(), "with its own origin");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", 1, 1, OwnerInput.key(Key.TAB), soon()),
                "only the page in view gets input");
        popup.listener.onClosed(popup);
        eq("p1", m.ownerStatus().page(), "a finished sign-in leads back to its opener");
        first.picture("back");
        eq("back", new String(m.ownerFrame("viewer", frame.id(), soon()).image().bytes()), "which is drawn again");
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        refused("tab_limit", () -> m.ownerOpen("viewer", URL, Mode.DESKTOP, soon()), "three for the owner too");
        refused("protected_ui", () -> m.ownerGoTo("viewer", "p1", "https://phone.tail1.ts.net/manage", soon()),
                "the owner's pages have no place here either");
        m.ownerGoTo("viewer", "p1", "https://shop.example/x", soon());
        m.ownerBack("viewer", "p1", soon());
        m.ownerReload("viewer", "p1", soon());
        eq(Mode.MOBILE, m.ownerResize("viewer", "p1", Mode.MOBILE, soon()) == null ? null : first.mode, "resized");
        m.ownerClose("viewer", "p1", soon());
        that(first.closed, "the owner closes any tab");
        eq(List.of("p3", "p4"), labels(m.ownerStatus().tabs()), "labels go on");
    }

    private void disconnect() throws Exception {
        FakeTab tab = open();
        m.ownerBegin("viewer", "", soon());
        tab.picture("a");
        m.ownerDisconnect("viewer");
        eq(State.DISCONNECTED, state(), "nobody has it");
        eq(null, tab.frames, "nothing is drawn");
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "the connection is over");
        refused("owner_control", () -> m.ownerInput("viewer", "p1", 1, 1, OwnerInput.key(Key.ENTER), soon()), "for input too");
        refused("owner_control", () -> m.ownerReturn("viewer", "p1", soon()), "and cannot return it");
        refused("owner_control", () -> m.snapshot(call(), "p1"), "the agent does not get it by default");
        that(world.saved.locked(), "still locked");
        m.ownerBegin("second", "", soon());
        tab.picture("b");
        eq("b", new String(m.ownerFrame("second", 0, soon()).image().bytes()), "no old picture");
        m.freeze();
        eq(State.DISCONNECTED, state(), "pause and revocation end the connection");
        m.ownerBegin("third", "", soon());
        AtomicReference<BrowserException> waiting = new AtomicReference<>();
        Thread viewer = new Thread(() -> waiting.set(failure(() -> m.ownerFrame("third", 1_000, soon()))));
        viewer.start();
        while (viewer.getState() != Thread.State.TIMED_WAITING) Thread.sleep(5);
        m.freeze();
        viewer.join(5_000);
        eq("owner_control", waiting.get() == null ? "nothing" : waiting.get().code, "a waiting viewer is told at once");
    }

    private void endLocksTheProfile() throws Exception {
        FakeTab tab = open();
        m.ownerBegin("viewer", "", soon());
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        refused("owner_control", () -> m.ownerEnd("another", false), "not by another viewer");
        BrowserSessionManager.OwnerStatus after = m.ownerEnd("viewer", false);
        that(tab.closed && engine.last().closed, "every tab is closed");
        that(after.state() == State.IDLE && after.locked(), "the profile stays locked");
        refused("profile_locked", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "no new task");
        that(m.status("agent").locked() && !m.status("agent").authorized(), "and the client can see why");

        restart();
        refused("profile_locked", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "not after a restart either");
        eq(0, engine.starts, "the engine does not even start");
        refused("profile_in_use", () -> m.authorize("other"), "another client never gets these site data");
        m.authorize("agent");
        that(!world.saved.locked(), "the owner allows it again");
        task = "";
        open();
        eq("managed-1", engine.profiles.get(0), "with its sign-ins");

        m.ownerBegin("viewer", "", soon());
        that(!m.ownerEnd("viewer", true).locked(), "or allows it while ending");
        task = "";
        open();
        m.ownerEnd("", false);
        that(world.saved.locked(), "ending an agent's task on the phone locks as well");
        eq(State.IDLE, state(), "ended");
    }

    private void crashDuringOwnerControl() throws Exception {
        open();
        m.ownerBegin("viewer", "", soon());
        restart();
        eq(State.IDLE, state(), "the tabs are lost");
        refused("profile_locked", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "but control never went back");
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "the task does not come back");
    }

    private void clearing() throws Exception {
        open();
        refused("busy", () -> m.clearProfile(), "not while it is used");
        m.ownerEnd("", false);
        BrowserSessionManager.OwnerStatus cleared = m.clearProfile();
        eq(List.of("managed-1"), engine.deleted, "the old data go");
        that(!cleared.locked() && !cleared.used() && cleared.client().equals("agent"), "the client may start afresh");
        task = "";
        open();
        eq("managed-2", engine.last() == null ? "" : engine.profiles.get(engine.profiles.size() - 1), "in a new profile");
        m.release(call());
        m.clearProfile();
        m.authorize("other");
        refused("browser_not_authorized", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "the first one is out");
        m.open(call("other", ""), URL, Mode.DESKTOP);
        eq("managed-3", engine.profiles.get(engine.profiles.size() - 1), "never a name again");
    }

    private void unavailable() throws Exception {
        m.authorize("agent");
        m = new BrowserSessionManager(new UnavailableBrowserEngine("android_version"), world);
        BrowserSessionManager.Status status = m.status("agent");
        that(!status.available() && status.reason().equals("android_version"), "Android 9 says why");
        BrowserException e = failure(() -> m.open(call(), URL, Mode.DESKTOP));
        eq("browser_unavailable", e.code, "and opens nothing");
        that(e.getMessage().contains("Android 10"), "with the version it takes");
        eq(State.IDLE, state(), "no task is left");
        that(!world.saved.used(), "and nothing counts as used");
        m.clearProfile();
        engine.availability = new Availability(false, "engine_failed");
        m = new BrowserSessionManager(engine, world);
        refused("browser_unavailable", () -> m.open(call(), URL, Mode.DESKTOP), "nor when the engine failed");
    }

    private void addresses() throws Exception {
        m.authorize("agent");
        String[][] cases = {{"https://phone.tail1.ts.net/manage", "protected_ui"},
                {"http://127.0.0.1:18787/", "blocked_address"}, {"file:///data/", "blocked_scheme"},
                {"javascript:alert(1)", "blocked_scheme"}, {"shop.example", "invalid_url"}};
        for (String[] each : cases) {
            refused(each[1], () -> m.open(call(), each[0], Mode.DESKTOP), each[0]);
        }
        eq(0, engine.starts, "refused before anything starts");
        eq(State.IDLE, state(), "and no task is left");
        FakeTab tab = open();
        for (String[] each : cases) refused(each[1], () -> m.goTo(call(), "p1", each[0]), each[0]);
        eq(List.of("load"), tab.done, "the page stays");
        eq("protected_ui", engine.policy.refusal("https://phone.tail1.ts.net/approve/1", true), "links and redirects");
        eq("protected_ui", engine.policy.refusal("https://phone.tail1.ts.net/x.png", false), "and what pages load");
        eq("blocked_address", engine.policy.refusal("ws://localhost:9222/", false), "sockets as well");
        eq(null, engine.policy.refusal("https://cdn.example/a.js", false), "the rest is allowed");
    }

    private void pause() throws Exception {
        FakeTab tab = open();
        PageView seen = m.snapshot(call(), "p1");
        world.paused = true;
        m.freeze();
        for (Step step : List.<Step>of(() -> m.snapshot(call(), "p1"), () -> m.click(call(), "p1", BUY),
                () -> m.open(call(), URL, Mode.DESKTOP), () -> m.tabs(call()), () -> m.release(call()),
                () -> m.ownerBegin("viewer", "", soon()))) {
            refused("paused", step, "nothing works while paused");
        }
        world.paused = false;
        m.click(call(), "p1", Target.ref(ref(seen, "Buy")));
        eq(1L, count(tab, "click Buy"), "the task goes on after a resume");

        // Paused and resumed again while a click was on its way.
        tab.before = m::freeze;
        refused("request_cancelled", () -> m.click(call(), "p1", BUY), "what was running does not");
        Call old = new Call("agent", task, soon(), () -> true);
        refused("paused", () -> m.click(old, "p1", BUY), "nor what arrived before the pause");
        eq(1L, count(tab, "click Buy"), "neither clicked");

        m.ownerBegin("viewer", "", soon());
        world.paused = true;
        m.freeze();
        refused("paused", () -> m.ownerFrame("viewer", 0, soon()), "a pause stops the owner's viewer too");
        world.paused = false;
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "a resume brings back no handoff");
        m.ownerEnd("", true);

        task = "";
        engine.duringLoad = () -> {
            world.paused = true;
            m.freeze();
        };
        refused("paused", this::open, "paused while the first page loads");
        world.paused = false;
        eq(State.IDLE, state(), "leaves no task that nobody knows");
        that(engine.last().closed, "and no tab");
        task = "";
        open();
    }

    private void failedLoads() throws Exception {
        engine.failLoad = BrowserException.failed("navigation_failed", "no");
        refused("navigation_failed", this::open, "the first page does not load");
        eq(State.IDLE, state(), "no task");
        that(engine.last().closed, "no tab");
        task = "";
        open();
        engine.failLoad = BrowserException.failed("navigation_failed", "no");
        refused("navigation_failed", this::open, "the second one");
        eq(List.of("p1"), labels(m.tabs(call())), "costs only its own tab");
        engine.failLoad = BrowserException.failed("navigation_failed", "no");
        refused("navigation_failed", () -> m.goTo(call(), "p1", URL), "a failed address");
        eq(List.of("p1"), labels(m.tabs(call())), "keeps the tab");
        open();
        eq(List.of("p1", "p3"), labels(m.tabs(call())), "a failed tab's label is used up");
    }

    private void revocation() throws Exception {
        FakeTab tab = open();
        m.revoked("other");
        m.snapshot(call(), "p1");
        m.revoked("agent");
        that(tab.closed && state() == State.IDLE, "the task ends");
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "at once");
        refused("browser_not_authorized", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "for good");
        refused("profile_in_use", () -> m.authorize("next"), "its site data are nobody else's");
        restart();
        refused("profile_in_use", () -> m.authorize("next"), "after a restart too");
        m.clearProfile();
        task = "";
        open();
        m.ownerBegin("viewer", "", soon());
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        FakeTab owners = engine.last();
        m.freeze();
        m.revoked(null);
        that(!owners.closed, "what the owner has open stays");
        eq(State.DISCONNECTED, state(), "for the owner to see again");
        m.ownerBegin("viewer", "", soon());
        refused("no_agent", () -> m.ownerReturn("viewer", "p1", soon()), "but not to return");
        m.ownerEnd("viewer", false);
        eq(State.IDLE, state(), "only to end");
        m.revoked(null);
    }

    private void fullStorage() throws Exception {
        world.full = true;
        refused("storage_error", () -> m.authorize("agent"), "an authorization that cannot be saved");
        that(!m.status("agent").authorized(), "does not count");
        world.full = false;
        FakeTab tab = open();
        world.full = true;
        refused("storage_error", () -> m.ownerBegin("viewer", "", soon()), "a lock that cannot be saved");
        eq(null, tab.frames, "shows the owner nothing");
        refused("waiting_for_owner", () -> m.snapshot(call(), "p1"), "and the agent stays out");
        world.full = false;
        m.ownerBegin("viewer", "", soon());
        world.full = true;
        refused("storage_error", () -> m.ownerReturn("viewer", "p1", soon()), "a return that cannot be saved");
        refused("owner_control", () -> m.snapshot(call(), "p1"), "is none");
        eq(State.OWNER, state(), "the owner keeps control");
        refused("storage_error", () -> m.ownerEnd("viewer", false), "nor an end");
        that(!tab.closed, "which closes nothing yet");
    }

    private void crashedPage() throws Exception {
        FakeTab tab = open();
        PageView seen = m.snapshot(call(), "p1");
        tab.listener.onCrashed(tab);
        refused("page_crashed", () -> m.snapshot(call(), "p1"), "nothing to read");
        refused("page_crashed", () -> m.click(call(), "p1", BUY), "nothing to click");
        eq(1, m.tabs(call()).size(), "the tab is still there");
        m.reload(call(), "p1");
        stale(seen, "a page that was loaded again");
        m.snapshot(call(), "p1");
        m.ownerBegin("viewer", "", soon());
        m.ownerReturn("viewer", "p1", soon());
        tab.listener.onCrashed(tab);
        m.reload(call(), "p1");
    }

    private void oneAtATime() throws Exception {
        FakeTab tab = open();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        tab.before = () -> {
            running.countDown();
            try {
                go.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        Thread slow = new Thread(() -> failure(() -> m.snapshot(call(), "p1")));
        slow.start();
        that(running.await(5, TimeUnit.SECONDS), "running");
        refused("busy", () -> m.click(call(), "p1", BUY), "a second call is turned away");
        eq(1, m.tabs(call()).size(), "but can still ask for the tabs");
        refused("busy", () -> m.ownerBegin("viewer", "", world.now() + 50), "control only without a call in flight");
        refused("waiting_for_owner", () -> m.snapshot(call(), "p1"), "and the agent does not go on meanwhile");
        go.countDown();
        slow.join(5_000);
        m.ownerBegin("viewer", "", soon());
    }

    private void waiting() throws Exception {
        FakeTab tab = open();
        m.waitFor(call(), "p1", BUY, true, 1_000);
        refused("wait_timeout", () -> m.waitFor(call(), "p1", Target.css("dialog"), true, 30), "never appears");
        refused("wait_timeout", () -> m.waitFor(call(), "p1", BUY, false, 30), "never goes");
        Target buy = Target.ref(ref(m.snapshot(call(), "p1"), "Buy"));
        tab.nodes.remove(1);
        m.waitFor(call(), "p1", buy, false, 1_000);
        Thread later = new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            synchronized (tab) {
                tab.put("dialog", "Done", true);
            }
        });
        later.start();
        m.waitFor(call(), "p1", Target.css("dialog"), true, 5_000);
        later.join();
        Call brief = new Call("agent", task, world.now() + 40, () -> false);
        String code = failure(() -> m.waitFor(brief, "p1", Target.css("nothing"), true, 60_000)).code;
        that(code.equals("wait_timeout") || code.equals("deadline_exceeded"), "ends with the call: " + code);
    }

    private void stopping() throws Exception {
        FakeTab tab = open();
        m.stopped();
        that(tab.closed && state() == State.IDLE, "DroidPod stops, and the agent's task with it");
        that(!world.saved.locked(), "which is no reason to lock");
        task = "";
        open();
        m.ownerBegin("viewer", "", soon());
        m.stopped();
        eq(State.DISCONNECTED, state(), "the owner's stays");
    }

    private static void urls() {
        String[] good = {"https://example.com", "http://example.com:8080/a?b#c", "HTTPS://Example.COM/",
                "https://xn--9n2bp8q.kr/", "https://한글.kr/", "https://192.168.0.10/", "https://8.8.8.8/",
                "https://[2606:4700::1111]/", "https://user:pw@example.com/", "https://localhost.example/",
                "https://127.example.com/"};
        for (String url : good) eq(null, code(url), "may be opened: " + url);
        String[][] bad = {
                {null, "invalid_url"}, {"", "invalid_url"}, {"example.com", "invalid_url"}, {"https:", "invalid_url"},
                {"https:/example.com", "invalid_url"}, {"https:///example.com", "invalid_url"}, {"https://", "invalid_url"},
                {"https://exa mple.com/", "invalid_url"}, {"https://example.com\\@evil", "invalid_url"},
                {"https://example.com/\n", "invalid_url"}, {" https://example.com/", "invalid_url"},
                {"file:///sdcard/x", "blocked_scheme"}, {"content://x/y", "blocked_scheme"},
                {"javascript:alert(1)", "blocked_scheme"}, {"JavaScript:alert(1)", "blocked_scheme"},
                {"data:text/html,x", "blocked_scheme"}, {"blob:https://example.com/1", "blocked_scheme"},
                {"about:blank", "blocked_scheme"}, {"chrome://settings", "blocked_scheme"},
                {"devtools://devtools/x", "blocked_scheme"}, {"view-source:https://example.com", "blocked_scheme"},
                {"intent://x#Intent;end", "blocked_scheme"}, {"ftp://example.com/", "blocked_scheme"},
                {"ws://example.com/", "blocked_scheme"}, {"tel:123", "blocked_scheme"},
                {"http://localhost:18787/", "blocked_address"}, {"http://LOCALHOST./", "blocked_address"},
                {"http://a.localhost/", "blocked_address"}, {"http://127.0.0.1/", "blocked_address"},
                {"http://127.1/", "blocked_address"}, {"http://2130706433/", "blocked_address"},
                {"http://0x7f.0.0.1/", "blocked_address"}, {"http://0177.0.0.1/", "blocked_address"},
                {"http://0/", "blocked_address"}, {"http://0.0.0.0/", "blocked_address"},
                {"http://%31%32%37.0.0.1/", "blocked_address"}, {"http://１２７.0.0.1/", "blocked_address"},
                {"http://169.254.169.254/latest", "blocked_address"}, {"http://[::1]/", "blocked_address"},
                {"http://[::]/", "blocked_address"}, {"http://[::ffff:127.0.0.1]/", "blocked_address"},
                {"http://[fe80::1]/", "blocked_address"}, {"http://x@127.0.0.1/", "blocked_address"},
                {"https://phone.tail1.ts.net/manage", "protected_ui"}, {"https://phone.tail1.ts.net:443/", "protected_ui"},
                {"https://a@phone.tail1.ts.net/", "protected_ui"}, {"https://phone.tail1.ts.net./", "protected_ui"},
                {"https://%70hone.tail1.ts.net/", "protected_ui"}, {"https://PHONE.tail1.ts.net/", "protected_ui"},
        };
        for (String[] each : bad) eq(each[1], code(each[0]), "must not be opened: " + each[0]);
        eq(null, BrowserUrls.refusal("about:blank", true, OWN), "a new window starts empty");
        eq(null, BrowserUrls.refusal("about:srcdoc", true, OWN), "a frame written by its page");
        eq(null, BrowserUrls.refusal("data:image/png;base64,x", false, OWN), "an image in the page");
        eq("blocked_scheme", BrowserUrls.refusal("data:text/html,x", true, OWN), "but no page");
        eq("blocked_scheme", BrowserUrls.refusal("chrome://version", true, OWN), "nor the engine's");
        eq("blocked_address", BrowserUrls.refusal("http://127.0.0.1:18788/x", false, OWN), "nor the local links");
        eq("https://example.com:8443", BrowserUrls.origin("https://u:p@example.com:8443/a?token=1"), "origin only");
        eq("", BrowserUrls.origin("about:blank"), "none");
        that(!BrowserUrls.refused("protected_ui").getMessage().contains("ts.net"), "a refusal names no host");
    }

    private static final java.util.function.Predicate<String> OWN = url -> {
        // Strict on purpose: BrowserUrls has to ask with the host in its plain form as well.
        String host = url.substring(url.indexOf("://") + 3);
        return host.equals("phone.tail1.ts.net");
    };

    private static String code(String url) {
        try {
            BrowserUrls.requireOpenable(url, OWN);
            return null;
        } catch (BrowserException e) {
            return e.code;
        }
    }
}
