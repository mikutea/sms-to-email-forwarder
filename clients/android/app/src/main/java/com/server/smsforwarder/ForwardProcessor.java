package com.server.smsforwarder;

import android.content.Context;

import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.mail.MessagingException;

final class ForwardProcessor {
    static final long MAX_RETRY_MS = TimeUnit.HOURS.toMillis(6L);
    static final int MAX_LOCAL_BATCH = 8;
    private static final int PRIMARY = 1;
    private static final int BACKUP = 2;

    private ForwardProcessor() {
    }

    interface Sender {
        void send(SmtpProfile profile, QueueItem item) throws MessagingException;
    }

    static ProcessResult processReady(Context context, int limit, boolean prioritizeSms) {
        return processReady(context, QueueDatabase.get(context), limit, prioritizeSms, SmtpMailer::send);
    }

    static ProcessResult processReady(
            Context context, QueueDatabase database, int limit, boolean prioritizeSms, Sender sender) {
        Login primary = new Login(context, false);
        Login backup = new Login(context, true);
        AppConfig config = AppConfig.load(context);
        if (!config.enabled) {
            // Keep queued data intact, but do not create an immediate WorkManager loop
            // while the owner has deliberately paused forwarding.
            return new ProcessResult(0, false, false);
        }
        String validationError = config.validateForForwarding();
        if (validationError != null) {
            AppConfig.setSmtpFailure(context, "配置无效，发送已暂停：" + validationError);
            // Saving a valid configuration or enabling forwarding schedules the queue again.
            return new ProcessResult(0, false, false);
        }

        // Never lease multiple rows for real SMTP. Only a snapshot that rules out every
        // configured connection may combine local bookkeeping. The same snapshot is enforced
        // in send(), even if a deadline expires or a setting changes during the batch.
        boolean localOnly = primary.retryAt > 0L && (!usesBackup(config) || backup.retryAt > 0L);
        int claimLimit = Math.min(limit, localOnly ? MAX_LOCAL_BATCH : 1);
        List<QueueItem> ready = database.claimReady(
                System.currentTimeMillis(), claimLimit, prioritizeSms);
        int processed = 0;
        for (QueueItem item : ready) {
            Delivery delivery = new Delivery(context, database, item, sender);
            Failure failure = delivery.dispatch(config, primary, backup);
            if (failure != null) {
                int attempts = delivery.started ? Math.min(item.attempts + 1, 1000) : item.attempts;
                String detail = failure.detail;
                if (delivery.started) {
                    detail += " · " + NetworkState.diagnosticSummary(context);
                }
                database.markRetry(item.id, attempts, failure.retryAt, detail);
                AppConfig.setSmtpFailure(context, detail + "，已保留在加密队列中重试");
                processed++;
                continue;
            }
            // Local persistence errors are not SMTP rejections. In particular, retrying
            // finalization must never resend a channel already recorded as accepted.
            long smtpAcceptedAt = database.ensureSmtpAcceptedAt(
                    item.id, delivery.acceptedAt > 0L ? delivery.acceptedAt : System.currentTimeMillis());
            completeAcceptedDelivery(context, database, item, smtpAcceptedAt);
            processed++;
        }
        long finishedAt = System.currentTimeMillis();
        return new ProcessResult(
                processed,
                database.count() > 0,
                database.hasReady(finishedAt));
    }

    private static void completeAcceptedDelivery(
            Context context, QueueDatabase database, QueueItem item, long smtpAcceptedAt) {
        if (QueueItem.KIND_SMS.equals(item.kind)) {
            synchronized (SmsReadFeature.operationLock()) {
                completeAcceptedDeliveryLocked(context, database, item, smtpAcceptedAt);
            }
            return;
        }
        completeAcceptedDeliveryLocked(context, database, item, smtpAcceptedAt);
    }

    private static void completeAcceptedDeliveryLocked(
            Context context, QueueDatabase database, QueueItem item, long smtpAcceptedAt) {
        // The terminal history state and pending-row removal are one local transaction. If local
        // persistence fails after SMTP acceptance, the delivered-channel mask already prevents
        // an automatic SMTP resend while the worker retries this finalization.
        database.completeAcceptedDelivery(
                item.id,
                item.attempts,
                "SMTP 服务器已接受邮件",
                smtpAcceptedAt);
        if (QueueItem.KIND_SMS.equals(item.kind)) {
            startReadLinkBestEffort(context, database, item);
            AppConfig.setSmsForwarded(context, item.localReceivedAt, smtpAcceptedAt);
        }
        AppConfig.setSuccess(context, successMessage(item.kind));
    }

    static String successMessage(String kind) {
        switch (kind) {
            case QueueItem.KIND_SMS:
                return "短信已被 SMTP 服务器接受";
            case QueueItem.KIND_HEARTBEAT:
                return "设备心跳已被 SMTP 服务器接受";
            case QueueItem.KIND_ALERT:
                return "设备提醒已被 SMTP 服务器接受";
            case QueueItem.KIND_TEST:
                return "SMTP 测试邮件已发送";
            default:
                return "邮件已被 SMTP 服务器接受";
        }
    }

    private static void startReadLinkBestEffort(
            Context context, QueueDatabase database, QueueItem item) {
        try {
            SmsReadFeature.onForwardSuccess(context, database, item);
        } catch (RuntimeException ignored) {
            // Delivery is final. Read linkage is optional and must never requeue an email that
            // the SMTP server already accepted. The base success detail remains authoritative.
            try {
                SmsReadFeature.recordReadLinkUnavailable(context, database, item.id);
            } catch (RuntimeException databaseUnavailable) {
                // There is no safe local recovery action here; importantly, do not retry SMTP.
            }
        }
        try {
            // If receipt insertion succeeded but cleanup scheduling failed, still give the
            // listener an immediate chance to process the durable request.
            SmsNotificationListener.requestProcessing(context);
        } catch (RuntimeException ignored) {
            // Notification linkage remains best-effort after final SMTP acceptance.
        }
    }

    private static boolean usesBackup(AppConfig config) {
        return config.backupEnabled && !AppConfig.STRATEGY_PRIMARY_ONLY.equals(config.dispatchStrategy);
    }

    private static final class Login {
        final boolean backup;
        final long revision;
        final long retryAt;

        Login(Context context, boolean backup) {
            this.backup = backup;
            this.revision = ForwardScheduler.authenticationRevision(context, backup);
            this.retryAt = ForwardScheduler.authenticationRetryAt(context, backup);
        }
    }

    private static final class Delivery {
        private final Context context;
        private final QueueDatabase database;
        private final QueueItem item;
        private final Sender sender;
        private int deliveredMask;
        private long acceptedAt;
        private boolean started;

        Delivery(Context context, QueueDatabase database, QueueItem item, Sender sender) {
            this.context = context;
            this.database = database;
            this.item = item;
            this.sender = sender;
            deliveredMask = item.deliveredMask;
            acceptedAt = item.smtpAcceptedAt;
        }

        Failure dispatch(AppConfig config, Login primaryLogin, Login backupLogin) {
            boolean useBackup = usesBackup(config);
            String strategy = useBackup ? config.dispatchStrategy : AppConfig.STRATEGY_PRIMARY_ONLY;
            // In failover mode even a backup-only acceptance is terminal, including after a
            // crash between marking that channel and finalizing the history transaction.
            if (deliveryComplete(deliveredMask, strategy)) {
                return null;
            }
            Failure primary = null;
            if ((deliveredMask & PRIMARY) == 0) {
                primary = send(config.primaryProfile(), primaryLogin);
            }
            if (!useBackup || deliveryComplete(deliveredMask, strategy)
                    || (deliveredMask & BACKUP) != 0) {
                return primary;
            }
            Failure backup = send(config.backupProfile(), backupLogin);
            if (deliveryComplete(deliveredMask, strategy)) {
                return null;
            }
            // A failed login on one channel must not impose a six-hour delay on a transient
            // network failure on the other. Each channel enforces its own login deadline.
            return Failure.earlier(primary, backup);
        }

        private Failure send(SmtpProfile profile, Login login) {
            boolean backup = login.backup;
            if (login.retryAt > 0L) {
                return new Failure(login.retryAt, (backup ? "备用" : "主") + "通道认证失败，暂停登录（诊断码 AUTH）");
            }
            if (!started) {
                database.markAttemptStarted(item.id, System.currentTimeMillis());
                started = true;
            }
            try {
                sender.send(profile, item);
            } catch (MessagingException | RuntimeException error) {
                String code = SmtpFailure.diagnosticCode(error);
                long now = System.currentTimeMillis();
                long retryAt = "AUTH".equals(code)
                        ? ForwardScheduler.pauseAuthentication(context, backup, login.revision, now)
                        : now + retryDelay(item.attempts + 1, code, QueueItem.KIND_SMS.equals(item.kind));
                return new Failure(retryAt, (backup ? "备用通道" : "主通道")
                        + " · " + SmtpFailure.describeForRecord(error));
            }
            deliveredMask |= backup ? BACKUP : PRIMARY;
            acceptedAt = database.markDelivered(item.id, deliveredMask);
            ForwardScheduler.authenticationSucceeded(context, backup, login.revision);
            return null;
        }
    }

    static boolean deliveryComplete(int deliveredMask, String strategy) {
        int accepted = deliveredMask & (PRIMARY | BACKUP);
        if (AppConfig.STRATEGY_ALL.equals(strategy)) return accepted == (PRIMARY | BACKUP);
        if (AppConfig.STRATEGY_FAILOVER.equals(strategy)) return accepted != 0;
        return (accepted & PRIMARY) != 0;
    }

    static final class Failure {
        final long retryAt;
        final String detail;

        Failure(long retryAt, String detail) {
            this.retryAt = retryAt;
            this.detail = detail;
        }

        static Failure earlier(Failure primary, Failure backup) {
            if (primary == null) return backup;
            if (backup == null) return primary;
            return primary.retryAt <= backup.retryAt ? primary : backup;
        }
    }

    static long retryDelay(int attempts, boolean authenticationFailure) {
        return retryDelay(attempts, authenticationFailure ? "AUTH" : "UNKNOWN", false);
    }

    static long authenticationRetryDelay(int failures) {
        if (failures <= 1) return TimeUnit.MINUTES.toMillis(15L);
        if (failures == 2) return TimeUnit.HOURS.toMillis(1L);
        return MAX_RETRY_MS;
    }

    static long retryDelay(int attempts, String code, boolean sms) {
        if ("AUTH".equals(code)) {
            return authenticationRetryDelay(attempts);
        }
        long base = 30_000L;
        long cap = MAX_RETRY_MS;
        if ("TLS".equals(code) || "ADDRESS".equals(code) || code.startsWith("SMTP-5")) {
            base = TimeUnit.MINUTES.toMillis(30L);
        } else if ("NET-BLOCKED".equals(code)) {
            base = TimeUnit.MINUTES.toMillis(15L);
        } else if (code.startsWith("SMTP-4")) {
            base = TimeUnit.MINUTES.toMillis(2L);
            cap = TimeUnit.HOURS.toMillis(2L);
        } else if ("DNS".equals(code) || "TIMEOUT".equals(code) || "NO-ROUTE".equals(code)
                || "CONNECT".equals(code) || "CONNECTION-RESET".equals(code)
                || "CONNECTION-CLOSED".equals(code)) {
            base = sms ? 15_000L : 30_000L;
            cap = TimeUnit.MINUTES.toMillis(sms ? 30L : 120L);
        }
        int shift = Math.min(Math.max(attempts, 1) - 1, 10);
        return Math.min(cap, base << shift);
    }

    static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return error.getClass().getSimpleName();
        }
        message = message.replace('\r', ' ').replace('\n', ' ');
        return message.length() > 160 ? message.substring(0, 160) : message;
    }

    static final class ProcessResult {
        final int processed;
        final boolean hasPending;
        final boolean hasReady;

        ProcessResult(int processed, boolean hasPending, boolean hasReady) {
            this.processed = processed;
            this.hasPending = hasPending;
            this.hasReady = hasReady;
        }
    }
}
