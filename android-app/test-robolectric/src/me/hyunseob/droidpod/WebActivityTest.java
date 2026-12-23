package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.MutableContextWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.WebView;
import android.widget.CheckBox;
import android.widget.TextView;
import java.util.Collections;
import java.util.TreeSet;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;

/** The page a client hands to the owner: what the owner is told, and what happens to the login. */
@RunWith(RobolectricTestRunner.class)
public class WebActivityTest {
    private static final int NOTIFICATION = 41;
    private Application app;

    @Before
    public void setup() {
        TestApp.reset();
        TestApp.allow(true, false, false, false);
        app = TestApp.app();
    }

    @Test
    public void notificationNamesTheSiteAndTheClientButNotThePath() {
        invite("Claude\n\u202eevil", "https://shop.example/reset/s3cret?token=abc");
        Notification n = notification();
        assertEquals("Login request: shop.example", n.extras.getString(Notification.EXTRA_TITLE));
        assertEquals("Opens https://shop.example. Asked by Claude evil", n.extras.getString(Notification.EXTRA_TEXT));
    }

    @Test
    public void ownerSeesTheRealAddress() {
        invite("Claude", "https://bank.example@evil.example/login?next=bank.example");
        Activity a = open().get();
        assertNotNull(text(a, "https://evil.example/login"));
        assertNotNull(text(a, "Website login · asked by Claude"));
        assertNull(text(a, app.getString(R.string.web_not_secure)));
        assertNull("the notification would cover the address", notification());
        assertTrue((a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        View root = ((ViewGroup) a.findViewById(android.R.id.content)).getChildAt(0);
        assertEquals("the address is as private as the page", R.id.web_page, root.getId());
    }

    @Test
    public void ownerIsWarnedAboutPlainHttpAndForeignLetters() {
        WebPages.Tab t = invite("Claude", "http://shop.example/");
        Activity a = open().get();
        assertNotNull(text(a, app.getString(R.string.web_not_secure)));
        t.addressChanged.accept("https://www.xn--80ak6aa92e.com/");
        assertNotNull(text(a, "https://www.xn--80ak6aa92e.com/"));
        assertNotNull(text(a, app.getString(R.string.web_odd_letters)));
        t.addressChanged.accept("https://shop.example/");
        assertNull(text(a, app.getString(R.string.web_not_secure)));
        assertNull(text(a, app.getString(R.string.web_odd_letters)));
    }

    @Test
    public void doneGivesThePageBackAndKeepsTheLogin() {
        WebPages.Tab t = invite("Claude", "https://shop.example/login");
        Activity a = open().get();
        assertTrue(t.shown);
        text(a, app.getString(R.string.web_done)).performClick();
        assertFalse(t.withOwner);
        assertFalse(t.shown);
        assertNull(t.view.getParent());
        assertTrue(a.isFinishing());
        assertNull(notification());
        assertEquals(new TreeSet<>(Collections.singleton("shop.example")), WebPages.sites(app));
    }

    @Test
    public void loginIsNotKeptWhenTheOwnerSaysSo() {
        WebPages.Tab t = invite("Claude", "https://shop.example/login");
        Activity a = open().get();
        ((CheckBox) text(a, app.getString(R.string.web_stay_signed_in))).setChecked(false);
        text(a, app.getString(R.string.web_done)).performClick();
        assertTrue(WebPages.sites(app).isEmpty());
        assertTrue("forgotten when the page closes", t.forget.contains("shop.example"));
    }

    @Test
    public void backLeavesThePageWaiting() {
        WebPages.Tab t = invite("Claude", "https://shop.example/login");
        ActivityController<WebActivity> c = open();
        c.get().onBackPressed();
        assertTrue(c.get().isFinishing());
        c.pause().stop().destroy();
        assertTrue(t.withOwner);
        assertFalse(t.shown);
        assertNotNull("the way back to it", notification());
    }

    @Test
    public void clientMovingOnWithdrawsOnlyWhatTheOwnerHasNotOpen() {
        WebPages.Tab t = invite("Claude", "https://shop.example/login");
        ActivityController<WebActivity> c = open();
        WebActivity.withdraw(app, t);
        assertTrue("the owner is on it", t.withOwner);
        c.pause().stop().destroy();
        WebActivity.withdraw(app, t);
        assertFalse(t.withOwner);
        assertNull(notification());
    }

    @Test
    public void openingAnotherRequestEndsTheFirst() {
        WebPages.Tab first = invite("Claude", "https://one.example/");
        ActivityController<WebActivity> c = open();
        WebPages.Tab second = invite("ChatGPT", "https://two.example/");
        assertTrue("a request does not take the page away", first.shown);
        c.newIntent(new Intent());
        TestApp.settle();
        assertFalse(first.withOwner);
        assertFalse(first.shown);
        assertTrue(second.withOwner);
    }

    @Test
    public void nothingToShowWithoutARequestOrWhilePaused() {
        assertTrue(Robolectric.buildActivity(WebActivity.class).create().get().isFinishing());
        WebPages.Tab t = invite("Claude", "https://shop.example/");
        InputPauseGuard.setPaused(app, true);
        assertTrue(Robolectric.buildActivity(WebActivity.class).create().get().isFinishing());
        assertFalse(t.shown);
    }

    @Test
    public void requestNeedsNotifications() {
        assertTrue(WebActivity.canInvite(app));
        shadowOf(app.getSystemService(NotificationManager.class)).setNotificationsEnabled(false);
        assertFalse(WebActivity.canInvite(app));
    }

    @Test
    public void pageIsClosedOrAbsentForAClientThatOpenedNone() throws Exception {
        try {
            WebPages.get(app).run(new JSONObject().put("action", "read"), "c", "Claude", Long.MAX_VALUE);
            org.junit.Assert.fail("expected no_page");
        } catch (BridgeException e) {
            assertEquals("no_page", e.code);
        }
    }

    private WebPages.Tab invite(String client, String url) {
        WebPages.Tab t = new WebPages.Tab(client);
        t.clientName = WebText.name(client);
        t.context = new MutableContextWrapper(app);
        t.view = new WebView(t.context);
        t.view.loadUrl(url);
        t.url = url;
        t.withOwner = true;
        WebActivity.invite(app, t);
        return t;
    }

    private static ActivityController<WebActivity> open() {
        return Robolectric.buildActivity(WebActivity.class).setup();
    }

    private Notification notification() {
        return shadowOf(app.getSystemService(NotificationManager.class)).getNotification(NOTIFICATION);
    }

    /** The visible text view that says exactly this, or null. */
    private static TextView text(Activity a, String words) {
        return text(a.findViewById(android.R.id.content), words);
    }

    private static TextView text(View v, String words) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && words.contentEquals(((TextView) v).getText())) return (TextView) v;
        if (!(v instanceof ViewGroup)) return null;
        for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
            TextView found = text(((ViewGroup) v).getChildAt(i), words);
            if (found != null) return found;
        }
        return null;
    }
}
