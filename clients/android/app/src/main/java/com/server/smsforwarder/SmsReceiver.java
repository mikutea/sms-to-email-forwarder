package com.server.smsforwarder;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Telephony;
import android.telephony.SmsMessage;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

public final class SmsReceiver extends BroadcastReceiver {
    // A slow WorkManager commit must not keep another broadcast from reaching local storage.
    private static final ExecutorService INBOX = Executors.newFixedThreadPool(2);
    private static final ExecutorService HANDOFF = Executors.newSingleThreadExecutor();
    private static final String FAILURE_PREFS = "sms_reception_failures";
    private static final String LAST_FAILURE = "last_failure";
    private static final String LAST_FAILURE_AT = "last_failure_at";
    private static final String QUEUED_AFTER_FAILURE = "queued_after_failure";
    private static final String DUPLICATES = "duplicates";
    private static long lastRecordedStart = Long.MIN_VALUE;

    private enum Failure {
        PARSE("parse", "解析", "短信无法解析或分段不完整，本条未入队，无法自动补发"),
        SETTINGS("settings", "设置", "转发设置或规则读取失败，本条未入队，无法自动补发"),
        STORAGE("storage", "保存", "无法确认短信已安全保存，本条可能丢失，请核对系统短信和待发队列"),
        OVERFLOW("overflow", "容量", "待发队列已满，本条未入队，正文未保存，无法补发"),
        FILTER_HISTORY("filter_history", "过滤记录", "短信已按规则跳过，过滤记录保存失败");

        final String key;
        final String label;
        final String message;

        Failure(String key, String label, String message) {
            this.key = key;
            this.label = label;
            this.message = message;
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) {
            return;
        }
        long localReceivedAt = System.currentTimeMillis();
        long startedAt = SystemClock.elapsedRealtime();
        Context app = context.getApplicationContext();
        PendingResult pending = goAsync();
        try {
            INBOX.execute(() -> {
                boolean waiting = false;
                try {
                    if (!handle(app, intent, localReceivedAt, startedAt)) {
                        return;
                    }
                    Future<?> task = ForwardScheduler.scheduleFromQueue(app);
                    HANDOFF.execute(() -> {
                        try {
                            ForwardScheduler.awaitPersistence(app, task, startedAt);
                        } finally {
                            pending.finish();
                        }
                    });
                    waiting = true;
                } catch (RuntimeException error) {
                    // The encrypted insert already returned. Do not count a scheduling failure
                    // as an intake failure or repeat a committed insert.
                    ForwardScheduler.scheduleEnqueueRecovery(app);
                } finally {
                    if (!waiting) {
                        pending.finish();
                    }
                }
            });
        } catch (RejectedExecutionException unavailable) {
            try {
                recordFailure(app, Failure.STORAGE);
            } finally {
                pending.finish();
            }
        }
    }

    private static boolean handle(Context context, Intent intent, long localReceivedAt, long startedAt) {
        return receive(context, localReceivedAt, startedAt, () -> decode(intent),
                () -> QueueDatabase.get(context));
    }

    private static SmsReception.Incoming decode(Intent intent) {
        SmsMessage[] parts = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        String original = SmsReception.assemble(parts == null ? 0 : parts.length, index -> {
            SmsMessage part = parts[index];
            return part == null ? null : part.getDisplayMessageBody();
        });
        return new SmsReception.Incoming(parts[0].getDisplayOriginatingAddress(), original,
                parts[0].getTimestampMillis(), SmsReception.simSlot(intent::getIntExtra));
    }

    // Return whether the scheduler should inspect durable work. This is not delivery evidence.
    static boolean receive(Context context, long localReceivedAt, long startedAt,
            SmsReception.Operation<SmsReception.Incoming> decoder,
            SmsReception.Operation<QueueDatabase> database) {
        Failure stage = Failure.SETTINGS;
        try {
            AppConfig config = AppConfig.loadForReception(context);
            if (!config.enabled || !config.privacyConsent) {
                return false;
            }

            stage = Failure.PARSE;
            SmsReception.Incoming incoming = decoder.run();
            String original = incoming.original;
            String sender = incoming.sender;
            boolean timestampMissing = incoming.timestamp <= 0L;
            long receivedAt = timestampMissing ? localReceivedAt : incoming.timestamp;
            int simSlot = incoming.simSlot;

            stage = Failure.SETTINGS;
            RuleConfig rules = RuleConfig.load(context, config);
            MessageFilter.Decision decision = MessageFilter.decide(
                    sender, original, simSlot, localReceivedAt, rules);
            String body = SmsReception.limitBody(MessageFilter.transformBody(original, rules));
            if (decision != MessageFilter.Decision.FORWARD) {
                stage = Failure.FILTER_HISTORY;
                String reason = decisionText(decision);
                boolean recorded = SmsReception.save(startedAt, SystemClock::elapsedRealtime, () -> {
                    String id = QueueDatabase.stableSmsId(sender, original, receivedAt, simSlot);
                    return database.run().recordFiltered(
                            id, receivedAt, localReceivedAt, sender, body, simSlot, reason);
                });
                if (!recorded) {
                    return recordDuplicate(context);
                }
                recordReceipt(context, localReceivedAt, startedAt, reason, false);
                return false;
            }

            stage = Failure.STORAGE;
            QueueDatabase.EnqueueResult result = SmsReception.save(
                    startedAt, SystemClock::elapsedRealtime,
                    () -> SmsReadFeature.enqueueIncomingSms(context, database.run(),
                            sender, body, original, receivedAt, localReceivedAt, simSlot,
                            timestampMissing));
            if (result == QueueDatabase.EnqueueResult.INSERTED) {
                recordReceipt(context, localReceivedAt, startedAt, "新短信已进入本机加密发送队列", true);
                return true;
            }
            if (result == QueueDatabase.EnqueueResult.DUPLICATE) {
                return recordDuplicate(context);
            }

            // Capacity rejection is final for this broadcast even if the history table is full.
            recordFailure(context, Failure.OVERFLOW);
            try {
                SmsReception.save(startedAt, SystemClock::elapsedRealtime, () -> {
                    String id = QueueDatabase.stableSmsId(sender, original, receivedAt, simSlot);
                    database.run().recordOverflow(
                            id, receivedAt, localReceivedAt, sender, simSlot);
                    return null;
                });
            } catch (RuntimeException ignored) {
                // The independent counter already records this rejection without any SMS data.
            }
            return true; // Give the already-persisted backlog a chance to drain.
        } catch (RuntimeException error) {
            recordFailure(context, stage);
            // A failure during commit may have left a durable row. Reconcile only saved work.
            return stage == Failure.STORAGE;
        }
    }

    private static synchronized void recordReceipt(
            Context context, long localReceivedAt, long startedAt, String status, boolean queued) {
        if (queued) {
            try {
                SharedPreferences prefs = statistics(context);
                if (prefs.contains(LAST_FAILURE) && !prefs.getBoolean(QUEUED_AFTER_FAILURE, false)) {
                    prefs.edit().putBoolean(QUEUED_AFTER_FAILURE, true).apply();
                }
            } catch (RuntimeException ignored) {
                // This optional indicator is independent of the queue and the receipt proof.
            }
        }
        if (startedAt < lastRecordedStart) {
            return;
        }
        try {
            AppConfig.setSmsReceived(context, localReceivedAt);
            lastRecordedStart = startedAt;
        } catch (RuntimeException ignored) {
            // Receipt indicators are optional once the encrypted item has been committed.
        }
        setStatus(context, status);
    }

    private static void setStatus(Context context, String status) {
        try {
            AppConfig.setStatus(context, status);
        } catch (RuntimeException ignored) {
            // Status preferences must never delay or cancel a durable queue handoff.
        }
    }

    private static synchronized void recordFailure(Context context, Failure reason) {
        try {
            SharedPreferences prefs = statistics(context);
            prefs.edit().putLong(reason.key, nextCount(prefs, reason.key))
                    .putLong(LAST_FAILURE_AT, System.currentTimeMillis())
                    .putBoolean(QUEUED_AFTER_FAILURE, false)
                    .putString(LAST_FAILURE, reason.key).apply();
        } catch (RuntimeException ignored) {
            // A storage failure can also affect preferences. Never fall back to plaintext.
        }
        setStatus(context, reason.message);
    }

    private static SharedPreferences statistics(Context context) {
        return context.getSharedPreferences(FAILURE_PREFS, Context.MODE_PRIVATE);
    }

    private static long nextCount(SharedPreferences prefs, String key) {
        long count = prefs.getLong(key, 0L);
        return count == Long.MAX_VALUE ? count : count + 1L;
    }

    private static synchronized boolean recordDuplicate(Context context) {
        try {
            SharedPreferences prefs = statistics(context);
            prefs.edit().putLong(DUPLICATES, nextCount(prefs, DUPLICATES)).apply();
        } catch (RuntimeException ignored) {
            // Duplicate counters do not affect whether the existing row should be scheduled.
        }
        setStatus(context, "重复短信广播已忽略");
        return ForwardScheduler.shouldReconcileAfterDuplicate(QueueDatabase.EnqueueResult.DUPLICATE);
    }

    static String duplicateSummary(Context context) {
        try {
            long count = statistics(context).getLong(DUPLICATES, 0L);
            return count > 0L ? "已忽略重复广播 " + count + " 次" : "";
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    static String failureSummary(Context context) {
        try {
            SharedPreferences prefs = statistics(context);
            String last = prefs.getString(LAST_FAILURE, "");
            StringBuilder summary = new StringBuilder();
            String message = "";
            for (Failure reason : Failure.values()) {
                long count = prefs.getLong(reason.key, 0L);
                if (count <= 0L) {
                    continue;
                }
                summary.append(summary.length() == 0 ? "接收异常累计 · " : " · ")
                        .append(reason.label).append(' ').append(count).append(" 次");
                if (reason.key.equals(last)) {
                    message = reason.message;
                }
            }
            if (!message.isEmpty()) {
                summary.append("。最近一次");
                long at = prefs.getLong(LAST_FAILURE_AT, 0L);
                if (at > 0L) {
                    summary.append(' ').append(new SimpleDateFormat(
                            "yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(at)));
                }
                summary.append(" · ").append(message);
                if (prefs.getBoolean(QUEUED_AFTER_FAILURE, false)) {
                    summary.append("。此后已有新短信入队");
                }
            }
            return summary.toString();
        } catch (RuntimeException ignored) {
            return "暂时无法读取短信接收异常统计";
        }
    }

    static String decisionText(MessageFilter.Decision decision) {
        switch (decision) {
            case SENDER_NOT_ALLOWED:
                return "短信因发送方未命中白名单而跳过";
            case SENDER_BLOCKED:
                return "短信因发送方命中黑名单而跳过";
            case POSSIBLE_OTP:
                return "疑似验证码短信已按隐私规则跳过";
            case MODE_NOT_MATCHED:
                return "短信类型未命中转发模式";
            case BODY_NOT_MATCHED:
                return "短信正文未命中关键词或正则规则";
            case BODY_BLOCKED:
                return "短信正文命中排除关键词";
            case SIM_UNKNOWN:
                return "系统未提供有效 SIM 卡槽，无法匹配指定 SIM 规则";
            case SIM_NOT_MATCHED:
                return "短信 SIM 卡槽未命中转发规则";
            case OUTSIDE_SCHEDULE:
                return "本机收到短信时不在规则生效时段";
            default:
                return "短信已按规则跳过";
        }
    }
}
