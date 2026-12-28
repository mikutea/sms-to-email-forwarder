package com.server.smsforwarder;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.nio.BufferUnderflowException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.crypto.BadPaddingException;
import javax.crypto.IllegalBlockSizeException;

final class QueueDatabase extends SQLiteOpenHelper {
    private static final String DATABASE_NAME = "forward_queue.db";
    private static final int DATABASE_VERSION = 10;
    private static final long CLAIM_LEASE_MS = 5L * 60L * 1000L;
    private static final long QUARANTINE_RECHECK_MS = 60L * 60L * 1000L;
    private static final int MAX_BAD_ROWS_PER_CLAIM = 4;
    private static final int MAX_RETRY_BYPASSES = 3;
    private static final String READY = "next_attempt_at <= ? AND lease_until <= ?";
    // An authentication cooldown can defer delivery before an SMTP attempt was made.
    // Preserve that distinction even when the user clears the separate history table.
    private static final String RETRY = "(attempts > 0 OR delivered_mask <> 0 "
            + "OR quarantined <> 0 OR lease_until > 0 OR deferred <> 0)";
    private static final int MAX_SMS_ROWS = 500;
    private static final int EXTRA_SMS_ROWS = 50;
    private static final int MAX_NON_SMS_ROWS = 50;
    private static final int MAX_PENDING_ROWS = MAX_SMS_ROWS + MAX_NON_SMS_ROWS;
    private static final int MAX_READ_RECEIPTS = 50;
    private static final int MAX_HISTORY_ROWS = MAX_PENDING_ROWS + EXTRA_SMS_ROWS + MAX_READ_RECEIPTS;
    private static final long MAX_PENDING_CIPHERTEXT_CHARS = 8L * 1024L * 1024L;
    private static final long SUCCESS_STATS_RETENTION_MS = 8L * 24L * 60L * 60L * 1000L;
    private static volatile QueueDatabase instance;
    private final Context applicationContext;

    enum EnqueueResult {
        INSERTED,
        DUPLICATE,
        CAPACITY_REACHED
    }

    static QueueDatabase get(Context context) {
        if (instance == null) {
            synchronized (QueueDatabase.class) {
                if (instance == null) {
                    instance = new QueueDatabase(context.getApplicationContext(), DATABASE_NAME);
                }
            }
        }
        return instance;
    }

    // Tests pass null to keep synthetic queues in an isolated, in-memory database.
    QueueDatabase(Context context, String name) {
        super(context, name, null, DATABASE_VERSION);
        applicationContext = context.getApplicationContext();
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        if (!db.isReadOnly()) QueueClock.open(db, applicationContext);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE pending_messages ("
                + "id TEXT PRIMARY KEY,"
                + "kind TEXT NOT NULL,"
                + "received_at INTEGER NOT NULL,"
                + "sender_encrypted TEXT NOT NULL,"
                + "body_encrypted TEXT NOT NULL,"
                + "match_clue_encrypted TEXT NOT NULL DEFAULT '',"
                + "sim_slot INTEGER NOT NULL,"
                + "attempts INTEGER NOT NULL DEFAULT 0,"
                + "next_attempt_at INTEGER NOT NULL,"
                + "lease_until INTEGER NOT NULL DEFAULT 0,"
                + "delivered_mask INTEGER NOT NULL DEFAULT 0,"
                + "read_link_generation INTEGER NOT NULL DEFAULT 0,"
                + "smtp_accepted_at INTEGER NOT NULL DEFAULT 0,"
                + "enqueued_at INTEGER NOT NULL DEFAULT 0,"
                + "quarantined INTEGER NOT NULL DEFAULT 0,"
                + "deferred INTEGER NOT NULL DEFAULT 0,"
                + "retry_bypasses INTEGER NOT NULL DEFAULT 0,"
                + "created_at INTEGER NOT NULL"
                + ")");
        db.execSQL("CREATE INDEX pending_messages_next_idx "
                + "ON pending_messages(next_attempt_at, created_at)");
        createHistoryTable(db);
        createSuccessStatsTable(db);
        createReadReceiptTable(db);
        createReliabilityTables(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE pending_messages ADD COLUMN lease_until INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE pending_messages ADD COLUMN delivered_mask INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 4) {
            createHistoryTable(db);
        }
        if (oldVersion < 5) {
            createReadReceiptTable(db);
        }
        if (oldVersion < 6) {
            db.execSQL(
                    "ALTER TABLE pending_messages "
                            + "ADD COLUMN match_clue_encrypted TEXT NOT NULL DEFAULT ''");
            if (oldVersion >= 5) {
                db.execSQL(
                        "ALTER TABLE pending_read_receipts "
                                + "ADD COLUMN match_clue_encrypted TEXT NOT NULL DEFAULT ''");
            }
            coalescePendingHeartbeats(db);
        }
        if (oldVersion < 7) {
            trimPendingNonSms(db);
            db.execSQL(
                    "ALTER TABLE pending_messages "
                            + "ADD COLUMN read_link_generation INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 8) {
            db.execSQL(
                    "ALTER TABLE pending_messages "
                            + "ADD COLUMN smtp_accepted_at INTEGER NOT NULL DEFAULT 0");
            if (oldVersion >= 4) {
                db.execSQL(
                        "ALTER TABLE message_history "
                                + "ADD COLUMN succeeded_at INTEGER NOT NULL DEFAULT 0");
            }
            // Before v8 a later read-receipt update could overwrite the only timestamp.
            // Keep those successes in history without inventing an SMTP acceptance time.
            createHistorySuccessIndex(db);
        }
        if (oldVersion < 9) {
            db.execSQL("ALTER TABLE pending_messages ADD COLUMN enqueued_at INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE pending_messages ADD COLUMN quarantined INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE pending_messages ADD COLUMN deferred INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE pending_messages ADD COLUMN retry_bypasses INTEGER NOT NULL DEFAULT 0");
            if (oldVersion >= 4) {
                // Earlier databases created the current history table above.
                db.execSQL("ALTER TABLE message_history ADD COLUMN kind TEXT NOT NULL DEFAULT 'unknown'");
                db.execSQL("ALTER TABLE message_history ADD COLUMN local_received_at INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE message_history ADD COLUMN enqueued_at INTEGER NOT NULL DEFAULT 0");
                db.execSQL("ALTER TABLE message_history ADD COLUMN last_attempt_at INTEGER NOT NULL DEFAULT 0");
            }
            // A retained queue row identifies its kind. Sender, SIM slot and ciphertext do
            // not distinguish SMS from device reports once that row has been removed.
            db.execSQL("UPDATE message_history SET kind = 'sms' WHERE status = 'FILTERED' "
                    + "OR id IN (SELECT id FROM pending_read_receipts)");
            db.execSQL("UPDATE message_history SET kind = (SELECT kind FROM pending_messages "
                    + "WHERE id = message_history.id) WHERE id IN (SELECT id FROM pending_messages)");
            if (oldVersion >= 6) {
                db.execSQL("UPDATE message_history SET local_received_at = "
                        + "(SELECT created_at FROM pending_messages WHERE id = message_history.id) "
                        + "WHERE kind = 'sms' AND id IN (SELECT id FROM pending_messages)");
                db.execSQL("UPDATE message_history SET local_received_at = "
                        + "(SELECT received_at FROM pending_read_receipts WHERE id = message_history.id) "
                        + "WHERE local_received_at = 0 AND id IN (SELECT id FROM pending_read_receipts)");
            }
            if (oldVersion == 8) {
                db.execSQL("ALTER TABLE delivery_success_minutes RENAME TO legacy_success_minutes");
            }
            createSuccessStatsTable(db);
            if (oldVersion == 8) {
                // A minute may contain mixed kinds or successes already pruned from history.
                db.execSQL("INSERT INTO delivery_success_minutes (bucket_start, kind, success_count) "
                        + "SELECT bucket_start, 'unknown', success_count FROM legacy_success_minutes");
                db.execSQL("DROP TABLE legacy_success_minutes");
            }
        }
        if (oldVersion < 10 && newVersion >= 10) {
            createReliabilityTables(db);
            SmsReplayGuard.migrate(db, System.currentTimeMillis());
            DeliveryProgress.bindLegacy(db, applicationContext);
        }
    }

    private static void createReliabilityTables(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE pending_messages ADD COLUMN lease_token TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE pending_messages ADD COLUMN uncertain INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE pending_messages ADD COLUMN history_pending INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE message_history ADD COLUMN delivery_detail TEXT NOT NULL DEFAULT ''");
        SmsReplayGuard.create(db);
        QueueClock.create(db);
        DeliveryProgress.create(db);
    }

    synchronized EnqueueResult enqueueSms(String sender, String body, long receivedAt, int simSlot) {
        return enqueueSms(sender, body, "", receivedAt, System.currentTimeMillis(), simSlot, 0L);
    }

    synchronized EnqueueResult enqueueSms(
            String sender,
            String body,
            String bodyMatchClue,
            long receivedAt,
            int simSlot) {
        return enqueueSms(
                sender, body, bodyMatchClue, receivedAt, System.currentTimeMillis(), simSlot, 0L);
    }

    synchronized EnqueueResult enqueueSms(
            String sender,
            String body,
            String bodyMatchClue,
            long receivedAt,
            long localReceivedAt,
            int simSlot) {
        return enqueueSms(
                sender, body, bodyMatchClue, receivedAt, localReceivedAt, simSlot, 0L);
    }

    synchronized EnqueueResult enqueueSms(
            String sender,
            String body,
            String bodyMatchClue,
            long receivedAt,
            long localReceivedAt,
            int simSlot,
            long readLinkGeneration) {
        return enqueueIncomingSms(sender, body, body, bodyMatchClue,
                receivedAt, localReceivedAt, simSlot, readLinkGeneration, false);
    }

    synchronized EnqueueResult enqueueIncomingSms(
            String sender, String transformedBody, String originalBody, String bodyMatchClue,
            long receivedAt, long localReceivedAt, int simSlot, long readLinkGeneration,
            boolean timestampMissing) {
        SmsReplayGuard.Event event = new SmsReplayGuard.Event(
                sender, originalBody, receivedAt, localReceivedAt, simSlot, timestampMissing);
        return insert(event.id, QueueItem.KIND_SMS, sender, transformedBody, bodyMatchClue,
                receivedAt, localReceivedAt, simSlot, readLinkGeneration, event);
    }

    synchronized boolean enqueueTest() {
        long now = System.currentTimeMillis();
        return insert(
                UUID.randomUUID().toString(),
                QueueItem.KIND_TEST,
                "设备自检",
                "如果你收到这封邮件，说明短信转邮箱 App 的 SMTP 配置可以正常发送邮件。",
                "",
                now,
                now,
                -1,
                0L) == EnqueueResult.INSERTED;
    }

    synchronized boolean enqueueStatus(String kind, String title, String body) {
        long now = System.currentTimeMillis();
        if (QueueItem.KIND_HEARTBEAT.equals(kind) && hasPendingKind(getReadableDatabase(), kind)) {
            return refreshPendingHeartbeat(title, body, now);
        }
        return insert(UUID.randomUUID().toString(), kind, title, body, "", now, now, -1, 0L)
                == EnqueueResult.INSERTED;
    }

    private boolean refreshPendingHeartbeat(String title, String body, long now) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try (Cursor cursor = database.query(
                "pending_messages",
                new String[]{"id", "sender_encrypted", "body_encrypted", "match_clue_encrypted"},
                "kind = ? AND lease_until <= ? AND quarantined = 0 AND uncertain = 0",
                new String[]{QueueItem.KIND_HEARTBEAT, Long.toString(now)},
                null,
                null,
                "created_at DESC",
                "1")) {
            if (!cursor.moveToFirst()) {
                return false;
            }

            String id = cursor.getString(0);
            long replacedCiphertextChars = cursor.getString(1).length()
                    + cursor.getString(2).length()
                    + cursor.getString(3).length();
            String safeTitle = title == null ? "未知状态" : title;
            String safeBody = body == null ? "" : body;
            String encryptedTitle = CryptoStore.encrypt(safeTitle);
            String encryptedBody = CryptoStore.encrypt(safeBody);
            String encryptedClue = CryptoStore.encrypt("");
            long replacementCiphertextChars = encryptedTitle.length()
                    + encryptedBody.length()
                    + encryptedClue.length();
            long[] usage = pendingUsage(database);
            long retainedCiphertextChars = Math.max(0L, usage[1] - replacedCiphertextChars);
            if (retainedCiphertextChars
                    > MAX_PENDING_CIPHERTEXT_CHARS - replacementCiphertextChars) {
                return false;
            }

            ContentValues values = new ContentValues();
            values.put("received_at", now);
            values.put("sender_encrypted", encryptedTitle);
            values.put("body_encrypted", encryptedBody);
            values.put("match_clue_encrypted", encryptedClue);
            values.put("sim_slot", -1);
            values.put("attempts", 0);
            long enqueuedAt = System.currentTimeMillis();
            values.put("enqueued_at", enqueuedAt);
            values.put("next_attempt_at", enqueuedAt);
            values.put("deferred", 0);
            values.put("retry_bypasses", 0);
            values.put("lease_until", 0L);
            values.put("lease_token", "");
            values.put("history_pending", 0);
            values.put("delivered_mask", 0);
            values.put("smtp_accepted_at", 0L);
            values.put("created_at", now);
            int updated = database.update(
                    "pending_messages",
                    values,
                    "id = ? AND lease_until <= ?",
                    new String[]{id, Long.toString(now)});
            if (updated != 1) {
                return false;
            }
            upsertHistory(id, now, safeTitle, safeBody, -1, "QUEUED", 0, "等待发送",
                    QueueItem.KIND_HEARTBEAT, 0L, enqueuedAt);
            database.setTransactionSuccessful();
            return true;
        } finally {
            database.endTransaction();
        }
    }

    private EnqueueResult insert(
            String id,
            String kind,
            String sender,
            String body,
            String bodyMatchClue,
            long receivedAt,
            long localReceivedAt,
            int simSlot,
            long readLinkGeneration) {
        return insert(id, kind, sender, body, bodyMatchClue, receivedAt,
                localReceivedAt, simSlot, readLinkGeneration, null);
    }

    private EnqueueResult insert(
            String id, String kind, String sender, String body, String bodyMatchClue,
            long receivedAt, long localReceivedAt, int simSlot, long readLinkGeneration,
            SmsReplayGuard.Event event) {
        SQLiteDatabase database = getWritableDatabase();
        QueueClock.reconcile(database);
        database.beginTransaction();
        try {
            if (containsPending(database, id)
                    || (event != null && event.isReplay(database, System.currentTimeMillis()))) {
                database.setTransactionSuccessful();
                return EnqueueResult.DUPLICATE;
            }

            String encryptedSender = CryptoStore.encrypt(sender == null ? "未知发件人" : sender);
            String encryptedBody = CryptoStore.encrypt(body == null ? "" : body);
            String encryptedMatchClue = CryptoStore.encrypt(
                    bodyMatchClue == null ? "" : bodyMatchClue);
            long[] usage = pendingUsage(database);
            long newCiphertextChars = encryptedSender.length()
                    + encryptedBody.length()
                    + encryptedMatchClue.length();
            // Keep the normal limits for status traffic and explicit resends. Allow only real
            // incoming SMS to use the emergency slots, still subject to the ciphertext budget.
            long extra = event != null ? EXTRA_SMS_ROWS : 0;
            if (wouldExceedCapacity(Math.max(0L, usage[0] - extra), usage[1], newCiphertextChars)
                    || wouldExceedKindCapacity(kind, Math.max(0L, usage[2] - extra), usage[3])) {
                database.setTransactionSuccessful();
                return EnqueueResult.CAPACITY_REACHED;
            }

            ContentValues values = new ContentValues();
            values.put("id", id);
            values.put("kind", kind);
            values.put("received_at", receivedAt);
            values.put("sender_encrypted", encryptedSender);
            values.put("body_encrypted", encryptedBody);
            values.put("match_clue_encrypted", encryptedMatchClue);
            values.put("sim_slot", simSlot);
            values.put("attempts", 0);
            long enqueuedAt = System.currentTimeMillis();
            values.put("enqueued_at", enqueuedAt);
            values.put("next_attempt_at", enqueuedAt);
            values.put("deferred", QueueItem.KIND_SMS.equals(kind) && localReceivedAt <= 0L ? 1 : 0);
            values.put("lease_until", 0L);
            values.put("delivered_mask", 0);
            values.put("read_link_generation", readLinkGeneration);
            values.put("smtp_accepted_at", 0L);
            values.put("created_at", localReceivedAt);
            values.put("history_pending", 1);
            boolean inserted = database.insertWithOnConflict(
                    "pending_messages",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_IGNORE) != -1;
            if (!inserted) {
                if (!containsPending(database, id)) {
                    throw new IllegalStateException("未能保存待发消息");
                }
                database.setTransactionSuccessful();
                return EnqueueResult.DUPLICATE;
            }
            if (event != null) event.remember(database);
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
        // A full history table, interrupted process or transient history failure cannot roll
        // back the only durable copy of the incoming message.
        repairPendingHistory(database);
        return EnqueueResult.INSERTED;
    }

    private static void repairPendingHistory(SQLiteDatabase db) {
        try {
            if (DatabaseUtils.longForQuery(db,
                    "SELECT EXISTS(SELECT 1 FROM pending_messages WHERE history_pending=1)", null) == 0) {
                return;
            }
            db.beginTransaction();
            try {
                db.execSQL("INSERT OR REPLACE INTO message_history "
                        + "(id,kind,received_at,local_received_at,enqueued_at,sender_encrypted,"
                        + "body_encrypted,sim_slot,status,attempts,detail,updated_at) "
                        + "SELECT id,kind,received_at,CASE WHEN kind='sms' THEN created_at ELSE 0 END,"
                        + "enqueued_at,sender_encrypted,body_encrypted,sim_slot,"
                        + "CASE WHEN uncertain=1 THEN 'UNKNOWN' WHEN deferred=1 THEN 'RETRY_WAIT' "
                        + "ELSE 'QUEUED' END,attempts,'等待发送',enqueued_at FROM pending_messages "
                        + "WHERE history_pending=1");
                db.execSQL("UPDATE pending_messages SET history_pending=0 WHERE history_pending=1");
                pruneHistory(db);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (RuntimeException ignored) {
            // The separate, durable flag lets the next claim or history read rebuild this view.
        }
    }

    synchronized List<QueueItem> claimReady(long now, int limit) {
        return claimReady(now, limit, false);
    }

    synchronized List<QueueItem> claimReady(long now, int limit, boolean prioritizeSms) {
        List<QueueItem> items = new ArrayList<>();
        if (limit <= 0) {
            return items;
        }
        int badRows = 0;
        int newSmsClaims = 0;
        SQLiteDatabase database = getWritableDatabase();
        QueueClock.reconcile(database);
        repairPendingHistory(database);
        // A burst of previously offline SMS has not failed yet, so attempts alone cannot
        // identify it as backlog. Keep small bursts FIFO. For a large backlog, offer the
        // newest SMS a turn and promote the oldest bypassed work after three overtakes.
        String priority = prioritizeSms && count() > 8
                ? "WHEN rowid IN (SELECT rowid FROM pending_messages WHERE kind='sms' AND NOT "
                + RETRY + " AND next_attempt_at<=" + now
                + " ORDER BY created_at DESC,rowid DESC LIMIT 1) THEN 1 "
                : "";
        String order = prioritizeSms
                ? "CASE WHEN retry_bypasses >= " + MAX_RETRY_BYPASSES + " THEN 0 "
                + priority
                + "WHEN kind='sms' AND NOT " + RETRY + " THEN 2 "
                + "WHEN kind='sms' THEN 3 ELSE 4 END, next_attempt_at, created_at, rowid"
                : "created_at, rowid";
        database.beginTransaction();
        try (Cursor cursor = database.query(
                "pending_messages",
                new String[]{"id", "kind", "received_at", "sender_encrypted", "body_encrypted",
                        "sim_slot", "attempts", "delivered_mask", "match_clue_encrypted",
                        "created_at", "read_link_generation", "smtp_accepted_at", RETRY},
                READY,
                new String[]{Long.toString(now), Long.toString(now)},
                null,
                null,
                order,
                Integer.toString(Math.min(pendingRowCapacity(), limit) + MAX_BAD_ROWS_PER_CLAIM))) {
            while (items.size() < limit && badRows < MAX_BAD_ROWS_PER_CLAIM && cursor.moveToNext()) {
                String id = cursor.getString(0);
                String sender = decryptField(cursor.getString(3));
                String body = decryptField(cursor.getString(4));
                String clue = decryptField(cursor.getString(8));
                if (sender == null || body == null || clue == null) {
                    quarantine(database, id, now, cursor.getInt(6));
                    badRows++;
                    continue;
                }
                ContentValues claim = new ContentValues();
                String leaseToken = UUID.randomUUID().toString();
                claim.put("lease_token", leaseToken);
                claim.put("lease_until", now + CLAIM_LEASE_MS);
                claim.put("quarantined", 0);
                claim.put("retry_bypasses", 0);
                int updated = database.update(
                        "pending_messages",
                        claim,
                        "id = ? AND lease_until <= ?",
                        new String[]{id, Long.toString(now)});
                if (updated != 1) {
                    continue;
                }
                if (prioritizeSms && QueueItem.KIND_SMS.equals(cursor.getString(1))
                        && cursor.getInt(12) == 0) {
                    newSmsClaims++;
                }
                updateHistory(id, "SENDING", cursor.getInt(6), "正在连接 SMTP");
                items.add(new QueueItem(
                        id,
                        cursor.getString(1),
                        cursor.getLong(2),
                        sender,
                        body,
                        cursor.getInt(5),
                        cursor.getInt(6),
                        cursor.getInt(7),
                        clue,
                        cursor.getLong(9),
                        cursor.getLong(10),
                        cursor.getLong(11), leaseToken));
            }
            if (newSmsClaims > 0) {
                // Do not make a due retry wait for all older, never-attempted rows to drain.
                promoteBypassed(database, RETRY, newSmsClaims, now);
                if (!priority.isEmpty()) {
                    promoteBypassed(database, "kind='sms' AND NOT " + RETRY, newSmsClaims, now);
                }
            }
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
        return items;
    }

    private static void promoteBypassed(SQLiteDatabase db, String condition, int count, long now) {
        db.execSQL("UPDATE pending_messages SET retry_bypasses=retry_bypasses+? "
                + "WHERE id=(SELECT id FROM pending_messages WHERE " + READY + " AND " + condition
                + " ORDER BY next_attempt_at,created_at,rowid LIMIT 1)", new Object[]{count, now, now});
    }

    private static String decryptField(String ciphertext) {
        try {
            return CryptoStore.decrypt(ciphertext);
        } catch (IllegalStateException failure) {
            // CryptoStore wraps both malformed records and service/key failures. Its explicit
            // invalid-format check throws a plain GeneralSecurityException. Propagate provider,
            // key access and I/O failures so WorkManager backs off without quarantining the queue.
            Throwable cause = failure.getCause();
            if (cause instanceof BufferUnderflowException || cause instanceof IllegalArgumentException
                    || cause instanceof BadPaddingException || cause instanceof IllegalBlockSizeException
                    || (cause != null && cause.getClass() == GeneralSecurityException.class)) {
                return null;
            }
            throw failure;
        }
    }

    private static void quarantine(SQLiteDatabase database, String id, long now, int attempts) {
        ContentValues values = new ContentValues();
        values.put("quarantined", 1);
        values.put("retry_bypasses", 0);
        values.put("next_attempt_at", now + QUARANTINE_RECHECK_MS);
        values.put("lease_until", 0L);
        values.put("lease_token", "");
        database.update("pending_messages", values, "id = ?", new String[]{id});
        updateHistoryLocked(database, id, "RETRY_WAIT", attempts,
                "本机密文暂时无法读取，已隔离保留，1 小时后自动重试");
    }

    void requireLease(QueueItem item) {
        if (item.leaseToken.isEmpty() || DatabaseUtils.longForQuery(getReadableDatabase(),
                "SELECT EXISTS(SELECT 1 FROM pending_messages WHERE id=? AND lease_token=?)",
                new String[]{item.id, item.leaseToken}) == 0) {
            throw new IllegalStateException("任务已清除或已被重新领取");
        }
    }

    synchronized boolean renewLease(QueueItem item) {
        if (item.leaseToken.isEmpty()) return false;
        QueueClock.reconcile(getWritableDatabase());
        ContentValues renewal = new ContentValues();
        renewal.put("lease_until", System.currentTimeMillis() + CLAIM_LEASE_MS);
        return getWritableDatabase().update("pending_messages", renewal,
                "id=? AND lease_token=?", new String[]{item.id, item.leaseToken}) == 1;
    }

    private interface LeaseWrite {
        long execute();
    }

    // Run the ownership check and all dependent writes under one SQLite writer lock. A
    // late callback may commit if it still owns the row, never after a replacement claim.
    private synchronized long writeOwned(QueueItem item, LeaseWrite write) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            requireLease(item);
            long result = write.execute();
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    void markRetry(QueueItem item, int attempts, long nextAttemptAt, String detail) {
        writeOwned(item, () -> {
            defer(item.id, attempts, nextAttemptAt, detail, false);
            return 0;
        });
    }

    void markUncertain(QueueItem item, int attempts, long nextAttemptAt, String detail) {
        writeOwned(item, () -> {
            DeliveryProgress.noteUncertain(getWritableDatabase(), item.id);
            defer(item.id, attempts, nextAttemptAt, detail, true);
            return 0;
        });
    }

    synchronized void markRetry(String id, int attempts, long nextAttemptAt) {
        markRetry(id, attempts, nextAttemptAt, "等待自动重试");
    }

    synchronized void markRetry(String id, int attempts, long nextAttemptAt, String detail) {
        defer(id, attempts, nextAttemptAt, detail, false);
    }

    private void defer(String id, int attempts, long nextAttemptAt, String detail, boolean uncertain) {
        QueueClock.reconcile(getWritableDatabase());
        ContentValues values = new ContentValues();
        values.put("attempts", attempts);
        values.put("deferred", 1);
        values.put("uncertain", uncertain ? 1 : 0);
        values.put("next_attempt_at", nextAttemptAt);
        values.put("lease_until", 0L);
        values.put("lease_token", "");
        getWritableDatabase().update("pending_messages", values, "id=?", new String[]{id});
        updateHistory(id, uncertain ? "UNKNOWN" : "RETRY_WAIT", attempts,
                detail + " · 下次自动重试 " + new java.text.SimpleDateFormat(
                        "MM-dd HH:mm", java.util.Locale.getDefault())
                        .format(new java.util.Date(nextAttemptAt)));
    }

    void markAttemptStarted(QueueItem item, long startedAt) {
        writeOwned(item, () -> {
            markAttemptStarted(item.id, startedAt);
            return 0;
        });
    }

    long markDelivered(QueueItem item, int deliveredMask) {
        return writeOwned(item, () -> markDelivered(item.id, deliveredMask));
    }

    long ensureSmtpAcceptedAt(QueueItem item, long fallbackAcceptedAt) {
        return writeOwned(item, () -> ensureSmtpAcceptedAt(item.id, fallbackAcceptedAt));
    }

    void completeAcceptedDelivery(QueueItem item, int attempts, String detail, long succeededAt) {
        writeOwned(item, () -> {
            completeAcceptedDelivery(item.id, attempts, detail, succeededAt);
            return 0;
        });
    }

    synchronized void markAttemptStarted(String id, long startedAt) {
        ContentValues values = new ContentValues();
        values.put("last_attempt_at", startedAt);
        getWritableDatabase().update("message_history", values,
                "id = ? AND status = 'SENDING'", new String[]{id});
    }

    synchronized long markDelivered(String id, int deliveredMask) {
        return markDelivered(id, deliveredMask, System.currentTimeMillis());
    }

    synchronized long markDelivered(String id, int deliveredMask, long acceptedAt) {
        SQLiteDatabase database = getWritableDatabase();
        database.execSQL(
                "UPDATE pending_messages SET delivered_mask = delivered_mask | ?, "
                        + "smtp_accepted_at = CASE WHEN smtp_accepted_at = 0 "
                        + "THEN ? ELSE smtp_accepted_at END WHERE id = ?",
                new Object[]{deliveredMask, acceptedAt, id});
        return smtpAcceptedAt(database, id);
    }

    synchronized long ensureSmtpAcceptedAt(String id, long fallbackAcceptedAt) {
        SQLiteDatabase database = getWritableDatabase();
        database.execSQL(
                "UPDATE pending_messages SET smtp_accepted_at = ? "
                        + "WHERE id = ? AND smtp_accepted_at = 0",
                new Object[]{fallbackAcceptedAt, id});
        return smtpAcceptedAt(database, id);
    }

    synchronized void markSuccess(String id, int attempts, String detail) {
        updateHistory(id, "SUCCESS", attempts, detail);
    }

    synchronized void completeAcceptedDelivery(
            String id, int attempts, String detail, long succeededAt) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try (Cursor cursor = database.query(
                "pending_messages", new String[]{"kind", "smtp_accepted_at"},
                "id = ?", new String[]{id}, null, null, null)) {
            // A repeated finalization or a user-cleared queue cannot add a second success.
            if (!cursor.moveToFirst()) {
                database.setTransactionSuccessful();
                return;
            }
            long acceptedAt = cursor.getLong(1) > 0L ? cursor.getLong(1) : succeededAt;
            if (acceptedAt > 0L) {
                recordSuccessfulDeliveryLocked(database, acceptedAt, cursor.getString(0));
            }
            updateHistoryLocked(database, id, "SUCCESS", attempts, detail, acceptedAt);
            if (QueueItem.KIND_SMS.equals(cursor.getString(0))) {
                SmsReplayGuard.finish(database, id, System.currentTimeMillis());
            }
            database.delete("pending_messages", "id = ?", new String[]{id});
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    synchronized void recordFiltered(
            String id,
            long receivedAt,
            String sender,
            String body,
            int simSlot,
            String detail) {
        recordFiltered(id, receivedAt, 0L, sender, body, simSlot, detail);
    }

    synchronized boolean recordFiltered(
            String id,
            long receivedAt,
            long localReceivedAt,
            String sender,
            String body,
            int simSlot,
            String detail) {
        if (alreadyRecorded(id)) return false;
        upsertHistory(id, receivedAt, sender, body, simSlot, "FILTERED", 0, detail,
                QueueItem.KIND_SMS, localReceivedAt, 0L);
        return true;
    }

    private boolean alreadyRecorded(String id) {
        SQLiteDatabase db = getReadableDatabase();
        return containsPending(db, id) || DatabaseUtils.longForQuery(db,
                "SELECT EXISTS(SELECT 1 FROM message_history WHERE id=? AND status='SUCCESS')",
                new String[]{id}) != 0;
    }

    synchronized void recordOverflow(
            String id, long receivedAt, long localReceivedAt, String sender, int simSlot) {
        if (alreadyRecorded(id)) return;
        upsertHistory(id, receivedAt, sender, "（待发空间已满，正文未保存）", simSlot,
                "OVERFLOW", 0, "未入队，无法自动补发，请检查设备和收件邮箱",
                QueueItem.KIND_SMS, localReceivedAt, 0L);
    }

    synchronized boolean shouldWarnCapacity() {
        long[] usage = pendingUsage(getReadableDatabase());
        return usage[2] >= MAX_SMS_ROWS * 9 / 10
                || usage[1] >= MAX_PENDING_CIPHERTEXT_CHARS * 9 / 10;
    }

    synchronized long filteredCount() {
        return DatabaseUtils.queryNumEntries(
                getReadableDatabase(), "message_history", "status = 'FILTERED'", null);
    }

    synchronized long successfulDeliveryCount(long startInclusive, long endExclusive) {
        return successfulDeliveryCount(startInclusive, endExclusive, null);
    }

    synchronized long successfulDeliveryCount(long startInclusive, long endExclusive, String kind) {
        if (endExclusive <= startInclusive) {
            return 0;
        }
        String start = Long.toString(startInclusive);
        String end = Long.toString(endExclusive);
        return DatabaseUtils.longForQuery(getReadableDatabase(),
                "SELECT COALESCE(SUM(success_count), 0) FROM delivery_success_minutes "
                        + "WHERE bucket_start >= ? AND bucket_start < ?"
                        + (kind == null ? "" : " AND kind = ?"),
                kind == null ? new String[]{start, end} : new String[]{start, end, kind});
    }

    List<HistoryItem> recentHistory(int limit) {
        return historyPage(0, Math.max(1, limit), 0);
    }

    List<HistoryItem> historyPage(int filter, int limit, int offset) {
        String selection;
        switch (filter) {
            case 1: selection = "status IN ('QUEUED','SENDING','RETRY_WAIT','UNKNOWN')"; break;
            case 2: selection = "status = 'SUCCESS'"; break;
            case 3: selection = "status = 'FILTERED'"; break;
            case 4: selection = "status IN ('OVERFLOW','CANCELLED','UNKNOWN')"; break;
            default: selection = null;
        }
        boolean cleanupDeferred = false;
        List<HistoryItem> items = new ArrayList<>();
        if (limit <= 0) {
            return items;
        }
        synchronized (SmsReadFeature.operationLock()) {
            synchronized (this) {
                repairPendingHistory(getWritableDatabase());
                // Vendor power managers may defer WorkManager well past the logical receipt TTL.
                // A history read must never keep showing an already-expired request as active, and
                // it is also a safe foreground opportunity to erase the encrypted match clue.
                try {
                    expireReadReceiptsLocked(System.currentTimeMillis());
                } catch (RuntimeException error) {
                    // History is still useful when SQLite can read but a transient condition such
                    // as full storage rejects writes. Preserve the read path and retry settlement
                    // through durable work instead of crashing the activity.
                    cleanupDeferred = true;
                }
                try (Cursor cursor = getReadableDatabase().query(
                        "message_history",
                        new String[]{"id", "received_at", "sender_encrypted", "body_encrypted",
                                "sim_slot", "status", "attempts", "detail", "kind",
                                "local_received_at", "enqueued_at", "last_attempt_at",
                                // A second channel can still be retrying after first acceptance.
                                "COALESCE(NULLIF((SELECT smtp_accepted_at FROM pending_messages "
                                + "WHERE id = message_history.id), 0), succeeded_at)",
                                "COALESCE((SELECT next_attempt_at FROM pending_messages "
                                        + "WHERE id = message_history.id), 0)"},
                        selection,
                        null,
                        null,
                        null,
                        "updated_at DESC, rowid DESC",
                        Math.max(0, offset) + "," + Math.min(limit, 200))) {
                    while (cursor.moveToNext()) {
                        String sender = decryptField(cursor.getString(2));
                        String body = decryptField(cursor.getString(3));
                        boolean available = sender != null && body != null;
                        items.add(new HistoryItem(
                                cursor.getString(0),
                                cursor.getLong(1),
                                available ? sender : "内容不可用",
                                available ? body : "本机密文暂时无法读取",
                                cursor.getInt(4),
                                cursor.getString(5),
                                cursor.getInt(6),
                                cursor.getString(7),
                                cursor.getString(8),
                                cursor.getLong(9),
                                cursor.getLong(10),
                                cursor.getLong(11),
                                cursor.getLong(12),
                                available, cursor.getLong(13)));
                    }
                }
            }
        }
        if (cleanupDeferred) {
            ReadReceiptCleanupWorker.scheduleReceiptReconcile(applicationContext);
        }
        return items;
    }

    void clearHistory() {
        synchronized (SmsReadFeature.operationLock()) {
            synchronized (this) {
                SQLiteDatabase database = getWritableDatabase();
                database.beginTransaction();
                try {
                    cancelReadReceiptsLocked(
                            database,
                            "SMTP 服务器已接受邮件 · 历史与已读联动数据已由用户清除");
                    // Do not recreate history that the user explicitly cleared.
                    database.execSQL("UPDATE pending_messages SET history_pending=0 WHERE history_pending=1");
                    database.delete("message_history", null, null);
                    database.delete("delivery_success_minutes", null, null);
                    database.setTransactionSuccessful();
                } finally {
                    database.endTransaction();
                }
            }
        }
    }

    boolean requeue(HistoryItem item) {
        if (!item.contentAvailable || !QueueItem.KIND_SMS.equals(item.kind)
                || !"SUCCESS".equals(item.status)) {
            return false;
        }
        synchronized (SmsReadFeature.operationLock()) {
            synchronized (this) {
                removeReadReceipt(item.id);
                return insert(
                        item.id,
                        QueueItem.KIND_SMS,
                        item.sender,
                        item.body,
                        "",
                        item.receivedAt,
                        0L,
                        item.simSlot,
                        0L) == EnqueueResult.INSERTED;
            }
        }
    }

    synchronized void remove(String id) {
        getWritableDatabase().delete("pending_messages", "id = ?", new String[]{id});
    }

    synchronized int count() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM pending_messages",
                null)) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    synchronized int quarantinedCount() {
        return (int) DatabaseUtils.queryNumEntries(
                getReadableDatabase(), "pending_messages", "quarantined = 1", null);
    }

    synchronized long oldestPendingSmsAt() {
        // Manual resends intentionally have no local SMS receipt. Their wait starts at enqueue.
        return DatabaseUtils.longForQuery(getReadableDatabase(),
                "SELECT COALESCE(MIN(COALESCE(NULLIF(created_at, 0), NULLIF(enqueued_at, 0))), 0) "
                        + "FROM pending_messages WHERE kind = ?",
                new String[]{QueueItem.KIND_SMS});
    }

    synchronized PendingStats pendingStats() {
        int sms = 0;
        int heartbeat = 0;
        int alert = 0;
        int other = 0;
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT kind, COUNT(*) FROM pending_messages GROUP BY kind",
                null)) {
            while (cursor.moveToNext()) {
                String kind = cursor.getString(0);
                int count = cursor.getInt(1);
                if (QueueItem.KIND_SMS.equals(kind)) {
                    sms += count;
                } else if (QueueItem.KIND_HEARTBEAT.equals(kind)) {
                    heartbeat += count;
                } else if (QueueItem.KIND_ALERT.equals(kind)) {
                    alert += count;
                } else {
                    other += count;
                }
            }
        }
        return new PendingStats(sms, heartbeat, alert, other);
    }

    synchronized int forceReadyNow(long now) {
        QueueClock.reconcile(getWritableDatabase());
        ContentValues values = new ContentValues();
        values.put("next_attempt_at", now);
        values.put("lease_until", 0L);
        values.put("lease_token", "");
        int updated = getWritableDatabase().update(
                "pending_messages",
                values,
                "lease_until <= ? AND uncertain = 0",
                new String[]{Long.toString(now)});
        ContentValues history = new ContentValues();
        history.put("status", "QUEUED");
        history.put("detail", "已请求立即重试");
        history.put("updated_at", now);
        getWritableDatabase().update(
                "message_history",
                history,
                "id IN (SELECT id FROM pending_messages WHERE next_attempt_at = ? "
                        + "AND lease_until = 0 AND uncertain = 0)",
                new String[]{Long.toString(now)});
        return updated;
    }

    synchronized boolean forceReadyNow(String id, long now) {
        QueueClock.reconcile(getWritableDatabase());
        ContentValues values = new ContentValues();
        values.put("next_attempt_at", now);
        values.put("lease_until", 0L);
        values.put("lease_token", "");
        int updated = getWritableDatabase().update(
                "pending_messages",
                values,
                "id = ? AND lease_until <= ? AND uncertain = 0",
                new String[]{id, Long.toString(now)});
        if (updated == 1) {
            updateHistory(id, "QUEUED", currentAttempts(id), "已请求立即重试");
        }
        return updated == 1;
    }

    synchronized long earliestRunnableAt() {
        QueueClock.reconcile(getWritableDatabase());
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT MIN(CASE WHEN lease_until > next_attempt_at THEN lease_until ELSE next_attempt_at END) FROM pending_messages",
                null)) {
            if (cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getLong(0);
            }
            return 0L;
        }
    }

    synchronized boolean hasReady(long now) {
        try (Cursor cursor = getReadableDatabase().query(
                "pending_messages",
                new String[]{"id"},
                READY,
                new String[]{Long.toString(now), Long.toString(now)},
                null,
                null,
                null,
                "1")) {
            return cursor.moveToFirst();
        }
    }

    void clear() {
        synchronized (SmsReadFeature.operationLock()) {
            SmsReadFeature.invalidateReadLinkGeneration(applicationContext);
            synchronized (this) {
                SQLiteDatabase database = getWritableDatabase();
                database.beginTransaction();
                try {
                    database.execSQL("UPDATE message_history SET status='CANCELLED', "
                            + "detail='用户已清空队列，之前已提交的邮件仍可能送达', updated_at=? "
                            + "WHERE id IN (SELECT id FROM pending_messages)",
                            new Object[]{System.currentTimeMillis()});
                    database.delete("pending_messages", null, null);
                    cancelReadReceiptsLocked(
                            database,
                            "SMTP 服务器已接受邮件 · 已读联动请求已由用户清除");
                    database.setTransactionSuccessful();
                } finally {
                    database.endTransaction();
                }
            }
        }
    }

    synchronized void enqueueReadReceipt(QueueItem item, long expiresAt) {
        if (!QueueItem.KIND_SMS.equals(item.kind)) {
            return;
        }
        ContentValues values = new ContentValues();
        values.put("id", item.id);
        // pending_messages.created_at is the device-local broadcast/queue time. Carrier SMS
        // timestamps remain in message metadata but are not trusted for notification matching.
        values.put("received_at", item.localReceivedAt);
        values.put("sender_encrypted", CryptoStore.encrypt(item.sender));
        // Keep the legacy column empty. Only the bounded original-body clue is needed for
        // matching and it remains encrypted with the device Keystore.
        values.put("body_encrypted", "");
        values.put("match_clue_encrypted", CryptoStore.encrypt(item.bodyMatchClue));
        values.put("expires_at", expiresAt);
        getWritableDatabase().insertWithOnConflict(
                "pending_read_receipts", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        trimReadReceipts();
    }

    List<ReadReceiptRequest> readReceiptRequests(long now) {
        synchronized (SmsReadFeature.operationLock()) {
            synchronized (this) {
                expireReadReceiptsLocked(now);
                List<ReadReceiptRequest> requests = new ArrayList<>();
                try (Cursor cursor = getReadableDatabase().query(
                        "pending_read_receipts",
                        new String[]{"id", "received_at", "sender_encrypted", "match_clue_encrypted", "expires_at"},
                        null, null, null, null, "received_at ASC", Integer.toString(MAX_READ_RECEIPTS))) {
                    while (cursor.moveToNext()) {
                        String sender = decryptField(cursor.getString(2));
                        String clue = decryptField(cursor.getString(3));
                        if (sender == null || clue == null) {
                            // Never dispatch an unreadable match. Its original expiry still applies.
                            continue;
                        }
                        requests.add(new ReadReceiptRequest(
                                cursor.getString(0),
                                cursor.getLong(1),
                                sender,
                                clue,
                                cursor.getLong(4)));
                    }
                }
                return requests;
            }
        }
    }

    int expireReadReceipts(long now) {
        synchronized (SmsReadFeature.operationLock()) {
            synchronized (this) {
                return expireReadReceiptsLocked(now);
            }
        }
    }

    private int expireReadReceiptsLocked(long now) {
        List<String> expiredIds = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "pending_read_receipts",
                new String[]{"id"},
                "expires_at <= ?",
                new String[]{Long.toString(now)},
                null, null, null)) {
            while (cursor.moveToNext()) {
                expiredIds.add(cursor.getString(0));
            }
        }
        for (String id : expiredIds) {
            updateReadReceiptOutcome(
                    id,
                    "SMTP 服务器已接受邮件 · 系统短信未标记已读（未找到可安全调用的系统动作）");
        }
        if (!expiredIds.isEmpty()) {
            getWritableDatabase().delete(
                    "pending_read_receipts", "expires_at <= ?", new String[]{Long.toString(now)});
        }
        return expiredIds.size();
    }

    synchronized long earliestReadReceiptExpiry() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT MIN(expires_at) FROM pending_read_receipts",
                null)) {
            return cursor.moveToFirst() && !cursor.isNull(0) ? cursor.getLong(0) : 0L;
        }
    }

    synchronized void removeReadReceipt(String id) {
        getWritableDatabase().delete(
                "pending_read_receipts", "id = ?", new String[]{id});
    }

    synchronized boolean hasReadReceipt(String id) {
        try (Cursor cursor = getReadableDatabase().query(
                "pending_read_receipts",
                new String[]{"id"},
                "id = ?",
                new String[]{id},
                null, null, null, "1")) {
            return cursor.moveToFirst();
        }
    }

    synchronized boolean hasUnexpiredReadReceipt(String id, long now) {
        try (Cursor cursor = getReadableDatabase().query(
                "pending_read_receipts",
                new String[]{"id"},
                "id = ? AND expires_at > ?",
                new String[]{id, Long.toString(now)},
                null, null, null, "1")) {
            return cursor.moveToFirst();
        }
    }

    synchronized boolean consumeUnexpiredReadReceipt(String id, long now) {
        return getWritableDatabase().delete(
                "pending_read_receipts",
                "id = ? AND expires_at > ?",
                new String[]{id, Long.toString(now)}) == 1;
    }

    synchronized void cancelReadReceipts(String detail) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            cancelReadReceiptsLocked(database, detail);
            database.setTransactionSuccessful();
        } finally {
            database.endTransaction();
        }
    }

    private static void cancelReadReceiptsLocked(SQLiteDatabase database, String detail) {
        updateReceiptDetails(database, null, detail);
        database.delete("pending_read_receipts", null, null);
    }

    synchronized int clearPendingReadMatchClues() {
        ContentValues values = new ContentValues();
        values.put("match_clue_encrypted", "");
        values.put("read_link_generation", 0L);
        return getWritableDatabase().update(
                "pending_messages",
                values,
                "kind = ? AND (match_clue_encrypted <> '' OR read_link_generation <> 0)",
                new String[]{QueueItem.KIND_SMS});
    }

    synchronized void updateReadReceiptOutcome(String id, String detail) {
        if (id != null) updateReceiptDetails(getWritableDatabase(), id, detail);
    }

    // Optional read linkage can change many times. It cannot replace delivery evidence or
    // remove an ambiguous-acknowledgement warning from the success record.
    private static void updateReceiptDetails(SQLiteDatabase db, String id, String detail) {
        String value = sanitizeDetail(detail);
        String prefix = "SMTP 服务器已接受邮件";
        String suffix = value.startsWith(prefix) ? value.substring(prefix.length()) : " · " + value;
        String sql = "UPDATE message_history SET detail=CASE WHEN delivery_detail='' THEN ? "
                + "ELSE substr(delivery_detail || ?,1,240) END, updated_at=? WHERE ";
        long now = System.currentTimeMillis();
        if (id == null) {
            db.execSQL(sql + "id IN (SELECT id FROM pending_read_receipts)",
                    new Object[]{value, suffix, now});
        } else {
            db.execSQL(sql + "id=?", new Object[]{value, suffix, now, id});
        }
    }

    private void trimReadReceipts() {
        List<String> overflowIds = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "pending_read_receipts", new String[]{"id"},
                null, null, null, null, "expires_at DESC")) {
            int position = 0;
            while (cursor.moveToNext()) {
                if (position++ >= MAX_READ_RECEIPTS) {
                    overflowIds.add(cursor.getString(0));
                }
            }
        }
        for (String id : overflowIds) {
            updateReadReceiptOutcome(
                    id,
                    "SMTP 服务器已接受邮件 · 系统短信未标记已读（临时匹配队列容量已满）");
            removeReadReceipt(id);
        }
    }

    private synchronized void upsertHistory(
            String id,
            long receivedAt,
            String sender,
            String body,
            int simSlot,
            String status,
            int attempts,
            String detail,
            String kind,
            long localReceivedAt,
            long enqueuedAt) {
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("received_at", receivedAt);
        values.put("kind", kind);
        values.put("local_received_at", localReceivedAt);
        values.put("enqueued_at", enqueuedAt);
        values.put("sender_encrypted", CryptoStore.encrypt(sender == null ? "未知发件人" : sender));
        values.put("body_encrypted", CryptoStore.encrypt(body == null ? "" : body));
        values.put("sim_slot", simSlot);
        values.put("status", status);
        values.put("attempts", attempts);
        values.put("detail", sanitizeDetail(detail));
        long updatedAt = System.currentTimeMillis();
        values.put("succeeded_at", "SUCCESS".equals(status) ? updatedAt : 0L);
        values.put("updated_at", updatedAt);
        getWritableDatabase().insertWithOnConflict(
                "message_history", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        pruneHistory(getWritableDatabase());
    }

    private static void pruneHistory(SQLiteDatabase db) {
        db.delete(
                "message_history",
                "id NOT IN (SELECT id FROM pending_messages) "
                        + "AND id NOT IN (SELECT id FROM pending_read_receipts) "
                        + "AND id NOT IN (SELECT id FROM message_history "
                        + "ORDER BY updated_at DESC, rowid DESC LIMIT " + MAX_HISTORY_ROWS + ")",
                null);
        db.delete(
                "message_history",
                "updated_at < ? "
                        + "AND id NOT IN (SELECT id FROM pending_messages) "
                        + "AND id NOT IN (SELECT id FROM pending_read_receipts)",
                new String[]{Long.toString(System.currentTimeMillis() - 90L * 24L * 60L * 60L * 1000L)});
    }

    private synchronized void updateHistory(String id, String status, int attempts, String detail) {
        updateHistoryLocked(getWritableDatabase(), id, status, attempts, detail);
    }

    private static void updateHistoryLocked(
            SQLiteDatabase database,
            String id,
            String status,
            int attempts,
            String detail) {
        ContentValues values = new ContentValues();
        values.put("status", status);
        values.put("attempts", attempts);
        values.put("detail", sanitizeDetail(detail));
        long updatedAt = System.currentTimeMillis();
        values.put("succeeded_at", "SUCCESS".equals(status) ? updatedAt : 0L);
        values.put("updated_at", updatedAt);
        database.update("message_history", values, "id = ?", new String[]{id});
    }

    private static void updateHistoryLocked(
            SQLiteDatabase database,
            String id,
            String status,
            int attempts,
            String detail,
            long succeededAt) {
        ContentValues values = new ContentValues();
        values.put("status", status);
        values.put("attempts", attempts);
        values.put("detail", sanitizeDetail(detail));
        values.put("succeeded_at", "SUCCESS".equals(status) ? succeededAt : 0L);
        values.put("delivery_detail", "SUCCESS".equals(status) ? sanitizeDetail(detail) : "");
        values.put("updated_at", System.currentTimeMillis());
        database.update("message_history", values, "id = ?", new String[]{id});
    }

    private static void createHistoryTable(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE IF NOT EXISTS message_history ("
                + "id TEXT PRIMARY KEY,"
                + "received_at INTEGER NOT NULL,"
                + "kind TEXT NOT NULL DEFAULT 'unknown',"
                + "local_received_at INTEGER NOT NULL DEFAULT 0,"
                + "enqueued_at INTEGER NOT NULL DEFAULT 0,"
                + "last_attempt_at INTEGER NOT NULL DEFAULT 0,"
                + "sender_encrypted TEXT NOT NULL,"
                + "body_encrypted TEXT NOT NULL,"
                + "sim_slot INTEGER NOT NULL,"
                + "status TEXT NOT NULL,"
                + "attempts INTEGER NOT NULL DEFAULT 0,"
                + "detail TEXT NOT NULL DEFAULT '',"
                + "succeeded_at INTEGER NOT NULL DEFAULT 0,"
                + "updated_at INTEGER NOT NULL"
                + ")");
        database.execSQL("CREATE INDEX IF NOT EXISTS message_history_updated_idx "
                + "ON message_history(updated_at DESC)");
        createHistorySuccessIndex(database);
    }

    private static void createHistorySuccessIndex(SQLiteDatabase database) {
        database.execSQL("CREATE INDEX IF NOT EXISTS message_history_success_idx "
                + "ON message_history(status, succeeded_at)");
    }

    private static void createSuccessStatsTable(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE IF NOT EXISTS delivery_success_minutes ("
                + "bucket_start INTEGER NOT NULL,"
                + "kind TEXT NOT NULL,"
                + "success_count INTEGER NOT NULL,"
                + "PRIMARY KEY (bucket_start, kind)"
                + ")");
    }

    private static void recordSuccessfulDeliveryLocked(
            SQLiteDatabase database, long succeededAt, String kind) {
        long bucketStart = succeededAt / 60_000L * 60_000L;
        ContentValues values = new ContentValues();
        values.put("bucket_start", bucketStart);
        values.put("kind", kind);
        values.put("success_count", 1L);
        long inserted = database.insertWithOnConflict(
                "delivery_success_minutes", null, values, SQLiteDatabase.CONFLICT_IGNORE);
        if (inserted == -1L) {
            database.execSQL(
                    "UPDATE delivery_success_minutes "
                            + "SET success_count = success_count + 1 WHERE bucket_start = ? AND kind = ?",
                    new Object[]{bucketStart, kind});
        }
        database.delete(
                "delivery_success_minutes",
                "bucket_start < ?",
                new String[]{Long.toString(bucketStart - SUCCESS_STATS_RETENTION_MS)});
    }

    private static long smtpAcceptedAt(SQLiteDatabase database, String id) {
        try (Cursor cursor = database.query(
                "pending_messages",
                new String[]{"smtp_accepted_at"},
                "id = ?",
                new String[]{id},
                null,
                null,
                null,
                "1")) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0L;
        }
    }

    private static void createReadReceiptTable(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE IF NOT EXISTS pending_read_receipts ("
                + "id TEXT PRIMARY KEY,"
                + "received_at INTEGER NOT NULL,"
                + "sender_encrypted TEXT NOT NULL,"
                + "body_encrypted TEXT NOT NULL,"
                + "match_clue_encrypted TEXT NOT NULL DEFAULT '',"
                + "expires_at INTEGER NOT NULL"
                + ")");
        database.execSQL("CREATE INDEX IF NOT EXISTS pending_read_receipts_expiry_idx "
                + "ON pending_read_receipts(expires_at)");
    }

    private static boolean containsPending(SQLiteDatabase database, String id) {
        try (Cursor cursor = database.query(
                "pending_messages",
                new String[]{"id"},
                "id = ?",
                new String[]{id},
                null,
                null,
                null,
                "1")) {
            return cursor.moveToFirst();
        }
    }

    private static boolean hasPendingKind(SQLiteDatabase database, String kind) {
        try (Cursor cursor = database.query(
                "pending_messages", new String[]{"id"}, "kind = ? AND quarantined = 0",
                new String[]{kind}, null, null, null, "1")) {
            return cursor.moveToFirst();
        }
    }

    static int coalescePendingHeartbeats(SQLiteDatabase database) {
        String keepId = null;
        try (Cursor cursor = database.query(
                "pending_messages",
                new String[]{"id"},
                "kind = ?",
                new String[]{QueueItem.KIND_HEARTBEAT},
                null,
                null,
                "created_at DESC",
                "1")) {
            if (cursor.moveToFirst()) {
                keepId = cursor.getString(0);
            }
        }
        if (keepId == null) {
            return 0;
        }
        String where = "kind = ? AND id <> ?";
        String[] args = {QueueItem.KIND_HEARTBEAT, keepId};
        database.delete(
                "message_history",
                "id IN (SELECT id FROM pending_messages WHERE " + where + ")",
                args);
        return database.delete("pending_messages", where, args);
    }

    static int trimPendingNonSms(SQLiteDatabase database) {
        List<String> overflowIds = new ArrayList<>();
        try (Cursor cursor = database.query(
                "pending_messages",
                new String[]{"id"},
                "kind <> ?",
                new String[]{QueueItem.KIND_SMS},
                null,
                null,
                "created_at DESC, id DESC")) {
            int position = 0;
            while (cursor.moveToNext()) {
                if (position++ >= MAX_NON_SMS_ROWS) {
                    overflowIds.add(cursor.getString(0));
                }
            }
        }
        for (String id : overflowIds) {
            database.delete("message_history", "id = ?", new String[]{id});
            database.delete("pending_messages", "id = ?", new String[]{id});
        }
        return overflowIds.size();
    }

    private int currentAttempts(String id) {
        try (Cursor cursor = getReadableDatabase().query(
                "pending_messages", new String[]{"attempts"}, "id = ?",
                new String[]{id}, null, null, null, "1")) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    private static long[] pendingUsage(SQLiteDatabase database) {
        try (Cursor cursor = database.rawQuery(
                "SELECT COUNT(*), COALESCE(SUM(LENGTH(sender_encrypted) "
                        + "+ LENGTH(body_encrypted) + LENGTH(match_clue_encrypted)), 0) "
                        + "FROM pending_messages",
                null)) {
            if (cursor.moveToFirst()) {
                long smsRows;
                long nonSmsRows;
                try (Cursor kindCursor = database.rawQuery(
                        "SELECT "
                                + "SUM(CASE WHEN kind = ? THEN 1 ELSE 0 END), "
                                + "SUM(CASE WHEN kind <> ? THEN 1 ELSE 0 END) "
                                + "FROM pending_messages",
                        new String[]{QueueItem.KIND_SMS, QueueItem.KIND_SMS})) {
                    if (kindCursor.moveToFirst()) {
                        smsRows = kindCursor.getLong(0);
                        nonSmsRows = kindCursor.getLong(1);
                    } else {
                        smsRows = 0L;
                        nonSmsRows = 0L;
                    }
                }
                return new long[]{cursor.getLong(0), cursor.getLong(1), smsRows, nonSmsRows};
            }
            return new long[]{0L, 0L, 0L, 0L};
        }
    }

    static boolean wouldExceedCapacity(long rows, long ciphertextChars, long newCiphertextChars) {
        if (rows >= MAX_PENDING_ROWS) {
            return true;
        }
        if (ciphertextChars < 0L || newCiphertextChars < 0L) {
            return true;
        }
        return ciphertextChars > MAX_PENDING_CIPHERTEXT_CHARS - newCiphertextChars;
    }

    static boolean wouldExceedKindCapacity(String kind, long smsRows, long nonSmsRows) {
        return QueueItem.KIND_SMS.equals(kind)
                ? smsRows >= MAX_SMS_ROWS
                : nonSmsRows >= MAX_NON_SMS_ROWS;
    }

    static int pendingRowCapacity() {
        return MAX_PENDING_ROWS + EXTRA_SMS_ROWS;
    }

    static int historyRowCapacity() {
        return MAX_HISTORY_ROWS;
    }

    private static String sanitizeDetail(String detail) {
        if (detail == null) {
            return "";
        }
        String safe = detail.replace('\r', ' ').replace('\n', ' ');
        return safe.length() > 240 ? safe.substring(0, 240) : safe;
    }

    static String stableSmsId(String sender, String body, long receivedAt, int simSlot) {
        String safeSender = sender == null ? "" : sender;
        String safeBody = body == null ? "" : body;
        String input = "yanjian-sms-dedup-v1\n"
                + receivedAt + "\n" + simSlot + "\n"
                + safeSender.length() + ":" + safeSender
                + safeBody.length() + ":" + safeBody;
        byte[] digest = CryptoStore.hmac(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            result.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }
}
