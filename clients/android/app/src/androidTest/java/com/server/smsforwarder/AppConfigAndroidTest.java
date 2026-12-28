package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.UUID;

/** Only isolated preferences and synthetic SMTP values. No workers or SMTP connections. */
public final class AppConfigAndroidTest {
    private final String primary = UUID.randomUUID().toString();
    private final String backup = UUID.randomUUID().toString();
    private SharedPreferences prefs;
    private Context context;

    @Before
    public void setUp() {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        prefs = target.getSharedPreferences("isolated_ui_credentials", Context.MODE_PRIVATE);
        prefs.edit().clear().apply();
        context = new ContextWrapper(target) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return prefs;
            }
        };
        AppConfig.save(context,
                "primary.invalid", 465, AppConfig.SECURITY_SSL_TLS, "sample", primary,
                "from@example.invalid", "to@example.invalid",
                true, "backup.invalid", 465, AppConfig.SECURITY_SSL_TLS, "sample", backup,
                "from@example.invalid", "backup@example.invalid",
                AppConfig.STRATEGY_PRIMARY_ONLY, "legacy", false, true, true);
    }

    @After
    public void tearDown() {
        prefs.edit().clear().apply();
    }

    @Test
    public void eachCredentialIsReadIndependentlyAndHealthChecksAreReadOnly() {
        AppConfig.setStatus(context, "synthetic-result");
        prefs.edit().putString("smtp_password_encrypted", "bad").apply();
        AppConfig config = AppConfig.load(context);
        assertTrue(config.primaryPasswordUnreadable);
        assertTrue(backup.equals(config.backupSmtpPassword));
        assertTrue(config.validateForForwarding().contains("主通道"));
        assertTrue(AppConfig.getLastStatus(context).startsWith("synthetic-result"));
    }

    @Test
    public void inactiveUnreadableBackupSurvivesPrimaryOnlySave() {
        prefs.edit().putString("backup_smtp_password_encrypted", "bad").apply();
        AppConfig config = AppConfig.load(context);
        assertTrue(primary.equals(config.smtpPassword));
        assertTrue(config.backupPasswordUnreadable);
        assertNull(config.validateForForwarding());
        config.withMail(config.primaryProfile(), true, config.backupProfile(),
                AppConfig.STRATEGY_PRIMARY_ONLY).persist(context);
        assertEquals("bad", prefs.getString("backup_smtp_password_encrypted", ""));
        assertNull(AppConfig.load(context).validateForForwarding());
        prefs.edit().putString("dispatch_strategy", AppConfig.STRATEGY_FAILOVER).apply();
        assertTrue(AppConfig.load(context).validateForForwarding().contains("备用通道"));
    }

    @Test
    public void receiptReadsOnlyTheSwitchConsentAndLegacyRuleDefaults() {
        prefs.edit().putString("smtp_port", "malformed").putInt("smtp_password_encrypted", 1).apply();
        AppConfig config = AppConfig.loadForReception(context);
        assertTrue(config.enabled);
        assertTrue(config.privacyConsent);
        assertFalse(config.skipOtp);
        assertEquals("legacy", config.senderAllowlist);
        assertTrue(config.smtpPassword.isEmpty());
        assertTrue(config.backupSmtpPassword.isEmpty());
    }
}
