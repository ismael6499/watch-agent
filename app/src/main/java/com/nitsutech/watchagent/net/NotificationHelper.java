package com.nitsutech.watchagent.net;

import android.app.Notification;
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
import com.nitsutech.watchagent.model.WatchAgentConfig;
import com.nitsutech.watchagent.ui.MainActivity;

import org.json.JSONObject;

/**
 * Manages Phone notifications and vibration honoring mute, duration, and event filters.
 */
public final class NotificationHelper {

    public static final String CHANNEL_RELAY = "watchagent_relay";
    public static final String CHANNEL_EVENTS = "watchagent_events";
    public static final int RELAY_NOTIFICATION_ID = 1001;

    private NotificationHelper() {
    }

    public static void ensureChannels(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel relayChannel = new NotificationChannel(
                CHANNEL_RELAY,
                context.getString(R.string.notif_channel_relay),
                NotificationManager.IMPORTANCE_LOW
        );
        nm.createNotificationChannel(relayChannel);

        NotificationChannel eventsChannel = new NotificationChannel(
                CHANNEL_EVENTS,
                context.getString(R.string.notif_channel_events),
                NotificationManager.IMPORTANCE_HIGH
        );
        nm.createNotificationChannel(eventsChannel);
    }

    public static Notification buildRelayNotification(Context context) {
        ensureChannels(context);
        Intent openIntent = new Intent(context, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                context, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(context, CHANNEL_RELAY)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(context.getString(R.string.notif_relay_title))
                .setContentText(context.getString(R.string.notif_relay_text))
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    public static void maybeNotifyPhoneEvent(Context context, WatchAgentConfig cfg, JSONObject event) {
        if (!cfg.phoneNotificationsEnabled || cfg.isMutedAt(System.currentTimeMillis())) {
            return;
        }
        String type = event.optString("type", "");
        boolean isTerminal = "session.completed".equals(type) || "session.error".equals(type);
        boolean isStatus = "session.status".equals(type) || "session.created".equals(type);
        if (!isTerminal && !(WatchAgentConfig.EVENTS_ALL.equals(cfg.notifyEventsMode) && isStatus)) {
            return;
        }

        ensureChannels(context);
        String titleArg = event.optString("title", event.optString("session_id", "Session"));
        String title;
        String body;
        if ("session.error".equals(type)) {
            title = context.getString(R.string.notif_agent_error_title, titleArg);
            body = event.optString("error", "Execution error");
        } else if ("session.completed".equals(type)) {
            title = context.getString(R.string.notif_agent_done_title, titleArg);
            body = event.optString("summary", "Completed");
        } else {
            title = context.getString(R.string.notif_agent_status_title, titleArg);
            body = event.optString("status", type);
        }

        Intent openIntent = new Intent(context, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                context, 1, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_EVENTS)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pi);

        long timeoutMs = cfg.getTimeoutMillis();
        if (timeoutMs > 0) {
            builder.setTimeoutAfter(timeoutMs);
        }

        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) {
            int notifId = (int) (System.currentTimeMillis() & 0x7FFF) + 2000;
            nm.notify(notifId, builder.build());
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
        if (WatchAgentConfig.VIBRATION_STRONG.equals(pattern)) {
            timings = new long[]{0, 220, 90, 220, 90, 260};
            amplitudes = new int[]{0, 255, 0, 255, 0, 255};
        } else if (WatchAgentConfig.VIBRATION_GENTLE.equals(pattern)) {
            timings = new long[]{0, 120};
            amplitudes = new int[]{0, 120};
        } else {
            timings = new long[]{0, 140, 80, 140};
            amplitudes = new int[]{0, 200, 0, 200};
        }
        vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1));
    }
}
