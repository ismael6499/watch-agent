package com.nitsutech.watchagent.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.nitsutech.watchagent.model.WatchAgentConfig;

import org.json.JSONException;
import org.json.JSONObject;

public class ConfigRepository {

    private static final String PREFS_NAME = "watchagent_prefs";
    private static final String KEY_CONFIG_JSON = "config_json";

    private final SharedPreferences prefs;

    public ConfigRepository(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public WatchAgentConfig load() {
        String raw = prefs.getString(KEY_CONFIG_JSON, "");
        if (raw == null || raw.isEmpty()) {
            return new WatchAgentConfig();
        }
        try {
            return WatchAgentConfig.fromJson(new JSONObject(raw));
        } catch (JSONException e) {
            return new WatchAgentConfig();
        }
    }

    public void save(WatchAgentConfig config) {
        prefs.edit().putString(KEY_CONFIG_JSON, config.toJson().toString()).apply();
    }
}
