package com.server.smsforwarder;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.PowerManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.ArrayList;
import java.util.List;

final class DeviceHealth {
    final boolean smsPermission;
    final boolean forwardingEnabled;
    final boolean smtpValid;
    final boolean smtpVerified;
    final boolean smtpFailed;
    final String smtpLabel;
    final boolean connected;
    final boolean batteryExempt;
    final boolean backgroundConfirmed;
    final int batteryPercent;
    final boolean charging;
    final int pendingCount;
    final PendingStats pendingStats;
    final long lastSuccessAt;
    final SmsEvidence sms;
    final int quarantined;
    final long oldestPendingSms;
    final long primaryRetryAt;
    final long backupRetryAt;
    final String networkLabel;
    final boolean backgroundDataRestricted;

    private DeviceHealth(
            boolean smsPermission,
            boolean forwardingEnabled,
            boolean smtpValid,
            boolean smtpVerified,
            boolean smtpFailed,
            String smtpLabel,
            boolean connected,
            boolean batteryExempt,
            boolean backgroundConfirmed,
            int batteryPercent,
            boolean charging,
            PendingStats pendingStats,
            long lastSuccessAt,
            SmsEvidence sms,
            int quarantined,
            long oldestPendingSms,
            long primaryRetryAt,
            long backupRetryAt,
            String networkLabel,
            boolean backgroundDataRestricted) {
        this.smsPermission = smsPermission;
        this.forwardingEnabled = forwardingEnabled;
        this.smtpValid = smtpValid;
        this.smtpVerified = smtpVerified;
        this.smtpFailed = smtpFailed;
        this.smtpLabel = smtpLabel;
        this.connected = connected;
        this.batteryExempt = batteryExempt;
        this.backgroundConfirmed = backgroundConfirmed;
        this.batteryPercent = batteryPercent;
        this.charging = charging;
        this.pendingStats = pendingStats;
        this.pendingCount = pendingStats.total;
        this.lastSuccessAt = lastSuccessAt;
        this.sms = sms;
        this.quarantined = quarantined;
        this.oldestPendingSms = oldestPendingSms;
        this.primaryRetryAt = primaryRetryAt;
        this.backupRetryAt = backupRetryAt;
        this.networkLabel = networkLabel;
        this.backgroundDataRestricted = backgroundDataRestricted;
    }

    static DeviceHealth inspect(Context context) {
        AppConfig config = AppConfig.load(context);
        BatterySnapshot battery = readBattery(context);
        NetworkState.Snapshot network = NetworkState.inspect(context);
        boolean smtpConfigured = config.validateForForwarding() == null;
        SmtpHealthState smtpState = SmtpHealthState.from(
                smtpConfigured,
                AppConfig.getSmtpVerificationState(context));
        PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean exempt = powerManager != null
                && powerManager.isIgnoringBatteryOptimizations(context.getPackageName());
        QueueDatabase db = QueueDatabase.get(context);
        PendingStats pendingStats = db.pendingStats();
        return new DeviceHealth(
                context.checkSelfPermission(Manifest.permission.RECEIVE_SMS)
                        == PackageManager.PERMISSION_GRANTED,
                config.enabled,
                smtpConfigured,
                smtpState.verified,
                smtpState.failed,
                smtpState.label,
                network.usableForBackground,
                exempt,
                TravelGuard.isBackgroundConfirmed(context),
                battery.percent,
                battery.charging,
                pendingStats,
                AppConfig.getLastSuccessAt(context),
                AppConfig.smsEvidence(context, System.currentTimeMillis()),
                db.quarantinedCount(),
                db.oldestPendingSmsAt(),
                ForwardScheduler.authenticationRetryAt(context, false),
                config.backupEnabled && !AppConfig.STRATEGY_PRIMARY_ONLY.equals(config.dispatchStrategy)
                        ? ForwardScheduler.authenticationRetryAt(context, true) : 0L,
                network.label,
                network.backgroundRestricted);
    }

    boolean readyForTravel() {
        return travelBlockers().isEmpty();
    }

    List<String> travelBlockers() {
        List<String> blockers = new ArrayList<>();
        if (!smsPermission) blockers.add("允许接收短信");
        if (!forwardingEnabled) blockers.add("启用自动转发");
        if (!smtpValid) {
            blockers.add("完成 SMTP 配置");
        } else if (!smtpVerified) {
            blockers.add(smtpFailed ? "修复并重新测试 SMTP" : "测试并验证 SMTP");
        }
        if (!connected) blockers.add(backgroundDataRestricted ? "允许后台联网" : "恢复可用网络");
        if (primaryRetryAt > 0) blockers.add("核对主通道认证，预计 " + clock(primaryRetryAt) + " 后重试");
        if (backupRetryAt > 0) blockers.add("核对备用通道认证，预计 " + clock(backupRetryAt) + " 后重试");
        if (!batteryExempt) blockers.add("允许忽略电池优化");
        if (!backgroundConfirmed) blockers.add("确认厂商后台启动设置");
        if (quarantined > 0) blockers.add("查看 " + quarantined + " 条暂时无法解密的待发记录");
        if (sms.overdue(oldestPendingSms)) blockers.add("检查已等待 5 分钟以上的短信");
        if (!sms.hasProof()) blockers.add("用一条新短信验证接收和投递");
        return blockers;
    }

    String attention() {
        List<String> blockers = travelBlockers();
        if (!blockers.isEmpty()) return "请" + blockers.get(0);
        if (sms.checkReception()) return "本轮试投尚未收到短信广播，请检查系统信息与转发权限";
        if (!sms.recentProof()) return "近 24 小时没有新的短信投递验证，建议锁屏试投";
        return "";
    }

    private static String clock(long timestamp) {
        return timestamp <= 0 ? "未记录" : new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                .format(new Date(timestamp));
    }

    String summary() {
        String lastSuccess = lastSuccessAt == 0L
                ? "尚未成功"
                : new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                        .format(new Date(lastSuccessAt));
        String warning = attention();
        return "短信权限：" + yesNo(smsPermission)
                + "\n自动转发：" + yesNo(forwardingEnabled)
                + "\nSMTP 状态：" + smtpLabel
                + "\n网络：" + networkLabel
                + "\n电量：" + (batteryPercent < 0 ? "未知" : batteryPercent + "%")
                + (charging ? "（充电中）" : "（未充电）")
                + "\n电池优化豁免：" + yesNo(batteryExempt)
                + "\n华为后台设置：" + (backgroundConfirmed ? "用户已确认" : "尚未确认")
                + "\n待发送：" + pendingCount + " 条（" + pendingStats.compactLabel() + "）"
                + "\n最近 SMTP 成功：" + lastSuccess
                + "\n最近接收短信广播：" + clock(sms.lastReceivedAt)
                + "\n最近成功短信的接收时间：" + clock(sms.verifiedReceipt)
                + "\n该短信的 SMTP 接受时间：" + clock(sms.verifiedAcceptance)
                + "\n暂时无法解密：" + quarantined + " 条"
                + (oldestPendingSms > 0 ? "\n最早待发短信：" + clock(oldestPendingSms) : "")
                + (warning.isEmpty() ? "" : "\n守护提示：" + warning);
    }

    private static BatterySnapshot readBattery(Context context) {
        Intent batteryIntent = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (batteryIntent == null) {
            return new BatterySnapshot(-1, false);
        }
        int level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int percent = level < 0 || scale <= 0 ? -1 : Math.round(level * 100f / scale);
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        return new BatterySnapshot(percent, charging);
    }

    private static String yesNo(boolean value) {
        return value ? "正常" : "未完成";
    }

    private static final class BatterySnapshot {
        final int percent;
        final boolean charging;

        BatterySnapshot(int percent, boolean charging) {
            this.percent = percent;
            this.charging = charging;
        }
    }
}
