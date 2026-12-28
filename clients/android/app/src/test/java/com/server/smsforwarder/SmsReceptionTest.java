package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public final class SmsReceptionTest {
    @Test
    public void standardSlotWinsAndInvalidSlotsFallThroughToValidLegacyValues() {
        Map<String, Integer> extras = new HashMap<>();
        extras.put("subscription", 0);
        extras.put("android.telephony.extra.SUBSCRIPTION_INDEX", 1);
        assertEquals(-1, SmsReception.simSlot(extras::getOrDefault));
        extras.put("android.telephony.extra.SLOT_INDEX", 1);
        extras.put("slot", 0);
        assertEquals(1, SmsReception.simSlot(extras::getOrDefault));
        extras.put("android.telephony.extra.SLOT_INDEX", -1);
        assertEquals(0, SmsReception.simSlot(extras::getOrDefault));
        extras.put("slot", Integer.MAX_VALUE);
        extras.put("simSlot", 2);
        extras.put("phone", -8);
        assertEquals(-1, SmsReception.simSlot(extras::getOrDefault));
        extras.put("slot_id", 1);
        assertEquals(1, SmsReception.simSlot(extras::getOrDefault));
    }

    @Test
    public void missingOrIncompletePartsAreNeverForwardedAsAValidMessage() {
        assertEquals("part1part2", SmsReception.assemble(2, i -> "part" + (i + 1)));
        assertThrows(IllegalArgumentException.class, () -> SmsReception.assemble(0, i -> ""));
        assertThrows(IllegalArgumentException.class,
                () -> SmsReception.assemble(2, i -> i == 0 ? "part1" : null));
        assertThrows(IllegalArgumentException.class,
                () -> SmsReception.assemble(2, i -> i == 0 ? "" : "part2"));
        assertThrows(IllegalArgumentException.class,
                () -> SmsReception.assemble(1, i -> "x".repeat(65_537)));
    }

    @Test
    public void onlyTheForwardedCopyIsTruncatedAndSurrogatePairsAreNeverSplit() {
        String prefix = "a".repeat(19_999);
        String original = SmsReception.assemble(2, i -> i == 0 ? prefix : "🌙suffix");
        String forwarded = SmsReception.limitBody(original);
        assertTrue(original.endsWith("🌙suffix"));
        assertTrue(forwarded.startsWith(prefix + "\n"));
        assertFalse(forwarded.contains("suffix"));
        assertEquals("short", SmsReception.limitBody("short"));
    }

    @Test
    public void transientFailureRetriesTheWriteButNeverRetriesACommittedResult() {
        AtomicInteger calls = new AtomicInteger();
        String saved = SmsReception.save(0L, () -> 1L, () -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException();
            return "saved";
        });
        assertEquals("saved", saved);
        assertEquals(2, calls.get());
        calls.set(0);
        assertEquals("full", SmsReception.save(0L, () -> 1L, () -> {
            calls.incrementAndGet();
            return "full";
        }));
        assertEquals(1, calls.get());
    }

    @Test
    public void repeatedFailureIsBoundedByAttemptCountAndBroadcastBudget() {
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException storage = new IllegalStateException();
        SmsReception.Operation<String> broken = () -> {
            calls.incrementAndGet();
            throw storage;
        };
        assertSame(storage, assertThrows(IllegalStateException.class,
                () -> SmsReception.save(0L, () -> 1L, broken)));
        assertEquals(3, calls.get());
        calls.set(0);
        assertSame(storage, assertThrows(IllegalStateException.class,
                () -> SmsReception.save(0L, () -> 5_000L, broken)));
        assertEquals(1, calls.get());
        calls.set(0);
        AtomicInteger reads = new AtomicInteger();
        assertSame(storage, assertThrows(IllegalStateException.class,
                () -> SmsReception.save(0L, () -> reads.incrementAndGet() * 2_000L, broken)));
        assertEquals(1, calls.get());
    }

    @Test
    public void interruptedReceiverDoesNotSleepOrClearItsInterruptStatus() {
        AtomicInteger calls = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> SmsReception.save(0L, () -> 1L, () -> {
                calls.incrementAndGet();
                throw new IllegalStateException();
            }));
            assertEquals(1, calls.get());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
