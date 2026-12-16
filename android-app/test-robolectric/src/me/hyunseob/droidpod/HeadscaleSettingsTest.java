package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** Drive the owner-only server picker without starting a network connection. */
@RunWith(RobolectricTestRunner.class)
public class HeadscaleSettingsTest {
    private static final String ORIGIN = "https://control.example.org";

    @Before public void freshInstall() {
        TestApp.reset();
    }

    private static AlertDialog choose(Screen screen, int index) {
        screen.tap(screen.activity.getString(R.string.control_server));
        ListView list = screen.log.dialog().getListView();
        list.performItemClick(list.getChildAt(index), index, index);
        screen.effects();
        return screen.log.dialog();
    }

    private static EditText address(AlertDialog editor) {
        ViewGroup fields = (ViewGroup) shadowOf(editor).getView();
        for (int i = 0; i < fields.getChildCount(); i++) {
            if (fields.getChildAt(i) instanceof EditText) return (EditText) fields.getChildAt(i);
        }
        throw new AssertionError("Missing Headscale address field");
    }

    @Test public void applicationLoadsTheSavedServerBeforeTheServiceStarts() {
        assertTrue(TestApp.app() instanceof DroidPodApp);
        TestApp.prefs().edit().putString(Prefs.KEY_CONTROL_URL, ORIGIN).commit();
        TestApp.app().onCreate();
        assertEquals(ORIGIN, BridgeState.get().profile.controlUrl);
        assertEquals(Prefs.MODE_TAILNET, Prefs.networkMode(TestApp.app()));
        TestApp.prefs().edit().putString(Prefs.KEY_CONTROL_URL, "http://invalid.example.org").commit();
        TestApp.app().onCreate();
        assertFalse(BridgeState.get().profile.usable());
    }

    @Test public void firstRunValidatesAddressAndDoesNotSwitchOnReviewOrCancel() {
        Screen s = Screen.launch(new Transcript());
        NetworkProfile original = BridgeState.get().profile;
        assertFalse(original.headscale);
        AlertDialog editor = choose(s, 1);
        EditText field = address(editor);
        field.setText(ORIGIN + "/register/untrusted");
        s.confirmDialog();
        assertTrue(editor.isShowing());
        assertEquals(s.activity.getString(R.string.headscale_invalid_address), field.getError().toString());
        assertSame(original, BridgeState.get().profile);

        field.setText(ORIGIN);
        s.confirmDialog();
        AlertDialog warning = s.log.dialog();
        assertTrue(shadowOf(warning).getMessage().toString().contains(ORIGIN));
        assertTrue(warning.getButton(AlertDialog.BUTTON_POSITIVE).getFilterTouchesWhenObscured());
        assertSame(original, BridgeState.get().profile);
        s.dismissDialog();
        assertSame(original, BridgeState.get().profile);
        assertEquals("", TestApp.prefs().getString(Prefs.KEY_CONTROL_URL, ""));
    }

    @Test public void settingsSwitchesToPrivateHeadscaleAndBackToOriginalTailscale() {
        TestApp.prefs().edit().putString(Prefs.KEY_HOSTNAME, "old-phone").commit();
        Screen s = Screen.launch(new Transcript());
        s.tap(s.activity.getString(R.string.tab_settings));
        address(choose(s, 1)).setText(ORIGIN);
        s.confirmDialog().confirmDialog();
        NetworkProfile selected = BridgeState.get().profile;
        assertTrue(selected.headscale);
        assertEquals(ORIGIN, selected.controlUrl);
        assertEquals(ORIGIN, TestApp.prefs().getString(Prefs.KEY_CONTROL_URL, ""));
        assertEquals(Prefs.MODE_TAILNET, Prefs.networkMode(TestApp.app()));
        assertFalse(TestApp.prefs().contains(selected.key(Prefs.KEY_HOSTNAME)));

        // Start with the saved selection, without reusing views from the old profile.
        Screen reopened = Screen.launch(new Transcript());
        reopened.tap(reopened.activity.getString(R.string.tab_settings));
        AlertDialog warning = choose(reopened, 0);
        assertTrue(shadowOf(warning).getMessage().toString().contains("Tailscale"));
        assertSame(selected, BridgeState.get().profile);
        reopened.confirmDialog();
        assertFalse(BridgeState.get().profile.headscale);
        assertEquals("", TestApp.prefs().getString(Prefs.KEY_CONTROL_URL, ""));
        assertEquals(Prefs.MODE_FUNNEL, Prefs.networkMode(TestApp.app()));
        assertEquals("old-phone", TestApp.prefs().getString(Prefs.KEY_HOSTNAME, ""));
    }
}
