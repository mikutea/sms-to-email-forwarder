package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** Synthetic decoded broadcasts only. No inbox access, work scheduling or mail transport. */
public final class SmsReceptionAndroidTest {
    private static final String SENDER = "synthetic-sender";
    private static final String BODY = "synthetic-private-body";
    private final Set<SharedPreferences> used = new HashSet<>();
    private final AtomicInteger permissionChecks = new AtomicInteger();
    private Context context;
    private QueueDatabase queue;
    private SQLiteDatabase db;
    private long now;

    @Before
    public void setUp() {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        context = new ContextWrapper(target) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                SharedPreferences prefs = super.getSharedPreferences("sms_inbound_test_" + name, mode);
                if (used.add(prefs)) prefs.edit().clear().apply();
                return prefs;
            }

            @Override
            public ContentResolver getContentResolver() {
                permissionChecks.incrementAndGet();
                throw new SecurityException("synthetic-access-refusal");
            }
        };
        queue = new QueueDatabase(context, null);
        db = queue.getWritableDatabase();
        now = System.currentTimeMillis();
        context.getSharedPreferences("sms_forwarder_config", Context.MODE_PRIVATE).edit()
                .putBoolean("enabled", true).putBoolean("privacy_consent", true).apply();
        rules(-1, false, RuleConfig.CONTENT_METADATA);
    }

    @After
    public void tearDown() {
        queue.close();
        for (SharedPreferences preferences : used) preferences.edit().clear().apply();
    }

    private void rules(int slot, boolean schedule, String mode) {
        RuleConfig.save(context, new RuleConfig(RuleConfig.MODE_ALL, "", "", "", "", "",
                false, slot, schedule, 540, 1080, 0x7f, mode));
    }

    private void receive(long carrierTime, long arrival, int slot) {
        SmsReceiver.receive(context, arrival, SystemClock.elapsedRealtime(),
                () -> new SmsReception.Incoming(SENDER, BODY, carrierTime, slot), () -> queue);
    }

    @Test
    public void optOutSkipsDecodingAndStorage() {
        context.getSharedPreferences("sms_forwarder_config", Context.MODE_PRIVATE).edit()
                .putBoolean("privacy_consent", false).apply();
        assertFalse(SmsReceiver.receive(context, now, SystemClock.elapsedRealtime(),
                () -> { throw new AssertionError("decoded despite opt-out"); },
                () -> { throw new AssertionError("opened database despite opt-out"); }));
        assertEquals("", SmsReceiver.failureSummary(context));
    }

    @Test
    public void disabledLinkSkipsPermissionProbeAndEnabledProbeFailureStillQueuesWithoutClue() {
        receive(now, now, 0);
        assertEquals(0, permissionChecks.get());
        assertEquals(1, queue.count());
        SmsReadFeature.setEnabled(context, true);
        receive(now + 1L, now + 1L, 0);
        assertEquals(1, permissionChecks.get());
        assertEquals(2, queue.count());
        List<QueueItem> pending = queue.claimReady(System.currentTimeMillis() + 1_000L, 2);
        assertEquals(2, pending.size());
        for (QueueItem item : pending) {
            assertEquals("", item.bodyMatchClue);
            assertEquals(0L, item.readLinkGeneration);
            assertFalse(item.body.contains(BODY));
        }
        assertEquals("", SmsReceiver.failureSummary(context));
    }

    @Test
    public void oneFailedTransactionRetriesWithoutReparsingOrDuplicatingHistory() {
        rejectPendingInserts();
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger parses = new AtomicInteger();
        assertTrue(SmsReceiver.receive(context, now, SystemClock.elapsedRealtime(), () -> {
            parses.incrementAndGet();
            return new SmsReception.Incoming(SENDER, BODY, now, 0);
        }, () -> {
            if (opens.incrementAndGet() == 2) db.execSQL("DROP TRIGGER reject_inbound");
            return queue;
        }));
        assertEquals(1, parses.get());
        assertEquals(2, opens.get());
        assertEquals(1, queue.count());
        assertEquals(1, queue.recentHistory(2).size());
        assertEquals(now, AppConfig.smsEvidence(context, now).lastReceivedAt);
        assertEquals("", SmsReceiver.failureSummary(context));
    }

    @Test
    public void parseAndPersistentWriteFailuresRemainVisibleWithoutMessageOrExceptionText() {
        rejectPendingInserts();
        assertFalse(SmsReceiver.receive(context, now, SystemClock.elapsedRealtime(),
                () -> { throw new IllegalArgumentException(BODY); }, () -> queue));
        assertTrue(SmsReceiver.failureSummary(context).contains("分段不完整"));
        receive(now, now, 0);
        assertEquals(0, queue.count());
        assertTrue(queue.recentHistory(1).isEmpty());
        assertEquals(0L, AppConfig.smsEvidence(context, now).lastReceivedAt);
        assertTrue(AppConfig.getLastStatus(context).contains("可能丢失"));
        db.execSQL("DROP TRIGGER reject_inbound");
        receive(now + 1L, now + 1L, 0);
        assertEquals(1, queue.count());
        String summary = SmsReceiver.failureSummary(context);
        assertTrue(summary.contains("解析 1 次"));
        assertTrue(summary.contains("保存 1 次"));
        assertTrue(summary.contains("此后已有新短信入队"));
        assertFalse(summary.contains(SENDER));
        assertFalse(summary.contains(BODY));
        assertFalse(summary.contains("synthetic-insert-failure"));
    }

    private void rejectPendingInserts() {
        db.execSQL("CREATE TEMP TRIGGER reject_inbound BEFORE INSERT ON pending_messages "
                + "BEGIN SELECT RAISE(ABORT,'synthetic-insert-failure'); END");
    }

    @Test
    public void scheduleUsesLocalArrivalAndUnknownSimFilterStoresOnlyTheChosenDisplayText() {
        rules(0, true, RuleConfig.CONTENT_METADATA);
        Calendar time = Calendar.getInstance();
        time.clear();
        time.set(2026, Calendar.JANUARY, 12, 8, 55);
        long carrier = time.getTimeInMillis();
        long local = carrier + 10 * 60_000L;
        receive(carrier, local, 0);
        assertEquals(1, queue.count());
        HistoryItem item = queue.recentHistory(1).get(0);
        assertEquals(carrier, item.receivedAt);
        assertEquals(local, item.localReceivedAt);
        receive(carrier + 1L, local + 1L, -1);
        HistoryItem filtered = queue.historyPage(3, 1, 0).get(0);
        assertEquals("FILTERED", filtered.status);
        assertTrue(filtered.detail.contains("未提供有效 SIM 卡槽"));
        assertFalse(filtered.body.contains(BODY));
    }

    @Test
    public void replaysIncludingAfterRuleChangeAreCountedSeparatelyFromFailures() {
        assertEquals("", SmsReceiver.duplicateSummary(context));
        receive(now, now, 0);
        receive(now, now + 1L, 0);
        RuleConfig.save(context, new RuleConfig(RuleConfig.MODE_ALL, "", SENDER, "", "", "",
                false, -1, false, 0, 0, 0x7f, RuleConfig.CONTENT_METADATA));
        receive(now, now + 2L, 0);
        assertEquals(1, queue.count());
        assertEquals(0, queue.filteredCount());
        assertEquals("QUEUED", queue.recentHistory(1).get(0).status);
        assertEquals(now, AppConfig.smsEvidence(context, now + 2L).lastReceivedAt);
        assertEquals("已忽略重复广播 2 次", SmsReceiver.duplicateSummary(context));
        assertTrue(AppConfig.getLastStatus(context).contains("重复"));
        assertEquals("", SmsReceiver.failureSummary(context));
    }

    @Test
    public void missingTimestampUsesLocalTimeAndShortReplayWindowAcrossPrivacyChanges() {
        receive(0L, now, 1);
        rules(-1, false, RuleConfig.CONTENT_FULL);
        receive(0L, now + 1_000L, -1);
        assertEquals(1, queue.count());
        HistoryItem item = queue.recentHistory(1).get(0);
        assertEquals(now, item.receivedAt);
        assertFalse(item.body.contains(BODY));
        receive(0L, now + 6_000L, 1);
        assertEquals(2, queue.count());
    }

    @Test
    public void exhaustedCapacityIsNotRuleFilteringOrEvidenceOfAQueuedMessage() {
        db.execSQL("WITH RECURSIVE rows(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM rows WHERE n<550) "
                + "INSERT INTO pending_messages (id,kind,received_at,sender_encrypted,body_encrypted,"
                + "sim_slot,attempts,next_attempt_at,created_at) "
                + "SELECT 'test-'||n,'sms',1,'','',0,0,1,1 FROM rows");
        receive(now, now, 0);
        assertEquals(550, queue.count());
        assertEquals(0, queue.filteredCount());
        HistoryItem overflow = queue.recentHistory(1).get(0);
        assertEquals("OVERFLOW", overflow.status);
        assertFalse(overflow.body.contains(BODY));
        assertTrue(SmsReceiver.failureSummary(context).contains("无法补发"));
        assertEquals(0L, AppConfig.smsEvidence(context, now).lastReceivedAt);
    }
}
