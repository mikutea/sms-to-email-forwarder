package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.mail.AuthenticationFailedException;

/** All deliveries use an injected sender, isolated preferences, and an in-memory queue. */
public final class ForwardReliabilityAndroidTest {
    private static final long MINUTE = 60_000L;
    private final Set<SharedPreferences> usedPreferences = new HashSet<>();
    private Context context;
    private QueueDatabase queue;

    @Before
    public void setUp() {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        context = new ContextWrapper(target) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                SharedPreferences preferences = super.getSharedPreferences(
                        "reliability_test_" + name, mode);
                if (usedPreferences.add(preferences)) {
                    preferences.edit().clear().apply();
                }
                return preferences;
            }
        };
        queue = new QueueDatabase(context, null);
    }

    @After
    public void tearDown() {
        queue.close();
        for (SharedPreferences preferences : usedPreferences) {
            preferences.edit().clear().apply();
        }
    }

    @Test
    public void proofTracksOneSuccessfulBroadcastAcrossRetriesAndChanges() {
        long start = System.currentTimeMillis();
        AppConfig.startSmsTrial(context);
        long trialStart = AppConfig.smsEvidence(context, start).trialStart;
        long received = trialStart + 1_000L;
        long now = received + 2_000L;
        AppConfig.setSmsReceived(context, received);
        AppConfig.setSmsForwarded(context, 0, now);
        assertFalse(AppConfig.smsEvidence(context, now).trialAccepted());
        AppConfig.setSmsForwarded(context, trialStart - 1L, received + 100L);
        assertFalse(AppConfig.smsEvidence(context, now).trialAccepted());
        AppConfig.setSmsForwarded(context, received, received + 200L);
        AppConfig.setSmsForwarded(context, trialStart - 1L, now);
        SmsEvidence proof = AppConfig.smsEvidence(context, now);
        assertTrue(proof.trialAccepted());
        assertEquals(received, proof.verifiedReceipt);
        assertEquals(received + 200L, proof.verifiedAcceptance);
        AppConfig.resetSmsProof(context);
        AppConfig.setSmsForwarded(context, start - 1L, now);
        assertFalse(AppConfig.smsEvidence(context, now).hasProof());
        assertFalse(AppConfig.smsEvidence(context, now).trialActive());
    }

    @Test
    public void missingOrCancelledReservationCanRecoverWithoutRestartingProcess() throws Exception {
        WorkManager manager = WorkManager.getInstance(
                InstrumentationRegistry.getInstrumentation().getTargetContext());
        assertFalse(ForwardScheduler.reserveUrgentWork(context).isEmpty());
        assertFalse(ForwardScheduler.hasPendingUrgentWork(context, manager));
        String token = ForwardScheduler.reserveUrgentWork(context);
        assertFalse(token.isEmpty());
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(ForwardRetryWakeupWorker.class)
                .setInitialDelay(1L, TimeUnit.HOURS)
                .addTag(ForwardScheduler.urgentTag(token))
                .build();
        try {
            manager.enqueue(request).getResult().get(5L, TimeUnit.SECONDS);
            assertTrue(ForwardScheduler.hasPendingUrgentWork(context, manager));
            assertEquals("", ForwardScheduler.reserveUrgentWork(context));
        } finally {
            manager.cancelWorkById(request.getId()).getResult().get(5L, TimeUnit.SECONDS);
        }
        assertFalse(ForwardScheduler.hasPendingUrgentWork(context, manager));
        assertFalse(ForwardScheduler.reserveUrgentWork(context).isEmpty());
    }

    @Test
    public void oneBadLoginCoolsTheWholeBatchAndNewArrivalsWithoutMovingTheDeadline() {
        configure(false, AppConfig.STRATEGY_PRIMARY_ONLY);
        for (int i = 0; i < 3; i++) assertTrue(queue.enqueueTest());
        AtomicInteger logins = new AtomicInteger();
        ForwardProcessor.Sender rejected = (profile, item) -> {
            logins.incrementAndGet();
            throw new AuthenticationFailedException("synthetic-private-reply");
        };
        long before = System.currentTimeMillis();
        assertEquals(1, process(3, rejected).processed);
        assertEquals(2, process(3, rejected).processed);
        long due = ForwardScheduler.authenticationRetryAt(context, false);
        assertTrue(due >= before + 15L * MINUTE);
        assertTrue(due <= System.currentTimeMillis() + 15L * MINUTE);
        assertEquals(1, logins.get());
        int attempts = 0;
        int started = 0;
        for (HistoryItem item : queue.recentHistory(3)) {
            assertEquals("RETRY_WAIT", item.status);
            assertFalse(item.detail.contains("synthetic-private-reply"));
            attempts += item.attempts;
            if (item.lastAttemptAt > 0L) started++;
        }
        assertEquals(1, attempts);
        assertEquals(1, started);
        assertEquals(QueueDatabase.EnqueueResult.INSERTED,
                queue.enqueueSms("synthetic", "虚构队列测试", System.currentTimeMillis(), 0));
        process(1, rejected);
        assertEquals(4, queue.forceReadyNow(System.currentTimeMillis()));
        assertEquals(4, process(4, rejected).processed);
        assertEquals(1, logins.get());
        assertEquals(due, queue.earliestRunnableAt());
        assertEquals(due, ForwardScheduler.authenticationRetryAt(context, false));
    }

    @Test
    public void authenticationEscalatesByChannelAndStaleFailureCannotUndoCorrection() {
        long now = System.currentTimeMillis();
        long revision = ForwardScheduler.authenticationRevision(context, false);
        long backupRevision = ForwardScheduler.authenticationRevision(context, true);
        long first = ForwardScheduler.pauseAuthentication(context, false, revision, now);
        assertEquals(now + 15L * MINUTE, first);
        assertEquals(first, ForwardScheduler.pauseAuthentication(context, false, revision, now + 5L));
        long second = ForwardScheduler.pauseAuthentication(context, false, revision, first);
        assertEquals(first + 60L * MINUTE, second);
        long third = ForwardScheduler.pauseAuthentication(context, false, revision, second);
        assertEquals(second + 360L * MINUTE, third);
        long backup = ForwardScheduler.pauseAuthentication(context, true, backupRevision, now);
        assertEquals(now + 15L * MINUTE, backup);
        ForwardScheduler.authenticationSucceeded(context, false, revision);
        assertEquals(0L, ForwardScheduler.authenticationRetryAt(context, false));
        assertEquals(first, ForwardScheduler.pauseAuthentication(context, false, revision, now));
        ForwardScheduler.resetAuthenticationBackoff(context, false);
        ForwardScheduler.pauseAuthentication(context, false, revision, now);
        assertEquals(0L, ForwardScheduler.authenticationRetryAt(context, false));
        assertEquals(backup, ForwardScheduler.authenticationRetryAt(context, true));
    }

    @Test
    public void acceptedBackupIsFinalizedWithoutANewLoginOrAttemptTimestamp() {
        configure(true, AppConfig.STRATEGY_FAILOVER);
        assertTrue(queue.enqueueTest());
        long now = System.currentTimeMillis();
        QueueItem item = queue.claimReady(now, 1).get(0);
        queue.markDelivered(item.id, 2, now);
        queue.markRetry(item.id, 0, now);
        process(1, (profile, row) -> fail("A backup acceptance must be terminal in failover mode"));
        assertEquals(0, queue.count());
        HistoryItem history = queue.recentHistory(1).get(0);
        assertEquals("SUCCESS", history.status);
        assertEquals(now, history.succeededAt);
        assertEquals(0L, history.lastAttemptAt);
    }

    @Test
    public void backupOnlyAcceptanceStillNeedsPrimaryWhenBackupIsDisabledOrPrimaryIsRequired() {
        for (boolean enabled : new boolean[]{false, true}) {
            configure(true, AppConfig.STRATEGY_ALL);
            assertTrue(queue.enqueueTest());
            long now = System.currentTimeMillis();
            QueueItem item = queue.claimReady(now, 1).get(0);
            queue.markDelivered(item.id, 2, now);
            queue.markRetry(item.id, 1, now);
            configure(enabled, enabled ? AppConfig.STRATEGY_PRIMARY_ONLY : AppConfig.STRATEGY_ALL);
            AtomicInteger primaryCalls = new AtomicInteger();
            process(1, (profile, row) -> {
                assertEquals("primary.invalid", profile.host);
                primaryCalls.incrementAndGet();
            });
            assertEquals(1, primaryCalls.get());
            assertEquals(0, queue.count());
            assertEquals("SUCCESS", queue.recentHistory(1).get(0).status);
        }
    }

    @Test
    public void dualDeliveryRetriesOnlyTheUnacceptedChannel() {
        configure(true, AppConfig.STRATEGY_ALL);
        assertTrue(queue.enqueueTest());
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger backupCalls = new AtomicInteger();
        process(1, (profile, item) -> {
            if ("primary.invalid".equals(profile.host)) {
                primaryCalls.incrementAndGet();
            } else {
                backupCalls.incrementAndGet();
                throw new AuthenticationFailedException();
            }
        });
        assertEquals(1, primaryCalls.get());
        assertEquals(1, backupCalls.get());
        assertEquals(1, queue.count());
        assertEquals(0L, ForwardScheduler.authenticationRetryAt(context, false));
        assertTrue(ForwardScheduler.authenticationRetryAt(context, true) > 0L);
        ForwardScheduler.resetAuthenticationBackoff(context, true);
        queue.forceReadyNow(System.currentTimeMillis());
        process(1, (profile, item) -> {
            assertEquals("backup.invalid", profile.host);
            backupCalls.incrementAndGet();
        });
        assertEquals(2, backupCalls.get());
        assertEquals(0, queue.count());
    }

    private void configure(boolean backup, String strategy) {
        AppConfig.save(context,
                "primary.invalid", 465, AppConfig.SECURITY_SSL_TLS, "synthetic",
                UUID.randomUUID().toString(), "from@example.invalid", "to@example.invalid",
                backup, "backup.invalid", 465, AppConfig.SECURITY_SSL_TLS, "synthetic",
                UUID.randomUUID().toString(), "from@example.invalid", "to@example.invalid",
                strategy, "", true, true, true);
    }

    private ForwardProcessor.ProcessResult process(int limit, ForwardProcessor.Sender sender) {
        return ForwardProcessor.processReady(context, queue, limit, true, sender);
    }
}
