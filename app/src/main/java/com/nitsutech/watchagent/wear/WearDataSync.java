package com.nitsutech.watchagent.wear;

import android.content.Context;

import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.PutDataMapRequest;
import com.google.android.gms.wearable.PutDataRequest;
import com.google.android.gms.wearable.Wearable;
import com.nitsutech.watchagent.model.WatchAgentConfig;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Syncs WatchAgentConfig via DataClient and dispatches messages/events to connected Wear OS nodes.
 */
public final class WearDataSync {

    public static final String PATH_CONFIG = "/watchagent/config";
    public static final String PATH_RPC_REQUEST = "/watchagent/rpc/request";
    public static final String PATH_RPC_RESPONSE = "/watchagent/rpc/response";
    public static final String PATH_EVENT = "/watchagent/event";
    public static final String KEY_CONFIG_JSON = "config_json";
    public static final String KEY_UPDATED_AT = "updated_at";

    private WearDataSync() {
    }

    public static boolean syncConfigToWatchBlocking(Context context, WatchAgentConfig cfg) {
        try {
            PutDataMapRequest dataMap = PutDataMapRequest.create(PATH_CONFIG);
            dataMap.getDataMap().putString(KEY_CONFIG_JSON, cfg.toJson().toString());
            dataMap.getDataMap().putLong(KEY_UPDATED_AT, System.currentTimeMillis());
            PutDataRequest req = dataMap.asPutDataRequest().setUrgent();
            Tasks.await(Wearable.getDataClient(context).putDataItem(req));
            List<Node> nodes = Tasks.await(Wearable.getNodeClient(context).getConnectedNodes());
            return nodes != null && !nodes.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    public static List<Node> getConnectedNodesBlocking(Context context) {
        try {
            return Tasks.await(Wearable.getNodeClient(context).getConnectedNodes());
        } catch (Exception e) {
            return java.util.Collections.emptyList();
        }
    }

    public static void sendMessageToNode(Context context, String nodeId, String path, String jsonPayload) {
        try {
            byte[] bytes = jsonPayload.getBytes(StandardCharsets.UTF_8);
            Tasks.await(Wearable.getMessageClient(context).sendMessage(nodeId, path, bytes));
        } catch (Exception ignored) {
        }
    }

    public static void broadcastEventToAllNodes(Context context, String jsonPayload) {
        List<Node> nodes = getConnectedNodesBlocking(context);
        byte[] bytes = jsonPayload.getBytes(StandardCharsets.UTF_8);
        for (Node node : nodes) {
            try {
                Tasks.await(Wearable.getMessageClient(context).sendMessage(node.getId(), PATH_EVENT, bytes));
            } catch (Exception ignored) {
            }
        }
    }
}
