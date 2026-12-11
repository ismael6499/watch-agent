package com.nitsutech.watchagent.wear.service;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import androidx.core.app.NotificationCompat;

import com.nitsutech.watchagent.R;
import com.nitsutech.watchagent.wear.data.WatchConfigStore;
import com.nitsutech.watchagent.wear.ui.WatchMainActivity;

import org.json.JSONObject;

/**
 * Fires configurable Wear OS background notifications and haptic pulses.
 */
public final class WatchNotificationHelper {

    public static final String CHANNEL_EVENTS = "watchagent_wear_events";

    private WatchNotificationHelper() {
    }

    public static void maybeNotifyEvent(Context context, WatchConfigStore.Config cfg, JSONObject event) {
        if (!cfg.watchNotificationsEnabled || cfg.isMutedAt(System.currentTimeMillis())) {
            return;
        }
        String type = event.optString("type", "");
        boolean isTerminal = "session.completed".equals(type) || "session.error".equals(type);
        boolean isStatus = "session.status".equals(type) || "session.created".equals(type);
        if (!isTerminal && !(WatchConfigStore.EVENTS_ALL.equals(cfg.notifyEventsMode) && isStatus)) {
            return;
        }

        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_EVENTS,
                    context.getString(R.string.notif_channel_events),
                    NotificationManager.IMPORTANCE_HIGH
            );
            nm.createNotificationChannel(ch);

            String titleArg = event.optString("title", event.optString("session_id", "Session"));
            String title;
            String body;
            if ("session.error".equals(type)) {
                title = context.getString(R.string.notif_error_title, titleArg);
                body = event.optString("error", "Error");
            } else if ("session.completed".equals(type)) {
                title = context.getString(R.string.notif_done_title, titleArg);
                body = event.optString("summary", "Completed");
            } else {
                title = context.getString(R.string.notif_update_title, titleArg);
                body = event.optString("status", type);
            }

            Intent intent = new Intent(context, WatchMainActivity.class);
            intent.putExtra("session_id", event.optString("session_id", ""));
            PendingIntent pi = PendingIntent.getActivity(
                    context, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_EVENTS)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setContentIntent(pi);

            if (cfg.notifyTimeoutSec > 0) {
                builder.setTimeoutAfter(cfg.notifyTimeoutSec * 1000L);
            }

            int id = (int) (System.currentTimeMillis() & 0x7FFF) + 3000;
            nm.notify(id, builder.build());
        }

        if (cfg.vibrationEnabled) {
            vibrate(context, cfg.vibrationPattern);
        }
    }

    public static void vibrate(Context context, String pattern) {
        Vibrator vibrator;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager vm = context.getSystemService(VibratorManager.class);
            vibrator = vm != null ? vm.getDefaultVibrator() : null;
        } else {
            vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        long[] timings;
        int[] amplitudes;
        if (WatchConfigStore.VIB_STRONG.equals(pattern)) {
            timings = new long[]{0, 200, 80, 200, 80, 240};
            amplitudes = new int[]{0, 255, 0, 255, 0, 255};
        } else if (WatchConfigStore.VIB_GENTLE.equals(pattern)) {
            timings = new long[]{0, 100};
            amplitudes = new int[]{0, 110};
        } else {
            timings = new long[]{0, 130, 80, 130};
            amplitudes = new int[]{0, 190, 0, 190};
        }
        vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1));
    }
}
