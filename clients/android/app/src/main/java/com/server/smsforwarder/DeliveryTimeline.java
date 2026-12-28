package com.server.smsforwarder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class DeliveryTimeline {
    private DeliveryTimeline() {}

    static String statusLabel(String status) {
        switch (status) {
            case "SUCCESS": return "SMTP 已接受";
            case "FILTERED": return "已过滤";
            case "OVERFLOW": return "队列已满，未入队";
            case "CANCELLED": return "用户已取消";
            case "UNKNOWN": return "发送结果不明";
            case "SENDING": return "发送中";
            case "RETRY_WAIT": return "等待重试";
            case "QUEUED": return "待发送";
            default: return "状态未记录";
        }
    }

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

    static String rowDetail(HistoryItem item) {
        String detail = item.detail == null ? "" : item.detail;
        if (!"UNKNOWN".equals(item.status) && !"RETRY_WAIT".equals(item.status)) return detail;
        // Older details embed a wall-clock estimate. Prefer the live queue deadline after a
        // clock correction or timezone change, so the summary and timeline cannot disagree.
        int suffix = detail.lastIndexOf(" · 下次自动重试 ");
        if (suffix >= 0 && item.nextAttemptAt > 0) detail = detail.substring(0, suffix);
        if ("UNKNOWN".equals(item.status)) detail += "\n重试可能重复，请先核对邮箱。";
        if (item.nextAttemptAt > 0) {
            detail += "\n最早重试时间 " + EmailFormatter.formatTime(item.nextAttemptAt);
        }
        return detail.trim();
    }

    static String detail(HistoryItem item) {
        boolean sms = QueueItem.KIND_SMS.equals(item.kind);
        StringBuilder lines = new StringBuilder();
        lines.append(sms ? "短信时间" : HistoryItem.KIND_UNKNOWN.equals(item.kind) ? "原始时间" : "生成时间")
                .append("  ").append(EmailFormatter.formatTime(item.receivedAt));
        if (sms) event(lines, "应用接收", item.localReceivedAt);
        if ("OVERFLOW".equals(item.status)) {
            lines.append("\n\n队列容量已满，这条消息未入队，未保存可补发的内容。腾出空间后也无法补发。");
        } else if ("FILTERED".equals(item.status)) {
            lines.append("\n\n此条已被规则过滤，未进入发送队列。");
        } else {
            if ("UNKNOWN".equals(item.status)) {
                lines.append("\n发送结果不明。服务器可能已接受邮件，请核对收件箱。"
                        + "保护期后会自动重试，可能收到重复邮件。");
            } else if ("CANCELLED".equals(item.status)) {
                lines.append("\n用户已清空待发队列，不再重试。已提交的邮件无法撤回。");
            }
            event(lines, "本机入队", item.enqueuedAt);
            event(lines, "最近发送开始", item.lastAttemptAt);
            event(lines, "首次 SMTP 接受", item.succeededAt);
            if (item.nextAttemptAt > 0 && ("UNKNOWN".equals(item.status)
                    || "RETRY_WAIT".equals(item.status))) {
                event(lines, "最早重试时间", item.nextAttemptAt);
            }
            elapsed(lines, "接收到入队", item.localReceivedAt, item.enqueuedAt);
            elapsed(lines, "入队到最近发送", item.enqueuedAt, item.lastAttemptAt);
            elapsed(lines, "应用接收到首次接受", item.localReceivedAt, item.succeededAt);
            lines.append("\n\n时间以手机时钟为准，排队可能包含重试等待。SMTP 接受不代表邮箱已收到。");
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
