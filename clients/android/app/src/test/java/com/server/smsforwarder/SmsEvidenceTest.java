package com.server.smsforwarder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class SmsEvidenceTest {
    private static final long START = 1_700_000_000_000L;

    @Test
    public void oldSuccessAndNewReceiptDoNotCompleteTrial() {
        SmsEvidence evidence = new SmsEvidence(START + 1000, START, START + 500, START - 10, START + 600);
        assertTrue(evidence.trialReceived());
        assertFalse(evidence.trialAccepted());
        assertFalse(new SmsEvidence(START + 1000, START, START + 500, 0, START + 600).hasProof());
        assertFalse(new SmsEvidence(START + 1000, START, START + 500, START + 501, START + 500).hasProof());
    }

    @Test
    public void trialUsesOneSuccessfulItemEvenIfAnotherArrivesOrClockChanges() {
        SmsEvidence evidence = new SmsEvidence(START + 1000, START, START + 800, START + 100, START + 450);
        assertTrue(evidence.trialAccepted());
        assertTrue(evidence.recentProof());
        assertFalse(new SmsEvidence(START - 1000, START, 0, START + 100, START + 450).trialAccepted());
        assertFalse(new SmsEvidence(START + 1_800_001, START, 0, START + 100, START + 450).trialAccepted());
    }

    @Test
    public void warningNeedsAnActiveTrialOrAnActualStaleQueueItem() {
        long now = START + 300_000;
        SmsEvidence trial = new SmsEvidence(now, START, START - 1, 0, 0);
        assertTrue(trial.checkReception());
        assertFalse(new SmsEvidence(now, 0, 0, 0, 0).checkReception());
        assertFalse(new SmsEvidence(now, START, START + 1, 0, 0).checkReception());
        assertFalse(trial.overdue(0));
        assertFalse(trial.overdue(START + 1));
        assertTrue(trial.overdue(START));
        SmsEvidence old = new SmsEvidence(START + 86_400_100, 0, START, START, START + 1);
        assertTrue(old.hasProof());
        assertFalse(old.recentProof());
    }
}
