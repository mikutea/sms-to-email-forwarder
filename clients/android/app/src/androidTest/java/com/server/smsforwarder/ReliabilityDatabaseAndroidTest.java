package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ReliabilityDatabaseAndroidTest {
    private static final long DAY = 86_400_000L;
    private static final String DAMAGED = "AA==";
    private QueueDatabase queue;
    private SQLiteDatabase db;

    @Before
    public void setUp() {
        queue = new QueueDatabase(
                InstrumentationRegistry.getInstrumentation().getTargetContext(), null);
        db = queue.getWritableDatabase();
    }

    @After
    public void tearDown() {
        queue.close();
    }

    @Test
    public void freshSmsOvertakesDueRetryButCannotStarveIt() {
        long start = System.currentTimeMillis();
        enqueue(1, start - DAY);
        QueueItem retry = queue.claimReady(System.currentTimeMillis(), 1).get(0);
        queue.markRetry(retry.id, 1, start);
        for (int n = 2; n <= 5; n++) {
            enqueue(n, start + n);
        }
        long now = System.currentTimeMillis();
        for (int n = 2; n <= 4; n++) {
            QueueItem item = queue.claimReady(now, 1, true).get(0);
            assertEquals("虚构正文" + n, item.body);
            assertEquals(0, item.attempts);
        }
        assertEquals(retry.id, queue.claimReady(now, 1, true).get(0).id);
        assertEquals("虚构正文5", queue.claimReady(now, 1, true).get(0).body);
        assertFalse(queue.hasReady(now));
    }

    @Test
    public void authenticationDeferralWithoutAnAttemptStillYieldsToNewSms() {
        long now = System.currentTimeMillis();
        enqueue(1, now - DAY);
        QueueItem deferred = queue.claimReady(System.currentTimeMillis(), 1).get(0);
        queue.markRetry(deferred.id, 0, now, "虚构认证暂停");
        assertEquals(0L, historyWithId(deferred.id).lastAttemptAt);
        queue.clearHistory();
        enqueue(2, now);
        long readyAt = System.currentTimeMillis();
        assertEquals("虚构正文2", queue.claimReady(readyAt, 1, true).get(0).body);
        assertEquals(deferred.id, queue.claimReady(readyAt, 1, true).get(0).id);
    }

    @Test
    public void badCiphertextIsRetainedAndAHealthyRowCanUseTheSameClaim() {
        long local = System.currentTimeMillis();
        enqueue(1, local - 5_000L);
        String id = queue.recentHistory(1).get(0).id;
        String original = pendingBody(id);
        db.execSQL("UPDATE pending_messages SET body_encrypted = ? WHERE id = ?",
                new Object[]{DAMAGED, id});
        enqueue(2, local);
        long now = System.currentTimeMillis();

        QueueItem healthy = queue.claimReady(now, 1, true).get(0);
        assertEquals("虚构正文2", healthy.body);
        queue.remove(healthy.id);
        assertEquals(1, queue.quarantinedCount());
        assertEquals(1, queue.count());
        assertFalse(queue.hasReady(now));
        assertEquals(now + 3_600_000L, queue.earliestRunnableAt());
        assertEquals(DAMAGED, pendingBody(id));
        HistoryItem isolated = historyWithId(id);
        assertEquals("RETRY_WAIT", isolated.status);
        assertEquals(0, isolated.attempts);
        assertFalse(isolated.detail.contains(DAMAGED));
        assertFalse(isolated.detail.contains("虚构正文"));

        // Retrying unchanged ciphertext must back off again and never send an empty substitute.
        assertTrue(queue.claimReady(now + 3_600_000L, 1).isEmpty());
        assertFalse(queue.hasReady(now + 3_600_000L));
        db.execSQL("UPDATE pending_messages SET body_encrypted = ? WHERE id = ?",
                new Object[]{original, id});
        assertTrue(queue.forceReadyNow(id, now));
        QueueItem recovered = queue.claimReady(now, 1).get(0);
        assertEquals("虚构正文1", recovered.body);
        assertEquals(0, queue.quarantinedCount());
    }

    @Test
    public void longRunOfBadRecordsYieldsAndLeavesRunnableWork() {
        for (int index = 0; index < 5; index++) {
            db.execSQL("INSERT INTO pending_messages "
                    + "(id, kind, received_at, sender_encrypted, body_encrypted, sim_slot, "
                    + "next_attempt_at, created_at) VALUES (?, 'sms', 1, '', ?, 0, 1, 1)",
                    new Object[]{"damaged-" + index, DAMAGED});
        }
        enqueue(6, System.currentTimeMillis());
        long now = System.currentTimeMillis();
        assertTrue(queue.claimReady(now, 1, true).isEmpty());
        assertEquals(4, queue.quarantinedCount());
        assertTrue(queue.hasReady(now));
        assertEquals("虚构正文6", queue.claimReady(now, 1, true).get(0).body);
        assertEquals(5, queue.quarantinedCount());
        assertFalse(queue.hasReady(now));
    }

    @Test
    public void databaseWriteFailureRollsBackInsteadOfQuarantiningAHealthyRow() {
        enqueue(1, System.currentTimeMillis());
        db.execSQL("CREATE TEMP TRIGGER reject_updates BEFORE UPDATE ON pending_messages "
                + "BEGIN SELECT RAISE(ABORT, 'synthetic write failure'); END");
        try {
            queue.claimReady(System.currentTimeMillis(), 1, true);
            fail("SQLite failure must reach the worker");
        } catch (SQLiteException expected) {
            assertEquals(0, queue.quarantinedCount());
            assertTrue(queue.hasReady(System.currentTimeMillis()));
            assertEquals("QUEUED", queue.recentHistory(1).get(0).status);
        }
    }

    @Test
    public void unreadableHistoryRowDoesNotLeakPartialContentOrPermitPlaceholderResend() {
        enqueue(1, System.currentTimeMillis());
        QueueItem item = queue.claimReady(System.currentTimeMillis(), 1).get(0);
        queue.completeAcceptedDelivery(item.id, 0, "虚构成功", System.currentTimeMillis());
        db.execSQL("UPDATE message_history SET sender_encrypted = ? WHERE id = ?",
                new Object[]{DAMAGED, item.id});
        enqueue(2, System.currentTimeMillis());
        assertEquals(2, queue.historyPage(0, 10, 0).size());
        HistoryItem unreadable = queue.historyPage(2, 10, 0).get(0);
        assertFalse(unreadable.contentAvailable);
        assertFalse(unreadable.sender.contains(DAMAGED));
        assertFalse(unreadable.body.contains("虚构正文"));
        assertFalse(queue.requeue(unreadable));
        assertEquals(1, queue.count());
        assertTrue(queue.historyPage(1, 10, 0).get(0).contentAvailable);
    }

    @Test
    public void recordsIndependentTimesAcrossChannelRetriesAndExplicitResend() {
        long local = System.currentTimeMillis() - 30_000L;
        long beforeInsert = System.currentTimeMillis();
        enqueue(1, local);
        long now = System.currentTimeMillis();
        QueueItem item = queue.claimReady(now, 1).get(0);
        HistoryItem queued = historyWithId(item.id);
        assertEquals(1L, queued.receivedAt);
        assertEquals(local, queued.localReceivedAt);
        assertEquals(local, queue.oldestPendingSmsAt());
        assertTrue(queued.enqueuedAt >= beforeInsert && queued.enqueuedAt <= now);
        assertEquals(0L, queued.lastAttemptAt);
        assertEquals(0L, queued.succeededAt);
        queue.markAttemptStarted(item.id, now + 5L);
        long accepted = now + 10L;
        queue.markDelivered(item.id, 1, accepted);
        queue.markRetry(item.id, 1, now + 20L);
        HistoryItem retry = historyWithId(item.id);
        assertEquals(now + 5L, retry.lastAttemptAt);
        assertEquals(accepted, retry.succeededAt);
        assertEquals(item.id, queue.claimReady(now + 20L, 1).get(0).id);
        queue.markAttemptStarted(item.id, now + 25L);
        queue.markDelivered(item.id, 3, now + DAY);
        queue.completeAcceptedDelivery(item.id, 1, "虚构成功", now + DAY);
        queue.updateReadReceiptOutcome(item.id, "虚构联动结果");
        HistoryItem success = historyWithId(item.id);
        assertEquals(QueueItem.KIND_SMS, success.kind);
        assertEquals(queued.enqueuedAt, success.enqueuedAt);
        assertEquals(now + 25L, success.lastAttemptAt);
        assertEquals(accepted, success.succeededAt);
        assertEquals(0L, queue.oldestPendingSmsAt());

        assertTrue(queue.requeue(success));
        HistoryItem resend = historyWithId(item.id);
        assertEquals(1L, resend.receivedAt);
        assertEquals(0L, resend.localReceivedAt);
        assertEquals(0L, resend.lastAttemptAt);
        assertEquals(0L, resend.succeededAt);
        assertEquals(resend.enqueuedAt, queue.oldestPendingSmsAt());
        assertEquals(0L, queue.claimReady(System.currentTimeMillis(), 1).get(0).localReceivedAt);
    }

    @Test
    public void sameMinuteCountsRemainTypedAndFinalizationIsIdempotent() {
        long start = 1_800_000_000_000L;
        long end = start + DAY;
        enqueue(1, System.currentTimeMillis());
        enqueue(2, System.currentTimeMillis());
        assertTrue(queue.enqueueStatus(QueueItem.KIND_HEARTBEAT, "虚构心跳", "状态"));
        assertTrue(queue.enqueueStatus(QueueItem.KIND_ALERT, "虚构提醒", "状态"));
        assertTrue(queue.enqueueTest());
        List<QueueItem> items = queue.claimReady(System.currentTimeMillis(), 5);
        assertEquals(5, items.size());
        for (QueueItem item : items) {
            queue.markDelivered(item.id, 1, end - 1L);
            queue.completeAcceptedDelivery(item.id, 0, "虚构成功", end);
            queue.completeAcceptedDelivery(item.id, 0, "重复终态", end);
            HistoryItem history = historyWithId(item.id);
            assertEquals(item.kind, history.kind);
            if (!QueueItem.KIND_SMS.equals(item.kind)) {
                assertFalse(queue.requeue(history));
            }
        }
        assertEquals(5L, queue.successfulDeliveryCount(start, end));
        assertEquals(2L, queue.successfulDeliveryCount(start, end, QueueItem.KIND_SMS));
        assertEquals(1L, queue.successfulDeliveryCount(start, end, QueueItem.KIND_HEARTBEAT));
        assertEquals(1L, queue.successfulDeliveryCount(start, end, QueueItem.KIND_ALERT));
        assertEquals(1L, queue.successfulDeliveryCount(start, end, QueueItem.KIND_TEST));
        assertEquals(0L, queue.successfulDeliveryCount(start, end, HistoryItem.KIND_UNKNOWN));
        assertEquals(0L, queue.successfulDeliveryCount(end, end + DAY));
        queue.clearHistory();
        assertEquals(0L, queue.successfulDeliveryCount(start, end));
    }

    @Test
    public void filtersBeforePagingAndBreaksTiesBeyondTwoHundredRows() {
        long local = System.currentTimeMillis();
        queue.recordFiltered("filtered", 77L, local, "", "", -1, "虚构过滤");
        enqueue(1, local);
        QueueItem success = queue.claimReady(System.currentTimeMillis(), 1).get(0);
        queue.completeAcceptedDelivery(success.id, 0, "虚构成功", local);
        enqueue(2, local);
        db.beginTransaction();
        try {
            for (int n = 0; n < 210; n++) {
                db.execSQL("INSERT INTO message_history "
                        + "(id, received_at, sender_encrypted, body_encrypted, sim_slot, status, updated_at) "
                        + "VALUES (?, 0, '', '', -1, 'FILTERED', ?)", new Object[]{"tie-" + n, local});
            }
            db.execSQL("UPDATE message_history SET updated_at = ?", new Object[]{local});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        assertEquals(211L, queue.filteredCount());
        assertEquals(1, queue.historyPage(1, 10, 0).size());
        assertEquals(success.id, queue.historyPage(2, 10, 0).get(0).id);
        assertTrue(queue.historyPage(2, 10, 1).isEmpty());
        HistoryItem filtered = queue.historyPage(3, 10, 210).get(0);
        assertEquals("filtered", filtered.id);
        assertEquals(QueueItem.KIND_SMS, filtered.kind);
        assertEquals(77L, filtered.receivedAt);
        assertEquals(local, filtered.localReceivedAt);
        assertEquals(0L, filtered.enqueuedAt);
        Set<String> ids = new HashSet<>();
        for (int offset = 0; offset < 213; offset += 40) {
            for (HistoryItem item : queue.historyPage(0, 40, offset)) {
                assertTrue(ids.add(item.id));
            }
        }
        assertEquals(213, ids.size());
        assertTrue(queue.historyPage(0, 40, 213).isEmpty());
    }

    @Test
    public void v8MigrationPreservesPendingDataAndDoesNotGuessLegacyKindsOrTimes() {
        try (SQLiteDatabase legacy = SQLiteDatabase.create(null)) {
            createLegacyTables(legacy, 8);
            legacy.execSQL("INSERT INTO delivery_success_minutes VALUES (60000, 7)");
            legacy.execSQL("INSERT INTO pending_messages "
                    + "(id, kind, created_at, body_encrypted, smtp_accepted_at) "
                    + "VALUES ('pending', 'sms', 321, 'synthetic-ciphertext', 450)");
            legacy.execSQL("INSERT INTO message_history (id, status, updated_at, succeeded_at) "
                    + "VALUES ('pending', 'RETRY_WAIT', 500, 0), ('old', 'SUCCESS', 600, 400)");
            queue.onUpgrade(legacy, 8, 9);
            assertEquals("synthetic-ciphertext", DatabaseUtils.stringForQuery(legacy,
                    "SELECT body_encrypted FROM pending_messages WHERE id = 'pending'", null));
            assertEquals(450L, DatabaseUtils.longForQuery(legacy,
                    "SELECT smtp_accepted_at FROM pending_messages WHERE id = 'pending'", null));
            try (Cursor rows = legacy.rawQuery("SELECT kind, local_received_at, enqueued_at, "
                    + "last_attempt_at, succeeded_at FROM message_history ORDER BY updated_at", null)) {
                assertTrue(rows.moveToFirst());
                assertEquals(QueueItem.KIND_SMS, rows.getString(0));
                assertEquals(321L, rows.getLong(1));
                assertEquals(0L, rows.getLong(2));
                assertEquals(0L, rows.getLong(3));
                assertTrue(rows.moveToNext());
                assertEquals(HistoryItem.KIND_UNKNOWN, rows.getString(0));
                assertEquals(0L, rows.getLong(1));
                assertEquals(400L, rows.getLong(4));
            }
            legacy.execSQL("INSERT INTO delivery_success_minutes VALUES (60000, 'sms', 1)");
            assertEquals(7L, DatabaseUtils.longForQuery(legacy,
                    "SELECT success_count FROM delivery_success_minutes WHERE kind = 'unknown'", null));
            assertEquals(8L, DatabaseUtils.longForQuery(legacy,
                    "SELECT SUM(success_count) FROM delivery_success_minutes", null));
        }
    }

    @Test
    public void upgradesBeforeV8DoNotTurnDetailUpdatesIntoAcceptanceTimes() {
        try (SQLiteDatabase legacy = SQLiteDatabase.create(null)) {
            createLegacyTables(legacy, 7);
            legacy.execSQL("INSERT INTO message_history (id, status, updated_at) "
                    + "VALUES ('old', 'SUCCESS', 123456)");
            queue.onUpgrade(legacy, 7, 9);
            assertEquals(0L, DatabaseUtils.longForQuery(legacy,
                    "SELECT succeeded_at FROM message_history WHERE id = 'old'", null));
            assertEquals(0L, DatabaseUtils.queryNumEntries(legacy, "delivery_success_minutes"));
        }
        try (SQLiteDatabase legacy = SQLiteDatabase.create(null)) {
            legacy.execSQL("CREATE TABLE pending_messages "
                    + "(id TEXT PRIMARY KEY, kind TEXT, created_at INTEGER)");
            queue.onUpgrade(legacy, 1, 9);
            assertEquals(0L, DatabaseUtils.queryNumEntries(legacy, "message_history"));
            assertEquals(0L, DatabaseUtils.queryNumEntries(legacy, "pending_read_receipts"));
        }
    }

    private static void createLegacyTables(SQLiteDatabase legacy, int version) {
        legacy.execSQL("CREATE TABLE pending_messages (id TEXT PRIMARY KEY, kind TEXT, "
                + "created_at INTEGER, body_encrypted TEXT"
                + (version == 8 ? ", smtp_accepted_at INTEGER" : "") + ")");
        legacy.execSQL("CREATE TABLE pending_read_receipts (id TEXT PRIMARY KEY, received_at INTEGER)");
        legacy.execSQL("CREATE TABLE message_history (id TEXT PRIMARY KEY, status TEXT, updated_at INTEGER"
                + (version == 8 ? ", succeeded_at INTEGER" : "") + ")");
        if (version == 8) {
            legacy.execSQL("CREATE TABLE delivery_success_minutes "
                    + "(bucket_start INTEGER PRIMARY KEY, success_count INTEGER NOT NULL)");
        }
    }

    private void enqueue(int number, long localReceivedAt) {
        assertEquals(QueueDatabase.EnqueueResult.INSERTED,
                queue.enqueueSms("虚构发送方", "虚构正文" + number, "", number, localReceivedAt, 0));
    }

    private String pendingBody(String id) {
        return DatabaseUtils.stringForQuery(db,
                "SELECT body_encrypted FROM pending_messages WHERE id = ?", new String[]{id});
    }

    private HistoryItem historyWithId(String id) {
        for (HistoryItem item : queue.recentHistory(10)) {
            if (id.equals(item.id)) {
                return item;
            }
        }
        throw new AssertionError("Missing synthetic history");
    }
}
