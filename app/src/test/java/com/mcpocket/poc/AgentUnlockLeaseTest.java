package com.mcpocket.poc;

import org.junit.Test;
import static org.junit.Assert.*;

public class AgentUnlockLeaseTest {
    @Test public void defaultIsOffAndSessionLastsFifteenMinutesAcrossIdleGaps() {
        AgentUnlockLease lease = new AgentUnlockLease();
        assertFalse(lease.active(100L));
        lease.grant(100L);
        assertTrue(lease.active(180_100L));
        assertTrue(lease.active(900_099L));
        assertFalse(lease.active(900_100L));
    }
    @Test public void statusPollingNeverRenewsAndExpiredGrantCannotResurrect() {
        AgentUnlockLease lease = new AgentUnlockLease(); lease.grant(0L);
        for (long now = 0; now < 900_000; now += 1000) { lease.active(now); lease.remaining(now); }
        assertFalse(lease.active(900_000));
        assertEquals(0, lease.remaining(900_001));
    }
    @Test public void clearDropsAuthorization() {
        AgentUnlockLease lease = new AgentUnlockLease(); lease.grant(10);
        lease.clear(); assertFalse(lease.active(20)); assertEquals(0, lease.remaining(20));
    }
}
