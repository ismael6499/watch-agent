package com.nitsutech.watchagent.wear.data;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Local Wear OS store mirroring WatchAgentConfig synced from the Phone companion.
 */
public class WatchConfigStore {

    private static final String PREFS_NAME = "watchagent_wear_prefs";
    private static final String KEY_CONFIG = "config_json";

    public static final String VIB_GENTLE = "gentle";
    public static final String VIB_DOUBLE = "double";
    public static final String VIB_STRONG = "strong";
    public static final String EVENTS_FINISH_ERROR = "finish_error";
    public static final String EVENTS_ALL = "all";

    public static class BridgeProfile {
        public String id;
        public String name;
        public String host;
        public int port;
        public String token;

        public BridgeProfile(String id, String name, String host, int port, String token) {
            this.id = id;
            this.name = name;
            this.host = host;
            this.port = port;
            this.token = token;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("name", name);
                o.put("host", host);
                o.put("port", port);
                o.put("token", token);
            } catch (JSONException ignored) {
            }
            return o;
        }

        public static BridgeProfile fromJson(JSONObject o) {
            return new BridgeProfile(
                    o.optString("id", "default"),
                    o.optString("name", "PC"),
                    o.optString("host", ""),
                    o.optInt("port", 8765),
                    o.optString("token", "")
            );
        }
    }

    public static class Config {
        public List<BridgeProfile> bridges = new ArrayList<>();
        public String activeBridgeId = "";
        public String bridgeHost = "";
        public int bridgePort = 8765;
        public String bridgeToken = "";
        public String defaultProvider = "antigravity";
        public String defaultMode = "auto";
        public boolean aiDigestEnabled = true;
        public boolean directWifiEnabled = true;
        public boolean relayEnabled = false;
        public List<String> presets = new ArrayList<>(Arrays.asList(
                "Summarize current status",
                "Run tests and report failures",
                "Fix the last error",
                "Explain recent file changes",
                "Check git status"
        ));

        public boolean watchNotificationsEnabled = true;
        public boolean phoneNotificationsEnabled = true;
        public boolean vibrationEnabled = true;
        public long muteUntilMs = 0L;
        public int notifyTimeoutSec = 30;
        public String vibrationPattern = VIB_DOUBLE;
        public String notifyEventsMode = EVENTS_FINISH_ERROR;

        public BridgeProfile getActiveBridge() {
            for (BridgeProfile b : bridges) {
                if (b.id.equals(activeBridgeId)) {
                    return b;
                }
            }
            return bridges.isEmpty() ? null : bridges.get(0);
        }

        public boolean selectBridge(String id) {
            for (BridgeProfile b : bridges) {
                if (b.id.equals(id)) {
                    activeBridgeId = b.id;
                    bridgeHost = b.host;
                    bridgePort = b.port;
                    bridgeToken = b.token;
                    return true;
                }
            }
            return false;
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

        public boolean isMutedAt(long nowMs) {
            if (muteUntilMs == -1L) {
                return true;
            }
            return muteUntilMs > 0L && nowMs < muteUntilMs;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("activeBridgeId", activeBridgeId);
                JSONArray bridgesArr = new JSONArray();
                for (BridgeProfile b : bridges) {
                    bridgesArr.put(b.toJson());
                }
                obj.put("bridges", bridgesArr);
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

        public static Config fromJson(JSONObject obj) {
            Config c = new Config();
            if (obj == null) {
                return c;
            }
            c.activeBridgeId = obj.optString("activeBridgeId", "");
            JSONArray bridgesArr = obj.optJSONArray("bridges");
            if (bridgesArr != null) {
                for (int i = 0; i < bridgesArr.length(); i++) {
                    JSONObject bo = bridgesArr.optJSONObject(i);
                    if (bo != null) {
                        c.bridges.add(BridgeProfile.fromJson(bo));
                    }
                }
            }
            c.bridgeHost = obj.optString("bridgeHost", "");
            c.bridgePort = obj.optInt("bridgePort", 8765);
            c.bridgeToken = obj.optString("bridgeToken", "");
            if (c.bridges.isEmpty() && !c.bridgeHost.trim().isEmpty()) {
                c.bridges.add(new BridgeProfile("default", "PC", c.bridgeHost, c.bridgePort, c.bridgeToken));
                c.activeBridgeId = "default";
            } else if (!c.bridges.isEmpty() && !c.selectBridge(c.activeBridgeId)) {
                c.selectBridge(c.bridges.get(0).id);
            }
            c.defaultProvider = obj.optString("defaultProvider", "antigravity");
            c.defaultMode = obj.optString("defaultMode", "auto");
            c.aiDigestEnabled = obj.optBoolean("aiDigestEnabled", true);
            c.directWifiEnabled = obj.optBoolean("directWifiEnabled", true);
            c.relayEnabled = obj.optBoolean("relayEnabled", false);
            JSONArray arr = obj.optJSONArray("presets");
            if (arr != null && arr.length() > 0) {
                List<String> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "").trim();
                    if (!s.isEmpty()) {
                        list.add(s);
                    }
                }
                if (!list.isEmpty()) {
                    c.presets = list;
                }
            }
            c.watchNotificationsEnabled = obj.optBoolean("watchNotificationsEnabled", true);
            c.phoneNotificationsEnabled = obj.optBoolean("phoneNotificationsEnabled", true);
            c.vibrationEnabled = obj.optBoolean("vibrationEnabled", true);
            c.muteUntilMs = obj.optLong("muteUntilMs", 0L);
            c.notifyTimeoutSec = obj.optInt("notifyTimeoutSec", 30);
            c.vibrationPattern = obj.optString("vibrationPattern", VIB_DOUBLE);
            c.notifyEventsMode = obj.optString("notifyEventsMode", EVENTS_FINISH_ERROR);
            return c;
        }
    }

    private final SharedPreferences prefs;

    public WatchConfigStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public Config load() {
        String raw = prefs.getString(KEY_CONFIG, "");
        if (raw == null || raw.isEmpty()) {
            return new Config();
        }
        try {
            return Config.fromJson(new JSONObject(raw));
        } catch (JSONException e) {
            return new Config();
        }
    }

    public void save(Config cfg) {
        prefs.edit().putString(KEY_CONFIG, cfg.toJson().toString()).apply();
    }
}
