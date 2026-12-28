package com.server.smsforwarder;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

/** Rebase queue deadlines after a wall-clock correction without changing historical timestamps. */
final class QueueClock {
    private static final long SKEW_TOLERANCE = 5_000L;

    private QueueClock() {}

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS queue_clock ("
                + "key INTEGER PRIMARY KEY, wall INTEGER NOT NULL, elapsed INTEGER NOT NULL, "
                + "boot INTEGER NOT NULL DEFAULT -1)");
        db.execSQL("INSERT OR IGNORE INTO queue_clock(key,wall,elapsed) VALUES(1,?,?)",
                new Object[]{System.currentTimeMillis(), SystemClock.elapsedRealtime()});
    }

    static void open(SQLiteDatabase db, Context context) {
        int boot = -1;
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                boot = Settings.Global.getInt(
                        context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
            } catch (RuntimeException ignored) {
                // Some firmware restricts access. An unavailable counter must not block intake.
            }
        }
        reconcile(db, System.currentTimeMillis(), SystemClock.elapsedRealtime(), boot);
    }

    static void reconcile(SQLiteDatabase db) {
        reconcile(db, System.currentTimeMillis(), SystemClock.elapsedRealtime());
    }

    static void reconcile(SQLiteDatabase db, long wall, long elapsed) {
        // A live SQLite connection cannot survive a reboot.
        reconcile(db, wall, elapsed, -1, false);
    }

    // Called on database open. A negative boot count is a missing reading, not a match.
    static void reconcile(SQLiteDatabase db, long wall, long elapsed, int boot) {
        reconcile(db, wall, elapsed, boot, true);
    }

    private static void reconcile(SQLiteDatabase db, long wall, long elapsed, int boot,
                                  boolean opening) {
        try (Cursor row = db.rawQuery("SELECT wall,elapsed,boot FROM queue_clock WHERE key=1", null)) {
            if (!row.moveToFirst()) return;
            long lastWall = row.getLong(0);
            long lastElapsed = row.getLong(1);
            int previousBoot = row.getInt(2);
            boolean reboot = elapsed < lastElapsed
                    || (opening && boot >= 0 && previousBoot >= 0 && boot != previousBoot);
            // Uptime after a late restart can exceed a stale anchor even on another boot.
            // Only a running connection or two matching readings justify extending a wait.
            boolean sameBoot = !reboot && (!opening || (boot >= 0 && boot == previousBoot));
            long expected = lastWall + (reboot ? 0 : elapsed - lastElapsed);
            long shift = wall - expected;
            if (!opening && !reboot && Math.abs(shift) < SKEW_TOLERANCE) return;
            db.beginTransaction();
            try {
                // A normal reboot counts offline time towards backoff. A backwards reset
                // cannot turn a short wait into days. Never move the receipt timestamps.
                if (shift < -SKEW_TOLERANCE || (sameBoot && shift > SKEW_TOLERANCE)) {
                    db.execSQL("UPDATE pending_messages SET next_attempt_at=MAX(0,next_attempt_at+?), "
                            + "lease_until=CASE WHEN lease_until>0 THEN MAX(0,lease_until+?) ELSE 0 END",
                            new Object[]{shift, shift});
                    db.execSQL("UPDATE sms_events SET completed_at=MAX(1,completed_at+?) "
                            + "WHERE completed_at>0", new Object[]{shift});
                }
                db.execSQL("UPDATE queue_clock SET wall=?,elapsed=?,boot=? WHERE key=1",
                        new Object[]{wall, elapsed, opening ? boot : previousBoot});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
    }
}
