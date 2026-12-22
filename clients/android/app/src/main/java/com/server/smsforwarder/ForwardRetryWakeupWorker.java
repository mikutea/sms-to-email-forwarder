package com.server.smsforwarder;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/**
 * Owns only an urgent retry delay. SMTP is always performed by the serialized urgent chain,
 * so replacing this wake-up request cannot interrupt an in-flight delivery.
 */
public final class ForwardRetryWakeupWorker extends Worker {
    public ForwardRetryWakeupWorker(
            @NonNull Context appContext,
            @NonNull WorkerParameters workerParams) {
        super(appContext, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context context = getApplicationContext();
        long startedAt = SystemClock.elapsedRealtime();
        ForwardScheduler.awaitPersistence(
                context, ForwardScheduler.scheduleFromQueue(context), startedAt);
        return Result.success();
    }
}
