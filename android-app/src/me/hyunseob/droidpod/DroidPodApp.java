package me.hyunseob.droidpod;

import android.app.Application;

/** Select the saved profile before any activity, boot receiver or service reads its state. */
public final class DroidPodApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        String origin = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).getString(Prefs.KEY_CONTROL_URL, "");
        BridgeState.selectProfile(NetworkProfile.load(origin));
    }
}
