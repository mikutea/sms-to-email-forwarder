package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** The instrumentation suite only runs on a disposable test device. */
public final class HistoryUiAndroidTest {
    @Test
    public void otherFilterSeparatesCapacityFromRuleFilteringAndDoesNotOfferResend() {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        Context context = runner.getTargetContext();
        QueueDatabase database = QueueDatabase.get(context);
        database.clearHistory();
        Activity activity = null;
        try {
            database.recordFiltered("filter-demo", 1000, 2000, "sample", "filtered-body", -1, "synthetic");
            database.recordOverflow("full-demo", 1100, 2100, "full-sender", -1);
            assertEquals(1L, database.filteredCount());
            assertEquals(1, database.historyPage(4, HistoryPage.SIZE, 0).size());
            assertTrue(database.historyPage(1, HistoryPage.SIZE, 0).isEmpty());
            Intent intent = new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("visual_test_mode", true)
                    .putExtra("visual_test_destination", UiDestination.HISTORY);
            activity = runner.startActivitySync(intent);
            Activity launched = activity;
            AtomicReference<View> decor = new AtomicReference<>();
            runner.runOnMainSync(() -> decor.set(launched.getWindow().getDecorView()));
            View root = decor.get();
            waitFor(runner, root, "其他", true);
            waitFor(runner, root, "full-sender", false);
            assertMissing(runner, root, "filtered-body");
            assertMissing(runner, root, "立即重试");
            assertMissing(runner, root, "重新转发");
            waitFor(runner, root, "已过滤", true);
            waitFor(runner, root, "filtered-body", false);
            assertMissing(runner, root, "full-sender");
        } finally {
            if (activity != null) runner.runOnMainSync(activity::finish);
            database.clearHistory();
        }
    }

    @Test
    public void canReachOlderFilteredItemsThenReturnToNewestPage() {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        Context context = runner.getTargetContext();
        QueueDatabase database = QueueDatabase.get(context);
        database.clearHistory();
        Activity activity = null;
        try {
            for (int i = 0; i <= HistoryPage.SIZE; i++) {
                database.recordFiltered("sample-" + i, 1000L + i, 2000L + i,
                        "sample", "example-" + i, -1, "synthetic");
            }
            Intent intent = new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("visual_test_mode", true)
                    .putExtra("visual_test_destination", UiDestination.HISTORY);
            activity = runner.startActivitySync(intent);
            Activity launched = activity;
            AtomicReference<View> decor = new AtomicReference<>();
            runner.runOnMainSync(() -> decor.set(launched.getWindow().getDecorView()));
            View root = decor.get();
            waitFor(runner, root, "example-" + HistoryPage.SIZE, false);
            waitFor(runner, root, "已过滤", true);
            waitFor(runner, root, "下一页", true);
            waitFor(runner, root, "第 2 页", false);
            waitFor(runner, root, "example-0", false);
            waitFor(runner, root, "上一页", true);
            waitFor(runner, root, "第 1 页", false);
            waitFor(runner, root, "example-" + HistoryPage.SIZE, false);
        } finally {
            if (activity != null) runner.runOnMainSync(activity::finish);
            database.clearHistory();
        }
    }

    private static void assertMissing(Instrumentation runner, View root, String label) {
        AtomicReference<View> match = new AtomicReference<>();
        runner.runOnMainSync(() -> match.set(find(root, label, false)));
        assertNull(match.get());
    }

    private static void waitFor(Instrumentation runner, View root, String label, boolean click) {
        AtomicBoolean matched = new AtomicBoolean();
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        while (!matched.get() && SystemClock.elapsedRealtime() < deadline) {
            runner.runOnMainSync(() -> {
                View target = find(root, label, click);
                if (target != null) matched.set(!click || target.performClick());
            });
            if (!matched.get()) SystemClock.sleep(50);
        }
        assertTrue("Missing view " + label, matched.get());
    }

    private static View find(View view, String label, boolean click) {
        if (view instanceof TextView && label.contentEquals(((TextView) view).getText())
                && (!click || (view.isClickable() && view.isEnabled()))) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), label, click);
                if (match != null) return match;
            }
        }
        return null;
    }
}
