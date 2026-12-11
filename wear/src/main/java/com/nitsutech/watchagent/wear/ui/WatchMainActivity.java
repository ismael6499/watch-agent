package com.nitsutech.watchagent.wear.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.InputDeviceCompat;
import androidx.core.view.MotionEventCompat;
import androidx.core.view.ViewConfigurationCompat;

import com.nitsutech.watchagent.R;
import com.nitsutech.watchagent.wear.data.WatchConfigStore;
import com.nitsutech.watchagent.wear.net.WatchTransport;
import com.nitsutech.watchagent.wear.service.WatchEventListenerService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native Wear OS WatchAgent UI (OLED dark, rotary bezel, back-stack navigation, Phone Relay + Wi-Fi fallback).
 */
public class WatchMainActivity extends AppCompatActivity implements WatchEventListenerService.EventListener {

    private enum Screen {
        HOME,
        PICKER,
        SESSION_DETAIL,
        COMPOSE,
        ALERTS
    }

    private enum PickerMode {
        BRIDGES,
        PROVIDERS,
        WORKSPACES,
        PRESETS
    }

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final WatchTransport transport = new WatchTransport();
    private final Deque<Screen> backStack = new ArrayDeque<>();

    private WatchConfigStore configStore;
    private WatchConfigStore.Config config;

    private Screen currentScreen = Screen.HOME;
    private PickerMode activePickerMode = PickerMode.PRESETS;
    private boolean composeForExistingSession = false;
    private boolean digestExpanded = false;
    private volatile boolean isSendingPrompt = false;

    private String selectedProviderId = "antigravity";
    private String selectedWorkspaceId = "";
    private String selectedWorkspaceName = "";
    private String activeMode = "auto";
    private String currentSessionId = "";

    private final List<JSONObject> cachedProviders = new ArrayList<>();
    private final List<JSONObject> cachedWorkspaces = new ArrayList<>();

    private ScrollView screenHome;
    private ScrollView screenPicker;
    private ScrollView screenSession;
    private ScrollView screenCompose;
    private ScrollView screenAlerts;

    private TextView tvTransportBadge;
    private Button btnBridgeChip;
    private Button btnProviderChip;
    private Button btnModeChip;
    private Button btnWorkspaceChip;
    private Button btnHomeRelay;
    private TextView tvSessionsEmpty;
    private LinearLayout sessionsListContainer;

    private TextView tvPickerTitle;
    private LinearLayout pickerContainer;

    private TextView tvSessionTitle;
    private TextView tvSessionStatus;
    private Button btnSessionCancel;
    private Button btnToggleDigest;
    private LinearLayout cardDigest;
    private TextView tvDigestSummary;
    private LinearLayout digestQuickRepliesContainer;
    private LinearLayout turnsContainer;

    private TextView tvComposeTitle;
    private EditText etComposePrompt;
    private Button btnComposeSend;

    private TextView tvWatchMuteLabel;
    private Button btnTogglePhoneRelay;
    private Button btnTestBridge;
    private Button btnToggleWatchNotifs;
    private Button btnTogglePhoneNotifs;
    private Button btnToggleAiDigest;
    private Button btnToggleWatchVib;
    private Button btnCycleTimeout;
    private Button btnCycleVibPattern;
    private Button btnCycleEventFilter;
    private Button btnToggleDirectWifi;

    private final int[] timeoutSteps = {10, 30, 60, 0};
    private final String[] vibPatterns = {
            WatchConfigStore.VIB_GENTLE,
            WatchConfigStore.VIB_DOUBLE,
            WatchConfigStore.VIB_STRONG
    };

    private final Runnable pollSessionRunnable = new Runnable() {
        @Override
        public void run() {
            if (currentScreen == Screen.SESSION_DETAIL && !currentSessionId.isEmpty()) {
                loadSessionMessages(currentSessionId, false);
            }
        }
    };

    private final ActivityResultLauncher<Intent> speechLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    ArrayList<String> matches = result.getData()
                            .getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                    if (matches != null && !matches.isEmpty()) {
                        etComposePrompt.setText(matches.get(0));
                        etComposePrompt.setSelection(etComposePrompt.getText().length());
                    }
                }
            }
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_watch_main);

        configStore = new WatchConfigStore(this);
        config = configStore.load();
        selectedProviderId = config.defaultProvider;
        activeMode = config.defaultMode;

        bindViews();
        setupRotaryScroll();
        setupBackStack();
        setupListeners();
        updateHeaderChips();
        updateAlertButtons();
        requestNotificationPermissionIfNeeded();

        String launchSession = getIntent() != null ? getIntent().getStringExtra("session_id") : null;
        if (launchSession != null && !launchSession.isEmpty()) {
            openSession(launchSession);
        } else {
            refreshHomeData();
        }
    }

    private void bindViews() {
        screenHome = findViewById(R.id.screenHome);
        screenPicker = findViewById(R.id.screenPicker);
        screenSession = findViewById(R.id.screenSession);
        screenCompose = findViewById(R.id.screenCompose);
        screenAlerts = findViewById(R.id.screenAlerts);

        tvTransportBadge = findViewById(R.id.tvTransportBadge);
        btnBridgeChip = findViewById(R.id.btnBridgeChip);
        btnProviderChip = findViewById(R.id.btnProviderChip);
        btnModeChip = findViewById(R.id.btnModeChip);
        btnWorkspaceChip = findViewById(R.id.btnWorkspaceChip);
        btnHomeRelay = findViewById(R.id.btnHomeRelay);
        tvSessionsEmpty = findViewById(R.id.tvSessionsEmpty);
        sessionsListContainer = findViewById(R.id.sessionsListContainer);

        tvPickerTitle = findViewById(R.id.tvPickerTitle);
        pickerContainer = findViewById(R.id.pickerContainer);

        tvSessionTitle = findViewById(R.id.tvSessionTitle);
        tvSessionStatus = findViewById(R.id.tvSessionStatus);
        btnSessionCancel = findViewById(R.id.btnSessionCancel);
        btnToggleDigest = findViewById(R.id.btnToggleDigest);
        cardDigest = findViewById(R.id.cardDigest);
        tvDigestSummary = findViewById(R.id.tvDigestSummary);
        digestQuickRepliesContainer = findViewById(R.id.digestQuickRepliesContainer);
        turnsContainer = findViewById(R.id.turnsContainer);

        tvComposeTitle = findViewById(R.id.tvComposeTitle);
        etComposePrompt = findViewById(R.id.etComposePrompt);
        btnComposeSend = findViewById(R.id.btnComposeSend);

        tvWatchMuteLabel = findViewById(R.id.tvWatchMuteLabel);
        btnTogglePhoneRelay = findViewById(R.id.btnTogglePhoneRelay);
        btnTestBridge = findViewById(R.id.btnTestBridge);
        btnToggleWatchNotifs = findViewById(R.id.btnToggleWatchNotifs);
        btnTogglePhoneNotifs = findViewById(R.id.btnTogglePhoneNotifs);
        btnToggleAiDigest = findViewById(R.id.btnToggleAiDigest);
        btnToggleWatchVib = findViewById(R.id.btnToggleWatchVib);
        btnCycleTimeout = findViewById(R.id.btnCycleTimeout);
        btnCycleVibPattern = findViewById(R.id.btnCycleVibPattern);
        btnCycleEventFilter = findViewById(R.id.btnCycleEventFilter);
        btnToggleDirectWifi = findViewById(R.id.btnToggleDirectWifi);
    }

    private ScrollView getActiveScrollView() {
        if (currentScreen == Screen.PICKER) return screenPicker;
        if (currentScreen == Screen.SESSION_DETAIL) return screenSession;
        if (currentScreen == Screen.COMPOSE) return screenCompose;
        if (currentScreen == Screen.ALERTS) return screenAlerts;
        return screenHome;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (ev != null
                && ev.getAction() == MotionEvent.ACTION_SCROLL
                && ev.isFromSource(InputDeviceCompat.SOURCE_ROTARY_ENCODER)) {
            float axis = -ev.getAxisValue(MotionEventCompat.AXIS_SCROLL);
            float factor = ViewConfigurationCompat.getScaledVerticalScrollFactor(
                    android.view.ViewConfiguration.get(this), this);
            float step = Math.max(factor, dp(42));
            ScrollView target = getActiveScrollView();
            if (target != null) {
                target.scrollBy(0, Math.round(axis * step));
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    private void setupRotaryScroll() {
        screenHome.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        screenPicker.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        screenSession.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        screenCompose.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        screenAlerts.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
    }

    private void setupBackStack() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (!backStack.isEmpty()) {
                    Screen prev = backStack.pop();
                    showScreen(prev, false);
                } else if (currentScreen != Screen.HOME) {
                    showScreen(Screen.HOME, false);
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });
    }

    private void showScreen(Screen target, boolean pushToBackStack) {
        if (pushToBackStack && currentScreen != target) {
            backStack.push(currentScreen);
        }
        currentScreen = target;
        screenHome.setVisibility(target == Screen.HOME ? View.VISIBLE : View.GONE);
        screenPicker.setVisibility(target == Screen.PICKER ? View.VISIBLE : View.GONE);
        screenSession.setVisibility(target == Screen.SESSION_DETAIL ? View.VISIBLE : View.GONE);
        screenCompose.setVisibility(target == Screen.COMPOSE ? View.VISIBLE : View.GONE);
        screenAlerts.setVisibility(target == Screen.ALERTS ? View.VISIBLE : View.GONE);

        ScrollView activeScroll = screenHome;
        if (target == Screen.PICKER) activeScroll = screenPicker;
        else if (target == Screen.SESSION_DETAIL) activeScroll = screenSession;
        else if (target == Screen.COMPOSE) activeScroll = screenCompose;
        else if (target == Screen.ALERTS) activeScroll = screenAlerts;
        activeScroll.requestFocus();
    }

    private void setupListeners() {
        findViewById(R.id.btnNewPrompt).setOnClickListener(v -> openCompose(false));
        btnBridgeChip.setOnClickListener(v -> openPicker(PickerMode.BRIDGES));
        btnProviderChip.setOnClickListener(v -> openPicker(PickerMode.PROVIDERS));
        btnWorkspaceChip.setOnClickListener(v -> openPicker(PickerMode.WORKSPACES));
        btnModeChip.setOnClickListener(v -> cycleMode());
        btnHomeRelay.setOnClickListener(v -> {
            config.relayEnabled = !config.relayEnabled;
            persistAndSyncSettings();
        });
        findViewById(R.id.btnOpenAlerts).setOnClickListener(v -> {
            syncLiveConfigFromPhone();
            updateAlertButtons();
            showScreen(Screen.ALERTS, true);
        });
        findViewById(R.id.btnRefreshSessions).setOnClickListener(v -> refreshHomeData());

        findViewById(R.id.btnReplyPrompt).setOnClickListener(v -> openCompose(true));
        findViewById(R.id.btnSessionPresets).setOnClickListener(v -> {
            composeForExistingSession = true;
            openPicker(PickerMode.PRESETS);
        });
        findViewById(R.id.btnSessionRefresh).setOnClickListener(v -> loadSessionMessages(currentSessionId, true));
        btnSessionCancel.setOnClickListener(v -> cancelCurrentSession());
        btnToggleDigest.setOnClickListener(v -> {
            digestExpanded = !digestExpanded;
            cardDigest.setVisibility(digestExpanded ? View.VISIBLE : View.GONE);
            btnToggleDigest.setText(digestExpanded ? R.string.btn_hide_digest : R.string.btn_show_digest);
        });

        findViewById(R.id.btnComposeVoice).setOnClickListener(v -> launchVoiceInput());
        findViewById(R.id.btnComposePresets).setOnClickListener(v -> openPicker(PickerMode.PRESETS));
        btnComposeSend.setOnClickListener(v -> submitComposedPrompt());

        btnTogglePhoneRelay.setOnClickListener(v -> {
            config.relayEnabled = !config.relayEnabled;
            persistAndSyncSettings();
        });
        btnTestBridge.setOnClickListener(v -> testBridgeFromWatch());
        btnToggleWatchNotifs.setOnClickListener(v -> {
            config.watchNotificationsEnabled = !config.watchNotificationsEnabled;
            persistAndSyncSettings();
        });
        btnTogglePhoneNotifs.setOnClickListener(v -> {
            config.phoneNotificationsEnabled = !config.phoneNotificationsEnabled;
            persistAndSyncSettings();
        });
        btnToggleAiDigest.setOnClickListener(v -> {
            config.aiDigestEnabled = !config.aiDigestEnabled;
            persistAndSyncSettings();
        });
        btnToggleWatchVib.setOnClickListener(v -> {
            config.vibrationEnabled = !config.vibrationEnabled;
            persistAndSyncSettings();
        });
        btnCycleTimeout.setOnClickListener(v -> {
            int idx = 0;
            for (int i = 0; i < timeoutSteps.length; i++) {
                if (timeoutSteps[i] == config.notifyTimeoutSec) {
                    idx = (i + 1) % timeoutSteps.length;
                    break;
                }
            }
            config.notifyTimeoutSec = timeoutSteps[idx];
            persistAndSyncSettings();
        });
        btnCycleVibPattern.setOnClickListener(v -> {
            int idx = 0;
            for (int i = 0; i < vibPatterns.length; i++) {
                if (vibPatterns[i].equals(config.vibrationPattern)) {
                    idx = (i + 1) % vibPatterns.length;
                    break;
                }
            }
            config.vibrationPattern = vibPatterns[idx];
            persistAndSyncSettings();
        });
        btnCycleEventFilter.setOnClickListener(v -> {
            config.notifyEventsMode = WatchConfigStore.EVENTS_FINISH_ERROR.equals(config.notifyEventsMode)
                    ? WatchConfigStore.EVENTS_ALL
                    : WatchConfigStore.EVENTS_FINISH_ERROR;
            persistAndSyncSettings();
        });
        btnToggleDirectWifi.setOnClickListener(v -> {
            config.directWifiEnabled = !config.directWifiEnabled;
            persistAndSyncSettings();
        });

        findViewById(R.id.btnWatchMute15).setOnClickListener(v -> setMuteMinutes(15));
        findViewById(R.id.btnWatchMute30).setOnClickListener(v -> setMuteMinutes(30));
        findViewById(R.id.btnWatchMute1h).setOnClickListener(v -> setMuteMinutes(60));
        findViewById(R.id.btnWatchMuteForever).setOnClickListener(v -> {
            config.muteUntilMs = -1L;
            persistAndSyncSettings();
        });
        findViewById(R.id.btnWatchUnmute).setOnClickListener(v -> {
            config.muteUntilMs = 0L;
            persistAndSyncSettings();
        });
    }

    private void setMuteMinutes(int minutes) {
        config.muteUntilMs = System.currentTimeMillis() + (minutes * 60_000L);
        persistAndSyncSettings();
    }

    private void persistAndSyncSettings() {
        configStore.save(config);
        updateAlertButtons();
        JSONObject patch = new JSONObject();
        try {
            patch.put("activeBridgeId", config.activeBridgeId);
            patch.put("relayEnabled", config.relayEnabled);
            patch.put("watchNotificationsEnabled", config.watchNotificationsEnabled);
            patch.put("phoneNotificationsEnabled", config.phoneNotificationsEnabled);
            patch.put("aiDigestEnabled", config.aiDigestEnabled);
            patch.put("directWifiEnabled", config.directWifiEnabled);
            patch.put("vibrationEnabled", config.vibrationEnabled);
            patch.put("muteUntilMs", config.muteUntilMs);
            patch.put("notifyTimeoutSec", config.notifyTimeoutSec);
            patch.put("vibrationPattern", config.vibrationPattern);
            patch.put("notifyEventsMode", config.notifyEventsMode);
            patch.put("defaultMode", activeMode);
            patch.put("defaultProvider", selectedProviderId);
        } catch (Exception ignored) {
        }
        executor.execute(() -> {
            try {
                transport.call(this, config, "update_settings", patch);
                runOnUiThread(() -> Toast.makeText(this, R.string.msg_settings_saved, Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_error_prefix, e.getMessage()), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void testBridgeFromWatch() {
        executor.execute(() -> {
            try {
                WatchTransport.RpcResult res = transport.call(this, config, "ping", new JSONObject());
                runOnUiThread(() -> {
                    updateTransportBadge(res.mode);
                    Toast.makeText(this, R.string.msg_bridge_ok, Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    updateTransportBadge(WatchTransport.Mode.OFFLINE);
                    Toast.makeText(this, getString(R.string.msg_error_prefix, e.getMessage()), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void cycleMode() {
        if ("auto".equals(activeMode)) {
            activeMode = "plan";
        } else if ("plan".equals(activeMode)) {
            activeMode = "accept-edits";
        } else {
            activeMode = "auto";
        }
        updateHeaderChips();
    }

    private void updateHeaderChips() {
        WatchConfigStore.BridgeProfile activeBridge = config.getActiveBridge();
        String pcName = activeBridge != null ? activeBridge.name : getString(R.string.label_pc_default);
        btnBridgeChip.setText(getString(R.string.label_pc_chip, pcName));
        btnProviderChip.setText(getString(R.string.label_provider_chip, selectedProviderId));
        if (selectedWorkspaceName.isEmpty()) {
            btnWorkspaceChip.setText(R.string.label_workspace_all);
        } else {
            btnWorkspaceChip.setText(getString(R.string.label_workspace_chip, selectedWorkspaceName));
        }
        if ("plan".equals(activeMode)) {
            btnModeChip.setText(R.string.label_mode_plan);
            btnModeChip.setTextColor(ContextCompat.getColor(this, R.color.accent_amber));
        } else if ("accept-edits".equals(activeMode)) {
            btnModeChip.setText(R.string.label_mode_accept);
            btnModeChip.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan));
        } else {
            btnModeChip.setText(R.string.label_mode_auto);
            btnModeChip.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
        }
    }

    private void updateTransportBadge(WatchTransport.Mode mode) {
        if (mode == WatchTransport.Mode.PHONE_RELAY) {
            tvTransportBadge.setText(R.string.transport_phone_relay);
            tvTransportBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan));
        } else if (mode == WatchTransport.Mode.DIRECT_WIFI) {
            tvTransportBadge.setText(R.string.transport_direct_wifi);
            tvTransportBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
        } else {
            tvTransportBadge.setText(R.string.transport_offline);
            tvTransportBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red));
        }
    }

    private void updateAlertButtons() {
        long now = System.currentTimeMillis();
        if (config.muteUntilMs == -1L) {
            tvWatchMuteLabel.setText(R.string.mute_always_label);
            tvWatchMuteLabel.setTextColor(ContextCompat.getColor(this, R.color.accent_red));
        } else if (config.isMutedAt(now)) {
            int mins = Math.max(1, (int) Math.ceil((config.muteUntilMs - now) / 60_000.0));
            tvWatchMuteLabel.setText(getString(R.string.mute_remaining, mins));
            tvWatchMuteLabel.setTextColor(ContextCompat.getColor(this, R.color.accent_amber));
        } else {
            tvWatchMuteLabel.setText(R.string.mute_active);
            tvWatchMuteLabel.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
        }

        btnTogglePhoneRelay.setText(config.relayEnabled ? R.string.label_relay_on : R.string.label_relay_off);
        btnTogglePhoneRelay.setBackgroundResource(config.relayEnabled ? R.drawable.bg_pill_green : R.drawable.bg_pill_card);
        btnTogglePhoneRelay.setTextColor(ContextCompat.getColor(
                this, config.relayEnabled ? R.color.oled_black : R.color.text_primary));
        if (btnHomeRelay != null) {
            btnHomeRelay.setText(config.relayEnabled ? R.string.home_relay_on : R.string.home_relay_off);
            btnHomeRelay.setTextColor(ContextCompat.getColor(
                    this, config.relayEnabled ? R.color.accent_green : R.color.text_secondary));
        }
        btnToggleWatchNotifs.setText(config.watchNotificationsEnabled ? R.string.label_notifs_on : R.string.label_notifs_off);
        btnTogglePhoneNotifs.setText(config.phoneNotificationsEnabled ? R.string.label_phone_notifs_on : R.string.label_phone_notifs_off);
        btnToggleAiDigest.setText(config.aiDigestEnabled ? R.string.label_ai_digest_on : R.string.label_ai_digest_off);
        btnToggleWatchVib.setText(config.vibrationEnabled ? R.string.label_vib_on : R.string.label_vib_off);
        btnToggleDirectWifi.setText(config.directWifiEnabled ? R.string.label_direct_wifi_on : R.string.label_direct_wifi_off);

        String tVal;
        if (config.notifyTimeoutSec == 10) tVal = getString(R.string.timeout_10s);
        else if (config.notifyTimeoutSec == 60) tVal = getString(R.string.timeout_60s);
        else if (config.notifyTimeoutSec == 0) tVal = getString(R.string.timeout_persistent);
        else tVal = getString(R.string.timeout_30s);
        btnCycleTimeout.setText(getString(R.string.timeout_label, tVal));

        String pVal;
        if (WatchConfigStore.VIB_GENTLE.equals(config.vibrationPattern)) pVal = getString(R.string.vib_gentle);
        else if (WatchConfigStore.VIB_STRONG.equals(config.vibrationPattern)) pVal = getString(R.string.vib_strong);
        else pVal = getString(R.string.vib_double);
        btnCycleVibPattern.setText(getString(R.string.vib_pattern_label, pVal));

        String eVal = WatchConfigStore.EVENTS_ALL.equals(config.notifyEventsMode)
                ? getString(R.string.events_all)
                : getString(R.string.events_finish);
        btnCycleEventFilter.setText(getString(R.string.events_label, eVal));
    }

    private void syncLiveConfigFromPhone() {
        executor.execute(() -> {
            try {
                WatchTransport.RpcResult res = transport.call(this, config, "get_config", new JSONObject());
                if (res.data instanceof JSONObject) {
                    WatchConfigStore.Config live = WatchConfigStore.Config.fromJson((JSONObject) res.data);
                    configStore.save(live);
                    runOnUiThread(() -> {
                        config = live;
                        updateHeaderChips();
                        updateAlertButtons();
                    });
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void refreshHomeData() {
        syncLiveConfigFromPhone();
        executor.execute(() -> {
            try {
                WatchTransport.RpcResult provRes = transport.call(this, config, "get_providers", new JSONObject());
                if (provRes.data instanceof JSONArray) {
                    cachedProviders.clear();
                    JSONArray arr = (JSONArray) provRes.data;
                    for (int i = 0; i < arr.length(); i++) {
                        cachedProviders.add(arr.getJSONObject(i));
                    }
                }
                JSONObject wsPayload = new JSONObject();
                wsPayload.put("providerId", selectedProviderId);
                WatchTransport.RpcResult wsRes = transport.call(this, config, "get_workspaces", wsPayload);
                if (wsRes.data instanceof JSONArray) {
                    cachedWorkspaces.clear();
                    JSONArray arr = (JSONArray) wsRes.data;
                    for (int i = 0; i < arr.length(); i++) {
                        cachedWorkspaces.add(arr.getJSONObject(i));
                    }
                }

                JSONObject sessPayload = new JSONObject();
                sessPayload.put("providerId", selectedProviderId);
                sessPayload.put("workspaceId", selectedWorkspaceId);
                sessPayload.put("limit", 15);
                WatchTransport.RpcResult sessRes = transport.call(this, config, "list_sessions", sessPayload);
                JSONArray sessions = sessRes.data instanceof JSONArray ? (JSONArray) sessRes.data : new JSONArray();

                runOnUiThread(() -> {
                    updateTransportBadge(sessRes.mode);
                    renderSessions(sessions);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    updateTransportBadge(WatchTransport.Mode.OFFLINE);
                    tvSessionsEmpty.setVisibility(View.VISIBLE);
                    sessionsListContainer.removeAllViews();
                });
            }
        });
    }

    private void renderSessions(JSONArray sessions) {
        sessionsListContainer.removeAllViews();
        if (sessions.length() == 0) {
            tvSessionsEmpty.setVisibility(View.VISIBLE);
            return;
        }
        tvSessionsEmpty.setVisibility(View.GONE);
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject s = sessions.optJSONObject(i);
            if (s == null) continue;
            String sid = s.optString("id", "");
            String title = s.optString("title", sid);
            String summary = s.optString("summary", "");
            String status = s.optString("status", "idle");
            String source = s.optString("source", "cli");

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundResource(R.drawable.bg_pill_card);
            int pad = dp(11);
            card.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(6);
            card.setLayoutParams(lp);

            TextView tvTitle = new TextView(this);
            tvTitle.setText(title);
            tvTitle.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tvTitle.setTextSize(13f);
            tvTitle.setMaxLines(2);

            TextView tvMeta = new TextView(this);
            tvMeta.setText(statusLabel(status) + " · " + source);
            tvMeta.setTextColor(statusColor(status));
            tvMeta.setTextSize(11f);

            card.addView(tvTitle);
            card.addView(tvMeta);

            if (!summary.isEmpty()) {
                TextView tvSum = new TextView(this);
                tvSum.setText(summary);
                tvSum.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                tvSum.setTextSize(11f);
                tvSum.setMaxLines(2);
                card.addView(tvSum);
            }

            card.setOnClickListener(v -> openSession(sid));
            sessionsListContainer.addView(card);
        }
    }

    private void openPicker(PickerMode mode) {
        activePickerMode = mode;
        pickerContainer.removeAllViews();
        if (mode == PickerMode.BRIDGES) {
            tvPickerTitle.setText(R.string.section_select_pc);
            if (config.bridges.isEmpty()) {
                addPickerButton(getString(R.string.label_pc_default), v -> {
                    backStack.clear();
                    showScreen(Screen.HOME, false);
                });
            } else {
                for (WatchConfigStore.BridgeProfile b : config.bridges) {
                    String mark = b.id.equals(config.activeBridgeId) ? "✓ " : "";
                    addPickerButton(mark + b.name + " (" + b.host + ")", v -> {
                        config.selectBridge(b.id);
                        persistAndSyncSettings();
                        selectedWorkspaceId = "";
                        selectedWorkspaceName = "";
                        updateHeaderChips();
                        backStack.clear();
                        showScreen(Screen.HOME, false);
                        refreshHomeData();
                    });
                }
            }
        } else if (mode == PickerMode.PROVIDERS) {
            tvPickerTitle.setText(R.string.section_select_provider);
            for (JSONObject p : cachedProviders) {
                String id = p.optString("id");
                String name = p.optString("name", id);
                boolean avail = p.optBoolean("available", true);
                String badge = avail ? "✓ " : "○ ";
                addPickerButton(badge + name + " (" + id + ")", v -> {
                    selectedProviderId = id;
                    selectedWorkspaceId = "";
                    selectedWorkspaceName = "";
                    updateHeaderChips();
                    backStack.clear();
                    showScreen(Screen.HOME, false);
                    refreshHomeData();
                });
            }
            executor.execute(() -> {
                try {
                    WatchTransport.RpcResult res = transport.call(this, config, "get_providers", new JSONObject());
                    if (res.data instanceof JSONArray) {
                        List<JSONObject> fresh = new ArrayList<>();
                        JSONArray arr = (JSONArray) res.data;
                        for (int i = 0; i < arr.length(); i++) {
                            fresh.add(arr.getJSONObject(i));
                        }
                        runOnUiThread(() -> {
                            cachedProviders.clear();
                            cachedProviders.addAll(fresh);
                            if (currentScreen == Screen.PICKER && activePickerMode == PickerMode.PROVIDERS) {
                                pickerContainer.removeAllViews();
                                for (JSONObject p : cachedProviders) {
                                    String id = p.optString("id");
                                    String name = p.optString("name", id);
                                    boolean avail = p.optBoolean("available", true);
                                    String badge = avail ? "✓ " : "○ ";
                                    addPickerButton(badge + name + " (" + id + ")", v -> {
                                        selectedProviderId = id;
                                        selectedWorkspaceId = "";
                                        selectedWorkspaceName = "";
                                        updateHeaderChips();
                                        backStack.clear();
                                        showScreen(Screen.HOME, false);
                                        refreshHomeData();
                                    });
                                }
                            }
                        });
                    }
                } catch (Exception ignored) {
                }
            });
        } else if (mode == PickerMode.WORKSPACES) {
            tvPickerTitle.setText(R.string.section_select_workspace);
            addPickerButton(getString(R.string.label_workspace_all), v -> {
                selectedWorkspaceId = "";
                selectedWorkspaceName = "";
                updateHeaderChips();
                backStack.clear();
                showScreen(Screen.HOME, false);
                refreshHomeData();
            });
            for (JSONObject w : cachedWorkspaces) {
                String id = w.optString("id");
                String name = w.optString("name", id);
                addPickerButton(name, v -> {
                    selectedWorkspaceId = id;
                    selectedWorkspaceName = name;
                    updateHeaderChips();
                    backStack.clear();
                    showScreen(Screen.HOME, false);
                    refreshHomeData();
                });
            }
        } else {
            tvPickerTitle.setText(R.string.section_select_preset);
            for (String preset : config.presets) {
                addPickerButton(preset, v -> sendPromptText(preset, composeForExistingSession));
            }
        }
        showScreen(Screen.PICKER, true);
    }

    private void addPickerButton(String label, View.OnClickListener listener) {
        androidx.appcompat.widget.AppCompatButton btn = new androidx.appcompat.widget.AppCompatButton(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(12f);
        btn.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        btn.setBackgroundResource(R.drawable.bg_pill_card);
        btn.setStateListAnimator(null);
        btn.setPadding(dp(12), dp(9), dp(12), dp(9));
        btn.setMinHeight(dp(38));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        btn.setLayoutParams(lp);
        btn.setOnClickListener(listener);
        pickerContainer.addView(btn);
    }

    private void openSession(String sessionId) {
        currentSessionId = sessionId;
        digestExpanded = false;
        showScreen(Screen.SESSION_DETAIL, true);
        loadSessionMessages(sessionId, true);
    }

    private void loadSessionMessages(String sessionId, boolean showLoadingToast) {
        if (sessionId == null || sessionId.isEmpty()) return;
        mainHandler.removeCallbacks(pollSessionRunnable);
        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("providerId", selectedProviderId);
                payload.put("sessionId", sessionId);
                payload.put("limit", 12);
                payload.put("digest", config.aiDigestEnabled);
                WatchTransport.RpcResult res = transport.call(this, config, "get_messages", payload);
                JSONObject data = (JSONObject) res.data;
                runOnUiThread(() -> {
                    updateTransportBadge(res.mode);
                    renderSessionDetail(data);
                });
            } catch (Exception e) {
                if (showLoadingToast) {
                    runOnUiThread(() -> Toast.makeText(
                            this, getString(R.string.msg_error_prefix, e.getMessage()), Toast.LENGTH_SHORT).show());
                }
            }
        });
    }

    private void renderSessionDetail(JSONObject data) {
        JSONObject session = data.optJSONObject("session");
        if (session != null) {
            currentSessionId = session.optString("id", currentSessionId);
            tvSessionTitle.setText(session.optString("title", currentSessionId));
            String status = session.optString("status", "idle");
            tvSessionStatus.setText(statusLabel(status));
            tvSessionStatus.setTextColor(statusColor(status));
            boolean running = "running".equals(status);
            btnSessionCancel.setVisibility(running && session.optBoolean("supports_cancel", false) ? View.VISIBLE : View.GONE);
            if (running) {
                mainHandler.postDelayed(pollSessionRunnable, 3000L);
            }
        }

        turnsContainer.removeAllViews();
        btnToggleDigest.setVisibility(View.GONE);
        cardDigest.setVisibility(View.GONE);
        digestQuickRepliesContainer.removeAllViews();

        JSONArray msgs = data.optJSONArray("messages");
        if (msgs == null) return;

        boolean hasDigest = false;
        for (int i = msgs.length() - 1; i >= 0; i--) {
            JSONObject turn = msgs.optJSONObject(i);
            if (turn == null) continue;
            JSONObject digest = turn.optJSONObject("digest");
            if (digest != null && !hasDigest) {
                hasDigest = renderDigestCard(digest);
            }

            String role = turn.optString("role", "assistant");
            String text = turn.optString("text", "");

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundResource("user".equals(role) ? R.drawable.bg_card_user : R.drawable.bg_pill_card);
            int pad = dp(11);
            card.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(6);
            card.setLayoutParams(lp);

            TextView tvRole = new TextView(this);
            tvRole.setText("user".equals(role) ? R.string.role_you : R.string.role_agent);
            tvRole.setTextColor(ContextCompat.getColor(
                    this, "user".equals(role) ? R.color.accent_cyan : R.color.accent_green));
            tvRole.setTextSize(11f);

            TextView tvBody = new TextView(this);
            tvBody.setText(text);
            tvBody.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tvBody.setTextSize(12f);

            card.addView(tvRole);
            card.addView(tvBody);
            turnsContainer.addView(card);
        }
    }

    private boolean renderDigestCard(JSONObject digest) {
        String summary = digest.optString("summary", "");
        if (summary.isEmpty()) return false;
        btnToggleDigest.setVisibility(View.VISIBLE);
        btnToggleDigest.setText(digestExpanded ? R.string.btn_hide_digest : R.string.btn_show_digest);
        cardDigest.setVisibility(digestExpanded ? View.VISIBLE : View.GONE);
        StringBuilder sb = new StringBuilder(summary);
        JSONArray bullets = digest.optJSONArray("bullets");
        if (bullets != null) {
            for (int i = 0; i < bullets.length(); i++) {
                String b = bullets.optString(i, "").trim();
                if (!b.isEmpty()) {
                    sb.append("\n• ").append(b);
                }
            }
        }
        tvDigestSummary.setText(sb.toString());

        JSONArray chips = digest.optJSONArray("quick_replies");
        if (chips != null) {
            for (int i = 0; i < chips.length(); i++) {
                String reply = chips.optString(i, "").trim();
                if (reply.isEmpty()) continue;
                androidx.appcompat.widget.AppCompatButton chip = new androidx.appcompat.widget.AppCompatButton(this);
                chip.setText(reply);
                chip.setAllCaps(false);
                chip.setTextSize(11f);
                chip.setTextColor(ContextCompat.getColor(this, R.color.oled_black));
                chip.setBackgroundResource(R.drawable.bg_pill_cyan);
                chip.setStateListAnimator(null);
                chip.setPadding(dp(10), dp(7), dp(10), dp(7));
                chip.setMinHeight(dp(34));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(5);
                chip.setLayoutParams(lp);
                chip.setOnClickListener(v -> sendPromptText(reply, true));
                digestQuickRepliesContainer.addView(chip);
            }
        }
        return true;
    }

    private void openCompose(boolean forExistingSession) {
        composeForExistingSession = forExistingSession;
        tvComposeTitle.setText(forExistingSession ? R.string.btn_reply : R.string.btn_new_prompt);
        etComposePrompt.setText("");
        showScreen(Screen.COMPOSE, true);
    }

    private void launchVoiceInput() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.prompt_hint));
        try {
            speechLauncher.launch(intent);
        } catch (Exception e) {
            Toast.makeText(this, R.string.msg_speech_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    private void submitComposedPrompt() {
        String text = etComposePrompt.getText().toString().trim();
        if (text.isEmpty()) return;
        sendPromptText(text, composeForExistingSession);
    }

    private void sendPromptText(String promptText, boolean toExistingSession) {
        if (isSendingPrompt) return;
        isSendingPrompt = true;
        if (btnComposeSend != null) {
            btnComposeSend.setEnabled(false);
            btnComposeSend.setText(R.string.sending_prompt);
        }
        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("providerId", selectedProviderId);
                payload.put("prompt", promptText);
                payload.put("mode", activeMode);
                String action;
                if (toExistingSession && !currentSessionId.isEmpty()) {
                    action = "send_prompt";
                    payload.put("sessionId", currentSessionId);
                } else {
                    action = "create_session";
                    if (!selectedWorkspaceId.isEmpty()) {
                        payload.put("workspaceId", selectedWorkspaceId);
                    }
                }
                WatchTransport.RpcResult res = transport.call(this, config, action, payload);
                JSONObject session = (JSONObject) res.data;
                String sid = session.optString("id", currentSessionId);
                String title = session.optString("title", promptText);
                runOnUiThread(() -> {
                    isSendingPrompt = false;
                    if (btnComposeSend != null) {
                        btnComposeSend.setEnabled(true);
                        btnComposeSend.setText(R.string.btn_send);
                    }
                    updateTransportBadge(res.mode);
                    Toast.makeText(this, R.string.msg_prompt_sent, Toast.LENGTH_SHORT).show();
                    backStack.clear();
                    backStack.push(Screen.HOME);
                    currentSessionId = sid;
                    digestExpanded = false;
                    tvSessionTitle.setText(title);
                    tvSessionStatus.setText(R.string.status_running);
                    tvSessionStatus.setTextColor(statusColor("running"));
                    btnToggleDigest.setVisibility(View.GONE);
                    cardDigest.setVisibility(View.GONE);
                    turnsContainer.removeAllViews();
                    addTurnCard("user", promptText);
                    showScreen(Screen.SESSION_DETAIL, false);
                    screenSession.scrollTo(0, 0);
                    loadSessionMessages(sid, false);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    isSendingPrompt = false;
                    if (btnComposeSend != null) {
                        btnComposeSend.setEnabled(true);
                        btnComposeSend.setText(R.string.btn_send);
                    }
                    Toast.makeText(
                            this, getString(R.string.msg_error_prefix, e.getMessage()), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void addTurnCard(String role, String text) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource("user".equals(role) ? R.drawable.bg_card_user : R.drawable.bg_pill_card);
        int pad = dp(11);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        card.setLayoutParams(lp);

        TextView tvRole = new TextView(this);
        tvRole.setText("user".equals(role) ? R.string.role_you : R.string.role_agent);
        tvRole.setTextColor(ContextCompat.getColor(
                this, "user".equals(role) ? R.color.accent_cyan : R.color.accent_green));
        tvRole.setTextSize(11f);

        TextView tvBody = new TextView(this);
        tvBody.setText(text);
        tvBody.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        tvBody.setTextSize(12f);

        card.addView(tvRole);
        card.addView(tvBody);
        turnsContainer.addView(card);
    }

    private void cancelCurrentSession() {
        if (currentSessionId.isEmpty()) return;
        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("providerId", selectedProviderId);
                payload.put("sessionId", currentSessionId);
                transport.call(this, config, "cancel_session", payload);
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.msg_cancel_sent, Toast.LENGTH_SHORT).show();
                    loadSessionMessages(currentSessionId, false);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_error_prefix, e.getMessage()), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private String statusLabel(String status) {
        if ("running".equals(status)) return getString(R.string.status_running);
        if ("error".equals(status)) return getString(R.string.status_error);
        if ("cancelling".equals(status)) return getString(R.string.status_cancelling);
        return getString(R.string.status_idle);
    }

    private int statusColor(String status) {
        if ("running".equals(status)) return ContextCompat.getColor(this, R.color.accent_cyan);
        if ("error".equals(status)) return ContextCompat.getColor(this, R.color.accent_red);
        if ("cancelling".equals(status)) return ContextCompat.getColor(this, R.color.accent_amber);
        return ContextCompat.getColor(this, R.color.accent_green);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 201);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        WatchEventListenerService.setListener(this);
        config = configStore.load();
        updateAlertButtons();
    }

    @Override
    protected void onPause() {
        WatchEventListenerService.setListener(null);
        mainHandler.removeCallbacks(pollSessionRunnable);
        super.onPause();
    }

    @Override
    public void onBridgeEvent(JSONObject event) {
        runOnUiThread(() -> {
            String sid = event.optString("session_id", "");
            if (currentScreen == Screen.SESSION_DETAIL && sid.equals(currentSessionId)) {
                loadSessionMessages(currentSessionId, false);
            } else if (currentScreen == Screen.HOME) {
                refreshHomeData();
            }
        });
    }

    @Override
    public void onConfigSynced(WatchConfigStore.Config cfg) {
        runOnUiThread(() -> {
            config = cfg;
            selectedProviderId = cfg.defaultProvider;
            activeMode = cfg.defaultMode;
            updateHeaderChips();
            updateAlertButtons();
            if (currentScreen == Screen.HOME) {
                refreshHomeData();
            }
        });
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }
}
