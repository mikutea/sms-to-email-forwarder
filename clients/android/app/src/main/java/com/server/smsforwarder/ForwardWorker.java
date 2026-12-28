package com.server.smsforwarder;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

public final class ForwardWorker extends Worker {
    public ForwardWorker(@NonNull Context appContext, @NonNull WorkerParameters workerParams) {
        super(appContext, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context context = getApplicationContext();
        try {
            if (!ForwardScheduler.isUrgent(getInputData())) {
                // Delayed SMTP jobs persisted by older releases become wake-ups. Only the urgent
                // chain sends, so an old six-hour backoff cannot block a new message or race it.
                long startedAt = SystemClock.elapsedRealtime();
                ForwardScheduler.awaitPersistence(
                        context, ForwardScheduler.scheduleFromQueue(context), startedAt);
                return Result.success();
            }
            ForwardScheduler.acknowledgeUrgentWork(
                    context, ForwardScheduler.urgentReservationToken(getInputData()));
            if (isStopped()) {
                ForwardScheduler.scheduleEnqueueRecovery(context);
                return Result.success();
            }
            ForwardProcessor.ProcessResult result = ForwardProcessor.processReady(
                    context, ForwardProcessor.MAX_LOCAL_BATCH, true, this::isStopped);
            if (!result.paused && (result.hasReady || result.hasPending)) {
                long startedAt = SystemClock.elapsedRealtime();
                ForwardScheduler.awaitPersistence(
                        context, ForwardScheduler.scheduleSuccessor(context, result), startedAt);
            }
            return Result.success();
        } catch (RuntimeException error) {
            // A WorkManager retry here would hold every appended SMS behind the worker's backoff.
            // Recover independently, respecting any outstanding database lease.
            ForwardScheduler.scheduleEnqueueRecovery(context);
            AppConfig.setStatus(context, "后台发送发生本地错误：" + error.getClass().getSimpleName());
            return Result.success();
        }
    }
}
