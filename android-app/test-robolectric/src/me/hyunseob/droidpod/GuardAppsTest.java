package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;

/** The owner's own list of protected apps: what it changes everywhere the guard looks, and the screen that edits it. */
@RunWith(RobolectricTestRunner.class)
public class GuardAppsTest {
    private static final String WORK = "com.acme.chat";
    private static final String VAULT = "com.x8bit.bitwarden";
    private static final String SYSTEM_UI = "com.android.systemui";

    @Before
    public void installedSetUpAndLive() {
        TestApp.reset();
        A11y.reset();
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
    }

    private static void save(SensitiveApps list) {
        Prefs.saveSensitiveApps(TestApp.app(), list);
    }

    private static SensitiveApps list() {
        return Prefs.sensitiveApps(TestApp.app());
    }

    private static Node view(String pkg, int top, int bottom) {
        return Node.of(pkg, "android.widget.FrameLayout", 0, top, 320, bottom);
    }

    // ---- What the list changes

    @Test
    public void whatIsSavedCountsInAFreshProcess() {
        // The way a new process finds it: nothing in the app has read or written the list yet.
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.acme.*, !" + VAULT).commit();
        JSONObject work = new Bridge(new Transcript()).dispatch("open_app", "{\"app\":\"" + WORK + "\"}");
        assertEquals("blocked_app", work.optString("error_code"));
        JSONObject vault = new Bridge(new Transcript()).dispatch("open_app", "{\"app\":\"" + VAULT + "\"}");
        assertEquals("app_not_found", vault.optString("error_code"));
    }

    @Test
    public void addedAppIsNotOpenedByNameOrLink() {
        install(WORK, "Acme Chat");
        ComponentName viewer = new ComponentName(WORK, WORK + ".Main");
        IntentFilter links = new IntentFilter(Intent.ACTION_VIEW);
        links.addCategory(Intent.CATEGORY_DEFAULT);
        links.addCategory(Intent.CATEGORY_BROWSABLE);
        links.addDataScheme("acme");
        try {
            shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(viewer, links);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        Bridge b = new Bridge(new Transcript());
        String link = "{\"url\":\"acme://room/1\",\"allow_deep_link\":true}";
        assertFalse("blocked_app".equals(b.dispatch("open_app", "{\"app\":\"Acme Chat\"}").optString("error_code")));
        assertFalse("blocked_app".equals(b.dispatch("open_url", link).optString("error_code")));

        save(list().protect(WORK));
        assertEquals("blocked_app", b.dispatch("open_app", "{\"app\":\"Acme Chat\"}").optString("error_code"));
        assertEquals("blocked_app", b.dispatch("open_app", "{\"app\":\"" + WORK + "\"}").optString("error_code"));
        assertEquals("blocked_app", b.dispatch("open_url", link).optString("error_code"));

        Prefs.setSensitiveGuard(TestApp.app(), false);
        assertFalse("the switch still turns all of it off",
                "blocked_app".equals(b.dispatch("open_app", "{\"app\":\"" + WORK + "\"}").optString("error_code")));
    }

    @Test
    public void screensFollowTheListAtOnce() throws Exception {
        A11y a = new A11y();
        a.app("Acme", view(WORK, 0, 470).add(view(WORK, 0, 40).text("Payroll is late")));
        assertTrue(a.capture("{}").contains("Payroll is late"));

        save(list().protect("com.acme.*"));
        assertEquals(WORK, a.service.sensitiveOnScreen());
        assertFalse(a.capture("{}").contains("Payroll"));
        refuses(() -> a.service.guardScreen(true), "blocked_app");
        refuses(a.service::guardPixels, "blocked_app");

        save(list().unprotect(WORK));
        assertNull(a.service.sensitiveOnScreen());
        assertTrue(a.capture("{}").contains("Payroll is late"));

        a.clear().app("Bitwarden", view(VAULT, 0, 470).add(view(VAULT, 0, 40).text("Vault")));
        assertNull(a.service.sensitiveOnScreen());
        save(list().protect(VAULT));
        assertEquals(VAULT, a.service.sensitiveOnScreen());
        save(list().unprotect(VAULT));
        assertNull("removed by the owner", a.service.sensitiveOnScreen());
        assertTrue(a.capture("{}").contains("Vault"));
    }

    @Test
    public void addedAppsViewsInsideAnotherWindowAreLeftOut() throws Exception {
        A11y a = new A11y();
        a.app("Home", view("com.example.home", 0, 470).add(
                view("com.example.home", 0, 40).text("Monday"), view(WORK, 40, 90).text("3 unread from Payroll")));
        assertTrue(a.capture("{}").contains("Payroll"));
        a.service.guardPixels();
        save(list().protect(WORK));
        String tree = a.capture("{}");
        assertTrue(tree.contains("Monday"));
        assertFalse(tree.contains("Payroll"));
        refuses(a.service::guardPixels, "blocked_app");

        a.clear().app("Home", view("com.example.home", 0, 470).add(
                view("com.example.home", 0, 40).text("Monday"), view(WORK, 40, 90).text("off this page").invisible()));
        a.service.guardPixels();
    }

    @Test
    public void screenTooFullToCheckIsNotCaptured() throws Exception {
        save(list().protect(WORK));
        A11y a = new A11y();
        a.app("Home", crowd(PhoneAccessibilityService.MAX_VISIT - 1));
        a.service.guardPixels();
        // The app's widget sits in a view that comes after the last one looked at.
        a.clear().app("Home", crowd(PhoneAccessibilityService.MAX_VISIT).add(
                view("com.example.home", 40, 90).add(view(WORK, 40, 90).text("Payroll"))));
        refuses(a.service::guardPixels, "screenshot_failed");
    }

    /** A window's content with this many views in it, itself not counted. */
    private static Node crowd(int views) {
        Node root = view("com.example.home", 0, 470);
        for (int i = 0; i < views; i++) root.add(view("com.example.home", 0, 40));
        return root;
    }

    @Test
    public void recentsCardOfAnAppAddedASecondAgoIsNotCaptured() throws Exception {
        install(WORK, "Acme Chat");
        install(VAULT, "Bitwarden");
        A11y a = new A11y();
        a.app("Recents", view("com.example.home", 0, 470).add(view("com.example.home", 20, 400).desc("Acme Chat")));
        // Reads the names of the protected apps, which are kept for a minute.
        a.service.guardPixels();
        save(list().protect(WORK));
        refuses(a.service::guardPixels, "blocked_app");
        save(list().unprotect(WORK));
        a.service.guardPixels();
    }

    @Test
    public void notificationsAlreadyInTheShadeAreHidden() throws Exception {
        TestApp.allow(true, false, true, true);
        NotificationBridgeService listener = NotificationBridgeService.instance;
        listener.onNotificationPosted(posted(WORK, 1, "Acme Chat", "Payroll is late again"));
        listener.onNotificationPosted(posted("com.example.news", 2, "News", "Rain at noon today"));
        A11y a = new A11y();
        Node shade = view(SYSTEM_UI, 0, 470).add(
                view(SYSTEM_UI, 0, 40).text("Payroll is late again"), view(SYSTEM_UI, 40, 80).text("Rain at noon today"));
        shadowOf(a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Shade", new Rect(0, 0, 320, 470), shade)).setFocused(true);
        assertTrue(a.capture("{}").contains("Payroll"));
        assertTrue(listed(listener).contains(WORK));

        save(list().protect(WORK));
        String tree = a.capture("{}");
        assertFalse("posted before the app was added", tree.contains("Payroll"));
        assertTrue(tree.contains("Rain at noon"));
        refuses(a.service::guardPixels, "blocked_notification");
        assertEquals("[com.example.news]", listed(listener).toString());

        listener.onNotificationPosted(posted(WORK, 1, "Acme Chat", "Lunch is on us today"));
        assertTrue("an update replaces what is hidden", NotificationBridgeService.protectedTexts().contains("lunch is on us today"));
        assertFalse(NotificationBridgeService.protectedTexts().contains("payroll is late again"));
        listener.onNotificationRemoved(posted(WORK, 1, "", ""));
        assertTrue("a dismissed one hides nothing", NotificationBridgeService.protectedTexts().isEmpty());

        listener.onNotificationPosted(posted(WORK, 3, "Acme Chat", "Payroll is late again"));
        save(list().unprotect(WORK));
        assertTrue(a.capture("{}").contains("Payroll"));
        assertTrue(listed(listener).contains(WORK));
    }

    @Test
    public void aNotificationsIconAloneDoesNotStopAScreenshot() throws Exception {
        TestApp.allow(true, false, true, true);
        NotificationBridgeService.instance.onNotificationPosted(posted(WORK, 1, "Acme Chat", "Payroll is late again"));
        save(list().protect(WORK));
        A11y a = new A11y();
        // How Android 17 describes the icon, and how earlier versions do.
        for (String desc : new String[] {"Acme Chat notification: ", "Acme Chat notification: Payroll is late again"}) {
            a.clear().window(AccessibilityWindowInfo.TYPE_SYSTEM, "Status bar", new Rect(0, 0, 320, 24),
                    systemUi("android.widget.FrameLayout", 320, 24).add(
                            systemUi("android.widget.ImageView", 20, 24).desc(desc)));
            a.service.guardPixels();

            // Anything that could show the text still stops it: a bigger picture, or a view that may draw its own.
            for (Node other : new Node[] {
                    systemUi("android.widget.ImageView", 300, 24).desc(desc),
                    systemUi("android.widget.ImageView", 24, 200).desc(desc),
                    systemUi("android.view.View", 20, 24).desc(desc),
                    systemUi("android.widget.TextView", 20, 24).text("Payroll is late again")}) {
                a.clear().window(AccessibilityWindowInfo.TYPE_SYSTEM, "Shade", new Rect(0, 0, 320, 470),
                        systemUi("android.widget.FrameLayout", 320, 470).add(
                                systemUi("android.widget.ImageView", 20, 24).desc(desc), other));
                refuses(a.service::guardPixels, "blocked_notification");
            }
        }
    }

    private static Node systemUi(String cls, int width, int height) {
        return Node.of(SYSTEM_UI, cls, 0, 0, width, height);
    }

    /** A notification that looks at what is hidden at the moment its own content is read. */
    private static final class Watching extends StatusBarNotification {
        private final Set<String> seen;

        Watching(StatusBarNotification n, Set<String> seen) {
            super(n.getPackageName(), n.getPackageName(), n.getId(), null, 10100 + n.getId(), 1, 0, n.getNotification(),
                    UserHandle.getUserHandleForUid(Process.myUid()), n.getPostTime());
            this.seen = seen;
        }

        @Override
        public Notification getNotification() {
            if (seen != null) seen.add(new TreeSet<>(NotificationBridgeService.protectedTexts()).toString());
            return super.getNotification();
        }
    }

    @Test
    public void reconnectingTheListenerNeverUncoversANotification() {
        TestApp.allow(true, false, true, true);
        NotificationBridgeService listener = NotificationBridgeService.instance;
        save(list().protect(WORK));
        Set<String> seen = new HashSet<>();
        listener.onNotificationPosted(posted(WORK, 1, "", "Payroll is late"));
        listener.onNotificationPosted(posted(WORK, 2, "", "Lunch at noon"));
        listener.onNotificationPosted(posted(WORK, 3, "", "Gone by the time it reconnects"));
        shadowOf(listener).addActiveNotification(new Watching(posted(WORK, 1, "", "Payroll is late"), seen));
        shadowOf(listener).addActiveNotification(new Watching(posted(WORK, 2, "", "Lunch at noon"), seen));
        seen.clear();

        listener.onListenerConnected();
        assertFalse(seen.isEmpty());
        for (String hidden : seen) {
            assertTrue(hidden, hidden.contains("payroll is late") && hidden.contains("lunch at noon"));
        }
        assertEquals("[lunch at noon, payroll is late]",
                new TreeSet<>(NotificationBridgeService.protectedTexts()).toString());
    }

    @Test
    public void repeatedReplyDoesNotNameAConversationProtectedSince() throws Exception {
        TestApp.allow(true, false, true, true);
        NotificationBridgeService listener = NotificationBridgeService.instance;
        String args = "{\"reply_key\":\"k~1\",\"message\":\"On my way\",\"operation_id\":\"guard-apps-1\"}";
        OperationLog log = ReflectionHelpers.getStaticField(NotificationBridgeService.class, "operations");
        String print = sha8("k~1") + sha8("On my way");
        log.begin("claude", "guard-apps-1", print);
        log.finish("claude", "guard-apps-1", print,
                "{\"outcome\":\"sent\",\"package\":\"" + WORK + "\",\"title\":\"Payroll\",\"room\":\"HR\"}");

        assertEquals("Payroll", listener.reply(new JSONObject(args), "claude").optString("title"));
        save(list().protect(WORK));
        JSONObject again = listener.reply(new JSONObject(args), "claude");
        assertEquals("it did go out", "sent", again.optString("outcome"));
        assertTrue(again.optBoolean("duplicate_operation"));
        assertFalse(again.toString(), again.has("title") || again.has("room"));
    }

    @Test
    public void replyDoesNotNameAConversationProtectedWhileItWaits() throws Exception {
        TestApp.allow(true, false, true, true);
        NotificationBridgeService listener = NotificationBridgeService.instance;
        PendingIntent send = PendingIntent.getBroadcast(TestApp.app(), 0, new Intent("com.acme.REPLY"), PendingIntent.FLAG_MUTABLE);
        Notification n = new Notification.Builder(TestApp.app(), "c").setContentTitle("Payroll").setSubText("HR")
                .setContentText("Are you coming?")
                .addAction(new Notification.Action.Builder(null, "Reply", send)
                        .addRemoteInput(new RemoteInput.Builder("text").build()).build()).build();
        for (boolean protect : new boolean[] {false, true}) {
            StatusBarNotification sbn = posted(WORK, protect ? 2 : 1, n);
            shadowOf(listener).addActiveNotification(sbn);
            Object target = ReflectionHelpers.callStaticMethod(NotificationBridgeService.class, "targetOf",
                    ReflectionHelpers.ClassParameter.from(StatusBarNotification.class, sbn));
            String key = ReflectionHelpers.callStaticMethod(NotificationBridgeService.class, "replyKey",
                    ReflectionHelpers.ClassParameter.from(String.class, sbn.getKey()),
                    ReflectionHelpers.ClassParameter.from(target.getClass(), target));
            // The reply is out and waits for the app; only then does the owner act.
            Thread owner = new Thread(() -> {
                while (ReflectionHelpers.getField(listener, "ackLatch") == null) Thread.yield();
                if (protect) save(list().protect(WORK));
                listener.onNotificationRemoved(sbn);
            });
            owner.start();
            JSONObject out = listener.reply(new JSONObject().put("reply_key", key)
                    .put("message", "On my way").put("allow_duplicate", true), "claude");
            owner.join();
            assertEquals(out.toString(), "sent", out.optString("outcome"));
            assertEquals(out.toString(), protect ? "" : "Payroll", out.optString("title"));
            assertEquals(out.toString(), protect ? "" : "HR", out.optString("room"));
        }
    }

    private static String sha8(String s) {
        return ReflectionHelpers.callStaticMethod(NotificationBridgeService.class, "sha8",
                ReflectionHelpers.ClassParameter.from(String.class, s));
    }

    @Test
    public void webhookFollowsTheList() throws Exception {
        Prefs.saveWebhook(TestApp.app(), "https://hooks.example.com/x", "", "");
        JSONObject n = new JSONObject().put("package", WORK).put("title", "Acme").put("text", "hi");
        save(list().protect(VAULT));
        JSONObject vault = new JSONObject().put("package", VAULT).put("title", "Bitwarden").put("text", "hi");
        assertTrue(Webhooks.dispatchNotificationWebhook(TestApp.app(), n));
        assertFalse(Webhooks.dispatchNotificationWebhook(TestApp.app(), vault));
        save(list().protect("com.acme.*").unprotect(VAULT));
        assertFalse(Webhooks.dispatchNotificationWebhook(TestApp.app(), n));
        assertTrue(Webhooks.dispatchNotificationWebhook(TestApp.app(), vault));
    }

    // ---- The screen

    @Test
    public void appsAreSwitchedInTheList() throws Exception {
        phoneWithApps();
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        ListView rows = open(s, log);
        assertEquals("no initial selection, no keyboard or DroidPod",
                "[ ] Acme Chat (com.acme.chat)\n"
                + "[ ] Acme Mail (com.acme.mail)\n"
                + "[ ] Bitwarden (com.x8bit.bitwarden)\n"
                + "[ ] Notes (com.example.notes)\n", text(rows));

        tap(rows, "Acme Chat");
        assertEquals(WORK, TestApp.prefs().getString(Prefs.KEY_GUARD_APPS, null));
        assertTrue("in place, so the list does not move under the finger",
                text(rows).startsWith("[x] Acme Chat"));
        s.refresh();
        assertTrue(s.canTap("Change"));
        assertTrue(ScreenDump.of(s.activity).contains("Rules: 1\""));
        tap(rows, "Acme Chat");
        assertEquals("off again, without a question", "", TestApp.prefs().getString(Prefs.KEY_GUARD_APPS, null));
    }

    @Test
    public void freshInstallStaysEmptyAfterSetup() {
        TestApp.prefs().edit().clear().commit();
        DroidPodApplication.initializeGuard(TestApp.prefs());
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        DroidPodApplication.initializeGuard(TestApp.prefs());
        assertTrue(list().added().isEmpty());
        assertFalse(list().covers(VAULT));
    }

    @Test
    public void upgradeWithoutCustomRulesKeepsPreviousCoverage() {
        DroidPodApplication.initializeGuard(TestApp.prefs());
        assertEquals(62, list().added().size());
        assertTrue(list().covers(VAULT));
        assertTrue(list().covers("com.kbstar.bank"));
        assertFalse(list().covers("com.kbstars.bank"));
        save(SensitiveApps.of(""));
        DroidPodApplication.initializeGuard(TestApp.prefs());
        assertTrue(list().added().isEmpty());
    }

    @Test
    public void upgradeCopiesPreviousRulesOnlyOnce() {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, false)
                .putString(Prefs.KEY_GUARD_APPS, "com.acme.*, !com.acme.mail, !com.venmo, !com.kbstar.card").commit();
        DroidPodApplication.initializeGuard(TestApp.prefs());
        assertFalse(Prefs.sensitiveGuardEnabled(TestApp.app()));
        assertTrue(list().covers(WORK));
        assertFalse(list().covers("com.acme.mail"));
        assertTrue(list().covers(VAULT));
        assertFalse(list().covers("com.venmo"));
        assertTrue(list().covers("com.kbstar.bank"));
        assertFalse(list().covers("com.kbstar.card"));
        save(list().unprotect(VAULT));
        DroidPodApplication.initializeGuard(TestApp.prefs());
        assertFalse(list().covers(VAULT));
    }

    @Test
    public void packageNamesAndPrefixesAreTyped() throws Exception {
        phoneWithApps();
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        ListView rows = open(s, log);
        EditText search = search(log);

        search.setText("NOTES");
        assertEquals("[ ] Notes (com.example.notes)\n", text(rows));
        search.setText("no such app");
        assertEquals("", text(rows));
        assertEquals(View.GONE, rows.getVisibility());

        search.setText(" com.acme.* ");
        assertEquals("[ ] com.acme.* (Covers 2 installed apps)\n"
                + "[ ] Acme Chat (com.acme.chat)\n[ ] Acme Mail (com.acme.mail)\n", text(rows));
        tap(rows, "com.acme.*");
        assertEquals("[x] com.acme.* (Covers 2 installed apps)\n"
                + "[x] Acme Chat (com.acme.chat)\n[x] Acme Mail (com.acme.mail)\n", text(rows));
        tap(rows, "Acme Mail");
        assertEquals("com.acme.*, !com.acme.mail", TestApp.prefs().getString(Prefs.KEY_GUARD_APPS, null));

        search.setText("com.other.bank");
        assertEquals("[ ] com.other.bank (Not found on this phone)\n", text(rows));
        tap(rows, "com.other.bank");
        search.setText("");
        assertTrue("typed entries stay in the list", text(rows).startsWith(
                "[x] com.other.bank (Not found on this phone)\n[x] com.acme.* (Covers 2 installed apps)\n[x] Acme Chat"));

        log.dialog().dismiss();
        rows = open(s, log);
        assertEquals("and are there the next time",
                "[x] com.acme.* (Covers 2 installed apps)\n"
                + "[x] com.other.bank (Not found on this phone)\n"
                + "[x] Acme Chat (com.acme.chat)\n"
                + "[ ] Acme Mail (com.acme.mail)\n"
                + "[ ] Bitwarden (com.x8bit.bitwarden)\n"
                + "[ ] Notes (com.example.notes)\n", text(rows));
    }

    @Test
    public void whatEveryScreenShowsCannotBeProtected() throws Exception {
        phoneWithApps();
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        ListView rows = open(s, log);
        EditText search = search(log);
        String[][] refused = {
            {"com.android.*", "System UI"}, {SYSTEM_UI, "System UI"}, {"com.keys.board", "Keyboard"},
            {"com.example.home.*", "Launcher"}, {"me.hyunseob.*", "DroidPod"},
        };
        for (String[] r : refused) {
            search.setText(r[0]);
            String first = text(rows).split("\n")[0];
            assertEquals("[ ] " + r[0] + " (Can't be protected: " + r[1] + " is on every screen) disabled", first);
        }

        // The owner protected an app and made it the keyboard later: it can still be switched off.
        save(list().protect("com.keys.board"));
        log.dialog().dismiss();
        rows = open(s, log);
        assertTrue(text(rows), text(rows).contains("[x] Keyboard (com.keys.board)\n"));
        tap(rows, "Keyboard");
        assertFalse(list().covers("com.keys.board"));
        assertTrue(text(rows).contains("[ ] Keyboard (Can't be protected: Keyboard is on every screen) disabled\n"));
    }

    @Test
    public void rowsCarryTheAppsIcons() throws Exception {
        phoneWithApps();
        // Held back until the test has seen the row without it.
        CountDownLatch held = new CountDownLatch(1);
        shadowOf(TestApp.app().getPackageManager()).setApplicationIcon(WORK, new ColorDrawable(0xFF112233) {
            @Override
            public void draw(Canvas canvas) {
                try {
                    held.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                super.draw(canvas);
            }
        });
        // An app whose icon cannot be drawn must not take the list down with it.
        shadowOf(TestApp.app().getPackageManager()).setApplicationIcon("com.example.notes", new ColorDrawable(0) {
            @Override
            public void draw(Canvas canvas) {
                throw new IllegalStateException("broken icon");
            }
        });
        save(list().protect("com.acme.*").protect("com.other.bank"));
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        ListView rows = open(s, log);

        TextView prefix = icon(rows, "com.acme.*");
        assertEquals("*", prefix.getText().toString());
        assertTrue("a prefix has no icon to wait for", prefix.getBackground() instanceof GradientDrawable);
        assertTrue("a plain tile until the icon is read",
                icon(rows, WORK).getBackground() instanceof GradientDrawable);
        held.countDown();
        for (String pkg : new String[] {WORK, "com.example.notes", "com.other.bank"}) {
            long end = System.nanoTime() + 20_000_000_000L;
            while (!(icon(rows, pkg).getBackground() instanceof BitmapDrawable)) {
                assertTrue("no icon for " + pkg, System.nanoTime() < end);
                Thread.sleep(10);
                TestApp.settle();
            }
            Bitmap b = ((BitmapDrawable) icon(rows, pkg).getBackground()).getBitmap();
            assertEquals("a small copy", Math.round(36 * rows.getResources().getDisplayMetrics().density), b.getWidth());
            assertEquals("", icon(rows, pkg).getText().toString());
        }

        log.dialog().dismiss();
        TestApp.settle();
        ExecutorService reader = ReflectionHelpers.getField(rows.getAdapter(), "iconReader");
        assertTrue("closing the list stops the reading", reader.isShutdown());
        assertNull("and lets go of the icons", ReflectionHelpers.getField(s.activity, "guardAppsDialog"));
    }

    @Test
    public void listEndsAboveTheKeyboard() {
        phoneWithApps();
        Transcript log = new Transcript();
        open(Screen.launch(log), log);
        View decor = log.dialog().getWindow().getDecorView();
        int below = decor.getPaddingBottom();

        decor.dispatchApplyWindowInsets(keyboard(600));
        assertEquals("the button stays above the keyboard", below + 600, decor.getPaddingBottom());
        decor.dispatchApplyWindowInsets(keyboard(0));
        assertEquals(below, decor.getPaddingBottom());
    }

    private static WindowInsets keyboard(int height) {
        return new WindowInsets.Builder()
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, height)).build();
    }

    private static TextView icon(ListView rows, String entry) {
        for (int i = 0; i < rows.getAdapter().getCount(); i++) {
            TextView icon = (TextView) ((ViewGroup) rows.getAdapter().getView(i, null, rows)).getChildAt(0);
            if (entry.equals(icon.getTag())) return icon;
        }
        throw new AssertionError("no row for " + entry);
    }

    @Test
    public void keyboardChangedWhileTheListIsOpenIsRefused() throws Exception {
        phoneWithApps();
        Transcript log = new Transcript();
        ListView rows = open(Screen.launch(log), log);
        assertTrue(text(rows).contains("[ ] Notes (com.example.notes)\n"));
        Settings.Secure.putString(TestApp.app().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
                "com.example.notes/.Keyboard");
        tap(rows, "Notes");
        assertFalse(list().covers("com.example.notes"));
        assertTrue(text(rows).contains("[ ] Notes (Can't be protected: Notes is on every screen) disabled\n"));
    }

    @Test
    public void closingTheScreenClosesItsDialogs() throws Exception {
        phoneWithApps();
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        ListView rows = open(s, log);
        AlertDialog list = log.dialog();
        ReflectionHelpers.callInstanceMethod(s.activity, "onDestroy");
        assertFalse(list.isShowing());
    }

    // ---- Helpers

    private interface Guarded {
        void run() throws Exception;
    }

    private static void refuses(Guarded call, String code) throws Exception {
        try {
            call.run();
        } catch (BridgeException e) {
            assertEquals(code, e.toJson(false).optString("error_code"));
            return;
        }
        fail("expected " + code);
    }

    private static StatusBarNotification posted(String pkg, int id, String title, String text) {
        return posted(pkg, id,
                new Notification.Builder(TestApp.app(), "c").setContentTitle(title).setContentText(text).build());
    }

    private static StatusBarNotification posted(String pkg, int id, Notification n) {
        return new StatusBarNotification(pkg, pkg, id, null, 10100 + id, 1, 0, n,
                UserHandle.getUserHandleForUid(Process.myUid()), 1_765_500_000_000L + id);
    }

    private static List<String> listed(NotificationBridgeService listener) throws Exception {
        List<String> pkgs = new ArrayList<>();
        JSONArray arr = listener.getNotifications("", 30, false).getJSONArray("notifications");
        for (int i = 0; i < arr.length(); i++) pkgs.add(arr.getJSONObject(i).getString("package"));
        return pkgs;
    }

    private static void packageNamed(String pkg, String label) {
        PackageInfo p = new PackageInfo();
        p.packageName = pkg;
        p.applicationInfo = new ApplicationInfo();
        p.applicationInfo.packageName = pkg;
        p.applicationInfo.nonLocalizedLabel = label;
        shadowOf(TestApp.app().getPackageManager()).installPackage(p);
    }

    private static void install(String pkg, String label) {
        packageNamed(pkg, label);
        activity(pkg, Intent.CATEGORY_LAUNCHER);
    }

    private static void activity(String pkg, String category) {
        try {
            ComponentName name = new ComponentName(pkg, pkg + ".Main");
            shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(name);
            IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
            filter.addCategory(category);
            if (Intent.CATEGORY_HOME.equals(category)) filter.addCategory(Intent.CATEGORY_DEFAULT);
            shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(name, filter);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void phoneWithApps() {
        install("com.example.notes", "Notes");
        install("com.acme.mail", "Acme Mail");
        install(WORK, "Acme Chat");
        install(VAULT, "Bitwarden");
        install("com.keys.board", "Keyboard");
        packageNamed(SYSTEM_UI, "System UI");
        packageNamed("com.example.home", "Launcher");
        activity("com.example.home", Intent.CATEGORY_HOME);
        Settings.Secure.putString(TestApp.app().getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD,
                "com.keys.board/.Service");
    }

    private static ListView open(Screen s, Transcript log) {
        s.tap("Change");
        assertEquals("Protected apps", shadowOf(log.dialog()).getTitle().toString());
        return only(ListView.class, log);
    }

    private static EditText search(Transcript log) {
        return only(EditText.class, log);
    }

    private static <T extends View> T only(Class<T> type, Transcript log) {
        List<T> found = new ArrayList<>();
        collect(shadowOf(log.dialog()).getView(), type, found);
        assertEquals(1, found.size());
        return found.get(0);
    }

    private static <T extends View> void collect(View v, Class<T> type, List<T> found) {
        if (type.isInstance(v)) found.add(type.cast(v));
        if (!(v instanceof ViewGroup)) return;
        for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), type, found);
    }

    /** The rows as the user reads them, one per line. */
    private static String text(ListView rows) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < rows.getAdapter().getCount(); i++) {
            LinearLayout row = (LinearLayout) rows.getAdapter().getView(i, null, rows);
            LinearLayout col = (LinearLayout) row.getChildAt(1);
            out.append(((CheckBox) row.getChildAt(2)).isChecked() ? "[x] " : "[ ] ")
                    .append(((TextView) col.getChildAt(0)).getText())
                    .append(" (").append(((TextView) col.getChildAt(1)).getText()).append(')');
            assertEquals(rows.getAdapter().isEnabled(i), row.isEnabled());
            out.append(row.isEnabled() ? "\n" : " disabled\n");
        }
        return out.toString();
    }

    private static void tap(ListView rows, String title) {
        String[] lines = text(rows).split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].startsWith(title + " (", 4)) continue;
            assertTrue(title + " can be tapped", rows.getAdapter().isEnabled(i));
            rows.performItemClick(null, i, i);
            TestApp.settle();
            return;
        }
        fail("no row " + title + " in:\n" + text(rows));
    }
}
