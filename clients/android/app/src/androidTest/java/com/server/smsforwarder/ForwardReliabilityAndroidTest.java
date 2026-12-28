package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;

import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.mail.Address;
import javax.mail.AuthenticationFailedException;
import javax.mail.MessagingException;
import javax.mail.SendFailedException;
import javax.mail.internet.InternetAddress;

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

    @Test
    public void partialRejectionPersistsOnlyOpaqueReceiptsAndRetriesOnlyOutstandingAddresses() {
        configure(false, AppConfig.STRATEGY_PRIMARY_ONLY,
                "one@example.invalid;two@example.invalid;ONE@example.invalid", "");
        assertTrue(queue.enqueueTest());
        process(1, (profile, row) -> {
            assertEquals(Arrays.asList("one@example.invalid", "two@example.invalid"), profile.recipients());
            throw partialFailure();
        });
        assertEquals(1, queue.count());
        HistoryItem pending = queue.recentHistory(1).get(0);
        assertEquals("RETRY_WAIT", pending.status);
        assertTrue(pending.detail.contains("1/2"));
        assertFalse(pending.detail.contains("@"));
        assertFalse(pending.detail.contains("synthetic-private"));
        assertEquals(1L, progressRows());
        assertEquals(1L, DatabaseUtils.longForQuery(queue.getReadableDatabase(),
                "SELECT COUNT(*) FROM smtp_progress WHERE accepted_at>0 AND "
                        + "length(recipient_key)=64 AND recipient_key NOT GLOB '*[^0-9a-f]*'", null));
        queue.forceReadyNow(System.currentTimeMillis());
        process(1, (profile, row) -> {
            assertEquals(Collections.singletonList("two@example.invalid"), profile.recipients());
            assertTrue(row.smtpAcceptedAt > 0L);
        });
        assertEquals(0, queue.count());
        assertEquals(0L, progressRows());
        assertEquals("SUCCESS", queue.recentHistory(1).get(0).status);
    }

    @Test
    public void failoverDoesNotResubmitRecipientsAlreadyAcceptedByPrimary() {
        String group = "one@example.invalid,two@example.invalid";
        configure(true, AppConfig.STRATEGY_FAILOVER, group, group);
        assertTrue(queue.enqueueTest());
        List<String> attempts = new ArrayList<>();
        process(1, (profile, row) -> {
            attempts.add(profile.recipientsText);
            if ("primary.invalid".equals(profile.host)) throw partialFailure();
        });
        assertEquals(Arrays.asList(group, "two@example.invalid"), attempts);
        assertEquals(0, queue.count());
        assertTrue(queue.recentHistory(1).get(0).detail.contains("备用"));
    }

    @Test
    public void failoverOverlapAloneDoesNotSilentlyDropAnUnacceptedAddress() {
        configure(true, AppConfig.STRATEGY_FAILOVER,
                "one@example.invalid,two@example.invalid", "one@example.invalid");
        assertTrue(queue.enqueueTest());
        process(1, (profile, row) -> {
            assertEquals("primary.invalid", profile.host);
            throw partialFailure();
        });
        assertEquals("RETRY_WAIT", queue.recentHistory(1).get(0).status);
        assertEquals(1, queue.count());
        queue.forceReadyNow(System.currentTimeMillis());
        process(1, (profile, row) -> assertEquals("two@example.invalid", profile.recipientsText));
        assertEquals(0, queue.count());
    }

    @Test
    public void confirmedNewConfigurationRecomputesDeliveryFromRecipientsInsteadOfStaleChannelBit() {
        configure(true, AppConfig.STRATEGY_ALL);
        assertTrue(queue.enqueueTest());
        process(1, (profile, row) -> {
            if ("backup.invalid".equals(profile.host)) throw SmtpStageException.connect(timeout());
        });
        assertEquals(1, queue.count());
        configure(true, AppConfig.STRATEGY_ALL,
                "new@example.invalid,to@example.invalid", "to@example.invalid");
        queue.forceReadyNow(System.currentTimeMillis());
        List<String> calls = new ArrayList<>();
        process(1, (profile, row) -> calls.add(profile.host + " " + profile.recipientsText));
        assertEquals(Arrays.asList("primary.invalid new@example.invalid",
                "backup.invalid to@example.invalid"), calls);
        assertEquals(0, queue.count());
    }

    @Test
    public void legacyMaskIsBoundBeforeTheFirstSettingsChange() {
        configure(true, AppConfig.STRATEGY_ALL);
        assertTrue(queue.enqueueTest());
        SQLiteDatabase db = queue.getWritableDatabase();
        db.execSQL("UPDATE pending_messages SET delivered_mask = 1, smtp_accepted_at = 42000");
        DeliveryProgress.bindLegacy(db, context);
        assertEquals(1L, progressRows());
        configure(true, AppConfig.STRATEGY_ALL,
                "new@example.invalid,to@example.invalid", "to@example.invalid");
        DeliveryProgress.bindLegacy(db, context);
        assertEquals(1L, progressRows());
        List<String> attempts = new ArrayList<>();
        process(1, (profile, row) -> attempts.add(profile.recipientsText));
        assertEquals(Arrays.asList("new@example.invalid", "to@example.invalid"), attempts);
        assertEquals(42_000L, queue.recentHistory(1).get(0).succeededAt);
        assertEquals(0L, progressRows());
    }

    @Test
    public void confirmedSubsetSurvivesLostReplyOnTheRemainingAddressAndCleanup() {
        configure(false, AppConfig.STRATEGY_PRIMARY_ONLY,
                "one@example.invalid,two@example.invalid", "");
        assertEquals(QueueDatabase.EnqueueResult.INSERTED,
                queue.enqueueSms("fixture", "synthetic", System.currentTimeMillis(), 0));
        process(1, (profile, row) -> { throw partialFailure(); });
        assertEquals(1L, progressRows());
        queue.forceReadyNow(System.currentTimeMillis());
        process(1, (profile, row) -> {
            assertEquals("two@example.invalid", profile.recipientsText);
            throw SmtpStageException.finalReplyLost(timeout());
        });
        assertEquals("UNKNOWN", queue.recentHistory(1).get(0).status);
        assertEquals(2L, progressRows());
        assertEquals(0, queue.forceReadyNow(System.currentTimeMillis()));
        expireDeadline();
        process(1, (profile, row) -> assertEquals("two@example.invalid", profile.recipientsText));
        assertEquals(0, queue.count());
        assertEquals(0L, progressRows());
        HistoryItem success = queue.recentHistory(1).get(0);
        assertEquals("SUCCESS", success.status);
        assertTrue(success.detail.contains("重复"));
    }

    @Test
    public void refreshedHeartbeatAndClearedQueueDoNotRetainAnEarlierPayloadsReceipts() {
        configure(false, AppConfig.STRATEGY_PRIMARY_ONLY,
                "one@example.invalid,two@example.invalid", "");
        assertTrue(queue.enqueueStatus(QueueItem.KIND_HEARTBEAT, "synthetic", "first"));
        process(1, (profile, row) -> { throw partialFailure(); });
        assertEquals(1L, progressRows());
        assertTrue(queue.enqueueStatus(QueueItem.KIND_HEARTBEAT, "synthetic", "second"));
        assertEquals(0L, progressRows());
        process(1, (profile, row) -> {
            assertEquals(2, profile.recipients().size());
            assertEquals("second", row.body);
            throw partialFailure();
        });
        assertEquals(1L, progressRows());
        queue.clear();
        assertEquals(0L, progressRows());
    }

    @Test
    public void finalReplyLossBlocksFailoverAndManualWakeupsUntilProtectedRetry() {
        configure(true, AppConfig.STRATEGY_FAILOVER);
        assertTrue(queue.enqueueTest());
        long before = System.currentTimeMillis();
        AtomicInteger calls = new AtomicInteger();
        process(1, (profile, row) -> {
            calls.incrementAndGet();
            assertEquals("primary.invalid", profile.host);
            throw SmtpStageException.send(timeout());
        });
        assertEquals(1, calls.get());
        HistoryItem unknown = queue.recentHistory(1).get(0);
        assertEquals("UNKNOWN", unknown.status);
        assertTrue(unknown.detail.contains("重复"));
        assertFalse(unknown.detail.contains("synthetic-private"));
        assertTrue(queue.earliestRunnableAt() >= before + 5L * MINUTE);
        assertEquals(0, queue.forceReadyNow(System.currentTimeMillis()));
        assertFalse(queue.forceReadyNow(unknown.id, System.currentTimeMillis()));
        assertEquals(0, process(1, (profile, row) -> fail("Early resubmission")).processed);
        expireDeadline();
        process(1, (profile, row) -> calls.incrementAndGet());
        assertEquals(2, calls.get());
        assertEquals(0, queue.count());
        assertTrue(queue.recentHistory(1).get(0).detail.contains("重复"));
    }

    @Test
    public void connectionFailureCanSwitchImmediatelyButExplicitDualDeliveryKeepsBothRoutes() {
        configure(true, AppConfig.STRATEGY_FAILOVER);
        assertTrue(queue.enqueueTest());
        List<String> routes = new ArrayList<>();
        process(1, (profile, row) -> {
            routes.add(profile.host);
            if (routes.size() == 1) throw SmtpStageException.connect(timeout());
        });
        assertEquals(Arrays.asList("primary.invalid", "backup.invalid"), routes);
        assertEquals(0, queue.count());
        configure(true, AppConfig.STRATEGY_ALL);
        assertTrue(queue.enqueueTest());
        routes.clear();
        process(1, (profile, row) -> {
            routes.add(profile.host);
            if (routes.size() == 1) throw SmtpStageException.finalReplyLost(timeout());
        });
        assertEquals(Arrays.asList("primary.invalid", "backup.invalid"), routes);
        assertEquals("UNKNOWN", queue.recentHistory(1).get(0).status);
        expireDeadline();
        process(1, (profile, row) -> assertEquals("primary.invalid", profile.host));
        assertEquals(0, queue.count());
    }

    @Test
    public void failureSavingChannelMaskCannotUndoEarlierPerRecipientReceipt() {
        configure(true, AppConfig.STRATEGY_FAILOVER);
        assertTrue(queue.enqueueTest());
        SQLiteDatabase db = queue.getWritableDatabase();
        db.execSQL("CREATE TRIGGER fail_mask BEFORE UPDATE OF delivered_mask ON pending_messages "
                + "WHEN NEW.delivered_mask > 0 BEGIN SELECT RAISE(ABORT, 'synthetic'); END");
        AtomicInteger accepted = new AtomicInteger();
        try {
            process(1, (profile, row) -> accepted.incrementAndGet());
            fail("Expected injected failure");
        } catch (SQLiteException expected) {
            assertEquals(1L, progressRows());
        }
        db.execSQL("DROP TRIGGER fail_mask");
        expireDeadline();
        process(1, (profile, row) -> accepted.incrementAndGet());
        assertEquals(1, accepted.get());
        assertEquals(0, queue.count());
        assertEquals("SUCCESS", queue.recentHistory(1).get(0).status);
    }

    @Test
    public void interruptionSavingFirstReceiptRecoversAsUnknownWithoutSendingAgain() {
        configure(true, AppConfig.STRATEGY_FAILOVER);
        assertTrue(queue.enqueueTest());
        SQLiteDatabase db = queue.getWritableDatabase();
        db.execSQL("CREATE TRIGGER fail_receipt BEFORE INSERT ON smtp_progress "
                + "WHEN NEW.accepted_at > 0 BEGIN SELECT RAISE(ABORT, 'synthetic'); END");
        AtomicInteger calls = new AtomicInteger();
        try {
            process(1, (profile, row) -> calls.incrementAndGet());
            fail("Expected injected receipt failure");
        } catch (SQLiteException expected) {
            assertEquals(1L, progressRows());
        }
        db.execSQL("DROP TRIGGER fail_receipt");
        expireDeadline();
        process(1, (profile, row) -> fail("Unresolved submission must be protected"));
        assertEquals(1, calls.get());
        assertEquals("UNKNOWN", queue.recentHistory(1).get(0).status);
        assertEquals(0, queue.forceReadyNow(System.currentTimeMillis()));
        expireDeadline();
        process(1, (profile, row) -> calls.incrementAndGet());
        assertEquals(2, calls.get());
        assertEquals(0L, progressRows());
        assertEquals(0, queue.count());
    }

    @Test
    public void stoppedWorkerCannotStartBackupButRetainsConfirmedPrimary() {
        configure(true, AppConfig.STRATEGY_ALL);
        assertTrue(queue.enqueueTest());
        AtomicBoolean stopped = new AtomicBoolean(true);
        assertEquals(0, ForwardProcessor.processReady(context, queue, 1, true,
                (profile, row) -> fail("Stopped before claim"), stopped::get).processed);
        stopped.set(false);
        ForwardProcessor.processReady(context, queue, 1, true, (profile, row) -> {
            assertEquals("primary.invalid", profile.host);
            stopped.set(true);
        }, stopped::get);
        assertEquals(1, queue.count());
        assertEquals(1L, progressRows());
        process(1, (profile, row) -> assertEquals("backup.invalid", profile.host));
        assertEquals(0, queue.count());
    }

    @Test
    public void staleLeaseCannotRecordAReceiptOrClearTheReplacementClaim() {
        configure(false, AppConfig.STRATEGY_PRIMARY_ONLY);
        assertTrue(queue.enqueueTest());
        QueueItem original = queue.claimReady(System.currentTimeMillis(), 1).get(0);
        DeliveryProgress old = new DeliveryProgress(queue, original, AppConfig.load(context));
        old.submitting(DeliveryProgress.PRIMARY);
        expireDeadline();
        QueueItem replacement = queue.claimReady(System.currentTimeMillis(), 1).get(0);
        List<String> recipients = Collections.singletonList("to@example.invalid");
        try {
            old.accepted(DeliveryProgress.PRIMARY, recipients, recipients);
            fail("Stale receipt must not be persisted");
        } catch (IllegalStateException expected) {
            queue.requireLease(replacement);
        }
        assertTrue(new DeliveryProgress(queue, replacement, AppConfig.load(context)).interrupted());
    }

    @Test
    public void invalidConfigurationReportsPendingButPausedWithoutClaiming() {
        configure(false, AppConfig.STRATEGY_PRIMARY_ONLY, "", "");
        assertTrue(queue.enqueueTest());
        ForwardProcessor.ProcessResult paused = process(1, (profile, row) -> fail("Invalid profile"));
        assertTrue(paused.paused);
        assertTrue(paused.hasPending);
        assertFalse(paused.hasReady);
        assertEquals("QUEUED", queue.recentHistory(1).get(0).status);
    }

    @Test
    public void decodedSmsThroughQueueToRecipientReceiptsIgnoresLateAndEarlyReplays() {
        configure(false, AppConfig.STRATEGY_PRIMARY_ONLY);
        RuleConfig.save(context, new RuleConfig(RuleConfig.MODE_ALL, "", "", "", "", "",
                false, -1, false, 0, 0, 127, RuleConfig.CONTENT_METADATA));
        long timestamp = System.currentTimeMillis();
        List<String> calls = new ArrayList<>();
        ForwardProcessor.Sender sender = (profile, row) -> {
            assertFalse(row.body.contains("fixture-"));
            calls.add(row.id);
        };
        for (String original : Arrays.asList("fixture-a", "fixture-a", "fixture-b")) {
            SmsReceiver.receive(context, timestamp, android.os.SystemClock.elapsedRealtime(),
                    () -> new SmsReception.Incoming("fixture", original, timestamp, 0), () -> queue);
        }
        assertEquals(2, queue.count());
        process(1, sender);
        process(1, sender);
        RuleConfig.save(context, new RuleConfig(RuleConfig.MODE_ALL, "", "", "", "", "",
                false, -1, false, 0, 0, 127, RuleConfig.CONTENT_FULL));
        SmsReceiver.receive(context, timestamp + 1_000L, android.os.SystemClock.elapsedRealtime(),
                () -> new SmsReception.Incoming("fixture", "fixture-a", timestamp, -1), () -> queue);
        process(1, sender);
        assertEquals(2, calls.size());
        assertEquals(2, new HashSet<>(calls).size());
        assertEquals(0, queue.count());
        assertEquals(2, queue.historyPage(2, 10, 0).size());
        assertEquals(2, queue.successfulDeliveryCount(0L, Long.MAX_VALUE, QueueItem.KIND_SMS));
        assertEquals(0L, progressRows());
    }

    private void expireDeadline() {
        queue.getWritableDatabase().execSQL(
                "UPDATE pending_messages SET lease_until = 0, next_attempt_at = 0");
    }

    private long progressRows() {
        return DatabaseUtils.longForQuery(queue.getReadableDatabase(),
                "SELECT COUNT(*) FROM smtp_progress", null);
    }

    private static SendFailedException partialFailure() throws MessagingException {
        return new SendFailedException("synthetic-private", null,
                new Address[]{new InternetAddress("one@example.invalid")}, null,
                new Address[]{new InternetAddress("two@example.invalid")});
    }

    private static MessagingException timeout() {
        return new MessagingException("synthetic-private", new SocketTimeoutException());
    }

    private void configure(boolean backup, String strategy) {
        configure(backup, strategy, "to@example.invalid", "to@example.invalid");
    }

    private void configure(boolean backup, String strategy, String primaryRecipients, String backupRecipients) {
        AppConfig.save(context,
                "primary.invalid", 465, AppConfig.SECURITY_SSL_TLS, "synthetic",
                UUID.randomUUID().toString(), "from@example.invalid", primaryRecipients,
                backup, "backup.invalid", 465, AppConfig.SECURITY_SSL_TLS, "synthetic",
                UUID.randomUUID().toString(), "from@example.invalid", backupRecipients,
                strategy, "", true, true, true);
    }

    private ForwardProcessor.ProcessResult process(int limit, ForwardProcessor.Sender sender) {
        return ForwardProcessor.processReady(context, queue, limit, true, sender);
    }
}
