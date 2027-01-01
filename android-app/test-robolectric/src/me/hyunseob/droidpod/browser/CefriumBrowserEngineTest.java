package me.hyunseob.droidpod.browser;

import static org.junit.Assert.*;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import me.hyunseob.droidpod.BrowserActivity;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Presentation;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Tab;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.TabListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.TextInput;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/** Exercise real PageTab callbacks with the native end of the browser replaced. */
@RunWith(RobolectricTestRunner.class)
@Config(shadows = CefriumBrowserEngineTest.Browser.class, instrumentedPackages = "com.cefrium")
public class CefriumBrowserEngineTest {
    @Implements(className = "com.cefrium.CefriumBrowser", isInAndroidSdk = false)
    public static class Browser {
        Runnable onCheck;
        int cancelled;
        @Implementation protected void cancelDownload(int id) { cancelled = id; }
        @Implementation protected void __constructor__(int w, int h, float scale,
                @org.robolectric.annotation.ClassName("com.cefrium.CefriumProfile") Object profile) {}
        @Implementation protected boolean isClosed() {
            if (onCheck != null) onCheck.run();
            return false;
        }
        @Implementation protected void setPageVisible(boolean visible) {}
        @Implementation protected void onPause() {}
        @Implementation protected void setAudioMuted(boolean mute) {}
    }

    private Tab tab;
    private Browser nativeEnd;

    @Before public void setUp() throws Exception {
        var engine = new CefriumBrowserEngine(RuntimeEnvironment.getApplication());
        Object browser = Shadow.newInstanceOf("com.cefrium.CefriumBrowser");
        nativeEnd = Shadow.extract(browser);
        var listener = Proxy.newProxyInstance(TabListener.class.getClassLoader(), new Class<?>[]{TabListener.class},
                (proxy, method, args) -> method.getName().equals("remoteTurn") ? 1L : null);
        var constructor = Class.forName(CefriumBrowserEngine.class.getName() + "$PageTab").getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        tab = (Tab) constructor.newInstance(engine, browser, Mode.MOBILE, listener);
    }

    @Test public void popupCloseCancelsBeforeReleasingTheTransfer() {
        Map<Integer, ManagedBrowserEngine.Download> active = ReflectionHelpers.getField(tab, "agentDownloads");
        int[] finished = {0};
        active.put(17, new ManagedBrowserEngine.Download() {
            public java.io.File file() { throw new AssertionError(); }
            public boolean progress(long received) { throw new AssertionError(); }
            public void finish(boolean complete, long received) {
                assertFalse(complete);
                assertEquals(17, nativeEnd.cancelled);
                finished[0]++;
            }
        });
        ReflectionHelpers.callInstanceMethod(tab, "ended");
        assertTrue(active.isEmpty());
        assertEquals(1, finished[0]);
    }

    private void grantedSurface() {
        ReflectionHelpers.setField(tab, "surface", true);
        ReflectionHelpers.setField(tab, "shown", true);
        ReflectionHelpers.setField(tab, "captureGranted", true);
    }

    @Test public void previousDocumentGrantDoesNotCloseTheNextPagesFilePicker() {
        grantedSurface();
        ReflectionHelpers.callInstanceMethod(tab, "newDocument", ClassParameter.from(boolean.class, true));
        ReflectionHelpers.callInstanceMethod(tab, "hideOnMain");
        assertFalse(tab.closed());
    }

    @Test public void hidingDuringCaptureStillClosesTheRendererAcrossNavigation() {
        grantedSurface();
        ReflectionHelpers.setField(tab, "capturing", true);
        ReflectionHelpers.callInstanceMethod(tab, "newDocument", ClassParameter.from(boolean.class, true));
        ReflectionHelpers.callInstanceMethod(tab, "hideOnMain");
        assertTrue(tab.closed());
    }

    @Test public void sameDocumentHistoryCannotBypassCaptureShutdown() {
        grantedSurface();
        ReflectionHelpers.callInstanceMethod(tab, "newDocument", ClassParameter.from(boolean.class, false));
        ReflectionHelpers.callInstanceMethod(tab, "hideOnMain");
        assertTrue(tab.closed());
    }

    @Test public void duplicatePdfIsRejectedBeforeCommit() {
        ReflectionHelpers.setField(tab, "printing", true);
        var op = new ManagedBrowserEngine.Op() {
            public long deadline() { return Long.MAX_VALUE; }
            public void check() {}
            public void commit() { fail("a second print was not dispatched"); }
        };
        var error = assertThrows(BrowserException.class, () -> tab.viewerMedia("pdf", null, op));
        assertEquals("busy", error.code);
        assertEquals(BrowserException.Outcome.NOT_SENT, error.outcome);
    }

    @Test public void hiddenPasswordFieldRetainsItsTypeEvenWhenTheKeyboardIsDismissed() {
        ReflectionHelpers.setField(tab, "focused", TextInput.PASSWORD);
        for (TextInput request : List.of(TextInput.NUMBER, TextInput.NONE)) {
            ReflectionHelpers.callInstanceMethod(tab, "requestKeyboard", ClassParameter.from(TextInput.class, request));
            assertEquals(TextInput.PASSWORD, tab.editorFocus().mode());
        }
    }

    @Test public void closingDuringThePromptCheckCannotDereferenceADetachedHost() {
        var host = Robolectric.buildActivity(BrowserActivity.class).get();
        tab.present(new Presentation(host, tab, 1, 1, tab.editorFocus()));
        nativeEnd.onCheck = () -> ReflectionHelpers.callInstanceMethod(tab, "ended");
        assertNull(ReflectionHelpers.callInstanceMethod(tab, "human"));
        assertTrue(tab.closed());
    }
}
