package com.server.smsforwarder;

/** Bounds work performed on untrusted broadcast data before the encrypted queue takes over. */
final class SmsReception {
    private static final int MAX_BODY_CHARS = 20_000;
    // Retain the full event transiently for filtering and identification, including a suffix
    // beyond the forwarding limit. Never forward a partial or implausibly large multipart set.
    private static final int MAX_ASSEMBLED_CHARS = 65_536;
    private static final String[] SLOT_KEYS = {
            "android.telephony.extra.SLOT_INDEX", "slot", "slot_id", "simSlot",
            "slotId", "slotIndex", "simSlotIndex", "sim_slot", "phone", "phoneId", "phone_id"
    };
    // The scheduler shares the broadcast's five-second budget. Always try to save once.
    private static final long RETRY_WINDOW_MS = 3_500L;
    private static final long[] RETRY_DELAYS_MS = {25L, 75L};

    private SmsReception() {
    }

    static final class Incoming {
        final String sender;
        final String original;
        final long timestamp;
        final int simSlot;

        Incoming(String address, String original, long timestamp, int simSlot) {
            sender = address == null || address.trim().isEmpty() ? "未知发件人" : address;
            this.original = original;
            this.timestamp = timestamp;
            this.simSlot = simSlot;
        }
    }

    interface PartText {
        String get(int index);
    }

    static String assemble(int count, PartText parts) {
        if (count <= 0 || count > MAX_ASSEMBLED_CHARS) {
            throw new IllegalArgumentException("Missing or invalid SMS parts");
        }
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < count; i++) {
            String text = parts.get(i);
            if (text == null || text.isEmpty() || text.length() > MAX_ASSEMBLED_CHARS - body.length()) {
                throw new IllegalArgumentException("Incomplete or oversized SMS parts");
            }
            body.append(text);
        }
        return body.toString();
    }

    static String limitBody(String transformed) {
        if (transformed.length() <= MAX_BODY_CHARS) {
            return transformed;
        }
        int end = MAX_BODY_CHARS;
        if (Character.isHighSurrogate(transformed.charAt(end - 1))) {
            end--;
        }
        return transformed.substring(0, end) + "\n（短信正文过长，已在本机截断）";
    }

    interface SlotExtra {
        int get(String key, int fallback);
    }

    static int simSlot(SlotExtra extras) {
        // The UI supports SIM 1 and SIM 2. A subscription ID is not a slot index.
        for (String key : SLOT_KEYS) {
            int slot = extras.get(key, -1);
            if (slot == 0 || slot == 1) {
                return slot;
            }
        }
        return -1;
    }

    interface Operation<T> {
        T run();
    }

    interface Clock {
        long elapsedRealtime();
    }

    static <T> T save(long startedAt, Clock clock, Operation<T> write) {
        for (int retry = 0; ; retry++) {
            try {
                return write.run();
            } catch (RuntimeException failure) {
                if (retry >= RETRY_DELAYS_MS.length || Thread.currentThread().isInterrupted()) {
                    throw failure;
                }
                long delay = RETRY_DELAYS_MS[retry];
                if (clock.elapsedRealtime() - startedAt >= RETRY_WINDOW_MS - delay) {
                    throw failure;
                }
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
                if (clock.elapsedRealtime() - startedAt >= RETRY_WINDOW_MS) {
                    throw failure;
                }
            }
        }
    }
}
