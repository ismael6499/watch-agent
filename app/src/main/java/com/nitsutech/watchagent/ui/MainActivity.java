package com.nitsutech.watchagent.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.gms.wearable.Node;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.nitsutech.watchagent.R;
import com.nitsutech.watchagent.data.ConfigRepository;
import com.nitsutech.watchagent.model.WatchAgentConfig;
import com.nitsutech.watchagent.net.BridgeClient;
import com.nitsutech.watchagent.service.BridgeRelayService;
import com.nitsutech.watchagent.wear.WearDataSync;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity implements BridgeRelayService.RelayListener {

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final BridgeClient bridgeClient = new BridgeClient();
    private final Deque<Integer> tabBackStack = new ArrayDeque<>();
    private final List<String> eventLogLines = new ArrayList<>();

    private ConfigRepository configRepo;
    private WatchAgentConfig currentConfig;

    private View tabConnection;
    private View tabPresets;
    private View tabAlerts;
    private BottomNavigationView bottomNav;
    private int activeTabId = R.id.nav_connection;
    private boolean handlingBackNav = false;

    private TextView tvBridgeStatus;
    private TextView tvWatchStatus;
    private TextView tvLiveEvents;
    private TextView tvMuteStatus;

    private EditText etBridgeHost;
    private EditText etBridgePort;
    private EditText etBridgeToken;
    private EditText etNewPreset;
    private Spinner spinnerProvider;
    private Spinner spinnerMode;
    private Spinner spinnerTimeout;
    private Spinner spinnerVibrationPattern;
    private Spinner spinnerNotifyEvents;
    private MaterialSwitch switchAiDigest;
    private MaterialSwitch switchDirectWifi;
    private MaterialSwitch switchWatchNotifs;
    private MaterialSwitch switchPhoneNotifs;
    private MaterialSwitch switchVibration;
    private MaterialButton btnToggleRelay;
    private LinearLayout presetsContainer;

    private final List<String> providerIds = new ArrayList<>(Arrays.asList("antigravity"));
    private final List<String> modeKeys = Arrays.asList("auto", "accept-edits", "plan");
    private final int[] timeoutValues = {10, 30, 60, 0};
    private final List<String> vibrationKeys = Arrays.asList(
            WatchAgentConfig.VIBRATION_GENTLE,
            WatchAgentConfig.VIBRATION_DOUBLE,
            WatchAgentConfig.VIBRATION_STRONG
    );
    private final List<String> eventFilterKeys = Arrays.asList(
            WatchAgentConfig.EVENTS_FINISH_ERROR,
            WatchAgentConfig.EVENTS_ALL
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        configRepo = new ConfigRepository(this);
        currentConfig = configRepo.load();

        bindViews();
        setupSpinners();
        setupBottomNavigation();
        setupBackNavigation();
        setupListeners();
        populateUiFromConfig();
        requestNotificationPermissionIfNeeded();
        refreshStatus();
    }

    private void bindViews() {
        tabConnection = findViewById(R.id.tabConnection);
        tabPresets = findViewById(R.id.tabPresets);
        tabAlerts = findViewById(R.id.tabAlerts);
        bottomNav = findViewById(R.id.bottomNav);

        tvBridgeStatus = findViewById(R.id.tvBridgeStatus);
        tvWatchStatus = findViewById(R.id.tvWatchStatus);
        tvLiveEvents = findViewById(R.id.tvLiveEvents);
        tvMuteStatus = findViewById(R.id.tvMuteStatus);

        etBridgeHost = findViewById(R.id.etBridgeHost);
        etBridgePort = findViewById(R.id.etBridgePort);
        etBridgeToken = findViewById(R.id.etBridgeToken);
        etNewPreset = findViewById(R.id.etNewPreset);

        spinnerProvider = findViewById(R.id.spinnerProvider);
        spinnerMode = findViewById(R.id.spinnerMode);
        spinnerTimeout = findViewById(R.id.spinnerTimeout);
        spinnerVibrationPattern = findViewById(R.id.spinnerVibrationPattern);
        spinnerNotifyEvents = findViewById(R.id.spinnerNotifyEvents);

        switchAiDigest = findViewById(R.id.switchAiDigest);
        switchDirectWifi = findViewById(R.id.switchDirectWifi);
        switchWatchNotifs = findViewById(R.id.switchWatchNotifs);
        switchPhoneNotifs = findViewById(R.id.switchPhoneNotifs);
        switchVibration = findViewById(R.id.switchVibration);
        btnToggleRelay = findViewById(R.id.btnToggleRelay);
        presetsContainer = findViewById(R.id.presetsContainer);
    }

    private void setupSpinners() {
        ArrayAdapter<String> providerAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item, providerIds);
        spinnerProvider.setAdapter(providerAdapter);

        List<String> modeLabels = Arrays.asList(
                getString(R.string.mode_auto),
                getString(R.string.mode_accept_edits),
                getString(R.string.mode_plan)
        );
        spinnerMode.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, modeLabels));

        List<String> timeoutLabels = Arrays.asList(
                getString(R.string.timeout_10s),
                getString(R.string.timeout_30s),
                getString(R.string.timeout_60s),
                getString(R.string.timeout_persistent)
        );
        spinnerTimeout.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, timeoutLabels));

        List<String> vibLabels = Arrays.asList(
                getString(R.string.vib_gentle),
                getString(R.string.vib_double),
                getString(R.string.vib_strong)
        );
        spinnerVibrationPattern.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, vibLabels));

        List<String> eventLabels = Arrays.asList(
                getString(R.string.events_finish_error),
                getString(R.string.events_all)
        );
        spinnerNotifyEvents.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, eventLabels));
    }

    private void setupBottomNavigation() {
        bottomNav.setOnItemSelectedListener(item -> {
            int targetId = item.getItemId();
            if (!handlingBackNav && targetId != activeTabId) {
                tabBackStack.push(activeTabId);
            }
            activeTabId = targetId;
            tabConnection.setVisibility(targetId == R.id.nav_connection ? View.VISIBLE : View.GONE);
            tabPresets.setVisibility(targetId == R.id.nav_presets ? View.VISIBLE : View.GONE);
            tabAlerts.setVisibility(targetId == R.id.nav_alerts ? View.VISIBLE : View.GONE);
            return true;
        });
    }

    private void setupBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (!tabBackStack.isEmpty()) {
                    int prevId = tabBackStack.pop();
                    handlingBackNav = true;
                    bottomNav.setSelectedItemId(prevId);
                    handlingBackNav = false;
                } else if (activeTabId != R.id.nav_connection) {
                    handlingBackNav = true;
                    bottomNav.setSelectedItemId(R.id.nav_connection);
                    handlingBackNav = false;
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });
    }

    private void setupListeners() {
        findViewById(R.id.btnDiscoverLan).setOnClickListener(v -> discoverBridge());
        findViewById(R.id.btnTestConnection).setOnClickListener(v -> testConnection());
        findViewById(R.id.btnSaveSync).setOnClickListener(v -> saveAndSync());
        findViewById(R.id.btnSaveAlerts).setOnClickListener(v -> saveAndSync());
        btnToggleRelay.setOnClickListener(v -> toggleRelayService());

        findViewById(R.id.btnAddPreset).setOnClickListener(v -> {
            String text = etNewPreset.getText().toString().trim();
            if (!text.isEmpty()) {
                currentConfig.presets.add(text);
                etNewPreset.setText("");
                renderPresets();
                saveAndSync();
            }
        });

        findViewById(R.id.btnResetPresets).setOnClickListener(v -> {
            currentConfig.presets = WatchAgentConfig.defaultPresets();
            renderPresets();
            saveAndSync();
        });

        findViewById(R.id.btnMute15m).setOnClickListener(v -> setMuteMinutes(15));
        findViewById(R.id.btnMute30m).setOnClickListener(v -> setMuteMinutes(30));
        findViewById(R.id.btnMute1h).setOnClickListener(v -> setMuteMinutes(60));
        findViewById(R.id.btnMuteForever).setOnClickListener(v -> {
            currentConfig.muteUntilMs = -1L;
            updateMuteLabel();
            saveAndSync();
        });
        findViewById(R.id.btnUnmute).setOnClickListener(v -> {
            currentConfig.muteUntilMs = 0L;
            updateMuteLabel();
            saveAndSync();
        });
    }

    private void setMuteMinutes(int minutes) {
        currentConfig.muteUntilMs = System.currentTimeMillis() + (minutes * 60_000L);
        updateMuteLabel();
        saveAndSync();
    }

    private void populateUiFromConfig() {
        etBridgeHost.setText(currentConfig.bridgeHost);
        etBridgePort.setText(String.valueOf(currentConfig.bridgePort));
        etBridgeToken.setText(currentConfig.bridgeToken);
        switchAiDigest.setChecked(currentConfig.aiDigestEnabled);
        switchDirectWifi.setChecked(currentConfig.directWifiEnabled);
        switchWatchNotifs.setChecked(currentConfig.watchNotificationsEnabled);
        switchPhoneNotifs.setChecked(currentConfig.phoneNotificationsEnabled);
        switchVibration.setChecked(currentConfig.vibrationEnabled);

        int modeIdx = Math.max(0, modeKeys.indexOf(currentConfig.defaultMode));
        spinnerMode.setSelection(modeIdx);

        int timeoutIdx = 1;
        for (int i = 0; i < timeoutValues.length; i++) {
            if (timeoutValues[i] == currentConfig.notifyTimeoutSec) {
                timeoutIdx = i;
                break;
            }
        }
        spinnerTimeout.setSelection(timeoutIdx);
        spinnerVibrationPattern.setSelection(Math.max(0, vibrationKeys.indexOf(currentConfig.vibrationPattern)));
        spinnerNotifyEvents.setSelection(Math.max(0, eventFilterKeys.indexOf(currentConfig.notifyEventsMode)));

        updateMuteLabel();
        renderPresets();
        updateRelayButton();
    }

    private void updateMuteLabel() {
        long now = System.currentTimeMillis();
        if (currentConfig.muteUntilMs == -1L) {
            tvMuteStatus.setText(R.string.mute_indefinite);
            tvMuteStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber));
        } else if (currentConfig.isMutedAt(now)) {
            int mins = Math.max(1, (int) Math.ceil((currentConfig.muteUntilMs - now) / 60_000.0));
            tvMuteStatus.setText(getString(R.string.mute_until, mins));
            tvMuteStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_amber));
        } else {
            tvMuteStatus.setText(R.string.mute_active);
            tvMuteStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
        }
    }

    private void renderPresets() {
        presetsContainer.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        for (int i = 0; i < currentConfig.presets.size(); i++) {
            final int index = i;
            View row = inflater.inflate(R.layout.item_preset, presetsContainer, false);
            TextView tv = row.findViewById(R.id.tvPresetText);
            tv.setText(currentConfig.presets.get(index));
            row.findViewById(R.id.btnRemovePreset).setOnClickListener(v -> {
                currentConfig.presets.remove(index);
                renderPresets();
                saveAndSync();
            });
            presetsContainer.addView(row);
        }
    }

    private void readFieldsIntoConfig() {
        currentConfig.bridgeHost = etBridgeHost.getText().toString().trim();
        try {
            currentConfig.bridgePort = Integer.parseInt(etBridgePort.getText().toString().trim());
        } catch (NumberFormatException e) {
            currentConfig.bridgePort = WatchAgentConfig.DEFAULT_PORT;
        }
        currentConfig.bridgeToken = etBridgeToken.getText().toString().trim();
        int provIdx = Math.max(0, spinnerProvider.getSelectedItemPosition());
        if (provIdx < providerIds.size()) {
            currentConfig.defaultProvider = providerIds.get(provIdx);
        }
        int modeIdx = Math.max(0, spinnerMode.getSelectedItemPosition());
        currentConfig.defaultMode = modeKeys.get(modeIdx);
        currentConfig.aiDigestEnabled = switchAiDigest.isChecked();
        currentConfig.directWifiEnabled = switchDirectWifi.isChecked();

        currentConfig.watchNotificationsEnabled = switchWatchNotifs.isChecked();
        currentConfig.phoneNotificationsEnabled = switchPhoneNotifs.isChecked();
        currentConfig.vibrationEnabled = switchVibration.isChecked();
        currentConfig.notifyTimeoutSec = timeoutValues[Math.max(0, spinnerTimeout.getSelectedItemPosition())];
        currentConfig.vibrationPattern = vibrationKeys.get(Math.max(0, spinnerVibrationPattern.getSelectedItemPosition()));
        currentConfig.notifyEventsMode = eventFilterKeys.get(Math.max(0, spinnerNotifyEvents.getSelectedItemPosition()));
    }

    private void saveAndSync() {
        readFieldsIntoConfig();
        configRepo.save(currentConfig);
        executor.execute(() -> {
            boolean synced = WearDataSync.syncConfigToWatchBlocking(this, currentConfig);
            runOnUiThread(() -> {
                Toast.makeText(this, synced ? R.string.msg_saved_synced : R.string.msg_saved_local, Toast.LENGTH_SHORT).show();
                refreshStatus();
            });
        });
        if (BridgeRelayService.isRunning) {
            startForegroundService(new Intent(this, BridgeRelayService.class));
        }
    }

    private void discoverBridge() {
        executor.execute(() -> {
            try {
                BridgeClient.DiscoveredBridge found = bridgeClient.discoverLan(2500);
                runOnUiThread(() -> {
                    etBridgeHost.setText(found.host);
                    etBridgePort.setText(String.valueOf(found.port));
                    updateProviderChoices(found.providers);
                    Toast.makeText(this, getString(R.string.msg_discovered, found.host, found.port), Toast.LENGTH_LONG).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, R.string.msg_discover_failed, Toast.LENGTH_LONG).show());
            }
        });
    }

    private void testConnection() {
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                String raw = bridgeClient.get(currentConfig, "/api/info");
                JSONObject info = new JSONObject(raw);
                JSONArray providers = info.optJSONArray("providers");
                List<String> names = new ArrayList<>();
                if (providers != null) {
                    for (int i = 0; i < providers.length(); i++) {
                        names.add(providers.getJSONObject(i).optString("id"));
                    }
                }
                runOnUiThread(() -> {
                    tvBridgeStatus.setText(R.string.status_connected);
                    tvBridgeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
                    Toast.makeText(this, getString(R.string.msg_test_ok, String.join(", ", names)), Toast.LENGTH_LONG).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    tvBridgeStatus.setText(R.string.status_disconnected);
                    tvBridgeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red));
                    Toast.makeText(this, getString(R.string.msg_test_failed, e.getMessage()), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void updateProviderChoices(JSONArray providers) {
        if (providers == null || providers.length() == 0) {
            return;
        }
        providerIds.clear();
        for (int i = 0; i < providers.length(); i++) {
            String id = providers.optString(i, "");
            if (!id.isEmpty()) {
                providerIds.add(id);
            }
        }
        if (providerIds.isEmpty()) {
            providerIds.add(WatchAgentConfig.DEFAULT_PROVIDER);
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, providerIds);
        spinnerProvider.setAdapter(adapter);
    }

    private void toggleRelayService() {
        if (BridgeRelayService.isRunning) {
            stopService(new Intent(this, BridgeRelayService.class));
        } else {
            saveAndSync();
            startForegroundService(new Intent(this, BridgeRelayService.class));
        }
        btnToggleRelay.postDelayed(this::updateRelayButton, 250);
    }

    private void updateRelayButton() {
        btnToggleRelay.setText(BridgeRelayService.isRunning ? R.string.btn_stop_relay : R.string.btn_start_relay);
        if (BridgeRelayService.isWsConnected) {
            tvBridgeStatus.setText(R.string.status_connected);
            tvBridgeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
        }
    }

    private void refreshStatus() {
        updateRelayButton();
        executor.execute(() -> {
            List<Node> nodes = WearDataSync.getConnectedNodesBlocking(this);
            runOnUiThread(() -> {
                if (nodes.isEmpty()) {
                    tvWatchStatus.setText(R.string.status_watch_none);
                } else {
                    tvWatchStatus.setText(getString(R.string.status_watch_nodes, nodes.size(), nodes.get(0).getDisplayName()));
                }
            });
        });
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        BridgeRelayService.setListener(this);
        currentConfig = configRepo.load();
        updateMuteLabel();
        refreshStatus();
    }

    @Override
    protected void onPause() {
        BridgeRelayService.setListener(null);
        super.onPause();
    }

    @Override
    public void onConnectionChanged(boolean connected, String detail) {
        tvBridgeStatus.setText(connected ? R.string.status_connected : R.string.status_disconnected);
        tvBridgeStatus.setTextColor(ContextCompat.getColor(this, connected ? R.color.accent_green : R.color.accent_amber));
        updateRelayButton();
    }

    @Override
    public void onBridgeEvent(String summary) {
        eventLogLines.add(0, "• " + summary);
        if (eventLogLines.size() > 8) {
            eventLogLines.remove(eventLogLines.size() - 1);
        }
        tvLiveEvents.setText(String.join("\n", eventLogLines));
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
