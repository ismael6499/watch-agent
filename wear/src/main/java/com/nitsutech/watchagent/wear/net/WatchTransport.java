package com.nitsutech.watchagent.wear.net;

import android.content.Context;

import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import com.nitsutech.watchagent.wear.data.WatchConfigStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Dual-path Wear OS transport:
 * 1) Primary: Wearable MessageClient relay through Phone companion (zero watch Wi-Fi battery drain).
 * 2) Fallback: Direct LAN HTTP to pc-bridge over Watch Wi-Fi when Phone is unreachable.
 */
public class WatchTransport {

    public static final String PATH_RPC_REQUEST = "/watchagent/rpc/request";
    public static final String PATH_RPC_RESPONSE = "/watchagent/rpc/response";
    public static final String PATH_EVENT = "/watchagent/event";
    public static final String PATH_CONFIG = "/watchagent/config";

    public enum Mode {
        PHONE_RELAY,
        DIRECT_WIFI,
        OFFLINE
    }

    public static class RpcResult {
        public final Mode mode;
        public final Object data; // JSONObject or JSONArray

        public RpcResult(Mode mode, Object data) {
            this.mode = mode;
            this.data = data;
        }
    }

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final Map<String, CompletableFuture<JSONObject>> PENDING_RPCS = new ConcurrentHashMap<>();

    private final OkHttpClient directClient = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build();

    public static void completeRpcFromPhone(String rawJson) {
        try {
            JSONObject resp = new JSONObject(rawJson);
            String reqId = resp.optString("reqId", "");
            CompletableFuture<JSONObject> future = PENDING_RPCS.remove(reqId);
            if (future != null) {
                future.complete(resp);
            }
        } catch (Exception ignored) {
        }
    }

    public RpcResult call(Context context, WatchConfigStore.Config cfg, String action, JSONObject payload) throws Exception {
        Exception phoneFailure = null;
        try {
            List<Node> nodes = Tasks.await(Wearable.getNodeClient(context).getConnectedNodes(), 3, TimeUnit.SECONDS);
            if (nodes != null && !nodes.isEmpty()) {
                JSONObject phoneResp = callViaPhone(context, nodes.get(0).getId(), action, payload);
                if (phoneResp.optBoolean("ok", false)) {
                    return new RpcResult(Mode.PHONE_RELAY, phoneResp.opt("data"));
                }
                phoneFailure = new IOException(phoneResp.optString("error", "Phone relay error"));
            }
        } catch (Exception e) {
            phoneFailure = e;
        }

        if (cfg.directWifiEnabled && !cfg.getBaseUrl().isEmpty() && !cfg.bridgeToken.isEmpty() && !"update_settings".equals(action)) {
            Object directData = callDirectWifi(cfg, action, payload);
            return new RpcResult(Mode.DIRECT_WIFI, directData);
        }

        if (phoneFailure != null) {
            throw phoneFailure;
        }
        throw new IOException("No phone relay or direct Wi-Fi bridge available");
    }

    private JSONObject callViaPhone(Context context, String nodeId, String action, JSONObject payload) throws Exception {
        String reqId = UUID.randomUUID().toString();
        JSONObject req = new JSONObject();
        req.put("reqId", reqId);
        req.put("action", action);
        req.put("payload", payload != null ? payload : new JSONObject());

        CompletableFuture<JSONObject> future = new CompletableFuture<>();
        PENDING_RPCS.put(reqId, future);
        try {
            byte[] bytes = req.toString().getBytes(StandardCharsets.UTF_8);
            Tasks.await(Wearable.getMessageClient(context).sendMessage(nodeId, PATH_RPC_REQUEST, bytes), 5, TimeUnit.SECONDS);
            return future.get(25, TimeUnit.SECONDS);
        } finally {
            PENDING_RPCS.remove(reqId);
        }
    }

    private Object callDirectWifi(WatchConfigStore.Config cfg, String action, JSONObject payload) throws Exception {
        String providerId = payload.optString("providerId", cfg.defaultProvider);
        String encProvider = enc(providerId);
        String raw;
        switch (action) {
            case "ping":
                raw = directGet(cfg, "/api/info");
                break;
            case "get_providers":
                raw = directGet(cfg, "/api/providers");
                break;
            case "get_workspaces":
                raw = directGet(cfg, "/api/workspaces?provider_id=" + encProvider);
                break;
            case "list_sessions": {
                int limit = payload.optInt("limit", 20);
                String wsId = payload.optString("workspaceId", "");
                String q = "/api/sessions?provider_id=" + encProvider + "&limit=" + limit;
                if (!wsId.isEmpty()) {
                    q += "&workspace_id=" + enc(wsId);
                }
                raw = directGet(cfg, q);
                break;
            }
            case "get_messages": {
                String sid = payload.getString("sessionId");
                int limit = payload.optInt("limit", 12);
                boolean digest = payload.optBoolean("digest", cfg.aiDigestEnabled);
                raw = directGet(cfg, "/api/sessions/" + enc(sid)
                        + "/messages?provider_id=" + encProvider
                        + "&limit=" + limit + "&digest=" + digest);
                break;
            }
            case "create_session": {
                JSONObject body = new JSONObject();
                body.put("provider_id", providerId);
                body.put("prompt", payload.getString("prompt"));
                if (payload.has("workspaceId") && !payload.optString("workspaceId", "").isEmpty()) {
                    body.put("workspace_id", payload.getString("workspaceId"));
                }
                body.put("mode", payload.optString("mode", cfg.defaultMode));
                raw = directPost(cfg, "/api/sessions", body);
                break;
            }
            case "send_prompt": {
                String sid = payload.getString("sessionId");
                JSONObject body = new JSONObject();
                body.put("prompt", payload.getString("prompt"));
                body.put("mode", payload.optString("mode", cfg.defaultMode));
                raw = directPost(cfg, "/api/sessions/" + enc(sid) + "/prompt?provider_id=" + encProvider, body);
                break;
            }
            case "cancel_session": {
                String sid = payload.getString("sessionId");
                raw = directPost(cfg, "/api/sessions/" + enc(sid) + "/cancel?provider_id=" + encProvider, new JSONObject());
                break;
            }
            default:
                throw new IllegalArgumentException("Unsupported direct action: " + action);
        }
        String trimmed = raw.trim();
        return trimmed.startsWith("[") ? new JSONArray(trimmed) : new JSONObject(trimmed);
    }

    private String directGet(WatchConfigStore.Config cfg, String path) throws IOException {
        Request req = new Request.Builder()
                .url(cfg.getBaseUrl() + path)
                .header("Authorization", "Bearer " + cfg.bridgeToken)
                .get()
                .build();
        try (Response resp = directClient.newCall(req).execute()) {
            String body = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + ": " + body);
            }
            return body;
        }
    }

    private String directPost(WatchConfigStore.Config cfg, String path, JSONObject jsonBody) throws IOException {
        RequestBody body = RequestBody.create(jsonBody.toString(), JSON_MEDIA);
        Request req = new Request.Builder()
                .url(cfg.getBaseUrl() + path)
                .header("Authorization", "Bearer " + cfg.bridgeToken)
                .post(body)
                .build();
        try (Response resp = directClient.newCall(req).execute()) {
            String respBody = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + ": " + respBody);
            }
            return respBody;
        }
    }

    private static String enc(String val) {
        return URLEncoder.encode(val == null ? "" : val, StandardCharsets.UTF_8);
    }
}
