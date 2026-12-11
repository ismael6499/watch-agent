package com.nitsutech.watchagent.model;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Unified configuration and notification preferences synced between Phone and Wear OS.
 */
public class WatchAgentConfig {

    public static final int DEFAULT_PORT = 8765;
    public static final int DISCOVERY_PORT = 47620;
    public static final String DEFAULT_PROVIDER = "antigravity";
    public static final String DEFAULT_MODE = "auto";
    public static final String VIBRATION_GENTLE = "gentle";
    public static final String VIBRATION_DOUBLE = "double";
    public static final String VIBRATION_STRONG = "strong";
    public static final String EVENTS_FINISH_ERROR = "finish_error";
    public static final String EVENTS_ALL = "all";

    public String bridgeHost = "";
    public int bridgePort = DEFAULT_PORT;
    public String bridgeToken = "";
    public String defaultProvider = DEFAULT_PROVIDER;
    public String defaultMode = DEFAULT_MODE;
    public boolean aiDigestEnabled = true;
    public boolean directWifiEnabled = true;
    public boolean relayEnabled = false;
    public List<String> presets = defaultPresets();

    // Notification & vibration controls (synced across Phone & Watch)
    public boolean watchNotificationsEnabled = true;
    public boolean phoneNotificationsEnabled = true;
    public boolean vibrationEnabled = true;
    public long muteUntilMs = 0L; // 0 = active, -1 = muted indefinitely, >0 = epoch ms
    public int notifyTimeoutSec = 30; // 0 = persistent
    public String vibrationPattern = VIBRATION_DOUBLE;
    public String notifyEventsMode = EVENTS_FINISH_ERROR;

    public static List<String> defaultPresets() {
        return new ArrayList<>(Arrays.asList(
                "Summarize current status",
                "Run tests and report failures",
                "Fix the last error",
                "Explain recent file changes",
                "Check git status"
        ));
    }

    public String getBaseUrl() {
        String host = bridgeHost == null ? "" : bridgeHost.trim();
        if (host.isEmpty()) {
            return "";
        }
        if (host.startsWith("http://") || host.startsWith("https://")) {
            return host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
        }
        return "http://" + host + ":" + bridgePort;
    }

    public String getWebSocketUrl() {
        String base = getBaseUrl();
        if (base.isEmpty()) {
            return "";
        }
        String wsBase = base.startsWith("https://")
                ? "wss://" + base.substring("https://".length())
                : "ws://" + base.substring("http://".length());
        return wsBase + "/ws?token=" + bridgeToken;
    }

    public boolean isMutedAt(long nowMs) {
        if (muteUntilMs == -1L) {
            return true;
        }
        return muteUntilMs > 0L && nowMs < muteUntilMs;
    }

    public long getTimeoutMillis() {
        return notifyTimeoutSec > 0 ? notifyTimeoutSec * 1000L : 0L;
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("bridgeHost", bridgeHost);
            obj.put("bridgePort", bridgePort);
            obj.put("bridgeToken", bridgeToken);
            obj.put("defaultProvider", defaultProvider);
            obj.put("defaultMode", defaultMode);
            obj.put("aiDigestEnabled", aiDigestEnabled);
            obj.put("directWifiEnabled", directWifiEnabled);
            obj.put("relayEnabled", relayEnabled);
            JSONArray arr = new JSONArray();
            for (String p : presets) {
                arr.put(p);
            }
            obj.put("presets", arr);
            obj.put("watchNotificationsEnabled", watchNotificationsEnabled);
            obj.put("phoneNotificationsEnabled", phoneNotificationsEnabled);
            obj.put("vibrationEnabled", vibrationEnabled);
            obj.put("muteUntilMs", muteUntilMs);
            obj.put("notifyTimeoutSec", notifyTimeoutSec);
            obj.put("vibrationPattern", vibrationPattern);
            obj.put("notifyEventsMode", notifyEventsMode);
        } catch (JSONException ignored) {
        }
        return obj;
    }

    public static WatchAgentConfig fromJson(JSONObject obj) {
        WatchAgentConfig cfg = new WatchAgentConfig();
        if (obj == null) {
            return cfg;
        }
        cfg.bridgeHost = obj.optString("bridgeHost", "");
        cfg.bridgePort = obj.optInt("bridgePort", DEFAULT_PORT);
        cfg.bridgeToken = obj.optString("bridgeToken", "");
        cfg.defaultProvider = obj.optString("defaultProvider", DEFAULT_PROVIDER);
        cfg.defaultMode = obj.optString("defaultMode", DEFAULT_MODE);
        cfg.aiDigestEnabled = obj.optBoolean("aiDigestEnabled", true);
        cfg.directWifiEnabled = obj.optBoolean("directWifiEnabled", true);
        cfg.relayEnabled = obj.optBoolean("relayEnabled", false);
        JSONArray arr = obj.optJSONArray("presets");
        if (arr != null && arr.length() > 0) {
            List<String> list = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                String val = arr.optString(i, "").trim();
                if (!val.isEmpty()) {
                    list.add(val);
                }
            }
            if (!list.isEmpty()) {
                cfg.presets = list;
            }
        }
        cfg.watchNotificationsEnabled = obj.optBoolean("watchNotificationsEnabled", true);
        cfg.phoneNotificationsEnabled = obj.optBoolean("phoneNotificationsEnabled", true);
        cfg.vibrationEnabled = obj.optBoolean("vibrationEnabled", true);
        cfg.muteUntilMs = obj.optLong("muteUntilMs", 0L);
        cfg.notifyTimeoutSec = obj.optInt("notifyTimeoutSec", 30);
        cfg.vibrationPattern = obj.optString("vibrationPattern", VIBRATION_DOUBLE);
        cfg.notifyEventsMode = obj.optString("notifyEventsMode", EVENTS_FINISH_ERROR);
        return cfg;
    }
}
