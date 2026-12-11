package com.nitsutech.watchagent.net;

import com.nitsutech.watchagent.model.WatchAgentConfig;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * HTTP, WebSocket, and UDP LAN discovery client for WatchAgent PC Bridge.
 */
public class BridgeClient {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final String DISCOVERY_MAGIC = "WATCHAGENT_DISCOVER_V1";

    private final OkHttpClient httpClient;

    public static class DiscoveredBridge {
        public final String host;
        public final int port;
        public final String hostname;
        public final JSONArray providers;

        public DiscoveredBridge(String host, int port, String hostname, JSONArray providers) {
            this.host = host;
            this.port = port;
            this.hostname = hostname;
            this.providers = providers;
        }
    }

    public BridgeClient() {
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build();
    }

    public DiscoveredBridge discoverLan(int timeoutMs) throws IOException {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(timeoutMs);
            byte[] sendData = DISCOVERY_MAGIC.getBytes(StandardCharsets.UTF_8);

            java.util.Set<InetAddress> targets = new java.util.LinkedHashSet<>();
            java.util.Enumeration<java.net.NetworkInterface> ifaces = java.net.NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                java.net.NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                for (java.net.InterfaceAddress ia : iface.getInterfaceAddresses()) {
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast != null) {
                        targets.add(bcast);
                    }
                }
            }
            targets.add(InetAddress.getByName("255.255.255.255"));

            for (InetAddress target : targets) {
                try {
                    DatagramPacket sendPacket = new DatagramPacket(
                            sendData,
                            sendData.length,
                            target,
                            WatchAgentConfig.DISCOVERY_PORT
                    );
                    socket.send(sendPacket);
                } catch (IOException ignored) {
                }
            }

            byte[] recvBuf = new byte[2048];
            DatagramPacket recvPacket = new DatagramPacket(recvBuf, recvBuf.length);
            socket.receive(recvPacket);
            String body = new String(recvPacket.getData(), 0, recvPacket.getLength(), StandardCharsets.UTF_8);
            JSONObject obj = new JSONObject(body);
            String host = recvPacket.getAddress().getHostAddress();
            int port = obj.optInt("port", WatchAgentConfig.DEFAULT_PORT);
            String hostname = obj.optString("hostname", host);
            JSONArray providers = obj.optJSONArray("providers");
            return new DiscoveredBridge(host, port, hostname, providers != null ? providers : new JSONArray());
        } catch (Exception e) {
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException(e.getMessage(), e);
        }
    }

    public String get(WatchAgentConfig cfg, String pathAndQuery) throws IOException {
        String base = cfg.getBaseUrl();
        if (base.isEmpty()) {
            throw new IOException("PC Bridge host is not configured");
        }
        Request req = new Request.Builder()
                .url(base + pathAndQuery)
                .header("Authorization", "Bearer " + cfg.bridgeToken)
                .get()
                .build();
        try (Response resp = httpClient.newCall(req).execute()) {
            String body = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + ": " + body);
            }
            return body;
        }
    }

    public String post(WatchAgentConfig cfg, String pathAndQuery, JSONObject jsonBody) throws IOException {
        String base = cfg.getBaseUrl();
        if (base.isEmpty()) {
            throw new IOException("PC Bridge host is not configured");
        }
        RequestBody body = RequestBody.create(jsonBody.toString(), JSON_MEDIA);
        Request req = new Request.Builder()
                .url(base + pathAndQuery)
                .header("Authorization", "Bearer " + cfg.bridgeToken)
                .post(body)
                .build();
        try (Response resp = httpClient.newCall(req).execute()) {
            String respBody = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + ": " + respBody);
            }
            return respBody;
        }
    }

    public String delete(WatchAgentConfig cfg, String pathAndQuery) throws IOException {
        String base = cfg.getBaseUrl();
        if (base.isEmpty()) {
            throw new IOException("PC Bridge host is not configured");
        }
        Request req = new Request.Builder()
                .url(base + pathAndQuery)
                .header("Authorization", "Bearer " + cfg.bridgeToken)
                .delete()
                .build();
        try (Response resp = httpClient.newCall(req).execute()) {
            String respBody = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + ": " + respBody);
            }
            return respBody;
        }
    }

    public WebSocket connectWebSocket(WatchAgentConfig cfg, WebSocketListener listener) {
        String wsUrl = cfg.getWebSocketUrl();
        if (wsUrl.isEmpty()) {
            return null;
        }
        Request req = new Request.Builder().url(wsUrl).build();
        return httpClient.newWebSocket(req, listener);
    }

    public String executeRpcAction(WatchAgentConfig cfg, String action, JSONObject payload) throws Exception {
        String providerId = payload.optString("providerId", cfg.defaultProvider);
        String encProvider = enc(providerId);
        switch (action) {
            case "ping":
                return get(cfg, "/api/info");
            case "get_providers":
                return get(cfg, "/api/providers");
            case "get_workspaces":
                return get(cfg, "/api/workspaces?provider_id=" + encProvider);
            case "list_sessions": {
                int limit = payload.optInt("limit", 20);
                String wsId = payload.optString("workspaceId", "");
                String q = "/api/sessions?provider_id=" + encProvider + "&limit=" + limit;
                if (!wsId.isEmpty()) {
                    q += "&workspace_id=" + enc(wsId);
                }
                return get(cfg, q);
            }
            case "get_messages": {
                String sessionId = payload.getString("sessionId");
                int limit = payload.optInt("limit", 12);
                boolean digest = payload.optBoolean("digest", cfg.aiDigestEnabled);
                return get(cfg, "/api/sessions/" + enc(sessionId)
                        + "/messages?provider_id=" + encProvider
                        + "&limit=" + limit + "&digest=" + digest);
            }
            case "create_session": {
                JSONObject body = new JSONObject();
                body.put("provider_id", providerId);
                body.put("prompt", payload.getString("prompt"));
                if (payload.has("workspaceId") && !payload.optString("workspaceId", "").isEmpty()) {
                    body.put("workspace_id", payload.getString("workspaceId"));
                }
                body.put("mode", payload.optString("mode", cfg.defaultMode));
                if (payload.has("model") && !payload.optString("model", "").isEmpty()) {
                    body.put("model", payload.getString("model"));
                }
                if (payload.has("target") && !payload.optString("target", "").isEmpty()) {
                    body.put("target", payload.getString("target"));
                }
                return post(cfg, "/api/sessions", body);
            }
            case "send_prompt": {
                String sessionId = payload.getString("sessionId");
                JSONObject body = new JSONObject();
                body.put("prompt", payload.getString("prompt"));
                body.put("mode", payload.optString("mode", cfg.defaultMode));
                if (payload.has("model") && !payload.optString("model", "").isEmpty()) {
                    body.put("model", payload.getString("model"));
                }
                return post(cfg, "/api/sessions/" + enc(sessionId) + "/prompt?provider_id=" + encProvider, body);
            }
            case "cancel_session": {
                String sessionId = payload.getString("sessionId");
                return post(cfg, "/api/sessions/" + enc(sessionId) + "/cancel?provider_id=" + encProvider, new JSONObject());
            }
            default:
                throw new IllegalArgumentException("Unsupported RPC action: " + action);
        }
    }

    private static String enc(String val) {
        return URLEncoder.encode(val == null ? "" : val, StandardCharsets.UTF_8);
    }
}
