package com.server.smsforwarder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class DeliveryTimelineTest {
    @Test
    public void delayUsesBroadcastNotCarrierTimeAndDoesNotIncludeContent() {
        long start = 1_700_000_000_000L;
        HistoryItem item = new HistoryItem("demo", start - 7_200_000L, "example", "synthetic", 0,
                "SUCCESS", 1, "", QueueItem.KIND_SMS, start, start + 55, start + 600, start + 900, true);
        String detail = DeliveryTimeline.detail(item);
        assertTrue(detail.contains("应用接收到首次接受  900 毫秒"));
        assertTrue(detail.contains("入队到最近发送  545 毫秒"));
        assertFalse(detail.contains("example"));
        assertFalse(detail.contains("synthetic"));
    }

    @Test
    public void unknownStagesAndReversedClockHaveNoInventedDurations() {
        HistoryItem old = new HistoryItem("demo", 10, "", "", 0, "SUCCESS", 1, "",
                HistoryItem.KIND_UNKNOWN, 0, 0, 0, 20, true);
        assertTrue(DeliveryTimeline.detail(old).contains("本机入队  未记录"));
        assertFalse(DeliveryTimeline.detail(old).contains("毫秒"));
        HistoryItem pending = new HistoryItem("demo", 10, "", "", 0, "RETRY_WAIT", 1, "",
                QueueItem.KIND_SMS, 10, 9, 8, 0, false);
        assertFalse(DeliveryTimeline.detail(pending).contains("毫秒"));
        HistoryItem filtered = new HistoryItem("demo", 10, "", "", 0, "FILTERED", 0, "");
        assertFalse(DeliveryTimeline.detail(filtered).contains("最近发送开始"));
    }
}
