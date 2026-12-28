package com.server.smsforwarder;

import static org.junit.Assert.*;

import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Uses only an isolated SQLite database. No phone data, network, or SMTP service. */
public final class DeliveryQueueAndroidTest {
    private QueueDatabase queue;
    private SQLiteDatabase db;
    private long now;

    @Before public void setup() {
        queue = new QueueDatabase(InstrumentationRegistry.getInstrumentation().getTargetContext(), null);
        db = queue.getWritableDatabase();
        now = System.currentTimeMillis();
    }

    @After public void close() {
        queue.close();
    }

    private QueueDatabase.EnqueueResult incoming(String text, String display, int slot,
            long smsTime, long seen, boolean missing) {
        return queue.enqueueIncomingSms("fixture", display, text, "", smsTime, seen, slot, 0, missing);
    }

    private void enqueue(int i) {
        assertEquals(QueueDatabase.EnqueueResult.INSERTED,
                queue.enqueueSms("fixture", "message-" + i, now + i, 0));
    }

    private QueueItem claim() {
        return queue.claimReady(System.currentTimeMillis() + 1_000L, 1, true).get(0);
    }

    @Test public void replayIsSuppressedBeforeAndAfterSuccessAcrossHistoryClear() {
        enqueue(1);
        assertEquals(QueueDatabase.EnqueueResult.DUPLICATE,
                queue.enqueueSms("fixture", "message-1", now + 1, 0));
        QueueItem first = claim();
        queue.markDelivered(first, 1);
        queue.completeAcceptedDelivery(first, 0, "synthetic", now);
        queue.recordFiltered(first.id, now, "fixture", "changed", 0, "synthetic");
        HistoryItem success = queue.recentHistory(1).get(0);
        assertEquals("SUCCESS", success.status);
        assertEquals(QueueDatabase.EnqueueResult.DUPLICATE,
                queue.enqueueSms("fixture", "message-1", now + 1, 0));
        assertTrue(queue.requeue(success));
        QueueItem manual = claim();
        assertEquals(0, manual.localReceivedAt);
        queue.completeAcceptedDelivery(manual, 0, "synthetic", now);
        queue.clearHistory();
        assertEquals(QueueDatabase.EnqueueResult.DUPLICATE,
                queue.enqueueSms("fixture", "message-1", now + 1, 0));
        assertEquals(0, queue.count());
        db.execSQL("UPDATE sms_events SET completed_at=?", new Object[]{now - SmsReplayGuard.RETENTION_MS - 1});
        enqueue(1);
    }

    @Test public void originalIdentitySurvivesRedactionAndSlotChanges() {
        assertEquals(QueueDatabase.EnqueueResult.INSERTED, incoming("a","hidden",0,now,now,false));
        assertEquals(QueueDatabase.EnqueueResult.INSERTED, incoming("b","hidden",0,now,now,false));
        assertEquals(QueueDatabase.EnqueueResult.DUPLICATE, incoming("a","a",0,now,now,false));
        assertEquals(QueueDatabase.EnqueueResult.DUPLICATE, incoming("a","a",-1,now,now,false));
        assertEquals(QueueDatabase.EnqueueResult.INSERTED, incoming("a","hidden",1,now,now,false));
        assertEquals(QueueDatabase.EnqueueResult.INSERTED, incoming("a","hidden",0,now+1,now,false));
        assertEquals(4, queue.count());
        for (HistoryItem item : queue.recentHistory(10)) assertEquals("hidden", item.body);
    }

    @Test public void missingTimestampFallbackIsShortAndDoesNotMergeKnownSlots() {
        assertEquals(QueueDatabase.EnqueueResult.INSERTED, incoming("a","a",0,now,now,true));
        assertEquals(QueueDatabase.EnqueueResult.DUPLICATE, incoming("a","a",0,now+1000,now+1000,true));
        assertEquals(QueueDatabase.EnqueueResult.INSERTED, incoming("a","a",1,now+1000,now+1000,true));
        assertEquals(QueueDatabase.EnqueueResult.INSERTED, incoming("a","a",0,now+6000,now+6000,true));
    }

    @Test public void failedHistoryWriteDoesNotLoseMessageAndIsRepaired() {
        db.execSQL("CREATE TEMP TRIGGER fail_history BEFORE INSERT ON message_history "
                + "BEGIN SELECT RAISE(ABORT,'synthetic'); END");
        enqueue(1);
        assertEquals(1, queue.count());
        assertTrue(queue.recentHistory(1).isEmpty());
        db.execSQL("DROP TRIGGER fail_history");
        QueueItem item = claim();
        assertEquals(item.id, queue.recentHistory(1).get(0).id);
        assertEquals("SENDING", queue.recentHistory(1).get(0).status);
        queue.clearHistory();
        queue.markRetry(item, 1, now, "synthetic");
        assertTrue(queue.recentHistory(1).isEmpty());
        assertEquals(1, queue.count());
    }

    @Test public void failedInsertDoesNotPoisonDedupIndex() {
        db.execSQL("CREATE TEMP TRIGGER fail_pending BEFORE INSERT ON pending_messages "
                + "BEGIN SELECT RAISE(ABORT,'synthetic'); END");
        try {
            enqueue(1);
            fail("injection did not fire");
        } catch (SQLiteException expected) {
            assertEquals(0, queue.count());
            assertEquals(0, DatabaseUtils.queryNumEntries(db, "sms_events"));
        }
        db.execSQL("DROP TRIGGER fail_pending");
        enqueue(1);
    }

    @Test public void staleOwnerCannotReleaseOverwriteOrFinalizeNewClaim() {
        enqueue(1);
        QueueItem a = claim();
        QueueItem b = queue.claimReady(queue.earliestRunnableAt()+1, 1, true).get(0);
        assertNotEquals(a.leaseToken, b.leaseToken);
        assertFalse(queue.renewLease(a));
        assertTrue(queue.renewLease(b));
        assertThrows(IllegalStateException.class, () -> queue.markRetry(a, 1, now, "late"));
        assertThrows(IllegalStateException.class, () -> queue.markDelivered(a, 1));
        assertThrows(IllegalStateException.class, () -> queue.completeAcceptedDelivery(a, 1, "late", now));
        assertFalse(queue.hasReady(System.currentTimeMillis()));
        assertEquals(1, queue.count());
        queue.markDelivered(b, 1);
        queue.completeAcceptedDelivery(b, 0, "synthetic", now);
        assertEquals(0, queue.count());
    }

    @Test public void uncertainDelayIsNotChangedByRetryButtons() {
        enqueue(1);
        QueueItem item = claim();
        long due = now + 300_000L;
        queue.markUncertain(item, 1, due, "synthetic");
        assertEquals(0, queue.forceReadyNow(now + 1));
        assertFalse(queue.forceReadyNow(item.id, now + 1));
        assertEquals(due, queue.earliestRunnableAt());
        assertEquals(1, queue.historyPage(4,10,0).size());
        assertEquals("UNKNOWN", queue.historyPage(1,10,0).get(0).status);
        assertFalse(queue.hasReady(due - 1));
        assertTrue(queue.hasReady(due));
    }

    @Test public void newestEventGetsATurnWithoutStarvingOldest() {
        for (int i=1; i<=41; i++) enqueue(i);
        boolean oldest = false;
        boolean newest = false;
        for (int i=0; i<6; i++) {
            QueueItem item = claim();
            oldest |= item.body.equals("message-1");
            newest |= item.body.equals("message-41");
            queue.completeAcceptedDelivery(item, 0, "synthetic", now);
        }
        assertTrue(oldest);
        assertTrue(newest);
    }

    @Test public void capacityReserveIsFiniteAndOverflowIsNotAFilter() {
        // Populate an otherwise normal backlog without 500 trips through Android Keystore.
        db.beginTransaction();
        try {
            for (int n=1; n<=500; n++) {
                db.execSQL("INSERT INTO pending_messages(id,kind,received_at,sender_encrypted,"
                        + "body_encrypted,sim_slot,next_attempt_at,created_at) "
                        + "VALUES(?,'sms',1,'','',0,0,1)", new Object[]{"batch-"+n});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        assertTrue(queue.shouldWarnCapacity());
        enqueue(501);
        for (int n=502; n<=550; n++) {
            db.execSQL("INSERT INTO pending_messages(id,kind,received_at,sender_encrypted,"
                    + "body_encrypted,sim_slot,next_attempt_at,created_at) "
                    + "VALUES(?,'sms',1,'','',0,0,1)", new Object[]{"batch-"+n});
        }
        assertEquals(QueueDatabase.EnqueueResult.CAPACITY_REACHED,
                queue.enqueueSms("fixture", "overflow", now, 0));
        queue.recordOverflow("test-overflow", now, now, "fixture", 0);
        assertEquals(0, queue.filteredCount());
        assertEquals("OVERFLOW", queue.historyPage(4,10,0).get(0).status);
    }

    @Test public void clearingQueueCancelsVisibleHistoryAndDropsOnlyPendingEvidence() {
        enqueue(1);
        queue.clear();
        assertTrue(queue.historyPage(1,10,0).isEmpty());
        assertEquals("CANCELLED", queue.historyPage(4,10,0).get(0).status);
        enqueue(1);
    }

    @Test public void wallClockCorrectionPreservesRemainingWait() {
        enqueue(1);
        QueueItem item = claim();
        queue.markRetry(item, 1, now + 60_000, "synthetic");
        db.execSQL("UPDATE queue_clock SET wall=?, elapsed=1000", new Object[]{now});
        QueueClock.reconcile(db, now - 3_600_000 + 10_000, 11_000L);
        assertTrue(queue.hasReady(now - 3_600_000 + 60_000));
        assertFalse(queue.hasReady(now - 3_600_000 + 59_999));
    }

    @Test public void rebootDoesNotPostponeAnOverdueRetryWhenUptimeIsGreater() {
        enqueue(1);
        queue.markRetry(claim(), 1, now + 60_000, "synthetic");
        db.execSQL("UPDATE queue_clock SET wall=?, elapsed=1000, boot=41", new Object[]{now});
        QueueClock.reconcile(db, now + 3_600_000, 11_000L, 42);
        assertTrue(queue.hasReady(now + 3_600_000));
    }

    @Test public void lateReopenWithoutEitherBootReadingKeepsExpiredDeadlines() {
        long hour = 3_600_000L;
        enqueue(1);
        for (int[] boots : new int[][]{{-1,-1}, {41,-1}, {-1,42}}) {
            // A day-old anchor, a reboot and a late launch. Uptime alone looks increasing.
            db.execSQL("UPDATE queue_clock SET wall=?,elapsed=?,boot=?",
                    new Object[]{now - 26 * hour, hour, boots[0]});
            db.execSQL("UPDATE pending_messages SET next_attempt_at=?,lease_until=?",
                    new Object[]{now - 2 * hour, now - hour});
            QueueClock.reconcile(db, now, 2 * hour, boots[1]);
            assertTrue(queue.hasReady(now));
            assertEquals(now - 2 * hour, DatabaseUtils.longForQuery(db,
                    "SELECT next_attempt_at FROM pending_messages", null));
            assertEquals(now - hour, DatabaseUtils.longForQuery(db,
                    "SELECT lease_until FROM pending_messages", null));
            // A subsequent live reconciliation must not apply the skipped shift.
            QueueClock.reconcile(db, now + 1000, 2 * hour + 1000);
            assertTrue(queue.hasReady(now));
        }
    }

    @Test public void reopeningRefreshesAnUnavailableCounterEvenWithoutClockSkew() {
        db.execSQL("UPDATE queue_clock SET wall=?, elapsed=1000, boot=41", new Object[]{now});
        QueueClock.reconcile(db, now + 1000, 2000, -1);
        assertEquals(-1, DatabaseUtils.longForQuery(db, "SELECT boot FROM queue_clock", null));
        assertEquals(now + 1000, DatabaseUtils.longForQuery(db, "SELECT wall FROM queue_clock", null));
    }

    @Test public void verifiedForwardCorrectionPreservesRemainingBackoff() {
        enqueue(1);
        queue.markRetry(claim(), 1, now + 60_000, "synthetic");
        db.execSQL("UPDATE queue_clock SET wall=?, elapsed=1000, boot=41", new Object[]{now});
        QueueClock.reconcile(db, now + 3_610_000, 11_000L, 41);
        assertFalse(queue.hasReady(now + 3_659_999));
        assertTrue(queue.hasReady(now + 3_660_000));
    }

    @Test public void replayProtectionSurvivesBackwardClockAdjustment() {
        enqueue(1);
        QueueItem item = claim();
        queue.completeAcceptedDelivery(item, 0, "synthetic", now);
        db.execSQL("UPDATE queue_clock SET wall=?, elapsed=1000", new Object[]{now});
        QueueClock.reconcile(db, now - 3_600_000, 1000L);
        SmsReplayGuard.Event same = new SmsReplayGuard.Event(
                "fixture","message-1",now+1,now,0,false);
        assertTrue(same.isReplay(db, now - 3_600_000 + 10_000));
        assertEquals(now, queue.recentHistory(1).get(0).succeededAt);
    }

    @Test public void upgradeFromV9PreservesQueuedRowsAndSeedsRecentSuccesses() {
        try (SQLiteDatabase old = SQLiteDatabase.create(null)) {
            old.execSQL("CREATE TABLE pending_messages(id TEXT PRIMARY KEY,body_encrypted TEXT)");
            old.execSQL("INSERT INTO pending_messages VALUES('pending','fixture')");
            old.execSQL("CREATE TABLE message_history(id TEXT PRIMARY KEY,kind TEXT,"
                    + "status TEXT,succeeded_at INTEGER)");
            old.execSQL("INSERT INTO message_history VALUES('previous','sms','SUCCESS',?)", new Object[]{now});
            queue.onUpgrade(old, 9, 10);
            assertEquals("fixture", DatabaseUtils.stringForQuery(old,
                    "SELECT body_encrypted FROM pending_messages WHERE lease_token='' AND uncertain=0",null));
            assertEquals("previous", DatabaseUtils.stringForQuery(old,"SELECT id FROM sms_events",null));
            assertEquals(0, DatabaseUtils.queryNumEntries(old, "smtp_progress"));
        }
    }
}
