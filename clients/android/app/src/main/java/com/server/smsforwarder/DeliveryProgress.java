package com.server.smsforwarder;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Per-message receipts. No addresses, SMTP credentials or server replies are stored here. */
final class DeliveryProgress {
    static final int PRIMARY = 1;
    static final int BACKUP = 2;
    private static final String TABLE = "smtp_progress";
    private static final String STORE = "INSERT OR REPLACE INTO smtp_progress"
            + " (message_id, channel, recipient_key, accepted_at) VALUES (?, ?, ?, ?)";
    private final QueueDatabase queue;
    private final QueueItem item;
    private final Map<String, Integer> channels = new HashMap<>();
    private final Map<String, String> keys = new HashMap<>();
    private long firstAcceptedAt;
    private boolean interrupted;
    private boolean wasUncertain;

    static void create(SQLiteDatabase db) {
        // Positive time = accepted target. Zero = DATA in flight. -1 remembers the
        // duplicate risk across later retries. The latter two use an empty key.
        db.execSQL("CREATE TABLE IF NOT EXISTS smtp_progress (message_id TEXT NOT NULL,"
                + "channel INTEGER NOT NULL, recipient_key TEXT NOT NULL, accepted_at INTEGER NOT NULL,"
                + "PRIMARY KEY (message_id, channel, recipient_key))");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS smtp_progress_delete AFTER DELETE ON pending_messages "
                + "BEGIN DELETE FROM smtp_progress WHERE message_id = OLD.id; END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS smtp_progress_replace "
                + "AFTER UPDATE OF body_encrypted ON pending_messages "
                + "BEGIN DELETE FROM smtp_progress WHERE message_id = OLD.id; END");
    }

    /** Bind v9 receipts before the first settings edit, in SQLiteOpenHelper's upgrade transaction. */
    static void bindLegacy(SQLiteDatabase db, Context context) {
        boolean mask = false;
        boolean timestamp = false;
        try (Cursor columns = db.rawQuery("PRAGMA table_info(pending_messages)", null)) {
            while (columns.moveToNext()) {
                String name = columns.getString(1);
                if ("delivered_mask".equals(name)) mask = true;
                if ("smtp_accepted_at".equals(name)) timestamp = true;
            }
        }
        if (!mask) return;
        String query = "SELECT id, delivered_mask, " + (timestamp ? "smtp_accepted_at" : "0")
                + " FROM pending_messages WHERE delivered_mask <> 0 AND NOT EXISTS "
                + "(SELECT 1 FROM smtp_progress WHERE message_id = pending_messages.id)";
        try (Cursor rows = db.rawQuery(query, null)) {
            if (!rows.moveToFirst()) return;
            AppConfig config = AppConfig.load(context);
            List<String> primary = config.primaryProfile().recipients();
            List<String> backup = config.backupProfile().recipients();
            long now = System.currentTimeMillis();
            do {
                String id = rows.getString(0);
                int delivered = rows.getInt(1);
                long at = rows.getLong(2) > 0 ? rows.getLong(2) : now;
                Map<String, String> cache = new HashMap<>();
                if ((delivered & PRIMARY) != 0) {
                    bindRecipients(db, id, PRIMARY, primary, at, cache);
                }
                if ((delivered & BACKUP) != 0) {
                    bindRecipients(db, id, BACKUP, backup, at, cache);
                }
            } while (rows.moveToNext());
        }
        // A removed channel may no longer have any known addresses. Its unbound bit
        // must not be inherited by recipients added during a subsequent settings edit.
        db.execSQL("UPDATE pending_messages SET delivered_mask = 0 WHERE delivered_mask <> 0 "
                + "AND NOT EXISTS (SELECT 1 FROM smtp_progress WHERE message_id = pending_messages.id)");
    }

    private static void bindRecipients(SQLiteDatabase db, String id, int channel,
                                       List<String> recipients, long at, Map<String, String> cache) {
        for (String address : recipients) {
            db.execSQL(STORE, new Object[]{id, channel, key(id, address, cache), at});
        }
    }

    /** Called inside the same transaction that installs the protected retry deadline. */
    static void noteUncertain(SQLiteDatabase db, String id) {
        db.delete(TABLE, "message_id = ? AND accepted_at = 0", new String[]{id});
        db.execSQL(STORE, new Object[]{id, 0, "", -1L});
    }

    DeliveryProgress(QueueDatabase queue, QueueItem item, AppConfig config) {
        this.queue = queue;
        this.item = item;
        firstAcceptedAt = item.smtpAcceptedAt;
        try (Cursor cursor = queue.getReadableDatabase().query(TABLE,
                new String[]{"channel", "recipient_key", "accepted_at"},
                "message_id = ?", new String[]{item.id}, null, null, null)) {
            while (cursor.moveToNext()) {
                long acceptedAt = cursor.getLong(2);
                if (acceptedAt == 0L) {
                    interrupted = true;
                } else if (acceptedAt < 0L) {
                    wasUncertain = true;
                } else {
                    remember(cursor.getInt(0), cursor.getString(1), acceptedAt);
                }
            }
        }
        // Pre-upgrade rows have only a channel bit. Bind those once to the available
        // configuration. Once receipts exist, a stale bit can never cover a new address.
        if (channels.isEmpty() && !interrupted && !wasUncertain && item.deliveredMask != 0) {
            long at = firstAcceptedAt > 0L ? firstAcceptedAt : System.currentTimeMillis();
            List<String> primary = config.primaryProfile().recipients();
            List<String> backup = config.backupProfile().recipients();
            write(db -> {
                if ((item.deliveredMask & PRIMARY) != 0) store(db, PRIMARY, primary, at);
                if ((item.deliveredMask & BACKUP) != 0) store(db, BACKUP, backup, at);
            });
        }
    }

    boolean interrupted() {
        return interrupted;
    }

    boolean wasUncertain() {
        return wasUncertain;
    }

    long firstAcceptedAt() {
        return firstAcceptedAt;
    }

    List<String> remaining(SmtpProfile profile, int channel, boolean failover) {
        List<String> remaining = new ArrayList<>();
        for (String address : profile.recipients()) {
            Integer mask = channels.get(key(address));
            if (mask == null || (!failover && (mask & channel) == 0)) remaining.add(address);
        }
        return remaining;
    }

    boolean complete(SmtpProfile profile, int channel, boolean failover) {
        // An overlapping primary address alone does not constitute a backup delivery.
        boolean channelAccepted = false;
        for (String address : profile.recipients()) {
            Integer mask = channels.get(key(address));
            if (mask == null || (!failover && (mask & channel) == 0)) return false;
            if ((mask & channel) != 0 || (failover && channel == PRIMARY)) channelAccepted = true;
        }
        return channelAccepted;
    }

    void submitting(int channel) {
        write(db -> db.execSQL(STORE, new Object[]{item.id, channel, "", 0L}));
    }

    void rejected(int channel) {
        write(db -> clearSubmission(db, channel));
    }

    void accepted(int channel, List<String> requested, List<String> accepted) {
        Set<String> envelope = new HashSet<>();
        for (String address : requested) envelope.add(SmtpProfile.recipientKey(address));
        if (accepted.isEmpty()) throw new IllegalStateException("SMTP 缺少收件回执");
        for (String address : accepted) {
            if (!envelope.contains(SmtpProfile.recipientKey(address))) {
                throw new IllegalStateException("SMTP 回执与本次提交不符");
            }
        }
        long now = System.currentTimeMillis();
        write(db -> {
            store(db, channel, accepted, now);
            clearSubmission(db, channel);
        });
    }

    private void clearSubmission(SQLiteDatabase db, int channel) {
        db.delete(TABLE, "message_id = ? AND channel = ? AND accepted_at = 0",
                new String[]{item.id, Integer.toString(channel)});
    }

    private void store(SQLiteDatabase db, int channel, List<String> recipients, long at) {
        for (String address : recipients) {
            String key = key(address);
            db.execSQL(STORE, new Object[]{item.id, channel, key, at});
            remember(channel, key, at);
        }
    }

    private void remember(int channel, String key, long at) {
        Integer old = channels.get(key);
        channels.put(key, channel | (old == null ? 0 : old));
        if (firstAcceptedAt <= 0L || at < firstAcceptedAt) firstAcceptedAt = at;
    }

    private String key(String address) {
        return key(item.id, address, keys);
    }

    private static String key(String id, String address, Map<String, String> keys) {
        String canonical = SmtpProfile.recipientKey(address);
        String existing = keys.get(canonical);
        if (existing != null) return existing;
        byte[] input = ("yanjian-smtp-recipient-v1\n" + id + "\n" + canonical)
                .getBytes(StandardCharsets.UTF_8);
        byte[] digest = CryptoStore.hmac(input);
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        String key = result.toString();
        keys.put(canonical, key);
        return key;
    }

    private interface Mutation {
        void run(SQLiteDatabase db);
    }

    private void write(Mutation mutation) {
        // Match the queue's lock order. A lease check outside the transaction would allow
        // an expired worker to attach its receipt to a replacement claim.
        synchronized (queue) {
            SQLiteDatabase db = queue.getWritableDatabase();
            db.beginTransaction();
            try {
                queue.requireLease(item);
                mutation.run(db);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
    }
}
