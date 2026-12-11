package com.nitsutech.watchagent.model;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WatchAgentConfigTest {

    @Test
    public void roundTripJsonPreservesSettings() {
        WatchAgentConfig cfg = new WatchAgentConfig();
        cfg.bridgeHost = "my-pc.local";
        cfg.bridgePort = 9001;
        cfg.bridgeToken = "tok-123";
        cfg.defaultMode = "plan";
        cfg.muteUntilMs = 123456789L;
        cfg.notifyTimeoutSec = 60;
        cfg.vibrationPattern = WatchAgentConfig.VIBRATION_STRONG;
        cfg.notifyEventsMode = WatchAgentConfig.EVENTS_ALL;

        WatchAgentConfig restored = WatchAgentConfig.fromJson(cfg.toJson());
        assertEquals("http://my-pc.local:9001", restored.getBaseUrl());
        assertEquals("ws://my-pc.local:9001/ws?token=tok-123", restored.getWebSocketUrl());
        assertEquals("plan", restored.defaultMode);
        assertEquals(60_000L, restored.getTimeoutMillis());
        assertEquals(WatchAgentConfig.VIBRATION_STRONG, restored.vibrationPattern);
        assertEquals(WatchAgentConfig.EVENTS_ALL, restored.notifyEventsMode);
    }

    @Test
    public void muteChecksRespectExpiryAndIndefinite() {
        WatchAgentConfig cfg = new WatchAgentConfig();
        assertFalse(cfg.isMutedAt(1000L));

        cfg.muteUntilMs = 5000L;
        assertTrue(cfg.isMutedAt(4999L));
        assertFalse(cfg.isMutedAt(5000L));

        cfg.muteUntilMs = -1L;
        assertTrue(cfg.isMutedAt(999999L));
    }
}
