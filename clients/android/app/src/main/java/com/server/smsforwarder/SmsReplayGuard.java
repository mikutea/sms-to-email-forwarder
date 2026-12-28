package com.server.smsforwarder;

import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;

import java.util.concurrent.TimeUnit;

/** Short-lived evidence of automatic broadcasts, independent of display text and history. */
final class SmsReplayGuard {
    static final long RETENTION_MS = TimeUnit.HOURS.toMillis(24);
    private static final long MISSING_TIME_WINDOW_MS = 5_000L;
    private static final int MAX_COMPLETED = 4096;

    private SmsReplayGuard() {}

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS sms_events ("
                + "id TEXT PRIMARY KEY, signature TEXT NOT NULL DEFAULT '',"
                + "sms_time INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL DEFAULT -1,"
                + "seen_at INTEGER NOT NULL DEFAULT 0, completed_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX IF NOT EXISTS sms_events_signature ON sms_events(signature)");
        db.execSQL("CREATE INDEX IF NOT EXISTS sms_events_completed ON sms_events(completed_at)");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS forget_cancelled_sms AFTER DELETE ON pending_messages "
                + "BEGIN DELETE FROM sms_events WHERE id=OLD.id AND completed_at=0; END");
    }

    static void migrate(SQLiteDatabase db, long now) {
        // v9 only has the historical ID. Never try to recover the original text from redaction.
        db.execSQL("INSERT OR IGNORE INTO sms_events(id,completed_at) "
                + "SELECT id,succeeded_at FROM message_history WHERE kind='sms' AND status='SUCCESS' "
                + "AND succeeded_at BETWEEN ? AND ? ORDER BY succeeded_at DESC LIMIT " + MAX_COMPLETED,
                new Object[]{now - RETENTION_MS, now});
    }

    static final class Event {
        final String id;
        private final String signature;
        private final long smsTime;
        private final long seenAt;
        private final int slot;

        Event(String sender, String original, long receivedAt, long localTime, int slot,
                boolean timestampMissing) {
            id = QueueDatabase.stableSmsId(sender, original, receivedAt, slot);
            // Separate the fallback index from valid SMS timestamps. Never persist original text.
            signature = QueueDatabase.stableSmsId(sender, original, -1L, -1);
            this.smsTime = timestampMissing ? 0L : receivedAt;
            this.seenAt = localTime;
            this.slot = slot;
        }

        boolean isReplay(SQLiteDatabase db, long now) {
            // Only relax a comparison if the broadcast actually lacks the field. Two known
            // SIM slots or two known timestamps must never be combined.
            return DatabaseUtils.longForQuery(db,
                    "SELECT EXISTS(SELECT 1 FROM sms_events WHERE "
                    + "(completed_at=0 OR completed_at BETWEEN ? AND ?) AND (id=? OR "
                    + "(signature=? AND (slot=? OR slot<0 OR CAST(? AS INTEGER)<0) "
                    + "AND ((sms_time>0 AND sms_time=?) OR "
                    + "((sms_time=0 OR CAST(? AS INTEGER)=0) AND seen_at BETWEEN ? AND ?)))))",
                    new String[]{Long.toString(now - RETENTION_MS), Long.toString(now), id,
                            signature, Integer.toString(slot), Integer.toString(slot),
                            Long.toString(smsTime), Long.toString(smsTime),
                            Long.toString(seenAt - MISSING_TIME_WINDOW_MS),
                            Long.toString(seenAt + MISSING_TIME_WINDOW_MS)}) != 0;
        }

        void remember(SQLiteDatabase db) {
            db.execSQL("INSERT OR REPLACE INTO sms_events(id,signature,sms_time,slot,seen_at) "
                    + "VALUES(?,?,?,?,?)", new Object[]{id, signature, smsTime, slot, seenAt});
        }
    }

    static void finish(SQLiteDatabase db, String id, long now) {
        db.execSQL("INSERT OR IGNORE INTO sms_events(id) VALUES(?)", new Object[]{id});
        db.execSQL("UPDATE sms_events SET completed_at=? WHERE id=?", new Object[]{now, id});
        db.execSQL("DELETE FROM sms_events WHERE completed_at>0 AND (completed_at<? "
                + "OR id IN (SELECT id FROM sms_events WHERE completed_at>0 "
                + "ORDER BY completed_at DESC,rowid DESC LIMIT -1 OFFSET " + MAX_COMPLETED + "))",
                new Object[]{now - RETENTION_MS});
    }
}
