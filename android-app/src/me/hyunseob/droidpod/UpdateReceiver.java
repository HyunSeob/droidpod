package me.hyunseob.droidpod;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Hears from Android's installer how an update {@link Updater} handed over went. Not exported. */
public class UpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent != null) Updater.onInstallStatus(context, intent);
    }
}
