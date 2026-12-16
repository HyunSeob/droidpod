package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import java.util.concurrent.CountDownLatch;

/**
 * Foreground service of type mediaProjection that Android 10 requires to be
 * running before getMediaProjection. Legacy only: on SDK &gt;= 30 it stops
 * itself immediately. It captures nothing; {@link LegacyScreenCapture}
 * mirrors on demand per screenshot and stops this service on release.
 */
public class LegacyCaptureService extends Service {
    private static final String CHANNEL_ID = "droidpod-legacy-capture";
    private static final int NOTIFICATION_ID = 4102;
    private static volatile CountDownLatch foregroundLatch = new CountDownLatch(0);
    /** Session generation this instance was started for; teardown only releases that one. */
    private volatile long startedGeneration;

    /** A latch counted down once the next start reaches startForeground. */
    static CountDownLatch expectForeground() {
        CountDownLatch latch = new CountDownLatch(1);
        foregroundLatch = latch;
        return latch;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (!LegacyScreenCapture.isLegacy()) {
            stopSelf();
            return;
        }
        showForeground();
    }

    /** (Re)creates the channel and ongoing notification, e.g. after a locale change. */
    private void showForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            // Unconditional: a locale change must rename the channel too.
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, getString(R.string.legacy_capture_channel),
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification notification = b
                .setContentTitle(getString(R.string.legacy_capture_title))
                .setContentText(getString(R.string.legacy_capture_text))
                .setSmallIcon(R.drawable.ic_stat_droidpod)
                .setContentIntent(content)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        foregroundLatch.countDown();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!LegacyScreenCapture.isLegacy()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null) {
            startedGeneration = intent.getLongExtra(LegacyScreenCapture.EXTRA_GENERATION, 0);
        }
        // Android can deliver startForegroundService to an already-created
        // instance without re-running onCreate; the waiter must still wake.
        foregroundLatch.countDown();
        return START_NOT_STICKY;
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (LegacyScreenCapture.isLegacy()) showForeground();
    }

    @Override
    public void onDestroy() {
        // The projection dies with this service; drop the token to match —
        // but only our own session's: a newer consent may already own it.
        if (startedGeneration != 0) {
            LegacyScreenCapture.releaseSession(this, startedGeneration);
        }
        // startedGeneration == 0: this instance never owned a session, so
        // there is nothing of ours to release; a newer session may be live.
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
