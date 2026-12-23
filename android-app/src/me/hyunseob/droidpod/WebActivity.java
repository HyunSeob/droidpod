package me.hyunseob.droidpod;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;
import java.util.Locale;

/**
 * A page of phone_web in the owner's hands: to log in, to pay or to show that
 * they are no robot. A client can only ask for it; the owner opens it from the
 * notification and ends it with Done. Until then the client gets nothing from
 * the page, and what is on this screen is in no tree or screenshot.
 */
public final class WebActivity extends Activity {
    private static final String CHANNEL_ID = "web_page";
    private static final int NOTIFICATION_ID = 41;
    private static WebPages.Tab waiting;
    private static WebActivity open;

    private WebPages.Tab tab;
    private LinearLayout root;
    private CheckBox stay;
    private TextView address;
    private TextView warning;

    /** Whether a request would reach the owner at all. */
    static boolean canInvite(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
        return nm.areNotificationsEnabled() && (ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    /** Tells the owner that a client asks for them. The newest request replaces an unanswered one. */
    static synchronized void invite(Context ctx, WebPages.Tab t) {
        if (waiting != null && waiting != t && !waiting.shown) waiting.withOwner = false;
        waiting = t;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, ctx.getString(R.string.channel_web_name), NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription(ctx.getString(R.string.channel_web_desc));
        nm.createNotificationChannel(ch);
        PendingIntent show = PendingIntent.getActivity(ctx, NOTIFICATION_ID,
                new Intent(ctx, WebActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        // Other apps and clients can read notifications, and a path can be a secret link.
        String text = ctx.getString(R.string.web_needs_you_text, asker(ctx, t), WebText.origin(t.url));
        nm.notify(NOTIFICATION_ID, new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_droidpod)
                .setContentTitle(ctx.getString(R.string.web_needs_you, SafeUrls.hostOf(t.url)))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(show)
                .setOngoing(true)
                .build());
    }

    private static String asker(Context ctx, WebPages.Tab t) {
        return t.clientName.isEmpty() ? ctx.getString(R.string.app_name) : t.clientName;
    }

    /** Takes back a request, unless the owner has the page in front of them. */
    static synchronized void withdraw(Context ctx, WebPages.Tab t) {
        if (t.shown) return;
        t.withOwner = false;
        if (waiting != t) return;
        waiting = null;
        ctx.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    /** The page is gone: nothing is left to ask for or to show. Runs on the main thread. */
    static void closeFor(Context ctx, WebPages.Tab t) {
        WebActivity a;
        synchronized (WebActivity.class) {
            if (waiting == t) {
                waiting = null;
                ctx.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
            }
            a = open;
        }
        if (a != null && a.tab == t) {
            a.release();
            a.finishAndRemoveTask();
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        synchronized (WebActivity.class) {
            tab = waiting;
            if (tab != null && tab.withOwner && tab.view != null && tab.view.getParent() == null) tab.shown = true;
        }
        // Started late, or again after the page was given back: there is nothing to show.
        if (tab == null || !tab.withOwner || tab.view == null || tab.view.getParent() != null || Prefs.isPaused(this)) {
            if (tab != null && tab.view != null && tab.view.getParent() == null) tab.shown = false;
            tab = null;
            finishAndRemoveTask();
            return;
        }
        open = this;
        // Passwords are typed here.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        root = new LinearLayout(this);
        // Keeps all of this, the address too, out of what remote clients read; see isOwnerOnlyNode.
        root.setId(R.id.web_page);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F1215"));
        root.setFitsSystemWindows(true);
        int pad = Math.round(12 * getResources().getDisplayMetrics().density);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(pad, pad / 2, pad, pad / 2);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView asked = new TextView(this);
        asked.setText(getString(R.string.web_asked_by, asker(this, tab)));
        asked.setTextColor(Color.parseColor("#B4BCC4"));
        asked.setTextSize(12);
        words.addView(asked);
        address = new TextView(this);
        address.setTextSize(15);
        // An address reads from the left in every language, or its parts trade places.
        address.setTextDirection(View.TEXT_DIRECTION_LTR);
        words.addView(address);
        warning = new TextView(this);
        warning.setTextColor(Color.parseColor("#FF7B72"));
        warning.setTextSize(13);
        words.addView(warning);
        stay = new CheckBox(this);
        stay.setText(R.string.web_stay_signed_in);
        stay.setTextColor(Color.parseColor("#B4BCC4"));
        stay.setChecked(true);
        words.addView(stay);
        bar.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button done = new Button(this);
        done.setText(R.string.web_done);
        done.setOnClickListener(v -> giveBack());
        bar.addView(done);
        root.addView(bar);
        tab.context.setBaseContext(this);
        tab.view.getSettings().setLoadsImagesAutomatically(true);
        tab.addressChanged = this::showAddress;
        showAddress(tab.view.getUrl());
        root.addView(tab.view, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        tab.view.requestFocus();
    }

    /**
     * The address as the browser has it, so a page cannot dress it up. The host
     * is bright and never cut: "bank.example.evil.com" must show its end. A host
     * with foreign letters stays in its xn-- form.
     */
    private void showAddress(String url) {
        String all = WebText.address(url);
        int from = all.indexOf("://") + 3;
        int end = WebText.origin(url).length();
        String path = all.substring(end);
        SpannableString shown = new SpannableString(all.substring(0, end) + (path.length() > 60 ? path.substring(0, 60) + "…" : path));
        shown.setSpan(new ForegroundColorSpan(Color.parseColor("#8B949E")), 0, shown.length(), 0);
        if (from >= 3 && end > from) {
            shown.setSpan(new ForegroundColorSpan(Color.parseColor("#F1F3F5")), from, end, 0);
            shown.setSpan(new StyleSpan(Typeface.BOLD), from, end, 0);
        }
        address.setText(shown);
        boolean plain = !all.toLowerCase(Locale.ROOT).startsWith("https://");
        boolean odd = ("." + SafeUrls.hostOf(all)).contains(".xn--");
        warning.setText(plain ? R.string.web_not_secure : R.string.web_odd_letters);
        warning.setVisibility(plain || odd ? View.VISIBLE : View.GONE);
    }

    private void giveBack() {
        WebPages.Tab t = tab;
        if (t == null) return;
        boolean keep = stay.isChecked();
        release();
        synchronized (WebActivity.class) {
            if (waiting == t) waiting = null;
        }
        getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
        WebPages.get(this).handBack(t, keep);
        finishAndRemoveTask();
    }

    /** Takes the page off this screen, back to where nobody sees it. */
    private void release() {
        WebPages.Tab t = tab;
        tab = null;
        if (open == this) open = null;
        if (t == null || t.view == null) return;
        t.shown = false;
        t.addressChanged = null;
        root.removeView(t.view);
        t.context.setBaseContext(getApplicationContext());
        t.view.getSettings().setLoadsImagesAutomatically(false);
        WebPages.hide(t);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        goBack();
    }

    /** Back goes through the page first, then leaves it waiting. */
    private void goBack() {
        if (tab != null && tab.view != null && tab.view.canGoBack()) tab.view.goBack();
        else finish();
    }

    /** The notification would cover the address, which is what the owner has to read. */
    @Override
    protected void onStart() {
        super.onStart();
        if (tab != null) getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    /** Left without Done: the notification is the way back. */
    @Override
    protected void onStop() {
        if (tab != null && tab.withOwner && !tab.gone && !isChangingConfigurations()) invite(this, tab);
        super.onStop();
    }

    /** The owner turned to another request, so this one is over. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        boolean other;
        synchronized (WebActivity.class) {
            other = waiting != null && waiting != tab;
        }
        if (!other) return;
        WebPages.Tab t = tab;
        boolean keep = stay != null && stay.isChecked();
        release();
        if (t != null) WebPages.get(this).handBack(t, keep);
        recreate();
    }

    @Override
    protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
