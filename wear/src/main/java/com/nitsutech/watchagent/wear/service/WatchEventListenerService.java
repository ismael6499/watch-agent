package com.nitsutech.watchagent.wear.service;

import com.google.android.gms.wearable.DataEvent;
import com.google.android.gms.wearable.DataEventBuffer;
import com.google.android.gms.wearable.DataItem;
import com.google.android.gms.wearable.DataMapItem;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.WearableListenerService;
import com.nitsutech.watchagent.wear.data.WatchConfigStore;
import com.nitsutech.watchagent.wear.net.WatchTransport;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

/**
 * Receives synced settings, RPC responses, and real-time PC Bridge events on the Watch.
 */
public class WatchEventListenerService extends WearableListenerService {

    public interface EventListener {
        void onBridgeEvent(JSONObject event);
        void onConfigSynced(WatchConfigStore.Config cfg);
    }

    private static volatile EventListener uiListener;

    public static void setListener(EventListener listener) {
        uiListener = listener;
    }

    @Override
    public void onDataChanged(DataEventBuffer dataEvents) {
        for (DataEvent event : dataEvents) {
            if (event.getType() != DataEvent.TYPE_CHANGED) {
                continue;
            }
            DataItem item = event.getDataItem();
            if (WatchTransport.PATH_CONFIG.equals(item.getUri().getPath())) {
                String raw = DataMapItem.fromDataItem(item).getDataMap().getString("config_json", "");
                if (!raw.isEmpty()) {
                    try {
                        WatchConfigStore.Config cfg = WatchConfigStore.Config.fromJson(new JSONObject(raw));
                        new WatchConfigStore(this).save(cfg);
                        if (uiListener != null) {
                            uiListener.onConfigSynced(cfg);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    @Override
    public void onMessageReceived(MessageEvent messageEvent) {
        String path = messageEvent.getPath();
        String payload = new String(messageEvent.getData(), StandardCharsets.UTF_8);

        if (WatchTransport.PATH_RPC_RESPONSE.equals(path)) {
            WatchTransport.completeRpcFromPhone(payload);
            return;
        }

        if (WatchTransport.PATH_EVENT.equals(path)) {
            try {
                JSONObject event = new JSONObject(payload);
                WatchConfigStore.Config cfg = new WatchConfigStore(this).load();
                WatchNotificationHelper.maybeNotifyEvent(this, cfg, event);
                if (uiListener != null) {
                    uiListener.onBridgeEvent(event);
                }
            } catch (Exception ignored) {
            }
        }
    }
}
