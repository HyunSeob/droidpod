package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.graphics.Bitmap;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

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
            return made[0];
        });
        guardFails = true;
        try {
            LegacyScreenCapture.capture(TestApp.app(), guards);
            fail("expected protected_ui");
        } catch (BridgeException e) {
            assertEquals("protected_ui", e.code);
        }
    }

    @Test
    @Config(sdk = 29)
    public void consentPendingAndReleaseClearReadiness() {
        LegacyScreenCapture.beginConsent();
        assertTrue(LegacyScreenCapture.consentPending());
        LegacyScreenCapture.release(TestApp.app());
        assertFalse(LegacyScreenCapture.consentPending());
        assertFalse(LegacyScreenCapture.ready());
    }

    @Test
    @Config(sdk = 35)
    public void modernSdkNeverUsesLegacyPath() throws Exception {
        assertFalse(LegacyScreenCapture.isLegacy());
        assertFalse(LegacyScreenCapture.ready());
        assertFalse(LegacyScreenCapture.consentPending());
        LegacyScreenCapture.beginConsent();
        assertFalse(BridgeState.get().legacyConsentPending);
        try {
            LegacyScreenCapture.capture(TestApp.app(), guards);
            fail("expected refusal on modern SDK");
        } catch (BridgeException e) {
            assertEquals("screenshot_failed", e.code);
        }
    }
}
