package com.server.smsforwarder;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class BootReceiver extends BroadcastReceiver {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        boolean alarm = ForwardScheduler.ACTION_RECONCILE_QUEUE.equals(action);
        boolean clockChanged = Intent.ACTION_TIME_CHANGED.equals(action);
        if (!alarm && !clockChanged && !Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        PendingResult result = goAsync();
        Context app = context.getApplicationContext();
        long startedAt = SystemClock.elapsedRealtime();
        EXECUTOR.execute(() -> {
            try {
                if (alarm) {
                    ForwardScheduler.cancelEnqueueRecovery(app);
                } else if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                    AppConfig config = AppConfig.load(app);
                    if (config.enabled && config.privacyConsent
                            && SmtpHealthState.VERIFIED.equals(AppConfig.getSmtpVerificationState(app))) {
                        QueueDatabase.get(app).forceReadyNow(System.currentTimeMillis());
                    }
                }
                Future<?> scheduled = ForwardScheduler.reconcile(app);
                if (!alarm && !clockChanged) {
                    if (TravelGuard.isEnabled(app)) {
                        TravelGuard.scheduleHeartbeat(app);
                    }
                    ReadReceiptCleanupWorker.reconcile(app);
                }
                ForwardScheduler.awaitPersistence(app, scheduled, startedAt);
            } catch (RuntimeException error) {
                ForwardScheduler.handleNormalEnqueueFailure(app, error);
            } finally {
                result.finish();
            }
        });
    }
}
