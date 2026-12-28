package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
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

    @Test
    public void capacityAndCancellationAreNeitherFilteringNorPendingDelivery() {
        HistoryItem full = new HistoryItem("id", 10, "sender", "body", -1, "OVERFLOW", 0, "");
        HistoryItem cleared = new HistoryItem("id", 10, "sender", "body", -1, "CANCELLED", 1, "");
        assertEquals("队列已满，未入队", DeliveryTimeline.statusLabel(full.status));
        assertTrue(DeliveryTimeline.detail(full).contains("无法补发"));
        assertFalse(DeliveryTimeline.detail(full).contains("SMTP 接受"));
        assertFalse(DeliveryTimeline.detail(full).contains("本机入队"));
        assertEquals("用户已取消", DeliveryTimeline.statusLabel(cleared.status));
        assertTrue(DeliveryTimeline.detail(cleared).contains("不再重试"));
        assertFalse(full.canRetryOrResend());
        assertFalse(cleared.canRetryOrResend());
    }

    @Test
    public void uncertainResultExplainsRiskAndShowsRecordedDeadlineWithoutOfferingEarlyRetry() {
        long now = 1_700_000_000_000L;
        long retry = now + 300_000L;
        HistoryItem item = new HistoryItem("id", now, "sender", "body", 0, "UNKNOWN", 1,
                "sensitive-detail", QueueItem.KIND_SMS, now, now, now, 0, true, retry);
        assertEquals("发送结果不明", DeliveryTimeline.statusLabel(item.status));
        assertFalse(item.canRetryOrResend());
        String lines = DeliveryTimeline.detail(item);
        assertTrue(lines.contains("可能收到重复邮件"));
        assertTrue(lines.contains("最早重试时间  " + EmailFormatter.formatTime(retry)));
        assertFalse(lines.contains("sensitive-detail"));
        assertFalse(lines.contains("sender"));
        assertFalse(lines.contains("body"));
        HistoryItem missingDeadline = new HistoryItem("id", now, "", "", 0, "UNKNOWN", 1, "");
        assertFalse(DeliveryTimeline.detail(missingDeadline).contains("最早重试时间"));
    }

    @Test
    public void correctedDeadlineSupersedesStaleTextInTheRowAndTimeline() {
        long due = 1_700_000_000_000L;
        for (String status : new String[]{"RETRY_WAIT", "UNKNOWN"}) {
            HistoryItem item = new HistoryItem("demo", 10, "", "", -1, status, 1,
                    "诊断提示 · 下次自动重试 12-31 23:59", QueueItem.KIND_SMS, 10, 12, 14, 0, true, due);
            String row = DeliveryTimeline.rowDetail(item);
            assertTrue(row.contains("诊断提示"));
            assertFalse(row.contains("12-31 23:59"));
            assertTrue(row.contains(EmailFormatter.formatTime(due)));
            assertTrue(DeliveryTimeline.detail(item).contains(EmailFormatter.formatTime(due)));
            assertEquals("UNKNOWN".equals(status), row.contains("重试可能重复"));
        }
    }

    @Test
    public void actionsAreRestrictedToRealRetriesAndReadableSuccessfulSms() {
        assertTrue(new HistoryItem("id", 1, "", "", 0, "SUCCESS", 1, "").canRetryOrResend());
        assertTrue(new HistoryItem("id", 1, "", "", 0, "RETRY_WAIT", 1, "").canRetryOrResend());
        for (String status : new String[]{"QUEUED", "SENDING", "FILTERED", "UNRECOGNIZED"}) {
            assertFalse(new HistoryItem("id", 1, "", "", 0, status, 0, "").canRetryOrResend());
        }
        assertFalse(new HistoryItem("id", 1, "", "", 0, "SUCCESS", 1, "",
                QueueItem.KIND_HEARTBEAT, 1, 1, 1, true).canRetryOrResend());
        assertFalse(new HistoryItem("id", 1, "", "", 0, "SUCCESS", 1, "",
                QueueItem.KIND_SMS, 1, 1, 1, false).canRetryOrResend());
    }
}
