package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ForwardProcessorTest {
    @Test
    public void uncertainDeliveryHasItsOwnProtectedRetryWindowEvenWithAFasterBackup() {
        assertEquals(300_000L, ForwardProcessor.retryDelay(1, "UNCERTAIN", true));
        assertEquals(600_000L, ForwardProcessor.retryDelay(2, "UNCERTAIN", false));
        assertEquals(ForwardProcessor.MAX_RETRY_MS,
                ForwardProcessor.retryDelay(100, "UNCERTAIN", true));
        ForwardProcessor.Failure unknown = new ForwardProcessor.Failure(300_000L, "unknown", true);
        ForwardProcessor.Failure early = new ForwardProcessor.Failure(15_000L, "dns");
        assertSame(unknown, ForwardProcessor.Failure.earlier(early, unknown));
        assertSame(unknown, ForwardProcessor.Failure.earlier(unknown, early));
    }

    @Test
    public void retryDelayUsesExponentialBackoffWithCap() {
        assertEquals(30_000L, ForwardProcessor.retryDelay(1, false));
        assertEquals(60_000L, ForwardProcessor.retryDelay(2, false));
        assertEquals(6L * 60L * 60L * 1000L, ForwardProcessor.retryDelay(100, false));
    }

    @Test
    public void authenticationEscalatesGraduallyAndCapsAtSixHours() {
        assertEquals(900_000L, ForwardProcessor.retryDelay(1, true));
        assertEquals(3_600_000L, ForwardProcessor.retryDelay(2, true));
        assertEquals(21_600_000L, ForwardProcessor.retryDelay(3, true));
        assertEquals(21_600_000L, ForwardProcessor.retryDelay(100, true));
    }

    @Test
    public void shortNetworkInterruptionsRetrySmsSoonerThanStatusMail() {
        for (String code : new String[]{"DNS", "TIMEOUT", "NO-ROUTE", "CONNECT",
                "CONNECTION-RESET", "CONNECTION-CLOSED"}) {
            assertEquals(15_000L, ForwardProcessor.retryDelay(1, code, true));
            assertEquals(30_000L, ForwardProcessor.retryDelay(2, code, true));
            assertEquals(30_000L, ForwardProcessor.retryDelay(1, code, false));
            assertEquals(1_800_000L, ForwardProcessor.retryDelay(999, code, true));
            assertEquals(7_200_000L, ForwardProcessor.retryDelay(999, code, false));
        }
    }

    @Test
    public void serverThrottlingAndConfigurationFailuresDoNotSpin() {
        assertEquals(120_000L, ForwardProcessor.retryDelay(1, "SMTP-421", true));
        assertEquals(7_200_000L, ForwardProcessor.retryDelay(100, "SMTP-450", true));
        assertEquals(900_000L, ForwardProcessor.retryDelay(1, "NET-BLOCKED", true));
        for (String code : new String[]{"TLS", "SMTP-550", "ADDRESS"}) {
            assertEquals(1_800_000L, ForwardProcessor.retryDelay(1, code, true));
            assertEquals(21_600_000L, ForwardProcessor.retryDelay(999, code, true));
        }
    }

    @Test
    public void acceptedFailoverDoesNotResendPrimaryWhileDualDeliveryStillRequiresBoth() {
        assertFalse(ForwardProcessor.deliveryComplete(0, AppConfig.STRATEGY_FAILOVER));
        assertTrue(ForwardProcessor.deliveryComplete(1, AppConfig.STRATEGY_FAILOVER));
        assertTrue(ForwardProcessor.deliveryComplete(2, AppConfig.STRATEGY_FAILOVER));
        assertFalse(ForwardProcessor.deliveryComplete(1, AppConfig.STRATEGY_ALL));
        assertFalse(ForwardProcessor.deliveryComplete(2, AppConfig.STRATEGY_ALL));
        assertTrue(ForwardProcessor.deliveryComplete(3, AppConfig.STRATEGY_ALL));
    }

    @Test
    public void primaryOnlyNeverTreatsAnOldBackupAcceptanceAsComplete() {
        assertFalse(ForwardProcessor.deliveryComplete(0, AppConfig.STRATEGY_PRIMARY_ONLY));
        assertFalse(ForwardProcessor.deliveryComplete(2, AppConfig.STRATEGY_PRIMARY_ONLY));
        assertTrue(ForwardProcessor.deliveryComplete(1, AppConfig.STRATEGY_PRIMARY_ONLY));
        assertTrue(ForwardProcessor.deliveryComplete(3, AppConfig.STRATEGY_PRIMARY_ONLY));
    }

    @Test
    public void transientFailureCanRetryWhileOtherChannelIsCooling() {
        ForwardProcessor.Failure auth = new ForwardProcessor.Failure(900_000L, "AUTH");
        ForwardProcessor.Failure dns = new ForwardProcessor.Failure(15_000L, "DNS");
        assertSame(dns, ForwardProcessor.Failure.earlier(auth, dns));
        assertSame(dns, ForwardProcessor.Failure.earlier(dns, auth));
        assertSame(auth, ForwardProcessor.Failure.earlier(auth, null));
        assertSame(auth, ForwardProcessor.Failure.earlier(null, auth));
    }

    @Test
    public void statusAndTestSuccessCannotMasqueradeAsSms() {
        assertTrue(ForwardProcessor.successMessage(QueueItem.KIND_SMS).contains("短信"));
        assertTrue(ForwardProcessor.successMessage(QueueItem.KIND_HEARTBEAT).contains("心跳"));
        assertTrue(ForwardProcessor.successMessage(QueueItem.KIND_ALERT).contains("提醒"));
        assertTrue(ForwardProcessor.successMessage(QueueItem.KIND_TEST).contains("测试"));
    }
}
