package com.server.smsforwarder;

import java.util.List;
import java.util.TimeZone;

final class HistoryPage {
    static final int SIZE = 20;
    final List<HistoryItem> items;
    final int pending;
    final boolean nearCapacity;
    final long filtered;
    final long sms;
    final long heartbeats;
    final long alerts;
    final long unknown;

    HistoryPage(QueueDatabase db, int filter, int offset) {
        LocalDayWindow today = LocalDayWindow.containing(System.currentTimeMillis(), TimeZone.getDefault());
        items = db.historyPage(filter, SIZE + 1, offset);
        pending = db.count();
        nearCapacity = db.shouldWarnCapacity();
        filtered = db.filteredCount();
        sms = count(db, today, QueueItem.KIND_SMS);
        heartbeats = count(db, today, QueueItem.KIND_HEARTBEAT);
        alerts = count(db, today, QueueItem.KIND_ALERT);
        unknown = count(db, today, HistoryItem.KIND_UNKNOWN);
    }

    private static long count(QueueDatabase db, LocalDayWindow today, String kind) {
        return db.successfulDeliveryCount(today.startInclusive, today.endExclusive, kind);
    }
}
