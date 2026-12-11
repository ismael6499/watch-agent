package com.nitsutech.watchagent.wear.data;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WatchConfigStoreTest {

    @Test
    public void configSerializationAndMuteWork() {
        WatchConfigStore.Config cfg = new WatchConfigStore.Config();
        cfg.bridgeHost = "10.0.0.5";
        cfg.bridgePort = 8765;
        cfg.bridgeToken = "tok";
        cfg.watchNotificationsEnabled = false;
        cfg.notifyTimeoutSec = 10;
        cfg.muteUntilMs = 2000L;

        WatchConfigStore.Config out = WatchConfigStore.Config.fromJson(cfg.toJson());
        assertEquals("http://10.0.0.5:8765", out.getBaseUrl());
        assertFalse(out.watchNotificationsEnabled);
        assertEquals(10, out.notifyTimeoutSec);
        assertTrue(out.isMutedAt(1500L));
        assertFalse(out.isMutedAt(2500L));
        assertEquals(1, out.bridges.size());
        assertEquals("10.0.0.5", out.getActiveBridge().host);
    }
}
