package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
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
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;

/** Private, on-device viewer. Its lifetime is deliberately independent of the owner's turn. */
public final class BrowserActivity extends Activity {
    private static final int TEXT = 0xfff1f3f5, DIM = 0xff9aa4b0, BUTTON = 0xff262c34, GREEN = 0xff1f7a31;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "browser-phone"));
    private final List<CountDownLatch> closing = new ArrayList<>();
    private BrowserRpc rpc;
    private LocalView view;
    private BrowserCanvasView canvas;
    private TextView badge, warning, empty;
    private EditText address;
    private LinearLayout tabs, actions, strip, nav;
    private Button primary, end, keyboard, add, back, forward, reload, go;
    private boolean auto, resumed, keyboardVisible, busy, notice;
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
        if (acceptLaunch(getIntent())) build();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasExtra(BrowserDisplay.AUTO) && rpc.localOwner()) return;
        if (acceptLaunch(intent)) setIntent(intent);
    }

    private boolean acceptLaunch(Intent intent) {
        auto = intent.hasExtra(BrowserDisplay.AUTO);
        if (!auto || rpc.localOwner() || BrowserDisplay.valid(this, intent.getIntExtra(BrowserDisplay.AUTO, -1))) {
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
        if (acceptLaunch(getIntent())) poll.run();
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(poll);
        BrowserDisplay.paused(this);
        if (canvas != null) {
            rpc.detach(canvas);
            canvas.clearFrame(false);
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
        worker.shutdown();
        super.onDestroy();
    }

    void dismissWatch(CountDownLatch gone) {
        if (auto && resumed && !rpc.localOwner()) {
            if (gone != null) closing.add(gone);
            finish();
        } else if (gone != null) gone.countDown();
    }

    private void build() {
        LinearLayout root = row();
        root.setId(R.id.browser_private);
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff141619);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets padding = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                keyboardVisible = insets.isVisible(WindowInsets.Type.ime());
                v.setPadding(padding.left, padding.top, padding.right, padding.bottom);
            } else {
                int bottom = insets.getSystemWindowInsetBottom();
                keyboardVisible = bottom > dp(100);
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), bottom);
            }
            fitControls();
            return insets;
        });
        LinearLayout top = row();
        badge = label(12, TEXT);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(dp(8), dp(5), dp(8), dp(5));
        top.addView(badge, flex());
        keyboard = button(top, "⌨", R.string.browser_keyboard, () -> canvas.keyboard(!keyboardVisible || !canvas.isFocused()));
        button(top, "×", R.string.browser_close_view, this::finish);
        root.addView(top);

        actions = row();
        primary = button(actions, "", 0, this::primaryAction);
        primary.setLayoutParams(flex());
        primary.setBackground(round(GREEN));
        end = button(actions, getString(R.string.browser_end), 0, () -> finishTurn(false));
        end.setTextColor(0xffffa49e);
        button(actions, "1×", R.string.browser_reset_zoom, () -> canvas.resetZoom());
        root.addView(actions);
        warning = label(12, 0xffffd18b);
        warning.setPadding(dp(12), dp(6), dp(12), dp(6));
        warning.setText(R.string.browser_notice);
        root.addView(warning);

        strip = row();
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        tabs = row();
        scroll.addView(tabs);
        strip.addView(scroll, flex());
        add = button(strip, "+", R.string.browser_new, this::newTab);
        root.addView(strip);

        nav = row();
        back = button(nav, "←", R.string.browser_back, () -> navigate(Navigation.BACK, ""));
        forward = button(nav, "→", R.string.browser_forward, () -> navigate(Navigation.FORWARD, ""));
        reload = button(nav, "↻", R.string.browser_reload, () -> navigate(Navigation.RELOAD, ""));
        address = new EditText(this);
        address.setId(R.id.browser_private);
        address.setSaveEnabled(false);
        address.setSingleLine();
        address.setSelectAllOnFocus(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        address.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8192)});
        address.setTextSize(14);
        address.setTextColor(TEXT);
        address.setHintTextColor(DIM);
        address.setHint(R.string.browser_address);
        address.setBackground(round(BUTTON));
        address.setPadding(dp(10), dp(9), dp(8), dp(9));
        address.setOnEditorActionListener((v, action, key) -> {
            if (action == EditorInfo.IME_ACTION_GO || key != null && key.getKeyCode() == KeyEvent.KEYCODE_ENTER) {
                if (key == null || key.getAction() == KeyEvent.ACTION_DOWN) submit();
                return true;
            }
            return false;
        });
        nav.addView(address, flex());
        go = button(nav, "➜", R.string.browser_go, this::submit);
        root.addView(nav);
        empty = label(14, DIM);
        empty.setGravity(Gravity.CENTER);
        empty.setText(R.string.browser_empty);
        root.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        canvas = new BrowserCanvasView(this, this::input, () -> hint(R.string.browser_watch_hint));
        canvas.setOnFocusChangeListener((v, focused) -> fitControls());
        root.addView(canvas, new LinearLayout.LayoutParams(-1, 0, 1));
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        setContentView(root);
    }

    // Leave space for the page and the IME even on a phone turned sideways.
    private void fitControls() {
        if (canvas == null) return;
        boolean typing = keyboardVisible && canvas.isFocused();
        visible(actions, !keyboardVisible);
        visible(strip, !keyboardVisible);
        visible(nav, !typing);
        visible(warning, notice && !keyboardVisible);
    }

    private void refresh() {
        if (!resumed || isFinishing()) return;
        LocalView next = rpc.attach(canvas);
        OwnerStatus s = next.status();
        if (!s.available() || Prefs.isPaused(this) || auto && s.state() == State.IDLE) {
            finish();
            return;
        }
        boolean owner = next.controlling();
        boolean idle = s.state() == State.IDLE && !s.locked();
        boolean editing = idle || owner;
        boolean tab = !next.page().isEmpty();
        boolean change = view == null || !next.page().equals(view.page()) || next.loaded() != view.loaded()
                || s.takeover() != view.status().takeover();
        boolean rebuild = view == null || owner != view.controlling() || !s.tabs().equals(view.status().tabs())
                || !next.page().equals(view.page());
        if (change) canvas.clearFrame(owner);
        else if (next.document() != view.document()) canvas.cancelGesture();
        if (view != null && view.controlling() && !owner) {
            address.clearFocus();
            address.setText("");
        }
        view = next;
        int state = switch (s.state()) {
            case READY -> R.string.browser_watch;
            case WAITING -> R.string.browser_wait;
            case OWNER -> owner ? R.string.browser_owner : R.string.browser_remote;
            case DISCONNECTED -> R.string.browser_disconnected;
            case OWNER_TABS -> R.string.browser_status_owner_tabs;
            case IDLE -> idle ? R.string.browser_status_idle : R.string.browser_status_locked;
        };
        String text = getString(state);
        if (!text.contentEquals(badge.getText())) {
            badge.setText(text);
            badge.setBackground(round(owner ? 0xff19462b : 0xff243447));
        }
        visible(primary, idle || (owner ? !s.task().isEmpty() && tab : s.state() != State.OWNER && s.state() != State.IDLE));
        String action = getString(idle ? R.string.browser_new : owner ? R.string.browser_return : R.string.browser_take);
        if (!action.contentEquals(primary.getText())) primary.setText(action);
        primary.setEnabled(!busy);
        visible(end, owner);
        end.setEnabled(!busy);
        visible(keyboard, owner && tab);
        notice = s.tabs().stream().anyMatch(t -> t.label().equals(next.page()) && t.agentUsed());
        fitControls();
        visible(add, editing);
        visible(empty, !tab);
        visible(canvas, tab);
        back.setEnabled(owner && tab);
        forward.setEnabled(owner && tab);
        reload.setEnabled(owner && tab);
        go.setEnabled(editing);
        address.setEnabled(editing);
        if (!address.isFocused()) {
            String url = "about:blank".equals(next.url()) ? "" : next.url();
            if (!url.contentEquals(address.getText())) address.setText(url);
        }
        if (rebuild) drawTabs();
        if (change && address.isFocused() && !editing) address.clearFocus();
    }

    private void drawTabs() {
        tabs.removeAllViews();
        boolean owner = view.controlling();
        for (TabInfo tab : view.status().tabs()) {
            String name = tab.label() + (tab.title().isEmpty() ? "" : " · " + tab.title());
            Button select = button(tabs, name, 0, () -> navigate(Navigation.SELECT, tab.label()));
            select.setId(R.id.browser_private);
            select.setMaxWidth(dp(152));
            select.setSingleLine();
            select.setEllipsize(TextUtils.TruncateAt.END);
            select.setEnabled(owner);
            if (view.page().equals(tab.label())) {
                select.setBackground(round(0xff284562));
                select.post(() -> select.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                        select.getWidth(), select.getHeight()), true));
            }
            if (owner) button(tabs, "×", R.string.browser_close_tab, () -> navigate(Navigation.CLOSE, tab.label()));
        }
    }

    private void primaryAction() {
        if (view.controlling()) finishTurn(true);
        else if (view.status().state() == State.IDLE) newTab();
        else {
            LocalView seen = view;
            command(until -> rpc.localTake(seen, until));
        }
    }

    private void finishTurn(boolean giveBack) {
        LocalView seen = view;
        if (busy) return;
        canvas.finishInput();
        command(until -> rpc.localFinish(seen, giveBack, until));
    }

    private void newTab() {
        if (view.status().tabs().size() >= BrowserSessionManager.MAX_TABS) {
            hint(R.string.browser_limit);
            return;
        }
        navigate(Navigation.OPEN, "");
    }

    static String address(String typed) {
        String url = typed.trim();
        return url.matches("(?i)^[a-z][a-z0-9+.\\-]*:.*") && !url.matches("^[^:/]+\\.[^:/]+:[0-9]+([/?#].*)?$")
                ? url : "https://" + url;
    }

    private void submit() {
        if (!address.isEnabled() || address.length() == 0 || busy) return;
        String url = address(address.getText().toString());
        address.clearFocus();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(address.getWindowToken(), 0);
        navigate(view.page().isEmpty() ? Navigation.OPEN : Navigation.GO, url);
    }

    private void navigate(Navigation action, String value) {
        LocalView seen = view;
        address.clearFocus();
        command(until -> {
            LocalView target = seen;
            if (seen.status().state() == State.IDLE) {
                if (!value.isEmpty()) rpc.checkAddress(value);
                rpc.localTake(seen, until);
                target = rpc.localView();
            }
            rpc.localNavigate(target, action, value, until);
            if (action == Navigation.OPEN && value.isEmpty()) main.post(() -> {
                if (!resumed || !rpc.localView().controlling()) return;
                address.setText("");
                address.requestFocus();
                getSystemService(InputMethodManager.class).showSoftInput(address, 0);
            });
        });
    }

    private interface Command {
        void run(long deadline) throws BridgeException, BrowserException;
    }

    private void command(Command work) {
        if (busy || !resumed) return;
        busy = true;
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
                    refresh();
                });
            }
        });
    }

    private void input(OwnerInput input) {
        LocalView seen = view;
        if (seen == null || !seen.controlling() || worker.isShutdown()) return;
        long until = SystemClock.uptimeMillis() + 2500;
        worker.execute(() -> {
            try {
                rpc.localInput(seen, input, until);
            } catch (BrowserException | BridgeException | RuntimeException ignored) {
                // A stale input must never be replayed against a later document or turn.
                main.post(this::refresh);
            }
        });
    }

    private void hint(int message) {
        if (resumed) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        layout.setPadding(dp(3), dp(1), dp(3), dp(1));
        return layout;
    }

    private TextView label(int size, int color) {
        TextView v = new TextView(this);
        v.setTextSize(size);
        v.setTextColor(color);
        return v;
    }

    private Button button(LinearLayout row, String text, int description, Runnable click) {
        Button b = new Button(this);
        b.setText(text);
        if (description != 0) b.setContentDescription(getString(description));
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(dp(42));
        b.setMinHeight(dp(42));
        b.setMinimumHeight(dp(42));
        b.setTextSize(description == 0 ? 14 : 18);
        b.setTextColor(TEXT);
        b.setBackground(round(BUTTON));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setOnClickListener(v -> click.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(2), dp(1), dp(2), dp(1));
        row.addView(b, lp);
        return b;
    }

    private GradientDrawable round(int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(color);
        return bg;
    }

    private static void visible(View v, boolean show) { v.setVisibility(show ? View.VISIBLE : View.GONE); }
    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private static LinearLayout.LayoutParams flex() { return new LinearLayout.LayoutParams(0, -2, 1); }
}
