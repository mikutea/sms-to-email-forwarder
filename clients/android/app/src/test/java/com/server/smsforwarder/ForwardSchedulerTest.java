package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ForwardSchedulerTest {
    @Test
    public void expeditedWorkNeverRequiresAPreAndroid12ForegroundService() {
        assertFalse(ForwardScheduler.canExpedite(23));
        assertFalse(ForwardScheduler.canExpedite(30));
        assertTrue(ForwardScheduler.canExpedite(31));
        assertTrue(ForwardScheduler.canExpedite(35));
    }

    @Test
    public void repeatedPersistenceFailuresBackOffWithoutOverflowing() {
        assertEquals(60_000L, ForwardScheduler.recoveryDelay(0));
        assertEquals(120_000L, ForwardScheduler.recoveryDelay(1));
        assertEquals(240_000L, ForwardScheduler.recoveryDelay(2));
        assertEquals(3_600_000L, ForwardScheduler.recoveryDelay(Integer.MAX_VALUE));
    }
}
