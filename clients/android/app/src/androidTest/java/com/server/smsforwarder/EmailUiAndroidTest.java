package com.server.smsforwarder;

import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Spinner;
import android.widget.Switch;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;

/** Exercises the debug form without saving settings or testing an SMTP connection. */
public final class EmailUiAndroidTest {
    @Test
    public void inspectingBackupDoesNotActivateItAndAllDeliveryStrategiesAreAccessible() {
        Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        Intent intent = new Intent(runner.getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("visual_test_mode", true)
                .putExtra("visual_test_destination", UiDestination.EMAIL);
        Activity activity = runner.startActivitySync(intent);
        try {
            AtomicBoolean ready = new AtomicBoolean();
            AtomicBoolean stayedOff = new AtomicBoolean();
            AtomicBoolean policyVisible = new AtomicBoolean();
            long deadline = SystemClock.elapsedRealtime() + 10_000L;
            while (!ready.get() && SystemClock.elapsedRealtime() < deadline) {
                runner.runOnMainSync(() -> {
                    View root = activity.getWindow().getDecorView();
                    View tab = described(root, "查看备用通道配置");
                    View toggle = described(root, "启用备用通道");
                    View choice = described(root, "投递策略");
                    if (tab == null || !(toggle instanceof Switch) || !(choice instanceof Spinner)) return;
                    ready.set(true);
                    Switch backup = (Switch) toggle;
                    Spinner strategy = (Spinner) choice;
                    backup.setChecked(false);
                    stayedOff.set(tab.performClick() && !backup.isChecked() && !strategy.isShown());
                    backup.setChecked(true);
                    policyVisible.set(strategy.isShown() && strategy.getCount() == 3);
                });
                if (!ready.get()) SystemClock.sleep(50);
            }
            assertTrue("Email settings did not load", ready.get());
            assertTrue("Viewing another tab changed the delivery route", stayedOff.get());
            assertTrue("Missing delivery strategies", policyVisible.get());
        } finally {
            runner.runOnMainSync(activity::finish);
        }
    }

    private static View described(View view, String contentDescription) {
        if (contentDescription.equals(view.getContentDescription())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = described(group.getChildAt(i), contentDescription);
                if (match != null) return match;
            }
        }
        return null;
    }
}
