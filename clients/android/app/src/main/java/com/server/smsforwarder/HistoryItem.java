package com.server.smsforwarder;

final class HistoryItem {
    static final String KIND_UNKNOWN = "unknown";

    final String id;
    final long receivedAt;
    final String sender;
    final String body;
    final int simSlot;
    final String status;
    final int attempts;
    final String detail;
    final String kind;
    // Zero means this event has not happened or was not recorded by the previous schema.
    final long localReceivedAt;
    final long enqueuedAt;
    final long lastAttemptAt;
    final long succeededAt;
    final boolean contentAvailable;
    final long nextAttemptAt;

    HistoryItem(
            String id,
            long receivedAt,
            String sender,
            String body,
            int simSlot,
            String status,
            int attempts,
            String detail) {
        this(id, receivedAt, sender, body, simSlot, status, attempts, detail,
                QueueItem.KIND_SMS, 0L, 0L, 0L, true);
    }

    HistoryItem(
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
            long enqueuedAt,
            long succeededAt,
            boolean contentAvailable) {
        this(id, receivedAt, sender, body, simSlot, status, attempts, detail,
                kind, localReceivedAt, enqueuedAt, 0L, succeededAt, contentAvailable);
    }

    HistoryItem(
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
            long enqueuedAt,
            long lastAttemptAt,
            long succeededAt,
            boolean contentAvailable) {
        this(id, receivedAt, sender, body, simSlot, status, attempts, detail, kind, localReceivedAt,
                enqueuedAt, lastAttemptAt, succeededAt, contentAvailable, 0L);
    }

    HistoryItem(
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
            long enqueuedAt,
            long lastAttemptAt,
            long succeededAt,
            boolean contentAvailable,
            long nextAttemptAt) {
        this.id = id;
        this.receivedAt = receivedAt;
        this.sender = sender;
        this.body = body;
        this.simSlot = simSlot;
        this.status = status;
        this.attempts = attempts;
        this.detail = detail;
        this.kind = kind;
        this.localReceivedAt = localReceivedAt;
        this.enqueuedAt = enqueuedAt;
        this.lastAttemptAt = lastAttemptAt;
        this.succeededAt = succeededAt;
        this.contentAvailable = contentAvailable;
        this.nextAttemptAt = nextAttemptAt;
    }

    boolean canRetryOrResend() {
        return ForwardScheduler.isRetryOnlyHistoryStatus(status)
                || (contentAvailable && QueueItem.KIND_SMS.equals(kind)
                && ForwardScheduler.isExplicitHistoryResendStatus(status));
    }
}
