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
    private View tabChats;
    private View tabPresets;
    private View tabAlerts;
    private BottomNavigationView bottomNav;
    private int activeTabId = R.id.nav_connection;
    private boolean handlingBackNav = false;

    private View chatsListContainer;
    private View chatDetailContainer;
    private LinearLayout chatsSessionList;
    private LinearLayout phoneTurnsContainer;
    private TextView tvChatsEmpty;
    private TextView tvChatDetailTitle;
    private TextView tvChatDetailStatus;
    private TextView tvPhoneDigestBody;
    private View phoneDigestCard;
    private MaterialButton btnPhoneToggleDigest;
    private MaterialButton btnCancelChat;
    private EditText etNewChatPrompt;
    private EditText etReplyChatPrompt;
    private String activeChatSessionId = "";
    private boolean phoneDigestExpanded = false;
    private Spinner spinnerChatProvider;
    private LinearLayout harnessesContainer;
    private EditText etCustomHarnessId;
    private EditText etCustomHarnessName;
    private EditText etCustomHarnessCmd;
    private EditText etCustomHarnessArgs;
    private boolean updatingBridgeSpinner = false;
    private String activeChatProviderId = WatchAgentConfig.DEFAULT_PROVIDER;

    private TextView tvBridgeStatus;
    private TextView tvWatchStatus;
    private TextView tvLiveEvents;
    private TextView tvMuteStatus;

    private EditText etBridgeName;
    private EditText etBridgeHost;
    private EditText etBridgePort;
    private EditText etBridgeToken;
    private EditText etNewPreset;
    private Spinner spinnerBridgeProfile;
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
        tabChats = findViewById(R.id.tabChats);
        tabPresets = findViewById(R.id.tabPresets);
        tabAlerts = findViewById(R.id.tabAlerts);
        bottomNav = findViewById(R.id.bottomNav);

        chatsListContainer = findViewById(R.id.chatsListContainer);
        chatDetailContainer = findViewById(R.id.chatDetailContainer);
        chatsSessionList = findViewById(R.id.chatsSessionList);
        phoneTurnsContainer = findViewById(R.id.phoneTurnsContainer);
        tvChatsEmpty = findViewById(R.id.tvChatsEmpty);
        tvChatDetailTitle = findViewById(R.id.tvChatDetailTitle);
        tvChatDetailStatus = findViewById(R.id.tvChatDetailStatus);
        tvPhoneDigestBody = findViewById(R.id.tvPhoneDigestBody);
        phoneDigestCard = findViewById(R.id.phoneDigestCard);
        btnPhoneToggleDigest = findViewById(R.id.btnPhoneToggleDigest);
        btnCancelChat = findViewById(R.id.btnCancelChat);
        etNewChatPrompt = findViewById(R.id.etNewChatPrompt);
        etReplyChatPrompt = findViewById(R.id.etReplyChatPrompt);
        spinnerChatProvider = findViewById(R.id.spinnerChatProvider);
        harnessesContainer = findViewById(R.id.harnessesContainer);
        etCustomHarnessId = findViewById(R.id.etCustomHarnessId);
        etCustomHarnessName = findViewById(R.id.etCustomHarnessName);
        etCustomHarnessCmd = findViewById(R.id.etCustomHarnessCmd);
        etCustomHarnessArgs = findViewById(R.id.etCustomHarnessArgs);

        tvBridgeStatus = findViewById(R.id.tvBridgeStatus);
        tvWatchStatus = findViewById(R.id.tvWatchStatus);
        tvLiveEvents = findViewById(R.id.tvLiveEvents);
        tvMuteStatus = findViewById(R.id.tvMuteStatus);

        etBridgeName = findViewById(R.id.etBridgeName);
        etBridgeHost = findViewById(R.id.etBridgeHost);
        etBridgePort = findViewById(R.id.etBridgePort);
        etBridgeToken = findViewById(R.id.etBridgeToken);
        etNewPreset = findViewById(R.id.etNewPreset);

        spinnerBridgeProfile = findViewById(R.id.spinnerBridgeProfile);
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
        spinnerChatProvider.setAdapter(new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item, providerIds));
        spinnerChatProvider.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < providerIds.size()) {
                    String next = providerIds.get(position);
                    if (!next.equals(activeChatProviderId)) {
                        activeChatProviderId = next;
                        if (activeTabId == R.id.nav_chats && chatDetailContainer.getVisibility() != View.VISIBLE) {
                            loadPhoneSessions();
                        }
                    }
                }
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });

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
            tabChats.setVisibility(targetId == R.id.nav_chats ? View.VISIBLE : View.GONE);
            tabPresets.setVisibility(targetId == R.id.nav_presets ? View.VISIBLE : View.GONE);
            tabAlerts.setVisibility(targetId == R.id.nav_alerts ? View.VISIBLE : View.GONE);
            if (targetId == R.id.nav_chats && chatDetailContainer.getVisibility() != View.VISIBLE) {
                loadPhoneSessions();
            }
            return true;
        });
    }

    private void setupBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (activeTabId == R.id.nav_chats && chatDetailContainer.getVisibility() == View.VISIBLE) {
                    chatDetailContainer.setVisibility(View.GONE);
                    chatsListContainer.setVisibility(View.VISIBLE);
                    loadPhoneSessions();
                    return;
                }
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
        findViewById(R.id.btnAddNewPc).setOnClickListener(v -> startNewBridgeProfile());
        findViewById(R.id.btnDeletePc).setOnClickListener(v -> deleteCurrentBridgeProfile());
        spinnerBridgeProfile.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (updatingBridgeSpinner || position < 0 || position >= currentConfig.bridges.size()) {
                    return;
                }
                WatchAgentConfig.BridgeProfile chosen = currentConfig.bridges.get(position);
                if (!chosen.id.equals(currentConfig.activeBridgeId)) {
                    currentConfig.selectBridge(chosen.id);
                    configRepo.save(currentConfig);
                    populateBridgeFieldsOnly();
                    executor.execute(() -> WearDataSync.syncConfigToWatchBlocking(MainActivity.this, currentConfig));
                    if (BridgeRelayService.isRunning) {
                        startForegroundService(new Intent(MainActivity.this, BridgeRelayService.class));
                    }
                    refreshHarnesses();
                }
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });
        findViewById(R.id.btnTestConnection).setOnClickListener(v -> testConnection());
        findViewById(R.id.btnRefreshHarnesses).setOnClickListener(v -> refreshHarnesses());
        findViewById(R.id.btnAddCustomHarness).setOnClickListener(v -> addCustomHarness());
        findViewById(R.id.btnSaveSync).setOnClickListener(v -> saveAndSync());
        findViewById(R.id.btnSaveAlerts).setOnClickListener(v -> saveAndSync());
        btnToggleRelay.setOnClickListener(v -> toggleRelayService());

        findViewById(R.id.btnRefreshChats).setOnClickListener(v -> loadPhoneSessions());
        findViewById(R.id.btnCreateChat).setOnClickListener(v -> {
            String p = etNewChatPrompt.getText().toString().trim();
            if (!p.isEmpty()) {
                etNewChatPrompt.setText("");
                sendPhonePrompt(p, false);
            }
        });
        findViewById(R.id.btnBackChats).setOnClickListener(v -> {
            chatDetailContainer.setVisibility(View.GONE);
            chatsListContainer.setVisibility(View.VISIBLE);
            loadPhoneSessions();
        });
        findViewById(R.id.btnChatDetailRefresh).setOnClickListener(v -> loadPhoneSessionMessages(activeChatSessionId));
        btnPhoneToggleDigest.setOnClickListener(v -> {
            phoneDigestExpanded = !phoneDigestExpanded;
            phoneDigestCard.setVisibility(phoneDigestExpanded ? View.VISIBLE : View.GONE);
            btnPhoneToggleDigest.setText(phoneDigestExpanded ? R.string.btn_toggle_digest_hide : R.string.btn_toggle_digest_show);
        });
        btnCancelChat.setOnClickListener(v -> cancelPhoneSession());
        findViewById(R.id.btnSendChatReply).setOnClickListener(v -> {
            String p = etReplyChatPrompt.getText().toString().trim();
            if (!p.isEmpty() && !activeChatSessionId.isEmpty()) {
                etReplyChatPrompt.setText("");
                sendPhonePrompt(p, true);
            }
        });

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

    private void startNewBridgeProfile() {
        currentConfig.activeBridgeId = "";
        etBridgeName.setText("");
        etBridgeHost.setText("");
        etBridgePort.setText(String.valueOf(WatchAgentConfig.DEFAULT_PORT));
        etBridgeToken.setText("");
        etBridgeName.requestFocus();
    }

    private void deleteCurrentBridgeProfile() {
        if (currentConfig.bridges.isEmpty()) return;
        for (int i = 0; i < currentConfig.bridges.size(); i++) {
            if (currentConfig.bridges.get(i).id.equals(currentConfig.activeBridgeId)) {
                currentConfig.bridges.remove(i);
                break;
            }
        }
        if (!currentConfig.bridges.isEmpty()) {
            currentConfig.selectBridge(currentConfig.bridges.get(0).id);
        } else {
            currentConfig.activeBridgeId = "";
            currentConfig.bridgeHost = "";
            currentConfig.bridgePort = WatchAgentConfig.DEFAULT_PORT;
            currentConfig.bridgeToken = "";
        }
        configRepo.save(currentConfig);
        populateUiFromConfig();
        executor.execute(() -> WearDataSync.syncConfigToWatchBlocking(this, currentConfig));
        if (BridgeRelayService.isRunning) {
            startForegroundService(new Intent(this, BridgeRelayService.class));
        }
    }

    private void refreshBridgeSpinner() {
        updatingBridgeSpinner = true;
        List<String> labels = new ArrayList<>();
        int selectedIdx = 0;
        for (int i = 0; i < currentConfig.bridges.size(); i++) {
            WatchAgentConfig.BridgeProfile b = currentConfig.bridges.get(i);
            labels.add(b.name + " (" + b.host + ")");
            if (b.id.equals(currentConfig.activeBridgeId)) {
                selectedIdx = i;
            }
        }
        if (labels.isEmpty()) {
            labels.add(getString(R.string.hint_bridge_name));
        }
        spinnerBridgeProfile.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        if (selectedIdx < labels.size()) {
            spinnerBridgeProfile.setSelection(selectedIdx);
        }
        updatingBridgeSpinner = false;
    }

    private void populateBridgeFieldsOnly() {
        WatchAgentConfig.BridgeProfile active = currentConfig.getActiveBridge();
        etBridgeName.setText(active != null ? active.name : "");
        etBridgeHost.setText(currentConfig.bridgeHost);
        etBridgePort.setText(String.valueOf(currentConfig.bridgePort));
        etBridgeToken.setText(currentConfig.bridgeToken);
    }

    private void populateUiFromConfig() {
        refreshBridgeSpinner();
        populateBridgeFieldsOnly();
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
        String name = etBridgeName.getText().toString().trim();
        currentConfig.bridgeHost = etBridgeHost.getText().toString().trim();
        try {
            currentConfig.bridgePort = Integer.parseInt(etBridgePort.getText().toString().trim());
        } catch (NumberFormatException e) {
            currentConfig.bridgePort = WatchAgentConfig.DEFAULT_PORT;
        }
        currentConfig.bridgeToken = etBridgeToken.getText().toString().trim();
        if (!currentConfig.bridgeHost.isEmpty()) {
            WatchAgentConfig.BridgeProfile saved = currentConfig.upsertBridge(
                    currentConfig.activeBridgeId,
                    name,
                    currentConfig.bridgeHost,
                    currentConfig.bridgePort,
                    currentConfig.bridgeToken
            );
            currentConfig.activeBridgeId = saved.id;
            refreshBridgeSpinner();
        }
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
                    if (etBridgeName.getText().toString().trim().isEmpty()) {
                        etBridgeName.setText(found.hostname);
                    }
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
                JSONArray allProviders = info.optJSONArray("all_providers");
                JSONArray enabledProviders = info.optJSONArray("providers");
                List<String> names = new ArrayList<>();
                if (enabledProviders != null) {
                    for (int i = 0; i < enabledProviders.length(); i++) {
                        names.add(enabledProviders.getJSONObject(i).optString("id"));
                    }
                }
                runOnUiThread(() -> {
                    tvBridgeStatus.setText(R.string.status_connected);
                    tvBridgeStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green));
                    updateProviderChoicesFromObjects(enabledProviders);
                    renderHarnessesList(allProviders != null ? allProviders : enabledProviders);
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
        spinnerChatProvider.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, providerIds));
        int defIdx = Math.max(0, providerIds.indexOf(currentConfig.defaultProvider));
        spinnerProvider.setSelection(defIdx);
        int chatIdx = Math.max(0, providerIds.indexOf(activeChatProviderId));
        spinnerChatProvider.setSelection(chatIdx);
    }

    private void updateProviderChoicesFromObjects(JSONArray providers) {
        if (providers == null || providers.length() == 0) {
            return;
        }
        JSONArray ids = new JSONArray();
        for (int i = 0; i < providers.length(); i++) {
            JSONObject obj = providers.optJSONObject(i);
            if (obj != null) {
                ids.put(obj.optString("id"));
            }
        }
        updateProviderChoices(ids);
    }

    private void refreshHarnesses() {
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                String rawAll = bridgeClient.get(currentConfig, "/api/providers?include_disabled=true");
                JSONArray allArr = new JSONArray(rawAll);
                JSONArray enabledArr = new JSONArray();
                for (int i = 0; i < allArr.length(); i++) {
                    JSONObject obj = allArr.getJSONObject(i);
                    if (obj.optBoolean("enabled", true)) {
                        enabledArr.put(obj);
                    }
                }
                runOnUiThread(() -> {
                    updateProviderChoicesFromObjects(enabledArr);
                    renderHarnessesList(allArr);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_test_failed, e.getMessage()), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void renderHarnessesList(JSONArray providers) {
        harnessesContainer.removeAllViews();
        if (providers == null) return;
        for (int i = 0; i < providers.length(); i++) {
            JSONObject p = providers.optJSONObject(i);
            if (p == null) continue;
            String id = p.optString("id", "");
            String name = p.optString("name", id);
            boolean available = p.optBoolean("available", false);
            boolean enabled = p.optBoolean("enabled", true);
            boolean isCustom = p.optBoolean("is_custom", false);
            String detail = p.optString("status_detail", "");

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(android.view.Gravity.CENTER_VERTICAL);

            LinearLayout labels = new LinearLayout(this);
            labels.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            labels.setLayoutParams(labelLp);

            TextView tvName = new TextView(this);
            tvName.setText(name + " (" + id + ")");
            tvName.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tvName.setTextSize(13f);

            TextView tvStatus = new TextView(this);
            tvStatus.setText((available ? getString(R.string.status_harness_ready) : getString(R.string.status_harness_missing))
                    + (detail.isEmpty() ? "" : " · " + detail));
            tvStatus.setTextColor(ContextCompat.getColor(this, available ? R.color.accent_green : R.color.accent_amber));
            tvStatus.setTextSize(11f);

            labels.addView(tvName);
            labels.addView(tvStatus);

            MaterialSwitch sw = new MaterialSwitch(this);
            sw.setChecked(enabled);
            sw.setOnCheckedChangeListener((buttonView, isChecked) -> toggleHarness(id, isChecked));

            top.addView(labels);
            top.addView(sw);
            row.addView(top);

            if (isCustom) {
                MaterialButton btnDel = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
                btnDel.setText(R.string.btn_delete_harness);
                btnDel.setTextColor(ContextCompat.getColor(this, R.color.accent_red));
                btnDel.setOnClickListener(v -> deleteCustomHarness(id));
                row.addView(btnDel);
            }
            harnessesContainer.addView(row);
        }
    }

    private void toggleHarness(String providerId, boolean enabled) {
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                bridgeClient.post(currentConfig, "/api/providers/" + providerId + "/toggle",
                        new JSONObject().put("enabled", enabled));
                runOnUiThread(this::refreshHarnesses);
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_test_failed, e.getMessage()), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void addCustomHarness() {
        String id = etCustomHarnessId.getText().toString().trim().toLowerCase(java.util.Locale.US);
        String name = etCustomHarnessName.getText().toString().trim();
        String cmd = etCustomHarnessCmd.getText().toString().trim();
        String argsRaw = etCustomHarnessArgs.getText().toString().trim();
        if (id.isEmpty() || name.isEmpty() || cmd.isEmpty()) return;
        if (argsRaw.isEmpty()) {
            argsRaw = "-p {prompt}";
        }
        JSONArray argsArr = new JSONArray();
        for (String tok : argsRaw.split("\\s+")) {
            if (!tok.isEmpty()) argsArr.put(tok);
        }
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("command", cmd)
                        .put("args_template", argsArr)
                        .put("enabled", true);
                bridgeClient.post(currentConfig, "/api/providers/custom", body);
                runOnUiThread(() -> {
                    etCustomHarnessId.setText("");
                    etCustomHarnessName.setText("");
                    etCustomHarnessCmd.setText("");
                    etCustomHarnessArgs.setText("");
                    Toast.makeText(this, R.string.msg_harness_added, Toast.LENGTH_SHORT).show();
                    refreshHarnesses();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_test_failed, e.getMessage()), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void deleteCustomHarness(String providerId) {
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                bridgeClient.delete(currentConfig, "/api/providers/custom/" + providerId);
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.msg_harness_deleted, Toast.LENGTH_SHORT).show();
                    refreshHarnesses();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_test_failed, e.getMessage()), Toast.LENGTH_SHORT).show());
            }
        });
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
        populateUiFromConfig();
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
        if (activeTabId == R.id.nav_chats) {
            if (chatDetailContainer.getVisibility() == View.VISIBLE && !activeChatSessionId.isEmpty()) {
                loadPhoneSessionMessages(activeChatSessionId);
            } else {
                loadPhoneSessions();
            }
        }
    }

    private void loadPhoneSessions() {
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                String raw = bridgeClient.executeRpcAction(currentConfig, "list_sessions",
                        new JSONObject().put("providerId", activeChatProviderId).put("limit", 25));
                JSONArray sessions = new JSONArray(raw);
                runOnUiThread(() -> renderPhoneSessions(sessions));
            } catch (Exception e) {
                runOnUiThread(() -> {
                    chatsSessionList.removeAllViews();
                    tvChatsEmpty.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    private void renderPhoneSessions(JSONArray sessions) {
        chatsSessionList.removeAllViews();
        if (sessions.length() == 0) {
            tvChatsEmpty.setVisibility(View.VISIBLE);
            return;
        }
        tvChatsEmpty.setVisibility(View.GONE);
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject s = sessions.optJSONObject(i);
            if (s == null) continue;
            String sid = s.optString("id", "");
            String title = s.optString("title", sid);
            String status = s.optString("status", "idle");
            String source = s.optString("source", "cli");
            String summary = s.optString("summary", "");

            com.google.android.material.card.MaterialCardView card = new com.google.android.material.card.MaterialCardView(this);
            card.setCardBackgroundColor(ContextCompat.getColor(this, R.color.bg_card));
            card.setRadius(dp(12));
            card.setStrokeColor(ContextCompat.getColor(this, R.color.stroke_subtle));
            card.setStrokeWidth(dp(1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            card.setLayoutParams(lp);

            LinearLayout inner = new LinearLayout(this);
            inner.setOrientation(LinearLayout.VERTICAL);
            int pad = dp(12);
            inner.setPadding(pad, pad, pad, pad);

            TextView tvTitle = new TextView(this);
            tvTitle.setText(title);
            tvTitle.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            tvTitle.setTextSize(14f);
            tvTitle.setMaxLines(2);

            TextView tvMeta = new TextView(this);
            tvMeta.setText(status + " · " + source);
            int colorRes = "running".equals(status) ? R.color.accent_cyan
                    : ("error".equals(status) ? R.color.accent_red : R.color.accent_green);
            tvMeta.setTextColor(ContextCompat.getColor(this, colorRes));
            tvMeta.setTextSize(12f);

            inner.addView(tvTitle);
            inner.addView(tvMeta);
            if (!summary.isEmpty()) {
                TextView tvSum = new TextView(this);
                tvSum.setText(summary);
                tvSum.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                tvSum.setTextSize(12f);
                tvSum.setMaxLines(2);
                inner.addView(tvSum);
            }
            card.addView(inner);
            card.setOnClickListener(v -> openPhoneSessionDetail(sid));
            chatsSessionList.addView(card);
        }
    }

    private void openPhoneSessionDetail(String sessionId) {
        activeChatSessionId = sessionId;
        phoneDigestExpanded = false;
        chatsListContainer.setVisibility(View.GONE);
        chatDetailContainer.setVisibility(View.VISIBLE);
        loadPhoneSessionMessages(sessionId);
    }

    private void loadPhoneSessionMessages(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return;
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject()
                        .put("providerId", activeChatProviderId)
                        .put("sessionId", sessionId)
                        .put("limit", 20)
                        .put("digest", currentConfig.aiDigestEnabled);
                String raw = bridgeClient.executeRpcAction(currentConfig, "get_messages", payload);
                JSONObject resp = new JSONObject(raw);
                runOnUiThread(() -> renderPhoneSessionDetail(resp));
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_test_failed, e.getMessage()), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void renderPhoneSessionDetail(JSONObject resp) {
        JSONObject session = resp.optJSONObject("session");
        if (session != null) {
            activeChatSessionId = session.optString("id", activeChatSessionId);
            tvChatDetailTitle.setText(session.optString("title", activeChatSessionId));
            String status = session.optString("status", "idle");
            tvChatDetailStatus.setText(status);
            int colorRes = "running".equals(status) ? R.color.accent_cyan
                    : ("error".equals(status) ? R.color.accent_red : R.color.accent_green);
            tvChatDetailStatus.setTextColor(ContextCompat.getColor(this, colorRes));
            boolean running = "running".equals(status) && session.optBoolean("supports_cancel", false);
            btnCancelChat.setVisibility(running ? View.VISIBLE : View.GONE);
        }

        phoneTurnsContainer.removeAllViews();
        btnPhoneToggleDigest.setVisibility(View.GONE);
        phoneDigestCard.setVisibility(View.GONE);

        JSONArray msgs = resp.optJSONArray("messages");
        if (msgs == null) return;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject turn = msgs.optJSONObject(i);
            if (turn == null) continue;
            JSONObject digest = turn.optJSONObject("digest");
            if (digest != null) {
                String summary = digest.optString("summary", "");
                if (!summary.isEmpty()) {
                    StringBuilder sb = new StringBuilder(summary);
                    JSONArray bullets = digest.optJSONArray("bullets");
                    if (bullets != null) {
                        for (int b = 0; b < bullets.length(); b++) {
                            String item = bullets.optString(b, "").trim();
                            if (!item.isEmpty()) sb.append("\n• ").append(item);
                        }
                    }
                    tvPhoneDigestBody.setText(sb.toString());
                    btnPhoneToggleDigest.setVisibility(View.VISIBLE);
                    btnPhoneToggleDigest.setText(phoneDigestExpanded ? R.string.btn_toggle_digest_hide : R.string.btn_toggle_digest_show);
                    phoneDigestCard.setVisibility(phoneDigestExpanded ? View.VISIBLE : View.GONE);
                }
            }
            addPhoneTurnCard(turn.optString("role", "assistant"), turn.optString("text", ""));
        }
        View scroll = findViewById(R.id.phoneTurnsScroll);
        if (scroll != null) {
            scroll.post(() -> ((android.widget.ScrollView) scroll).fullScroll(View.FOCUS_DOWN));
        }
    }

    private void addPhoneTurnCard(String role, String text) {
        com.google.android.material.card.MaterialCardView card = new com.google.android.material.card.MaterialCardView(this);
        boolean isUser = "user".equals(role);
        card.setCardBackgroundColor(ContextCompat.getColor(this, isUser ? R.color.bg_input : R.color.bg_card));
        card.setRadius(dp(12));
        card.setStrokeColor(ContextCompat.getColor(this, R.color.stroke_subtle));
        card.setStrokeWidth(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        card.setLayoutParams(lp);

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        inner.setPadding(pad, pad, pad, pad);

        TextView tvRole = new TextView(this);
        tvRole.setText(isUser ? R.string.role_you : R.string.role_agent);
        tvRole.setTextColor(ContextCompat.getColor(this, isUser ? R.color.accent_cyan : R.color.accent_green));
        tvRole.setTextSize(12f);

        TextView tvBody = new TextView(this);
        tvBody.setText(text);
        tvBody.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        tvBody.setTextSize(13f);
        tvBody.setTextIsSelectable(true);

        inner.addView(tvRole);
        inner.addView(tvBody);
        card.addView(inner);
        phoneTurnsContainer.addView(card);
    }

    private void sendPhonePrompt(String promptText, boolean toExistingSession) {
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                JSONObject payload = new JSONObject()
                        .put("providerId", activeChatProviderId)
                        .put("prompt", promptText)
                        .put("mode", currentConfig.defaultMode);
                String action = toExistingSession ? "send_prompt" : "create_session";
                if (toExistingSession) {
                    payload.put("sessionId", activeChatSessionId);
                }
                String raw = bridgeClient.executeRpcAction(currentConfig, action, payload);
                JSONObject session = new JSONObject(raw);
                String sid = session.optString("id", activeChatSessionId);
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.msg_prompt_sent_phone, Toast.LENGTH_SHORT).show();
                    openPhoneSessionDetail(sid);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        this, getString(R.string.msg_test_failed, e.getMessage()), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void cancelPhoneSession() {
        if (activeChatSessionId.isEmpty()) return;
        readFieldsIntoConfig();
        executor.execute(() -> {
            try {
                bridgeClient.executeRpcAction(currentConfig, "cancel_session",
                        new JSONObject().put("providerId", activeChatProviderId).put("sessionId", activeChatSessionId));
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.msg_cancel_sent_phone, Toast.LENGTH_SHORT).show();
                    loadPhoneSessionMessages(activeChatSessionId);
                });
            } catch (Exception ignored) {
            }
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
