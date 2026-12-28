package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public final class SmsReadFeatureTest {
    @Test
    public void disabledReadLinkDoesNotProbeNotificationAccess() {
        SmsReadFeature.ReadLink link = SmsReadFeature.prepareReadLink(
                "synthetic body", () -> false,
                () -> { throw new AssertionError("Unnecessary access query"); },
                () -> { throw new AssertionError("Unnecessary generation query"); });
        assertSame(SmsReadFeature.ReadLink.NONE, link);
        assertEquals("", link.clue);
        assertEquals(0L, link.generation);
    }

    @Test
    public void optionalAccessFailuresDropCluesAndGeneration() {
        SmsReadFeature.Check broken = () -> { throw new SecurityException("synthetic"); };
        assertSame(SmsReadFeature.ReadLink.NONE, SmsReadFeature.prepareReadLink(
                "synthetic body", broken, () -> true, () -> 7L));
        assertSame(SmsReadFeature.ReadLink.NONE, SmsReadFeature.prepareReadLink(
                "synthetic body", () -> true, broken, () -> 7L));
        assertSame(SmsReadFeature.ReadLink.NONE, SmsReadFeature.prepareReadLink(
                "synthetic body", () -> true, () -> true,
                () -> { throw new IllegalStateException("synthetic"); }));
        assertSame(SmsReadFeature.ReadLink.NONE, SmsReadFeature.prepareReadLink(
                "synthetic body", () -> true, () -> false, () -> 7L));
        assertSame(SmsReadFeature.ReadLink.NONE, SmsReadFeature.prepareReadLink(
                "synthetic body", () -> true, () -> true, () -> 0L));
    }

    @Test
    public void optedInWithAccessKeepsOnlyTheBoundedClue() {
        String original = "synthetic-only-body-for-inbox";
        SmsReadFeature.ReadLink link = SmsReadFeature.prepareReadLink(
                original, () -> true, () -> true, () -> 42L);
        assertEquals(42L, link.generation);
        assertEquals(SmsNotificationMatcher.bodyMatchClue(original), link.clue);
        assertEquals(16, link.clue.length());
    }

    @Test
    public void receiptExpiryIsAnchoredToForwardSuccessTime() {
        long forwardingSucceededAt = 1_000_000L;

        assertEquals(
                forwardingSucceededAt + 10L * 60L * 1000L,
                SmsReadFeature.requestExpiry(forwardingSucceededAt));
    }

    @Test
    public void queueClearCannotContinueAfterGenerationCommitFailure() {
        assertThrows(
                IllegalStateException.class,
                () -> SmsReadFeature.requireGenerationInvalidationPersisted(false));
    }
}
