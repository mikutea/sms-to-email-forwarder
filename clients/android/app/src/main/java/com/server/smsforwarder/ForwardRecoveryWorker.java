package com.server.smsforwarder;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/** Restores missing queue work without bypassing delivery leases or retry deadlines. */
public final class ForwardRecoveryWorker extends Worker {
    public ForwardRecoveryWorker(
            @NonNull Context appContext, @NonNull WorkerParameters workerParams) {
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
