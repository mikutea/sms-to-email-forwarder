package com.server.smsforwarder;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.Operation;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class ForwardScheduler {
    private static final long MIN_BACKOFF_MS = 30_000L;
    private static final long ENQUEUE_RECOVERY_DELAY_MS = 60_000L;
    private static final long EMPTY_CLAIM_DELAY_MS = 5_000L;
    private static final long PERSISTENCE_TIMEOUT_MS = 5_000L;
    private static final int ENQUEUE_RECOVERY_REQUEST_CODE = 0x594a;
    static final String ACTION_RECONCILE_QUEUE =
            "com.server.smsforwarder.action.RECONCILE_QUEUE";
    // Older chains may still carry WorkManager backoff or pre-S expedited requests. Their
    // workers only trigger reconciliation and cannot delay or race the new SMTP chain.
    static final String URGENT_WORK_NAME = "sms_forwarding_queue_urgent_v2";
    static final String RETRY_WAKEUP_WORK_NAME = "sms_forwarding_queue_urgent_retry_wakeup";
    static final String RECOVERY_WORK_NAME = "sms_forwarding_queue_recovery";
    private static final String KEY_URGENT = "urgent_queue_lane_v2";
    private static final String KEY_URGENT_RESERVATION_TOKEN = "urgent_reservation_token";
    private static final String SCHEDULER_PREFS = "forward_scheduler";
    private static final String KEY_PENDING_URGENT_TOKEN = "pending_urgent_token";
    private static final String KEY_PENDING_URGENT_OWNER = "pending_urgent_owner";
    private static final Object URGENT_SCHEDULE_LOCK = new Object();
    private static final String PROCESS_URGENT_TOKEN = UUID.randomUUID().toString();
    // Keep WorkManager queries and writes ordered and off both the UI and WorkManager executors.
    // No SMTP operation runs on this executor.
    private static final ExecutorService SCHEDULER = Executors.newSingleThreadExecutor();
    private static long alarmDueAt;
    private static int consecutiveFailures;

    private ForwardScheduler() {
    }

    static void schedule(Context context) {
        scheduleFromQueue(context);
    }

    static int retryAllNow(Context context) {
        QueueDatabase database = QueueDatabase.get(context);
        int released = database.forceReadyNow(System.currentTimeMillis());
        if (released > 0) {
            schedule(context);
        }
        return released;
    }

    static boolean retryNow(Context context, String id) {
        boolean released = QueueDatabase.get(context).forceReadyNow(id, System.currentTimeMillis());
        if (released) {
            schedule(context);
        }
        return released;
    }

    static Future<?> reconcile(Context context) {
        return submit(context, true, false);
    }

    static boolean shouldReconcileAfterDuplicate(QueueDatabase.EnqueueResult result) {
        return result == QueueDatabase.EnqueueResult.DUPLICATE;
    }

    static boolean isRetryOnlyHistoryStatus(String status) {
        // A stale RETRY_WAIT row may disappear after the screen was rendered because a worker
        // completed delivery. It must never fall through to the explicit historical-resend path.
        return "RETRY_WAIT".equals(status);
    }

    static boolean isExplicitHistoryResendStatus(String status) {
        // Intermediate queue states are not user-resend candidates. Only an already terminal,
        // successful history record offers the deliberately explicit resend action.
        return "SUCCESS".equals(status);
    }

    static Future<?> scheduleFromQueue(Context context) {
        return submit(context, false, false);
    }

    static Future<?> scheduleSuccessor(Context context, ForwardProcessor.ProcessResult result) {
        // A bounded batch of unreadable rows may yield no claim and still leave more rows ready.
        // Yield briefly in that case, without placing a delay on the SMTP chain itself.
        return submit(context, false, result.processed == 0 && result.hasReady);
    }

    private static Future<?> submit(
            Context context, boolean refreshRegistration, boolean yieldAfterEmptyClaim) {
        Context app = context.getApplicationContext();
        return SCHEDULER.submit(() -> {
            try {
                AppConfig config = AppConfig.load(app);
                boolean enabled = config.enabled && config.privacyConsent;
                if (!enabled) {
                    maintainRecovery(app, false);
                    cancelEnqueueRecovery(app);
                    return;
                }
                try {
                    reconcileQueue(app, yieldAfterEmptyClaim);
                } finally {
                    // A failed periodic registration must not prevent an immediate handoff.
                    if (refreshRegistration) maintainRecovery(app, true);
                }
                synchronized (ForwardScheduler.class) {
                    consecutiveFailures = 0;
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                handleNormalEnqueueFailure(app, error);
            } catch (ExecutionException | TimeoutException | RuntimeException error) {
                handleNormalEnqueueFailure(app, error);
            }
        });
    }

    private static void maintainRecovery(Context context, boolean enabled)
            throws InterruptedException, ExecutionException, TimeoutException {
        WorkManager manager = WorkManager.getInstance(context);
        if (!enabled) {
            // Never cancel a worker performing SMTP. It checks the configuration before claiming.
            persist(manager.cancelUniqueWork(RECOVERY_WORK_NAME));
            persist(manager.cancelUniqueWork(RETRY_WAKEUP_WORK_NAME));
            return;
        }
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                ForwardRecoveryWorker.class, 1L, TimeUnit.HOURS)
                .setInitialDelay(1L, TimeUnit.HOURS)
                .setConstraints(connected())
                .build();
        // This survives a process kill between committing a queue row and scheduling its worker.
        // KEEP preserves the original deadline when the user repeatedly opens the app.
        persist(manager.enqueueUniquePeriodicWork(
                RECOVERY_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request));
    }

    private static void reconcileQueue(Context context, boolean yieldAfterEmptyClaim)
            throws InterruptedException, ExecutionException, TimeoutException {
        QueueDatabase database = QueueDatabase.get(context);
        long due = database.earliestRunnableAt();
        long now = System.currentTimeMillis();
        if (due == 0L && !database.hasReady(now)) {
            return;
        }
        WorkManager manager = WorkManager.getInstance(context);
        if (due > now || yieldAfterEmptyClaim) {
            long wakeAt = yieldAfterEmptyClaim ? Math.max(due, now + EMPTY_CLAIM_DELAY_MS) : due;
            if (!hasPendingTag(manager, wakeupTag(wakeAt), false)) {
                persist(scheduleWakeup(context, wakeAt));
            }
            return;
        }

        // A process token alone cannot detect a request cancelled before doWork(), or a lost
        // enqueue in this very process. Verify the exact reserved request, including after restart.
        if (hasPendingUrgentWork(context, manager)) {
            return;
        }
        String token = reserveUrgentWork(context);
        if (token.isEmpty()) {
            return;
        }
        try {
            persist(manager.enqueueUniqueWork(
                    URGENT_WORK_NAME,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    buildRequest(token)));
        } catch (ExecutionException | RuntimeException error) {
            acknowledgeUrgentWork(context, token);
            throw error;
        }
        // A timeout leaves the outcome unknown. Keep the token so recovery can check WorkManager
        // before appending another worker. The private alarm is armed by submit().
    }

    private static String pendingUrgentToken(Context context) {
        return schedulerPreferences(context).getString(KEY_PENDING_URGENT_TOKEN, "");
    }

    static boolean hasPendingUrgentWork(Context context, WorkManager manager)
            throws InterruptedException, ExecutionException, TimeoutException {
        String previous = pendingUrgentToken(context);
        if (previous.isEmpty()) return false;
        if (hasPendingTag(manager, urgentTag(previous), true)
                && previous.equals(pendingUrgentToken(context))) {
            return true;
        }
        acknowledgeUrgentWork(context, previous);
        return false;
    }

    static String urgentTag(String token) {
        return URGENT_WORK_NAME + "." + token;
    }

    private static String wakeupTag(long due) {
        return RETRY_WAKEUP_WORK_NAME + "." + due;
    }

    private static boolean hasPendingTag(WorkManager manager, String tag, boolean includeRunning)
            throws InterruptedException, ExecutionException, TimeoutException {
        List<WorkInfo> work = manager.getWorkInfosByTag(tag)
                .get(PERSISTENCE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        for (WorkInfo info : work) {
            // A wake-up running before its wall-clock deadline (e.g. after a clock change)
            // cannot cover that future deadline once it returns.
            if (!info.getState().isFinished()
                    && (includeRunning || info.getState() != WorkInfo.State.RUNNING)) {
                return true;
            }
        }
        return false;
    }

    static void scheduleUrgentRetryFromQueue(Context context) {
        long due = QueueDatabase.get(context).earliestRunnableAt();
        if (due > 0L) {
            scheduleWakeup(context, due);
        }
    }

    private static Operation scheduleWakeup(Context context, long due) {
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(ForwardRetryWakeupWorker.class)
                .setConstraints(connected())
                .addTag(wakeupTag(due))
                .setInitialDelay(Math.max(0L, due - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, MIN_BACKOFF_MS, TimeUnit.MILLISECONDS)
                .build();
        // Only the small delay owner is replaceable. Never interrupt an in-flight SMTP attempt.
        return WorkManager.getInstance(context).enqueueUniqueWork(
                RETRY_WAKEUP_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
    }

    private static Constraints connected() {
        return new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
    }

    private static OneTimeWorkRequest buildRequest(String token) {
        Data input = new Data.Builder()
                .putBoolean(KEY_URGENT, true)
                .putString(KEY_URGENT_RESERVATION_TOKEN, token)
                .build();
        OneTimeWorkRequest.Builder builder = new OneTimeWorkRequest.Builder(ForwardWorker.class)
                .setConstraints(connected())
                .addTag(urgentTag(token))
                .setInputData(input)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, MIN_BACKOFF_MS, TimeUnit.MILLISECONDS);
        if (canExpedite(Build.VERSION.SDK_INT)) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }
        return builder.build();
    }

    static boolean canExpedite(int sdk) {
        // Pre-S expedited workers require foreground-service information and a notification.
        return sdk >= Build.VERSION_CODES.S;
    }

    static boolean isUrgent(Data inputData) {
        return inputData.getBoolean(KEY_URGENT, false);
    }

    static String urgentReservationToken(Data inputData) {
        String token = inputData.getString(KEY_URGENT_RESERVATION_TOKEN);
        return token == null ? "" : token;
    }

    private static void persist(Operation operation)
            throws InterruptedException, ExecutionException, TimeoutException {
        operation.getResult().get(PERSISTENCE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    static void awaitPersistence(Context context, Future<?> task, long startedAt) {
        // Only called from worker or receiver background threads. Time already spent parsing a
        // broadcast or waiting behind a previous broadcast counts against the same budget.
        long remaining = PERSISTENCE_TIMEOUT_MS - (SystemClock.elapsedRealtime() - startedAt);
        try {
            task.get(Math.max(0L, remaining), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            scheduleEnqueueRecovery(context);
        } catch (ExecutionException | TimeoutException | RuntimeException error) {
            scheduleEnqueueRecovery(context);
        }
    }

    static void handleNormalEnqueueFailure(Context context, Throwable error) {
        AppConfig.setStatus(context, "后台调度未完成，将重试：" + error.getClass().getSimpleName());
        scheduleEnqueueRecovery(context);
    }

    static synchronized void scheduleEnqueueRecovery(Context context) {
        try {
            AlarmManager alarmManager =
                    (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            long now = SystemClock.elapsedRealtime();
            if (alarmManager == null || (alarmDueAt > now && hasEnqueueRecovery(context))) {
                return;
            }
            long delay = recoveryDelay(consecutiveFailures);
            alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    now + delay,
                    enqueueRecoveryIntent(context, PendingIntent.FLAG_UPDATE_CURRENT));
            alarmDueAt = now + delay;
            consecutiveFailures = Math.min(6, consecutiveFailures + 1);
        } catch (RuntimeException error) {
            AppConfig.setStatus(context, "后台调度恢复失败，将在下次队列检查时继续："
                    + error.getClass().getSimpleName());
        }
    }

    static long recoveryDelay(int failures) {
        return Math.min(TimeUnit.HOURS.toMillis(1L),
                ENQUEUE_RECOVERY_DELAY_MS << Math.min(6, Math.max(0, failures)));
    }

    static synchronized void cancelEnqueueRecovery(Context context) {
        alarmDueAt = 0L;
        PendingIntent pending = enqueueRecoveryIntent(context, PendingIntent.FLAG_NO_CREATE);
        if (pending == null) {
            return;
        }
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarmManager != null) {
            alarmManager.cancel(pending);
        }
        pending.cancel();
    }

    static boolean hasEnqueueRecovery(Context context) {
        return enqueueRecoveryIntent(context, PendingIntent.FLAG_NO_CREATE) != null;
    }

    @SuppressLint("ApplySharedPref")
    static String reserveUrgentWork(Context context) {
        synchronized (URGENT_SCHEDULE_LOCK) {
            SharedPreferences preferences = schedulerPreferences(context);
            String pendingToken = preferences.getString(KEY_PENDING_URGENT_TOKEN, "");
            String pendingOwner = preferences.getString(KEY_PENDING_URGENT_OWNER, "");
            if (!pendingToken.isEmpty() && PROCESS_URGENT_TOKEN.equals(pendingOwner)) {
                return "";
            }
            // A new app process owns a different token and may enqueue one recovery worker even
            // if the old process died between reserving and persisting WorkManager state.
            String reservationToken = UUID.randomUUID().toString();
            preferences.edit()
                    .putString(KEY_PENDING_URGENT_TOKEN, reservationToken)
                    .putString(KEY_PENDING_URGENT_OWNER, PROCESS_URGENT_TOKEN)
                    .commit();
            return reservationToken;
        }
    }

    @SuppressLint("ApplySharedPref")
    static void acknowledgeUrgentWork(Context context, String reservationToken) {
        synchronized (URGENT_SCHEDULE_LOCK) {
            SharedPreferences preferences = schedulerPreferences(context);
            if (reservationToken != null && !reservationToken.isEmpty()
                    && reservationToken.equals(
                    preferences.getString(KEY_PENDING_URGENT_TOKEN, ""))) {
                preferences.edit()
                        .remove(KEY_PENDING_URGENT_TOKEN)
                        .remove(KEY_PENDING_URGENT_OWNER)
                        .commit();
            }
        }
    }

    @SuppressLint("ApplySharedPref")
    static void clearUrgentWorkReservation(Context context) {
        synchronized (URGENT_SCHEDULE_LOCK) {
            schedulerPreferences(context).edit()
                    .remove(KEY_PENDING_URGENT_TOKEN)
                    .remove(KEY_PENDING_URGENT_OWNER)
                    .commit();
        }
    }

    static void resetAuthenticationBackoff(Context context) {
        resetAuthenticationBackoff(context, false);
        resetAuthenticationBackoff(context, true);
    }

    static synchronized void resetAuthenticationBackoff(Context context, boolean backup) {
        String key = authKey(backup);
        schedulerPreferences(context).edit()
                .remove(key)
                .remove(key + "_failures")
                .putLong(key + "_revision", authenticationRevision(context, backup) + 1L)
                .apply();
    }

    static long authenticationRevision(Context context, boolean backup) {
        return schedulerPreferences(context).getLong(authKey(backup) + "_revision", 0L);
    }

    @SuppressLint("ApplySharedPref")
    static synchronized long pauseAuthentication(
            Context context, boolean backup, long revision, long failedAt) {
        // An old in-flight connection may fail after the user has already corrected this channel.
        if (revision != authenticationRevision(context, backup)) {
            return failedAt + MIN_BACKOFF_MS;
        }
        long existing = authenticationRetryAt(context, backup, failedAt);
        if (existing > 0L) return existing;
        String key = authKey(backup);
        SharedPreferences preferences = schedulerPreferences(context);
        int failures = Math.min(3, preferences.getInt(key + "_failures", 0) + 1);
        long until = failedAt + ForwardProcessor.authenticationRetryDelay(failures);
        // Commit only the count and deadline. A crash must not let the next queued row repeat
        // this failed login. No credentials, profile identifiers or SMTP responses are stored.
        preferences.edit().putLong(key, until).putInt(key + "_failures", failures).commit();
        return until;
    }

    static synchronized void authenticationSucceeded(Context context, boolean backup, long revision) {
        String key = authKey(backup);
        SharedPreferences preferences = schedulerPreferences(context);
        if (revision == authenticationRevision(context, backup) && preferences.contains(key)) {
            preferences.edit().remove(key).remove(key + "_failures").apply();
        }
    }

    static long authenticationRetryAt(Context context, boolean backup) {
        return authenticationRetryAt(context, backup, System.currentTimeMillis());
    }

    private static long authenticationRetryAt(Context context, boolean backup, long now) {
        long until = schedulerPreferences(context).getLong(authKey(backup), 0L);
        return until > now && until - now <= ForwardProcessor.MAX_RETRY_MS ? until : 0L;
    }

    private static String authKey(boolean backup) {
        return backup ? "backup_auth_retry_at" : "primary_auth_retry_at";
    }

    private static SharedPreferences schedulerPreferences(Context context) {
        return context.getSharedPreferences(SCHEDULER_PREFS, Context.MODE_PRIVATE);
    }

    private static PendingIntent enqueueRecoveryIntent(Context context, int flags) {
        Intent intent = new Intent(context, BootReceiver.class).setAction(ACTION_RECONCILE_QUEUE);
        return PendingIntent.getBroadcast(
                context,
                ENQUEUE_RECOVERY_REQUEST_CODE,
                intent,
                flags | PendingIntent.FLAG_IMMUTABLE);
    }
}
