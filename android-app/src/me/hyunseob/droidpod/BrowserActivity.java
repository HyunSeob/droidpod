package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.autofill.AutofillManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.BrowserRpc.Navigation;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.BrowserSessionManager.LocalView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerStatus;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.BrowserSessionManager.TabInfo;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.SurfaceHost;

/** Private, on-device viewer. Its lifetime is deliberately independent of the owner's turn. */
public final class BrowserActivity extends Activity implements SurfaceHost {
    private static final int TEXT = 0xfff1f3f5, DIM = 0xff9aa4b0, BLUE = 0xff38bdf8, GREEN = 0xff34d399;
    private static final int BAR = 0xff11161d, PANEL = 0xff181c23;
    private static final int MAX_MOUNT_ATTEMPTS = 3;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "browser-phone"));
    private final List<CountDownLatch> closing = new ArrayList<>();
    private final List<TextView> tabTitles = new ArrayList<>();
    private BrowserRpc rpc;
    private LocalView view;
    private BrowserCanvasView canvas;
    private FrameLayout root, content, sheet;
    private LinearLayout toolbar, tip, pill;
    private View dot, divider;
    private TextView count, warning, primary, separator, end, agent, empty, retry;
    private String watchOwner;
    private EditText address;
    private View surface;
    private ProgressBar progress;
    private AgentOverlay overlay;
    private PhoneAccessibilityService overlayService;
    private long nextOverlayCheck;
    private boolean auto, keyboardVisible, busy, returning, notice;
    private int mountAttempts;
    private volatile boolean resumed;
    private int bottomInset;
    private String dismissed = "";
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!resumed || isFinishing()) return;
            refresh();
            main.postDelayed(this, 150);
        }
    };

    static void open(Context ctx) {
        ctx.startActivity(BrowserDisplay.intent(ctx));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        rpc = BrowserRpc.get(this);
        if (!acceptLaunch(getIntent())) return;
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::onBackPressed);
        }
        build();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (automatic(intent) && rpc.localOwner()) return;
        if (acceptLaunch(intent)) setIntent(intent);
    }

    private static boolean automatic(Intent intent) {
        return (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
                && intent.hasExtra(BrowserDisplay.AUTO);
    }

    private boolean acceptLaunch(Intent intent) {
        auto = automatic(intent);
        if (!auto || rpc.localOwner() || BrowserDisplay.valid(this, intent.getIntExtra(BrowserDisplay.AUTO, -1))) {
            // Keep the ticket through the create/resume race, then consume it once.
            if (resumed || !auto) intent.removeExtra(BrowserDisplay.AUTO);
            return true;
        }
        finish();
        return false;
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing()) return;
        resumed = true;
        // Register first so a concurrent phone call either sees us or invalidates the ticket below.
        BrowserDisplay.resumed(this);
        if (!acceptLaunch(getIntent())) return;
        poll.run();
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(poll);
        BrowserDisplay.paused(this);
        if (canvas != null) {
            stopEditing();
            rpc.detach(canvas);
            hideOverlay();
            dismissSheet();
            rpc.hideSurface(this, false);
            showSurface(null);
            canvas.clearFrame();
            view = null;
        }
        super.onPause();
    }

    @Override protected void onStop() {
        super.onStop();
        for (CountDownLatch latch : closing) latch.countDown();
        closing.clear();
    }

    @Override protected void onDestroy() {
        rpc.hideSurface(this, !isChangingConfigurations());
        worker.shutdown();
        super.onDestroy();
    }

    void dismissWatch(CountDownLatch gone) {
        if (auto && resumed && !rpc.localOwner()) {
            if (gone != null) closing.add(gone);
            finish();
        } else if (gone != null) gone.countDown();
    }

    @Override public boolean active() { return resumed && !isFinishing() && !isDestroyed(); }

    @Override public void onBackPressed() {
        if (sheet != null) dismissSheet();
        else if (address != null && address.isFocused()) stopEditing();
        else if (view != null && view.controlling() && busy) return; // History can change mid-load.
        else if (view != null && view.controlling() && view.back()) {
            LocalView seen = view;
            command(until -> {
                try {
                    rpc.localNavigate(seen, Navigation.BACK, "", until);
                } catch (BrowserException failure) {
                    if (!failure.code.equals("no_history")) throw failure;
                    main.post(this::finish);
                }
            });
        } else finish(); // Closing the window never hands back the turn.
    }

    private void build() {
        root = new FrameLayout(this);
        root.setId(R.id.browser_private);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(BAR);
        LinearLayout column = column();
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));
        toolbar = row();
        toolbar.setPadding(dp(10), 0, dp(2), 0);
        column.addView(toolbar, new LinearLayout.LayoutParams(-1, dp(52)));
        LinearLayout box = row();
        box.setBackground(round(0xff232932, 20, 0, 0));
        box.setPadding(dp(12), 0, dp(12), 0);
        toolbar.addView(box, new LinearLayout.LayoutParams(0, dp(40), 1));
        address = new EditText(this);
        address.setId(R.id.browser_private);
        address.setSaveEnabled(false);
        // Chromium supplies virtual fields under the local surface. Exclude only the omnibox.
        address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        address.setSingleLine();
        address.setSelectAllOnFocus(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        address.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8192)});
        address.setTextSize(15);
        address.setTextColor(TEXT);
        address.setHintTextColor(DIM);
        address.setHint(R.string.browser_address);
        address.setBackground(null);
        address.setPadding(0, 0, 0, 0);
        address.setOnFocusChangeListener((v, focus) -> {
            if (view == null) return;
            displayAddress();
            if (focus) address.selectAll();
        });
        address.setOnEditorActionListener((v, action, key) -> {
            if (action != EditorInfo.IME_ACTION_GO && (key == null || key.getKeyCode() != KeyEvent.KEYCODE_ENTER)) return false;
            if (key == null || key.getAction() == KeyEvent.ACTION_DOWN) submit();
            return true;
        });
        box.addView(address, new LinearLayout.LayoutParams(0, -1, 1));
        box.setOnClickListener(v -> editAddress());
        FrameLayout tabs = new FrameLayout(this);
        count = label(13, TEXT);
        count.setGravity(Gravity.CENTER);
        count.setTypeface(Typeface.DEFAULT_BOLD);
        count.setBackground(round(0, 6, TEXT, 2));
        tabs.addView(count, new FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER));
        tabs.setOnClickListener(v -> showSheet(true));
        toolbar.addView(tabs, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView menu = button(toolbar, "⋮", R.string.browser_menu, () -> showSheet(false));
        menu.setTextSize(26);
        tip = row();
        tip.setBackgroundColor(PANEL);
        tip.setPadding(dp(10), 0, 0, 0);
        warning = label(12, 0xfffde68a);
        warning.setSingleLine(false);
        warning.setText(R.string.browser_notice);
        tip.addView(warning, flex());
        button(tip, "+ " + getString(R.string.browser_new), 0, this::newTab).setTextColor(BLUE);
        button(tip, "×", R.string.action_dismiss, () -> {
            dismissed = noticeKey();
            notice = false;
            fitControls();
        }).setTextSize(21);
        column.addView(tip, new LinearLayout.LayoutParams(-1, -2));
        content = new FrameLayout(this);
        content.setBackgroundColor(0xff10151c);
        column.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        canvas = new BrowserCanvasView(this);
        content.addView(canvas, new FrameLayout.LayoutParams(-1, -1));
        empty = label(14, DIM);
        empty.setGravity(Gravity.CENTER);
        empty.setText(R.string.browser_empty);
        empty.setOnClickListener(v -> editAddress());
        content.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        retry = label(15, BLUE);
        retry.setText(R.string.action_retry);
        retry.setPadding(dp(16), dp(16), dp(16), dp(16));
        retry.setOnClickListener(v -> {
            mountAttempts = 0;
            refresh();
        });
        content.addView(retry, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        progress = new ProgressBar(this);
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(BLUE));
        progress.setVisibility(View.GONE);
        content.addView(progress, new FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER));

        buildPill();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                keyboardVisible = insets.isVisible(WindowInsets.Type.ime());
                bottomInset = bars.bottom;
                v.setPadding(bars.left, bars.top, bars.right, insets.getInsets(WindowInsets.Type.ime()).bottom);
            } else {
                bottomInset = insets.getSystemWindowInsetBottom();
                keyboardVisible = bottomInset > dp(100);
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), keyboardVisible ? bottomInset : 0);
            }
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) pill.getLayoutParams();
            p.setMargins(dp(10), 0, dp(10), Math.max(bottomInset, dp(8)) + dp(AgentOverlay.LABEL_BOTTOM_DP) - dp(5));
            pill.setLayoutParams(p);
            fitControls();
            return insets;
        });
        root.requestFocus();
        setContentView(root);
    }

    private void buildPill() {
        pill = row();
        // A 38dp pill, with the same 48dp touch targets as the toolbar.
        pill.setBackground(new InsetDrawable(round(AgentOverlay.LABEL_FILL, 19, 0x1affffff, 1), 0, dp(5), 0, dp(5)));
        pill.setPadding(dp(12), 0, dp(5), 0);
        pill.setElevation(dp(2));
        dot = new View(this);
        int diameter = dp(AgentOverlay.LABEL_DOT_DP);
        pill.addView(dot, new LinearLayout.LayoutParams(diameter, diameter));
        agent = label(13, AgentOverlay.LABEL_TEXT);
        agent.setTypeface(AgentOverlay.LABEL_FONT);
        agent.setLetterSpacing(.01f);
        agent.setTextSize(TypedValue.COMPLEX_UNIT_PX, AgentOverlay.labelSizePx(getResources()));
        agent.setPadding(dp(8), 0, dp(12), 0);
        agent.setMaxWidth(dp(245));
        pill.addView(agent, new LinearLayout.LayoutParams(-2, -2, 1));
        divider = new View(this);
        divider.setBackgroundColor(0x28ffffff);
        pill.addView(divider, new LinearLayout.LayoutParams(dp(1), dp(16)));
        primary = pillAction("", this::primaryAction);
        separator = label(13, DIM);
        separator.setText("·");
        pill.addView(separator);
        end = pillAction(getString(R.string.browser_end_short), () -> finishTurn(false));
        root.addView(pill, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
    }

    private TextView pillAction(String text, Runnable click) {
        TextView action = button(pill, text, 0, click);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        action.setTextColor(AgentOverlay.LABEL_DOT);
        action.setTextSize(TypedValue.COMPLEX_UNIT_PX, AgentOverlay.labelSizePx(getResources()));
        action.setPadding(dp(10), 0, dp(10), 0);
        return action;
    }

    private String noticeKey() { return view.status().takeover() + "/" + view.page(); }

    private void fitControls() {
        if (view == null) return;
        visible(tip, notice && !keyboardVisible);
        visible(warning, notice && !keyboardVisible);
        visible(pill, view.status().state() != State.IDLE && !keyboardVisible && sheet == null);
    }

    private void refresh() {
        if (!active()) return;
        LocalView next = rpc.attach(canvas);
        OwnerStatus s = next.status();
        if (!s.available() || Prefs.isPaused(this) || auto && (s.state() == State.IDLE || s.state() == State.OWNER_TABS)) {
            hideOverlay();
            finish();
            return;
        }
        boolean owner = next.controlling();
        boolean tab = !next.page().isEmpty();
        boolean remote = !owner && s.state() == State.OWNER;
        boolean changed = view == null || !next.page().equals(view.page()) || s.takeover() != view.status().takeover()
                || s.state() != view.status().state() || !s.task().equals(view.status().task());
        if (changed || next.loaded() != view.loaded()) canvas.clearFrame();
        if (sheet != null && !changed) refreshSheet(view.status().tabs(), s.tabs());
        if (changed) {
            mountAttempts = 0;
            dismissSheet();
            stopEditing();
            if (surface != null) showSurface(null);
        }
        view = next;
        if (changed) {
            boolean manual = owner && s.task().isEmpty();
            watchOwner = AgentOverlay.sanitizeOwner(this, agentName(s.client()));
            agent.setText(switch (s.state()) {
                case READY -> getString(R.string.overlay_controlling, watchOwner);
                case WAITING -> getString(R.string.browser_wait);
                case OWNER -> getString(manual ? R.string.browser_agents_held
                        : owner ? R.string.browser_owner : R.string.browser_remote);
                case DISCONNECTED -> getString(R.string.browser_disconnected);
                case OWNER_TABS -> getString(R.string.browser_status_owner_tabs);
                case IDLE -> "";
            });
            dot.setBackground(round(owner ? GREEN : AgentOverlay.LABEL_DOT, 4, 0, 0));
            primary.setText(owner ? R.string.browser_return : R.string.browser_take);
            visible(divider, !remote);
            visible(primary, !remote && !manual && (!owner || tab));
            visible(separator, owner && tab && !manual);
            visible(end, owner);
            address.setEnabled(owner || idle());
            empty.setText(s.state() == State.IDLE && s.locked() ? R.string.browser_status_locked : R.string.browser_empty);
        }
        syncOverlay(s);
        primary.setEnabled(!busy);
        end.setEnabled(!busy);
        String n = Integer.toString(s.tabs().size());
        if (!n.contentEquals(count.getText())) {
            count.setText(n);
            ((View) count.getParent()).setContentDescription(getString(R.string.browser_tabs, s.tabs().size(), BrowserSessionManager.MAX_TABS));
        }
        notice = owner && !noticeKey().equals(dismissed) &&
                s.tabs().stream().anyMatch(t -> t.label().equals(next.page()) && t.agentUsed());
        fitControls();
        if (!address.isFocused()) displayAddress();
        visible(canvas, !owner && tab);
        boolean failed = owner && tab && !next.surface() && !busy && mountAttempts >= MAX_MOUNT_ATTEMPTS;
        visible(retry, failed);
        visible(empty, !tab || owner && next.url().isEmpty() && !returning && !failed);
        visible(progress, busy && (returning || owner && !next.surface() || !tab));
        if (owner && tab && !returning) {
            if (next.surface()) {
                if (!busy) mountAttempts = 0;
                if (surface == null) showSurface(rpc.surface(this, next));
            } else if (!busy) {
                showSurface(null);
                if (failed) return;
                mountAttempts++;
                command(until -> rpc.mount(next, this, until));
            }
        }
    }

    private void showSurface(View next) {
        if (surface == next) return;
        if (surface != null) content.removeView(surface);
        surface = next;
        if (next == null) return;
        next.setId(R.id.browser_private);
        next.setSaveFromParentEnabled(false);
        content.addView(next, 0, new FrameLayout.LayoutParams(-1, -1));
    }

    private String agentName(String id) {
        for (BridgeState.ConnectedClient c : BridgeState.get().connectedClients) {
            if (id.equals(c.clientId) && c.clientName != null && !c.clientName.isBlank()) return c.clientName.trim();
        }
        return getString(R.string.overlay_default_agent);
    }

    private void syncOverlay(OwnerStatus state) {
        PhoneAccessibilityService service = PhoneAccessibilityService.instance;
        if (service == null || busy || state.state() != State.READY || state.task().isEmpty()
                || Prefs.isPaused(this) || !Prefs.showOverlayEnabled(this)
                || service.blackScreen != null || LegacyScreenCapture.consentPending()) {
            hideOverlay();
            return;
        }
        // browserOverlay walks accessibility windows. Check the cheap switches on every poll.
        long now = SystemClock.uptimeMillis();
        if (service == overlayService && now < nextOverlayCheck) return;
        AgentOverlay next = service.browserOverlay();
        if (next != overlay) hideOverlay();
        overlayService = service;
        nextOverlayCheck = now + 1000;
        overlay = next;
        if (overlay != null) overlay.showBrowser(watchOwner);
    }

    void actionStarted(String client, String task) {
        if (!active() || busy || view == null || view.status().state() != State.READY) return;
        OwnerStatus live = rpc.localView().status();
        if (live.state() != State.READY || !task.equals(live.task()) || !client.equals(live.client())
                || !task.equals(view.status().task())) return;
        syncOverlay(live);
        if (overlay != null) overlay.browserActionStarted();
    }

    void actionEnded() {
        if (overlay == null) return;
        overlay.browserActionEnded();
        if (rpc.localView().status().state() != State.READY) hideOverlay();
    }

    void pointer(String page, long document, int x, int y, int scroll) {
        if (!active() || overlay == null || view == null || busy || sheet != null || !Prefs.showOverlayEnabled(this)
                || !view.page().equals(page) || view.document() != document || rpc.localView().status().state() != State.READY) return;
        int[] point = canvas.screen(x, y);
        if (point != null) overlay.browserPoint(point[0], point[1], scroll);
    }

    private void hideOverlay() {
        if (overlay != null) overlay.hideBrowser();
        overlay = null;
        overlayService = null;
    }

    private void primaryAction() {
        if (view.controlling()) finishTurn(true);
        else {
            hideOverlay();
            LocalView seen = view;
            command(until -> rpc.localTake(seen, until));
        }
    }

    private void finishTurn(boolean giveBack) {
        if (busy) return;
        LocalView seen = view;
        returning = true;
        AutofillManager autofill = getSystemService(AutofillManager.class);
        if (autofill != null) autofill.cancel();
        stopEditing();
        rpc.hideSurface(this, false);
        showSurface(null);
        command(until -> {
            rpc.localFinish(seen, giveBack, until);
            if (!giveBack) main.post(this::finish);
        });
    }

    private boolean idle() {
        return view.status().state() == State.IDLE && !view.status().locked() && !auto;
    }

    private void newTab() {
        dismissSheet();
        if (view.status().tabs().size() >= BrowserSessionManager.MAX_TABS) {
            hint(R.string.browser_limit);
            return;
        }
        LocalView seen = view;
        command(until -> {
            if (seen.status().state() == State.IDLE) rpc.localTake(seen, until);
            rpc.newTab(seen.controlling() ? seen : rpc.localView(), this, until);
            main.post(() -> {
                if (active()) {
                    refresh();
                    editAddress();
                }
            });
        });
    }

    static String address(String typed) { return BrowserAddress.normalize(typed); }

    private void displayAddress() {
        String url = view.url();
        String text = url.equals("about:blank") ? "" : url;
        if (!address.isFocused()) text = BrowserAddress.display(text);
        if (!text.contentEquals(address.getText())) address.setText(text);
    }

    private void editAddress() {
        if (view == null || !active() || !view.controlling() && !idle()) return;
        address.requestFocus();
        getSystemService(InputMethodManager.class).showSoftInput(address, 0);
    }

    private void stopEditing() {
        if (address.isFocused()) {
            root.requestFocus();
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(address.getWindowToken(), 0);
        }
    }

    private void submit() {
        if (!address.isEnabled() || address.length() == 0 || busy) return;
        String url = address(address.getText().toString());
        stopEditing();
        if (!view.page().isEmpty()) {
            navigate(Navigation.GO, url);
            return;
        }
        LocalView seen = view;
        command(until -> {
            if (!seen.controlling()) rpc.localTake(seen, until);
            rpc.newTab(seen.controlling() ? seen : rpc.localView(), this, until);
            rpc.localNavigate(rpc.localView(), Navigation.GO, url, until);
        });
    }

    private void navigate(Navigation action, String value) {
        dismissSheet();
        stopEditing();
        LocalView seen = view;
        command(until -> rpc.localNavigate(seen, action, value, until));
    }

    // A sheet in the same secure window. No second activity, dialog or accessibility tree.
    private void showSheet(boolean tabs) {
        if (view == null || sheet != null || returning) return;
        stopEditing();
        sheet = new FrameLayout(this);
        sheet.setId(R.id.browser_private);
        sheet.setBackgroundColor(0x88000000);
        sheet.setOnClickListener(v -> dismissSheet());
        LinearLayout panel = column();
        panel.setClickable(true);
        panel.setPadding(dp(14), dp(10), dp(14), bottomInset + dp(14));
        panel.setBackground(round(PANEL, 24, 0x22ffffff, 1));
        View handle = new View(this);
        handle.setBackground(round(0xff677181, 3, 0, 0));
        LinearLayout.LayoutParams grab = new LinearLayout.LayoutParams(dp(38), dp(4));
        grab.gravity = Gravity.CENTER_HORIZONTAL;
        grab.bottomMargin = dp(8);
        panel.addView(handle, grab);
        if (tabs) tabList(panel);
        else menu(panel);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        sheet.addView(scroll, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        root.addView(sheet, new FrameLayout.LayoutParams(-1, -1));
        panel.setTranslationY(dp(48));
        panel.animate().translationY(0).setDuration(170).start();
        fitControls();
    }

    private void refreshSheet(List<TabInfo> before, List<TabInfo> after) {
        if (before.size() != after.size()) {
            dismissSheet();
            return;
        }
        for (int i = 0; i < after.size(); i++) {
            TabInfo old = before.get(i), tab = after.get(i);
            if (!old.label().equals(tab.label()) || old.agentUsed() != tab.agentUsed()) {
                dismissSheet();
                return;
            }
            if (!tabTitles.isEmpty() && !old.title().equals(tab.title())) {
                tabTitles.get(i).setText(tabTitle(tab, BrowserAddress.display(rpc.tabOrigin(tab.label()))));
            }
        }
    }

    private String tabTitle(TabInfo tab, String host) {
        if (!tab.title().isEmpty()) return tab.title();
        return host.isEmpty() ? getString(R.string.browser_new) : host;
    }

    private void tabList(LinearLayout panel) {
        boolean edit = (view.controlling() || idle()) && !busy;
        List<TabInfo> tabs = view.status().tabs();
        boolean full = tabs.size() >= BrowserSessionManager.MAX_TABS;
        LinearLayout header = row();
        TextView title = label(18, TEXT);
        title.setText(getString(R.string.browser_tabs, tabs.size(), BrowserSessionManager.MAX_TABS));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, flex());
        TextView add = button(header, "+ " + getString(R.string.browser_new), 0, this::newTab);
        add.setTextColor(BLUE);
        enabled(add, edit && !full);
        panel.addView(header);
        if (full || !view.controlling() && !idle()) {
            TextView help = label(12, DIM);
            help.setSingleLine(false);
            help.setText(full ? R.string.browser_limit : R.string.browser_watch_hint);
            help.setPadding(0, 0, 0, dp(10));
            panel.addView(help);
        }
        for (TabInfo tab : tabs) {
            LinearLayout row = row();
            boolean selected = tab.label().equals(view.page());
            row.setBackground(round(selected ? 0xff20344c : 0xff232932, 15, selected ? 0x885ab4ff : 0, 1));
            LinearLayout lines = column();
            lines.setPadding(dp(14), dp(10), dp(6), dp(10));
            TextView name = label(15, TEXT);
            String host = BrowserAddress.display(rpc.tabOrigin(tab.label()));
            name.setText(tabTitle(tab, host));
            tabTitles.add(name);
            lines.addView(name);
            TextView detail = label(12, tab.agentUsed() ? 0xfffde68a : GREEN);
            detail.setText(getString(tab.agentUsed() ? R.string.browser_used : R.string.browser_clean)
                    + (host.isEmpty() ? "" : "  ·  " + host));
            lines.addView(detail);
            row.addView(lines, flex());
            if (edit) {
                row.setOnClickListener(v -> navigate(Navigation.SELECT, tab.label()));
                button(row, "×", R.string.browser_close_tab, () -> navigate(Navigation.CLOSE, tab.label())).setTextSize(22);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = dp(8);
            panel.addView(row, lp);
        }
        if (view.controlling()) {
            LinearLayout quick = row();
            action(quick, Navigation.BACK, "←", R.string.browser_back, edit && view.back());
            action(quick, Navigation.FORWARD, "→", R.string.browser_forward, edit && view.forward());
            action(quick, Navigation.RELOAD, "↻", R.string.browser_reload, edit && !tabs.isEmpty());
            action(quick, Navigation.MODE, getString(view.mode() == Mode.MOBILE ? R.string.browser_pc : R.string.browser_mobile),
                    modeLabel(), edit && !tabs.isEmpty());
            panel.addView(quick);
        }
    }

    private int modeLabel() {
        return view.mode() == Mode.MOBILE ? R.string.browser_desktop_view : R.string.browser_mobile_view;
    }

    private void action(LinearLayout quick, Navigation nav, String icon, int description, boolean allowed) {
        TextView v = button(quick, icon, description, () -> navigate(nav, ""));
        v.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1));
        v.setTextSize(nav == Navigation.MODE ? 13 : 22);
        enabled(v, allowed);
    }

    private void menu(LinearLayout panel) {
        if (view.controlling()) {
            boolean page = !view.page().isEmpty() && !busy;
            item(panel, R.string.browser_reload, page, () -> navigate(Navigation.RELOAD, ""));
            item(panel, R.string.browser_back, page && view.back(), () -> navigate(Navigation.BACK, ""));
            item(panel, R.string.browser_forward, page && view.forward(), () -> navigate(Navigation.FORWARD, ""));
            item(panel, modeLabel(), page, () -> navigate(Navigation.MODE, ""));
            item(panel, R.string.browser_end, !busy, () -> finishTurn(false)).setTextColor(0xffff9c99);
        } else {
            item(panel, R.string.browser_reset_zoom, true, canvas::resetZoom);
            if (view.status().state() == State.READY || view.status().state() == State.WAITING) {
                LocalView seen = view;
                item(panel, R.string.browser_end, !busy, () -> command(until -> {
                    rpc.endWatching(seen, until);
                    main.post(this::finish);
                })).setTextColor(0xffff9c99);
            }
        }
        item(panel, R.string.browser_close_view, true, this::finish);
    }

    private TextView item(LinearLayout panel, int text, boolean allowed, Runnable run) {
        TextView item = button(panel, getString(text), 0, () -> {
            dismissSheet();
            run.run();
        });
        item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        item.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(48)));
        item.setTextSize(16);
        enabled(item, allowed);
        return item;
    }

    private void dismissSheet() {
        if (sheet == null) return;
        root.removeView(sheet);
        sheet = null;
        tabTitles.clear();
        fitControls();
    }

    private interface Command {
        void run(long deadline) throws BridgeException, BrowserException;
    }

    private void command(Command work) {
        if (busy || !active()) return;
        busy = true;
        primary.setEnabled(false);
        end.setEnabled(false);
        worker.execute(() -> {
            try {
                work.run(SystemClock.uptimeMillis() + 30000);
            } catch (BrowserException error) {
                int message = switch (error.code) {
                    case "tab_limit" -> R.string.browser_limit;
                    case "blocked_scheme", "invalid_url", "protected_ui", "blocked_host", "blocked_address" ->
                            R.string.browser_invalid;
                    default -> R.string.toast_browser_failed;
                };
                main.post(() -> hint(message));
            } catch (BridgeException | RuntimeException ignored) {
                main.post(() -> hint(R.string.toast_browser_failed));
            } finally {
                main.post(() -> {
                    busy = false;
                    if (returning) mountAttempts = 0;
                    returning = false;
                    refresh();
                });
            }
        });
    }

    private void hint(int message) {
        if (resumed) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView label(int size, int color) {
        TextView v = new TextView(this);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setSingleLine();
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }

    private TextView button(LinearLayout row, String text, int description, Runnable click) {
        TextView b = label(14, TEXT);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        if (description != 0) b.setContentDescription(getString(description));
        b.setMinimumWidth(dp(48));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setFocusable(true);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x30ffffff), null, round(TEXT, 18, 0, 0)));
        b.setOnClickListener(v -> click.run());
        row.addView(b, new LinearLayout.LayoutParams(-2, dp(row == tip ? 40 : 48)));
        return b;
    }

    private GradientDrawable round(int color, int radius, int border, int width) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(radius));
        bg.setColor(color);
        if (border != 0) bg.setStroke(dp(width), border);
        return bg;
    }

    private static void enabled(View v, boolean allow) {
        v.setEnabled(allow);
        v.setAlpha(allow ? 1 : .4f);
    }

    private static void visible(View v, boolean show) { v.setVisibility(show ? View.VISIBLE : View.GONE); }
    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private static LinearLayout.LayoutParams flex() { return new LinearLayout.LayoutParams(0, -2, 1); }
}
