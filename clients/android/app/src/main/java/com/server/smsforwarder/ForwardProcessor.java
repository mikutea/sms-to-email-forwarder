package com.server.smsforwarder;

import android.content.Context;

import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.mail.MessagingException;

final class ForwardProcessor {
    static final long MAX_RETRY_MS = TimeUnit.HOURS.toMillis(6L);
    static final int MAX_LOCAL_BATCH = 8;
    private static final int PRIMARY = DeliveryProgress.PRIMARY;
    private static final int BACKUP = DeliveryProgress.BACKUP;

    private ForwardProcessor() {
    }

    interface Sender {
        void send(SmtpProfile profile, QueueItem item) throws MessagingException;
    }

    // java.util.function.BooleanSupplier is unavailable on the minimum Android API (23).
    interface StopSignal {
        boolean getAsBoolean();
    }

    interface TrackedSender {
        void send(SmtpProfile profile, QueueItem item, SmtpMailer.Progress progress)
                throws MessagingException;
    }

    static ProcessResult processReady(Context context, int limit, boolean prioritizeSms) {
        return processReady(context, limit, prioritizeSms, () -> false);
    }

    static ProcessResult processReady(
            Context context, int limit, boolean prioritizeSms, StopSignal stopped) {
        return processTracked(context, QueueDatabase.get(context), limit, prioritizeSms,
                SmtpMailer::send, stopped);
    }

    static ProcessResult processReady(
            Context context, QueueDatabase database, int limit, boolean prioritizeSms, Sender sender) {
        return processReady(context, database, limit, prioritizeSms, sender, () -> false);
    }

    static ProcessResult processReady(Context context, QueueDatabase database, int limit,
                                      boolean prioritizeSms, Sender sender, StopSignal stopped) {
        return processTracked(context, database, limit, prioritizeSms, (profile, item, progress) -> {
            progress.submitting();
            try {
                sender.send(profile, item);
            } catch (MessagingException error) {
                List<String> accepted = SmtpFailure.acceptedRecipients(error);
                if (!accepted.isEmpty()) progress.accepted(accepted);
                throw error;
            }
            progress.accepted(profile.recipients());
        }, stopped);
    }

    static ProcessResult processTracked(Context context, QueueDatabase database, int limit,
                                        boolean prioritizeSms, TrackedSender sender, StopSignal stopped) {
        Login primary = new Login(context, false);
        Login backup = new Login(context, true);
        AppConfig config = AppConfig.load(context);
        if (!config.enabled) {
            // Keep queued data intact, but do not create an immediate WorkManager loop
            // while the owner has deliberately paused forwarding.
            return new ProcessResult(0, database.count() > 0, false, true);
        }
        String validationError = config.validateForForwarding();
        if (validationError != null) {
            AppConfig.setSmtpFailure(context, "配置无效，发送已暂停：" + validationError);
            // Saving a valid configuration or enabling forwarding schedules the queue again.
            return new ProcessResult(0, database.count() > 0, false, true);
        }
        if (stopped.getAsBoolean()) {
            return new ProcessResult(0, database.count() > 0, database.hasReady(System.currentTimeMillis()));
        }

        // Never lease multiple rows for real SMTP. Only a snapshot that rules out every
        // configured connection may combine local bookkeeping. The same snapshot is enforced
        // in send(), even if a deadline expires or a setting changes during the batch.
        boolean localOnly = primary.retryAt > 0L && (!config.usesBackup() || backup.retryAt > 0L);
        int claimLimit = Math.min(limit, localOnly ? MAX_LOCAL_BATCH : 1);
        List<QueueItem> ready = database.claimReady(
                System.currentTimeMillis(), claimLimit, prioritizeSms);
        int processed = 0;
        for (QueueItem item : ready) {
            Delivery delivery = new Delivery(context, database, item, config, sender, stopped);
            Failure failure = delivery.dispatch(primary, backup);
            if (failure != null) {
                int attempts = delivery.started || delivery.progress.interrupted()
                        ? Math.min(item.attempts + 1, 1000) : item.attempts;
                String detail = failure.detail;
                if (delivery.started && !failure.uncertain && !delivery.cancelled) {
                    detail += " · " + NetworkState.diagnosticSummary(context);
                }
                if (failure.uncertain) {
                    database.markUncertain(item, attempts, failure.retryAt, detail);
                } else {
                    database.markRetry(item, attempts, failure.retryAt, detail);
                }
                if (!delivery.cancelled || failure.uncertain) {
                    AppConfig.setSmtpFailure(context, detail + "，已保留在加密队列中重试");
                }
                processed++;
                continue;
            }
            // Local persistence errors are not SMTP rejections. In particular, retrying
            // finalization must never resend a channel already recorded as accepted.
            long smtpAcceptedAt = database.ensureSmtpAcceptedAt(item, delivery.progress.firstAcceptedAt());
            completeAcceptedDelivery(context, database, item, smtpAcceptedAt, delivery.successDetail());
            processed++;
        }
        long finishedAt = System.currentTimeMillis();
        return new ProcessResult(
                processed,
                database.count() > 0,
                database.hasReady(finishedAt));
    }

    private static void completeAcceptedDelivery(
            Context context, QueueDatabase database, QueueItem item, long smtpAcceptedAt, String detail) {
        if (QueueItem.KIND_SMS.equals(item.kind)) {
            synchronized (SmsReadFeature.operationLock()) {
                completeAcceptedDeliveryLocked(context, database, item, smtpAcceptedAt, detail);
            }
            return;
        }
        completeAcceptedDeliveryLocked(context, database, item, smtpAcceptedAt, detail);
    }

    private static void completeAcceptedDeliveryLocked(
            Context context, QueueDatabase database, QueueItem item, long smtpAcceptedAt, String detail) {
        // The terminal history state and pending-row removal are one local transaction. If local
        // persistence fails after SMTP acceptance, the per-target receipts survive.
        database.completeAcceptedDelivery(item, item.attempts, detail, smtpAcceptedAt);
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

    private static final class StopRequested extends RuntimeException {
    }

    private static final class Delivery {
        private final Context context;
        private final QueueDatabase database;
        private final QueueItem item;
        private final AppConfig config;
        private final TrackedSender sender;
        private final StopSignal stopped;
        private final String strategy;
        private final boolean failover;
        private final DeliveryProgress progress;
        private int deliveredMask;
        private boolean started;
        private boolean cancelled;

        Delivery(Context context, QueueDatabase database, QueueItem item, AppConfig config,
                 TrackedSender sender, StopSignal stopped) {
            this.context = context;
            this.database = database;
            this.item = item;
            this.config = config;
            this.sender = sender;
            this.stopped = stopped;
            strategy = config.usesBackup() ? config.dispatchStrategy : AppConfig.STRATEGY_PRIMARY_ONLY;
            failover = AppConfig.STRATEGY_FAILOVER.equals(strategy);
            progress = new DeliveryProgress(database, item, config);
            deliveredMask = currentMask();
        }

        private int currentMask() {
            int mask = progress.complete(config.primaryProfile(), PRIMARY, failover) ? PRIMARY : 0;
            if (config.usesBackup() && progress.complete(config.backupProfile(), BACKUP, failover)) {
                mask |= BACKUP;
            }
            return mask;
        }

        String successDetail() {
            String detail = "SMTP 服务器已接受邮件";
            if (AppConfig.STRATEGY_ALL.equals(strategy)) detail += " · 主备通道均已接受";
            else if (failover && (deliveredMask & BACKUP) != 0) detail += " · 备用通道已接受";
            if (progress.wasUncertain()) detail += " · 此前回执不确定，重试可能重复";
            return detail;
        }

        Failure dispatch(Login primaryLogin, Login backupLogin) {
            if (progress.interrupted()) {
                return uncertain("上次提交中断，无法确认服务器是否已接受邮件，重试可能重复");
            }
            if (deliveryComplete(deliveredMask, strategy)) return null;
            Failure primary = null;
            if ((deliveredMask & PRIMARY) == 0) {
                primary = send(config.primaryProfile(), primaryLogin);
            }
            // ALL explicitly requests two independent deliveries. Failover must never
            // turn an ambiguous primary acknowledgment into an immediate second submit.
            if (!config.usesBackup() || cancelled || deliveryComplete(deliveredMask, strategy)
                    || (deliveredMask & BACKUP) != 0
                    || (failover && primary != null && primary.uncertain)) {
                return primary;
            }
            Failure backup = send(config.backupProfile(), backupLogin);
            if (deliveryComplete(deliveredMask, strategy)) return null;
            return Failure.earlier(primary, backup);
        }

        private Failure uncertain(String detail) {
            return new Failure(System.currentTimeMillis()
                    + retryDelay(item.attempts + 1, "UNCERTAIN", true), detail, true);
        }

        private Failure send(SmtpProfile profile, Login login) {
            int channel = login.backup ? BACKUP : PRIMARY;
            List<String> remaining = progress.remaining(profile, channel, failover);
            if (remaining.isEmpty()) return null;
            if (login.retryAt > 0L) {
                return new Failure(login.retryAt, profile.name + "认证失败，暂停登录（诊断码 AUTH）");
            }
            Submission submission = new Submission(channel, remaining);
            try {
                submission.checkActive();
                if (!started) {
                    database.markAttemptStarted(item, System.currentTimeMillis());
                    started = true;
                }
                sender.send(profile.withRecipients(remaining), item, submission);
            } catch (StopRequested stopped) {
                cancelled = true;
                return new Failure(System.currentTimeMillis(), "后台任务停止或配置已变化，等待重新调度");
            } catch (MessagingException error) {
                String detail = profile.name + " · " + SmtpFailure.describeForRecord(error);
                if (submission.acceptedCount == 0 && SmtpFailure.mayHaveSubmitted(error)) {
                    return uncertain(detail);
                }
                if (submission.inFlight) progress.rejected(channel);
                if (submission.acceptedCount > 0) {
                    detail = profile.name + "部分成功，已接受 " + submission.acceptedCount + "/"
                            + remaining.size() + " 个地址，仅重试未接受的地址 · "
                            + SmtpFailure.describeForRecord(error);
                    ForwardScheduler.authenticationSucceeded(context, login.backup, login.revision);
                }
                String code = SmtpFailure.diagnosticCode(error);
                long now = System.currentTimeMillis();
                long retryAt = "AUTH".equals(code)
                        ? ForwardScheduler.pauseAuthentication(context, login.backup, login.revision, now)
                        : now + retryDelay(item.attempts + 1, code, QueueItem.KIND_SMS.equals(item.kind));
                return new Failure(retryAt, detail);
            }
            if (submission.acceptedCount != remaining.size()) {
                return uncertain(profile.name + "缺少完整收件回执，重试可能重复");
            }
            ForwardScheduler.authenticationSucceeded(context, login.backup, login.revision);
            return null;
        }

        private final class Submission implements SmtpMailer.Progress {
            private final int channel;
            private final List<String> requested;
            private int acceptedCount;
            private boolean inFlight;

            Submission(int channel, List<String> requested) {
                this.channel = channel;
                this.requested = requested;
            }

            @Override
            public void checkActive() {
                if (stopped.getAsBoolean()) throw new StopRequested();
                AppConfig current = AppConfig.load(context);
                if (!current.enabled || !current.privacyConsent || current.deliveryChangedFrom(config)) {
                    throw new StopRequested();
                }
                if (!database.renewLease(item)) throw new IllegalStateException("任务已重新领取或取消");
            }

            @Override
            public void submitting() {
                checkActive();
                progress.submitting(channel);
                inFlight = true;
            }

            @Override
            public void accepted(List<String> accepted) {
                // Never recheck cancellation here. The SMTP server has accepted the data.
                // Commit the receipt separately: a later mask/history failure must not undo it.
                progress.accepted(channel, requested, accepted);
                inFlight = false;
                acceptedCount = accepted.size();
                deliveredMask = currentMask();
                database.ensureSmtpAcceptedAt(item, progress.firstAcceptedAt());
                if (deliveredMask != 0) database.markDelivered(item, deliveredMask);
            }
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
        final boolean uncertain;

        Failure(long retryAt, String detail) {
            this(retryAt, detail, false);
        }

        Failure(long retryAt, String detail, boolean uncertain) {
            this.retryAt = retryAt;
            this.detail = detail;
            this.uncertain = uncertain;
        }

        static Failure earlier(Failure primary, Failure backup) {
            if (primary == null) return backup;
            if (backup == null) return primary;
            if (primary.uncertain != backup.uncertain) return primary.uncertain ? primary : backup;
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
        if ("UNCERTAIN".equals(code)) {
            base = TimeUnit.MINUTES.toMillis(5L);
        } else if ("TLS".equals(code) || "ADDRESS".equals(code) || code.startsWith("SMTP-5")) {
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
        final boolean paused;

        ProcessResult(int processed, boolean hasPending, boolean hasReady) {
            this(processed, hasPending, hasReady, false);
        }

        ProcessResult(int processed, boolean hasPending, boolean hasReady, boolean paused) {
            this.processed = processed;
            this.hasPending = hasPending;
            this.hasReady = hasReady;
            this.paused = paused;
        }
    }
}
