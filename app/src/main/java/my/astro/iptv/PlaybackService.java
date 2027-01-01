package my.astro.iptv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

/**
 * v3.12.8 — keeps the app process alive while audio plays with the screen off.
 *
 * The player itself still lives in MainActivity; this service exists only to
 * raise the process to foreground priority so Android does not freeze/kill it
 * when the Activity is stopped. It carries a mediaPlayback foreground type so
 * the system treats it as a legit background media player.
 */
public class PlaybackService extends Service {

    private static final String CHANNEL_ID = "mytv_playback";
    private static final int NOTIF_ID = 4711;
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_SUB = "sub";
    public static final String ACTION_STOP = "my.astro.iptv.STOP_PLAYBACK";

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setDescription("Keeps radio/video playing while the screen is off");
        nm.createNotificationChannel(ch);
    }

    private Notification build(String title, String sub) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        // v3.12.9 — Stop action, so playback can be killed from the
        // notification shade while the screen is off (no back button reachable).
        Intent stopIntent = new Intent(this, PlaybackService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, flags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title == null || title.isEmpty() ? "MyTV IPTV" : title)
                .setContentText(sub == null || sub.isEmpty() ? "Playing in background" : sub)
                .setOngoing(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // v3.12.9 — the notification's Stop action lands here. The player lives
        // in MainActivity, so tell it to stop, then drop the service.
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            MainActivity.requestStopPlayback();
            stopSelf();
            return START_NOT_STICKY;
        }

        ensureChannel();
        String title = intent == null ? null : intent.getStringExtra(EXTRA_TITLE);
        String sub = intent == null ? null : intent.getStringExtra(EXTRA_SUB);
        Notification n = build(title, sub);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(this, NOTIF_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            // Android 12+ can refuse a foreground start if the app is not in an
            // allowed state; never let that crash playback — audio keeps going
            // for as long as the process survives.
            android.util.Log.w("PlaybackService", "startForeground refused", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    /** Start (or update the title of) the keep-alive service. */
    public static void start(Context ctx, String title, String sub) {
        try {
            Intent i = new Intent(ctx, PlaybackService.class);
            i.putExtra(EXTRA_TITLE, title);
            i.putExtra(EXTRA_SUB, sub);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception e) {
            android.util.Log.w("PlaybackService", "start failed", e);
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, PlaybackService.class));
        } catch (Exception ignored) {
        }
    }
}
