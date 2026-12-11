package com.nitsutech.watchagent.wear;

import android.content.Intent;

import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.WearableListenerService;
import com.nitsutech.watchagent.data.ConfigRepository;
import com.nitsutech.watchagent.model.WatchAgentConfig;
import com.nitsutech.watchagent.net.BridgeClient;
import com.nitsutech.watchagent.service.BridgeRelayService;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Handles on-demand RPC requests sent from the Wear OS app over Wearable MessageClient.
 */
public class WearRpcListenerService extends WearableListenerService {

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final BridgeClient bridgeClient = new BridgeClient();

    @Override
    public void onMessageReceived(MessageEvent messageEvent) {
        if (!WearDataSync.PATH_RPC_REQUEST.equals(messageEvent.getPath())) {
            return;
        }
        String raw = new String(messageEvent.getData(), StandardCharsets.UTF_8);
        String sourceNodeId = messageEvent.getSourceNodeId();

        executor.execute(() -> handleRpcRequest(sourceNodeId, raw));
    }

    private void handleRpcRequest(String sourceNodeId, String rawJson) {
        String reqId = "";
        JSONObject response = new JSONObject();
        try {
            JSONObject req = new JSONObject(rawJson);
            reqId = req.optString("reqId", "");
            String action = req.getString("action");
            JSONObject payload = req.optJSONObject("payload");
            if (payload == null) {
                payload = new JSONObject();
            }

            ConfigRepository repo = new ConfigRepository(this);
            WatchAgentConfig cfg = repo.load();

            if ("get_config".equals(action)) {
                cfg.relayEnabled = BridgeRelayService.isRunning;
                repo.save(cfg);
                response.put("reqId", reqId);
                response.put("ok", true);
                response.put("data", cfg.toJson());
            } else if ("update_settings".equals(action)) {
                boolean prevRelay = cfg.relayEnabled;
                WatchAgentConfig updated = applySettingsPatch(cfg, payload);
                if (payload.has("relayEnabled")) {
                    boolean wantRelay = updated.relayEnabled;
                    if (wantRelay && !BridgeRelayService.isRunning) {
                        startForegroundService(new Intent(this, BridgeRelayService.class));
                    } else if (!wantRelay && BridgeRelayService.isRunning) {
                        stopService(new Intent(this, BridgeRelayService.class));
                    } else if (prevRelay != wantRelay && !wantRelay) {
                        stopService(new Intent(this, BridgeRelayService.class));
                    }
                }
                repo.save(updated);
                WearDataSync.syncConfigToWatchBlocking(this, updated);
                response.put("reqId", reqId);
                response.put("ok", true);
                response.put("data", updated.toJson());
            } else {
                String dataRaw = bridgeClient.executeRpcAction(cfg, action, payload);
                response.put("reqId", reqId);
                response.put("ok", true);
                if (dataRaw.trim().startsWith("[")) {
                    response.put("data", new org.json.JSONArray(dataRaw));
                } else {
                    response.put("data", new JSONObject(dataRaw));
                }
            }
        } catch (Exception e) {
            try {
                response.put("reqId", reqId);
                response.put("ok", false);
                response.put("error", e.getMessage() != null ? e.getMessage() : "Bridge request failed");
            } catch (Exception ignored) {
            }
        }
        WearDataSync.sendMessageToNode(this, sourceNodeId, WearDataSync.PATH_RPC_RESPONSE, response.toString());
    }

    private WatchAgentConfig applySettingsPatch(WatchAgentConfig cfg, JSONObject patch) {
        if (patch.has("watchNotificationsEnabled")) {
            cfg.watchNotificationsEnabled = patch.optBoolean("watchNotificationsEnabled", cfg.watchNotificationsEnabled);
        }
        if (patch.has("phoneNotificationsEnabled")) {
            cfg.phoneNotificationsEnabled = patch.optBoolean("phoneNotificationsEnabled", cfg.phoneNotificationsEnabled);
        }
        if (patch.has("vibrationEnabled")) {
            cfg.vibrationEnabled = patch.optBoolean("vibrationEnabled", cfg.vibrationEnabled);
        }
        if (patch.has("muteUntilMs")) {
            cfg.muteUntilMs = patch.optLong("muteUntilMs", cfg.muteUntilMs);
        }
        if (patch.has("notifyTimeoutSec")) {
            cfg.notifyTimeoutSec = patch.optInt("notifyTimeoutSec", cfg.notifyTimeoutSec);
        }
        if (patch.has("vibrationPattern")) {
            cfg.vibrationPattern = patch.optString("vibrationPattern", cfg.vibrationPattern);
        }
        if (patch.has("notifyEventsMode")) {
            cfg.notifyEventsMode = patch.optString("notifyEventsMode", cfg.notifyEventsMode);
        }
        if (patch.has("defaultMode")) {
            cfg.defaultMode = patch.optString("defaultMode", cfg.defaultMode);
        }
        if (patch.has("defaultProvider")) {
            cfg.defaultProvider = patch.optString("defaultProvider", cfg.defaultProvider);
        }
        if (patch.has("aiDigestEnabled")) {
            cfg.aiDigestEnabled = patch.optBoolean("aiDigestEnabled", cfg.aiDigestEnabled);
        }
        if (patch.has("directWifiEnabled")) {
            cfg.directWifiEnabled = patch.optBoolean("directWifiEnabled", cfg.directWifiEnabled);
        }
        if (patch.has("activeBridgeId")) {
            cfg.selectBridge(patch.optString("activeBridgeId", cfg.activeBridgeId));
            if (BridgeRelayService.isRunning) {
                startForegroundService(new Intent(this, BridgeRelayService.class));
            }
        }
        if (patch.has("relayEnabled")) {
            cfg.relayEnabled = patch.optBoolean("relayEnabled", cfg.relayEnabled);
        }
        return cfg;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }
}
