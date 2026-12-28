package com.server.smsforwarder;

import android.content.Context;

/** Fixed, redacted explanations shared by the queue screen and diagnostics. */
final class DeliveryNotice {
    private DeliveryNotice() {}

    static String summary(Context context, AppConfig config, int pending, boolean nearCapacity) {
        return summary(config, pending, nearCapacity,
                ForwardScheduler.authenticationRetryAt(context, false),
                config.usesBackup() ? ForwardScheduler.authenticationRetryAt(context, true) : 0L,
                SmsReceiver.failureSummary(context));
    }

    static String summary(AppConfig config, int pending, boolean nearCapacity, long primaryRetryAt,
                          long backupRetryAt, String reception) {
        StringBuilder notice = new StringBuilder();
        if (pending > 0) {
            String error = config.validateForForwarding();
            if (!config.enabled) {
                append(notice, "自动转发已暂停，" + pending + " 条待发消息会保留到重新启用。");
            } else if (error != null) {
                append(notice, "有 " + pending + " 条待发消息，配置无效，发送已暂停。" + error + "。");
            }
        }
        if (nearCapacity) {
            append(notice, "待发队列接近或已达上限。短信常规容量为 500 条，最多另有 50 条应急空间，"
                    + "还受总条数和密文大小限制。请检查网络和邮箱，容量用尽后新短信无法入队或补发。");
        }
        append(notice, authentication(primaryRetryAt, backupRetryAt));
        append(notice, reception);
        return notice.toString();
    }

    static String authentication(long primaryRetryAt, long backupRetryAt) {
        StringBuilder notice = new StringBuilder();
        if (primaryRetryAt > 0) append(notice, cooldown("主通道", primaryRetryAt));
        if (backupRetryAt > 0) append(notice, cooldown("备用通道", backupRetryAt));
        if (notice.length() > 0) {
            append(notice, "请核对登录信息。立即重试、修改收发地址或投递策略都不会解除认证冷却。");
        }
        return notice.toString();
    }

    private static String cooldown(String name, long time) {
        return name + "认证失败，冷却至 " + EmailFormatter.formatTime(time) + "。";
    }

    private static void append(StringBuilder notice, String line) {
        if (line.isEmpty()) return;
        if (notice.length() > 0) notice.append('\n');
        notice.append(line);
    }
}
