package com.nitsutech.watchagent.service;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.nitsutech.watchagent.data.ConfigRepository;
import com.nitsutech.watchagent.model.WatchAgentConfig;
import com.nitsutech.watchagent.net.BridgeClient;
import com.nitsutech.watchagent.net.NotificationHelper;
import com.nitsutech.watchagent.wear.WearDataSync;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * Persistent WebSocket relay service pushing PC Bridge events to Phone notifications and Wear OS.
 */
public class BridgeRelayService extends Service {

    public interface RelayListener {
        void onConnectionChanged(boolean connected, String detail);
        void onBridgeEvent(String summary);
    }

    public static volatile boolean isRunning = false;
    public static volatile boolean isWsConnected = false;
    private static volatile RelayListener uiListener;

    private final BridgeClient bridgeClient = new BridgeClient();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private WebSocket webSocket;
    private boolean shouldReconnect = true;

    public static void setListener(RelayListener listener) {
        uiListener = listener;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        isRunning = true;
        startForeground(NotificationHelper.RELAY_NOTIFICATION_ID, NotificationHelper.buildRelayNotification(this));
        ConfigRepository repo = new ConfigRepository(this);
        WatchAgentConfig cfg = repo.load();
        if (!cfg.relayEnabled) {
            cfg.relayEnabled = true;
            repo.save(cfg);
            executor.execute(() -> WearDataSync.syncConfigToWatchBlocking(this, cfg));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        shouldReconnect = true;
        connectSocket();
        return START_STICKY;
    }

    private void connectSocket() {
        if (webSocket != null) {
            webSocket.close(1000, "Reconnect");
            webSocket = null;
        }
        WatchAgentConfig cfg = new ConfigRepository(this).load();
        if (cfg.getBaseUrl().isEmpty() || cfg.bridgeToken.isEmpty()) {
            notifyState(false, "Missing host/token");
            return;
        }
        webSocket = bridgeClient.connectWebSocket(cfg, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                isWsConnected = true;
                notifyState(true, "WebSocket live");
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                handleIncomingEvent(text);
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                isWsConnected = false;
                notifyState(false, t.getMessage() != null ? t.getMessage() : "Disconnected");
                scheduleReconnect();
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                isWsConnected = false;
                notifyState(false, "Closed");
                scheduleReconnect();
            }
        });
    }

    private void handleIncomingEvent(String raw) {
        try {
            JSONObject obj = new JSONObject(raw);
            String type = obj.optString("type", "");
            if ("pong".equals(type) || "bridge.connected".equals(type)) {
                return;
            }
            WatchAgentConfig latestCfg = new ConfigRepository(this).load();
            NotificationHelper.maybeNotifyPhoneEvent(this, latestCfg, obj);
            executor.execute(() -> WearDataSync.broadcastEventToAllNodes(this, raw));

            String label = type + " · " + obj.optString("title", obj.optString("session_id", ""));
            if (uiListener != null) {
                mainHandler.post(() -> {
                    if (uiListener != null) {
                        uiListener.onBridgeEvent(label);
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }

    private void scheduleReconnect() {
        if (!shouldReconnect) {
            return;
        }
        mainHandler.removeCallbacksAndMessages(null);
        mainHandler.postDelayed(() -> {
            if (shouldReconnect && isRunning) {
                connectSocket();
            }
        }, 5000L);
    }

    private void notifyState(boolean connected, String detail) {
        if (uiListener != null) {
            mainHandler.post(() -> {
                if (uiListener != null) {
                    uiListener.onConnectionChanged(connected, detail);
                }
            });
        }
    }

    @Override
    public void onDestroy() {
        shouldReconnect = false;
        isRunning = false;
        isWsConnected = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (webSocket != null) {
            webSocket.close(1000, "Stopped");
        }
        ConfigRepository repo = new ConfigRepository(this);
        WatchAgentConfig cfg = repo.load();
        if (cfg.relayEnabled) {
            cfg.relayEnabled = false;
            repo.save(cfg);
            new Thread(() -> WearDataSync.syncConfigToWatchBlocking(getApplicationContext(), cfg)).start();
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
