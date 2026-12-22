package com.server.smsforwarder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class DeliveryTimeline {
    private DeliveryTimeline() {}

    static String title(HistoryItem item) {
        switch (item.kind) {
            case QueueItem.KIND_SMS: return "短信";
            case QueueItem.KIND_HEARTBEAT: return "心跳";
            case QueueItem.KIND_ALERT: return "设备提醒";
            case QueueItem.KIND_TEST: return "自检";
            default: return "旧版记录";
        }
    }

    static String caption(HistoryItem item) {
        long timestamp = item.localReceivedAt > 0 ? item.localReceivedAt : item.enqueuedAt;
        if (timestamp <= 0) timestamp = item.receivedAt;
        String time = timestamp <= 0L ? "未记录" :
                new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(timestamp));
        return title(item) + " · " + time;
    }

    static String detail(HistoryItem item) {
        boolean sms = QueueItem.KIND_SMS.equals(item.kind);
        StringBuilder lines = new StringBuilder();
        lines.append(sms ? "短信时间" : HistoryItem.KIND_UNKNOWN.equals(item.kind) ? "原始时间" : "生成时间")
                .append("  ").append(EmailFormatter.formatTime(item.receivedAt));
        if (sms) event(lines, "应用接收", item.localReceivedAt);
        if (!"FILTERED".equals(item.status)) {
            event(lines, "本机入队", item.enqueuedAt);
            event(lines, "最近发送开始", item.lastAttemptAt);
            event(lines, "首次 SMTP 接受", item.succeededAt);
            elapsed(lines, "接收到入队", item.localReceivedAt, item.enqueuedAt);
            elapsed(lines, "入队到最近发送", item.enqueuedAt, item.lastAttemptAt);
            elapsed(lines, "应用接收到首次接受", item.localReceivedAt, item.succeededAt);
            lines.append("\n\n时间以手机时钟为准，排队可能包含重试等待。SMTP 接受不代表邮箱已收到。");
        } else {
            lines.append("\n\n此条未进入发送队列。");
        }
        return lines.toString();
    }

    private static void event(StringBuilder lines, String label, long value) {
        lines.append('\n').append(label).append("  ").append(EmailFormatter.formatTime(value));
    }

    private static void elapsed(StringBuilder lines, String label, long start, long end) {
        if (start <= 0 || end < start) return;
        long ms = end - start;
        lines.append('\n').append(label).append("  ");
        if (ms < 1000) lines.append(ms).append(" 毫秒");
        else if (ms < 60_000) lines.append(String.format(Locale.getDefault(), "%.1f 秒", ms / 1000d));
        else lines.append(ms / 60_000).append(" 分 ").append(ms / 1000 % 60).append(" 秒");
    }
}
