package me.hyunseob.droidpod;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowService;
import org.robolectric.util.ReflectionHelpers;

/** Legacy (SDK &lt; 30) MediaProjection screenshot facade, with a fake frame source. */
@RunWith(RobolectricTestRunner.class)
public class LegacyScreenCaptureTest {
    private int guardChecks;
    private boolean guardFails;

    private final LegacyScreenCapture.Guards guards = () -> {
        guardChecks++;
        if (guardFails) throw BridgeException.guarded("protected_ui", "blocked");
    };

    @Before
    public void setUp() {
        TestApp.reset();
        guardChecks = 0;
        guardFails = false;
    }

    @After
    public void tearDown() {
        LegacyScreenCapture.setBackendForTest(null);
        LegacyScreenCapture.release(TestApp.app());
        LegacyScreenCapture.cancelConsent(0);
    }

    @Test
    @Config(sdk = 29)
    public void withoutConsentScreenshotFailsWithStructuredError() throws Exception {
        try {
            LegacyScreenCapture.capture(TestApp.app(), guards);
            fail("expected screenshot_consent");
        } catch (BridgeException e) {
            assertEquals("screenshot_consent", e.code);
            assertEquals("enable_screenshots_in_app", e.extra.optString("action_required"));
        }
        assertFalse(LegacyScreenCapture.ready());
    }

    @Test
    @Config(sdk = 29)
    public void captureRunsGuardsBeforeAndAfterFrame() throws Exception {
        LegacyScreenCapture.setBackendForTest(ctx ->
                Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888));
        Bitmap frame = LegacyScreenCapture.capture(TestApp.app(), guards);
        assertEquals(4, frame.getWidth());
        assertEquals(2, guardChecks);
        frame.recycle();
    }

    @Test
    @Config(sdk = 29)
    public void postCaptureGuardFailureRecyclesAndRefuses() throws Exception {
        Bitmap[] made = new Bitmap[1];
        LegacyScreenCapture.setBackendForTest(ctx -> {
            made[0] = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888);
            // The screen turns protected while the frame is being taken:
            // the pre-capture check passed, the post-capture one must not.
            guardFails = true;
            return made[0];
        });
        try {
            LegacyScreenCapture.capture(TestApp.app(), guards);
            fail("expected protected_ui");
        } catch (BridgeException e) {
            assertEquals("protected_ui", e.code);
        }
        assertEquals(2, guardChecks);
        assertNotNull(made[0]);
        assertTrue(made[0].isRecycled());
    }

    @Test
    @Config(sdk = 29)
    public void releaseDuringCaptureRecyclesAndRefuses() throws Exception {
        Bitmap[] made = new Bitmap[1];
        LegacyScreenCapture.setBackendForTest(ctx -> {
            made[0] = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888);
            // Pause/revoke lands mid-capture: the generation moves on.
            LegacyScreenCapture.release(TestApp.app());
            return made[0];
        });
        try {
            LegacyScreenCapture.capture(TestApp.app(), guards);
            fail("expected refusal after release");
        } catch (BridgeException e) {
            assertEquals("protected_ui", e.code);
        }
        assertTrue(made[0].isRecycled());
    }

    @Test
    @Config(sdk = 29)
    public void consentPendingSurvivesReleaseAndBlocksRemoteActions() throws Exception {
        long gen = LegacyScreenCapture.beginConsent();
        assertTrue(LegacyScreenCapture.consentPending());
        // onInterrupt/release must not clear a dialog still on screen.
        LegacyScreenCapture.release(TestApp.app());
        assertTrue(LegacyScreenCapture.consentPending());
        assertFalse(LegacyScreenCapture.ready());

        Bridge bridge = new Bridge(new Transcript());
        for (String[] call : new String[][] {
                {"open_app", "{\"package\":\"com.example\"}"},
                {"open_url", "{\"url\":\"https://example.com\"}"},
                {"list_apps", "{}"},
                {"get_tree", "{}"},
                {"find", "{\"text\":\"Allow\"}"},
                {"read_list", "{}"},
                {"click", "{\"x\":1,\"y\":1}"},
                {"global_action", "{\"action\":\"back\"}"},
        }) {
            JSONObject out = bridge.dispatch(call[0], call[1]);
            assertEquals(call[0], "protected_ui", out.optString("error_code"));
        }
        // Status still answers, and reports consent not granted.
        JSONObject status = bridge.dispatch("status", "{}");
        assertEquals("not_granted", status.optString("screenshot_consent"));

        LegacyScreenCapture.cancelConsent(gen);
        assertFalse(LegacyScreenCapture.consentPending());
    }

    @Test
    @Config(sdk = 29)
    public void staleGenerationCannotReleaseNewerSession() {
        long first = LegacyScreenCapture.beginConsent();
        long second = LegacyScreenCapture.beginConsent();
        assertTrue(second > first);
        // A late teardown for the first session leaves the second alone.
        LegacyScreenCapture.releaseSession(TestApp.app(), first);
        assertTrue(LegacyScreenCapture.consentPending());
        LegacyScreenCapture.cancelConsent(first);
        assertTrue(LegacyScreenCapture.consentPending());
        LegacyScreenCapture.cancelConsent(second);
        assertFalse(LegacyScreenCapture.consentPending());
    }

    @Test
    @Config(sdk = 29)
    public void grantingConsentWhilePausedStartsNothing() {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        LegacyScreenCapture.beginConsent();
        boolean ok = LegacyScreenCapture.onConsentResult(
                TestApp.app(), Activity.RESULT_OK, new Intent());
        assertFalse(ok);
        assertFalse(LegacyScreenCapture.ready());
        assertFalse(LegacyScreenCapture.consentPending());
        assertNull(shadowOf(TestApp.app()).getNextStartedService());
    }

    @Test
    @Config(sdk = 29)
    public void captureServiceReuseCountsDownLatchInOnStartCommand() throws Exception {
        LegacyCaptureService service = Robolectric.buildService(LegacyCaptureService.class)
                .create().get();
        CountDownLatch latch = LegacyCaptureService.expectForeground();
        Intent start = new Intent(TestApp.app(), LegacyCaptureService.class)
                .putExtra(LegacyScreenCapture.EXTRA_GENERATION, 7L);
        service.onStartCommand(start, 0, 1);
        assertTrue(latch.await(1, TimeUnit.SECONDS));
    }

    @Test
    @Config(sdk = 35)
    public void modernSdkNeverScreenshotsThroughMediaProjection() throws Exception {
        assertFalse(LegacyScreenCapture.isLegacy());
        assertFalse(LegacyScreenCapture.consentPending());
        // The consent for the owner's video never makes agent screenshots legacy ones.
        BridgeState.update(bs -> bs.legacyScreenshotReady = true);
        assertFalse(LegacyScreenCapture.ready());
        // release() must not stopService the capture service without a consent.
        LegacyScreenCapture.release(TestApp.app());
        assertNull(shadowOf(TestApp.app()).getNextStoppedService());
        try {
            LegacyScreenCapture.capture(TestApp.app(), guards);
            fail("expected refusal on modern SDK");
        } catch (BridgeException e) {
            assertEquals("screenshot_failed", e.code);
        }
    }

    @Test
    @Config(sdk = 35)
    public void videoConsentOnModernSdkSaysSoAndBlocksRemoteActions() throws Exception {
        LegacyCaptureService service = Robolectric.buildService(LegacyCaptureService.class)
                .create().get();
        ShadowService shadow = shadowOf(service);
        assertEquals(service.getString(R.string.take_video_notification),
                shadowOf(shadow.getLastForegroundNotification()).getContentText().toString());

        // Nobody but the person holding the phone may answer Android's dialog.
        long gen = LegacyScreenCapture.beginConsent();
        assertTrue(LegacyScreenCapture.consentPending());
        TestApp.reset();
        BridgeState.update(bs -> bs.legacyConsentPending = true);
        A11y a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        a.app("Consent", Node.of("com.android.systemui", "Button", 0, 0, 320, 100).text("Start now"));
        JSONObject tap = new RpcDispatcher(a.service).dispatch("click", new JSONObject().put("text", "Start now"),
                android.os.SystemClock.uptimeMillis() + 3000, "agent", 0);
        assertEquals(tap.toString(), "protected_ui", tap.optString("error_code"));
        LegacyScreenCapture.cancelConsent(gen);
        assertFalse(LegacyScreenCapture.consentPending());
    }

    @Test
    @Config(sdk = 35)
    public void videoButtonFollowsTheConsentAndPause() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        View root = activity.getWindow().getDecorView();
        assertTrue(findButton(root, activity.getString(R.string.take_video_on)).isEnabled());
        BridgeState.update(bs -> bs.takeVideoAllowed = true);
        ReflectionHelpers.callInstanceMethod(activity, "updateUi");
        assertTrue(findButton(root, activity.getString(R.string.take_video_off)).isEnabled());
        BridgeState.update(bs -> bs.takeVideoAllowed = false);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        ReflectionHelpers.callInstanceMethod(activity, "updateUi");
        assertFalse(findButton(root, activity.getString(R.string.take_video_on)).isEnabled());
    }

    @Test
    @Config(sdk = 29)
    public void screenshotConsentOnSdk29LeavesVideoOffUntilTheOwnerTurnsItOn() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        View root = activity.getWindow().getDecorView();
        assertFalse(findButton(root, activity.getString(R.string.take_video_on)).isEnabled());
        LegacyScreenCapture.allowVideo(true);
        assertFalse("no consent yet", BridgeState.get().takeVideoAllowed);

        BridgeState.update(bs -> bs.legacyScreenshotReady = true);
        ReflectionHelpers.callInstanceMethod(activity, "updateUi");
        assertFalse(BridgeState.get().takeVideoAllowed);
        findButton(root, activity.getString(R.string.take_video_on)).performClick();
        assertTrue(BridgeState.get().takeVideoAllowed);
        // Turning video off again keeps the agent's screenshots.
        findButton(root, activity.getString(R.string.take_video_off)).performClick();
        assertFalse(BridgeState.get().takeVideoAllowed);
        assertTrue(LegacyScreenCapture.ready());

        LegacyScreenCapture.allowVideo(true);
        LegacyScreenCapture.release(TestApp.app());
        assertFalse("the next consent starts without video", BridgeState.get().takeVideoAllowed);
    }

    @Test
    @Config(sdk = 29)
    public void screenshotConsentAloneNeverFeedsTheVideo() {
        ReflectionHelpers.setStaticField(LegacyScreenCapture.class, "projection",
                Shadow.newInstanceOf(android.media.projection.MediaProjection.class));
        try {
            BridgeState.update(bs -> bs.legacyScreenshotReady = true);
            assertNull(LegacyScreenCapture.projection());
            assertFalse(OwnerVideo.available());
            LegacyScreenCapture.allowVideo(true);
            assertTrue(OwnerVideo.available());
            LegacyScreenCapture.allowVideo(false);
            assertFalse(OwnerVideo.available());
        } finally {
            ReflectionHelpers.setStaticField(LegacyScreenCapture.class, "projection", null);
        }
    }

    @Test
    @Config(sdk = 29)
    public void mainActivityShowsLegacyScreenshotButtonOnSdk29() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).create().get();
        assertNotNull(findButton(activity.getWindow().getDecorView(),
                activity.getString(R.string.legacy_screenshot_enable)));
    }

    @Test
    @Config(sdk = 35)
    public void mainActivityHidesLegacyScreenshotButtonOnSdk35() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).create().get();
        assertNull(findButton(activity.getWindow().getDecorView(),
                activity.getString(R.string.legacy_screenshot_enable)));
    }


    @Test
    @Config(sdk = 29)
    public void legacyScreenshotSucceedsAndIdsArePerCaller() throws Exception {
        TestApp.reset();
        A11y.reset();
        A11y a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        a.app("Canvas", Node.of("example.canvas", "View", 0, 0, 320, 470));
        LegacyScreenCapture.setBackendForTest(ctx ->
                Bitmap.createBitmap(320, 470, Bitmap.Config.ARGB_8888));
        JSONObject first = a.service.takeLegacyScreenshotBase64(
                new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "caller-a"));
        JSONObject second = a.service.takeLegacyScreenshotBase64(
                new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "caller-b"));
        assertTrue(first.has("base64"));
        assertTrue(second.has("base64"));
        assertFalse(first.getString("screenshot_id")
                .equals(second.getString("screenshot_id")));
    }

    @Test
    @Config(sdk = 29)
    public void legacyScreenshotReturnsAFileIdForTheDeliveredJpeg() throws Exception {
        TestApp.reset();
        A11y.reset();
        A11y a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        a.app("Canvas", Node.of("example.canvas", "View", 0, 0, 320, 470));
        LegacyScreenCapture.setBackendForTest(ctx ->
                Bitmap.createBitmap(320, 470, Bitmap.Config.ARGB_8888));

        JSONObject shot = a.service.takeLegacyScreenshotBase64(
                new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "caller-a"));
        assertTrue(shot.has("base64"));
        String fileId = shot.optString("file_id", "");
        assertTrue("no file_id on the legacy capture: " + shot, fileId.startsWith("file_"));
        assertEquals(300, shot.getInt("file_id_ttl_seconds"));
        ImageStore.Lookup look = a.service.images.find("caller-a", fileId);
        assertNotNull(look.entry);
        byte[] delivered = android.util.Base64.decode(shot.getString("base64"), android.util.Base64.DEFAULT);
        assertArrayEquals("the file_id refers to the JPEG the call delivered", delivered, look.entry.jpeg);
        assertNull("a file_id belongs to the client it was issued to",
                a.service.images.find("caller-b", fileId).entry);
    }

    @Test
    @Config(sdk = 29)
    public void legacyScreenshotGuardRefusal() throws Exception {
        TestApp.reset();
        A11y.reset();
        A11y a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        a.app("DroidPod", Node.of(BridgeService.PACKAGE, "View", 0, 0, 320, 470));
        LegacyScreenCapture.setBackendForTest(ctx ->
                Bitmap.createBitmap(320, 470, Bitmap.Config.ARGB_8888));
        try {
            a.service.takeLegacyScreenshotBase64(new JSONObject());
            fail("expected protected_ui");
        } catch (BridgeException e) {
            assertEquals("protected_ui", e.code);
        }
    }

    @Test
    @Config(sdk = 29)
    public void releaseWhileConsentCompletingLeavesReadyFalse() throws Exception {
        LegacyScreenCapture.beginConsent();
        boolean[] ok = {true};
        Thread t = new Thread(() -> ok[0] = LegacyScreenCapture.onConsentResult(
                TestApp.app(), Activity.RESULT_OK, new Intent()));
        t.start();
        // Wait until the capture service start is recorded; the consent
        // thread is then parked on the foreground latch.
        long deadline = System.currentTimeMillis() + 5000;
        while (shadowOf(TestApp.app()).getNextStartedService() == null) {
            assertTrue(System.currentTimeMillis() < deadline);
            Thread.sleep(10);
        }
        LegacyScreenCapture.release(TestApp.app());
        // Creating the service counts the foreground latch down.
        Robolectric.buildService(LegacyCaptureService.class).create();
        t.join(5000);
        assertFalse(t.isAlive());
        assertFalse(ok[0]);
        assertFalse(BridgeState.get().legacyScreenshotReady);
        assertFalse(LegacyScreenCapture.ready());
    }

    @Test
    @Config(sdk = 29)
    public void callDuringConsentDoesNotShowOverlay() throws Exception {
        TestApp.reset();
        A11y.reset();
        A11y a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        a.app("Canvas", Node.of("example.canvas", "View", 0, 0, 320, 470));
        AgentOverlay overlay = new AgentOverlay(a.service);
        ReflectionHelpers.setField(a.service, "overlay", overlay);
        overlay.onActionStart("Claude", "click");
        assertTrue(ReflectionHelpers.getField(overlay, "shownHint"));
        long gen = LegacyScreenCapture.beginConsent();
        JSONObject out = new RpcDispatcher(a.service).dispatch("click",
                new JSONObject().put("x", 1).put("y", 1),
                android.os.SystemClock.uptimeMillis() + 5000, "Claude", 0);
        assertEquals("protected_ui", out.optString("error_code"));
        assertFalse(ReflectionHelpers.getField(overlay, "shownHint"));
        LegacyScreenCapture.cancelConsent(gen);
    }

    @Test
    @Config(sdk = 29)
    public void mainActivityDisablesLegacyButtonWhilePaused() {
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).create().get();
        Button b = findButton(activity.getWindow().getDecorView(),
                activity.getString(R.string.legacy_screenshot_enable));
        assertNotNull(b);
        assertFalse(b.isEnabled());
    }

    private static Button findButton(View root, String text) {
        if (root instanceof Button && text.contentEquals(((Button) root).getText())) {
            return (Button) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = findButton(group.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    // ---- bitmapFrom stride/padding validation ----
    // Image/Plane have package-private constructors, so tests drive the
    // plane-data core bitmapFrom delegates to.

    @Test
    @Config(sdk = 29)
    public void bitmapFromCropsRowPadding() throws Exception {
        // 2x2 RGBA with one padding pixel per row: rowStride 12, pixelStride 4.
        Bitmap out = LegacyScreenCapture.bitmapFromPlane(
                ByteBuffer.allocate(12 * 2), 4, 12, 2, 2);
        assertEquals(2, out.getWidth());
        assertEquals(2, out.getHeight());
        out.recycle();
        // No padding: rowStride == pixelStride * width.
        // Padding on every row but the last: buffer is rowStride*(h-1)+tight row.
        Bitmap lastRowTight = LegacyScreenCapture.bitmapFromPlane(
                ByteBuffer.allocate(12 + 8), 4, 12, 2, 2);
        assertEquals(2, lastRowTight.getWidth());
        lastRowTight.recycle();
        Bitmap tight = LegacyScreenCapture.bitmapFromPlane(
                ByteBuffer.allocate(8 * 2), 4, 8, 2, 2);
        assertEquals(2, tight.getWidth());
        tight.recycle();
    }

    @Test
    @Config(sdk = 29)
    public void bitmapFromRejectsBadStridesAndSizes() {
        assertBitmapRefused(ByteBuffer.allocate(16), 0, 8, 2, 2);    // pixelStride 0
        assertBitmapRefused(ByteBuffer.allocate(16), 4, 4, 2, 2);    // rowStride < pixelStride*width
        assertBitmapRefused(ByteBuffer.allocate(64), 4, 10, 2, 2);   // unaligned padding
        assertBitmapRefused(ByteBuffer.allocate(4), 4, 8, 2, 2);     // buffer too small
        assertBitmapRefused(ByteBuffer.allocate(16), 4, 8, 0, 2);    // width 0
        assertBitmapRefused(ByteBuffer.allocate(16), 4, 8, 2, -1);   // height < 0
        assertBitmapRefused(null, 4, 8, 2, 2);                        // no buffer
    }

    private static void assertBitmapRefused(ByteBuffer buffer, int pixelStride,
            int rowStride, int width, int height) {
        try {
            LegacyScreenCapture.bitmapFromPlane(buffer, pixelStride, rowStride, width, height);
            fail("expected screenshot_failed");
        } catch (BridgeException e) {
            assertEquals("screenshot_failed", e.code);
        }
    }
}
