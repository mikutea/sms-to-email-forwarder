package com.server.smsforwarder;

import java.util.concurrent.TimeUnit;

/** Only the two timestamps taken from a single successful queue item are proof. */
final class SmsEvidence {
    private static final long TRIAL_WINDOW = TimeUnit.MINUTES.toMillis(30);
    private static final long CHECK_AFTER = TimeUnit.MINUTES.toMillis(5);
    final long now;
    final long trialStart;
    final long lastReceivedAt;
    final long verifiedReceipt;
    final long verifiedAcceptance;

    SmsEvidence(long now, long trialStart, long lastReceivedAt,
            long verifiedReceipt, long verifiedAcceptance) {
        this.now = now;
        this.trialStart = trialStart;
        this.lastReceivedAt = lastReceivedAt;
        this.verifiedReceipt = verifiedReceipt;
        this.verifiedAcceptance = verifiedAcceptance;
    }

    boolean hasProof() {
        return verifiedReceipt > 0 && verifiedReceipt <= verifiedAcceptance && verifiedAcceptance <= now;
    }

    boolean recentProof() {
        return hasProof() && now - verifiedReceipt <= TimeUnit.DAYS.toMillis(1);
    }

    boolean trialActive() {
        return trialStart > 0 && trialStart <= now && now - trialStart <= TRIAL_WINDOW;
    }

    boolean trialAccepted() {
        return trialActive() && hasProof() && verifiedReceipt > trialStart;
    }

    boolean trialReceived() {
        return trialAccepted() || (trialActive() && lastReceivedAt > trialStart && lastReceivedAt <= now);
    }

    boolean checkReception() {
        return trialActive() && !trialReceived() && now - trialStart >= CHECK_AFTER;
    }

    boolean overdue(long oldestPendingAt) {
        return oldestPendingAt > 0 && now - oldestPendingAt >= CHECK_AFTER;
    }
}
