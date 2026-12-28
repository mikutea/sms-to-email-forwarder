package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.junit.Test;

public final class AppConfigTest {
    private final String primarySecret = UUID.randomUUID().toString();
    private final String backupSecret = UUID.randomUUID().toString();

    private AppConfig config(boolean enabled, boolean backup, String strategy, String backupPassword) {
        return new AppConfig("primary.invalid", 465, AppConfig.SECURITY_SSL_TLS, "sample",
                primarySecret, "from@example.invalid", "to@example.invalid",
                backup, "backup.invalid", 465, AppConfig.SECURITY_SSL_TLS, "sample",
                backupPassword, "from@example.invalid", "backup@example.invalid",
                strategy, "", false, true, enabled);
    }

    private static SmtpProfile addressing(SmtpProfile base, String sender, String recipients) {
        return new SmtpProfile(base.name, base.host, base.port, base.security, base.username,
                base.password, sender, recipients);
    }

    @Test
    public void inactiveBackupDoesNotBlockPrimaryOrWakeWaitingRowsOnBackupEdit() {
        AppConfig only = config(true, true, AppConfig.STRATEGY_PRIMARY_ONLY, null);
        assertFalse(only.usesBackup());
        assertNull(only.validateForForwarding());
        assertTrue(only.withMail(only.primaryProfile(), true, only.backupProfile(),
                only.dispatchStrategy).backupPasswordUnreadable);
        AppConfig corrected = only.withMail(only.primaryProfile(), true,
                config(true, true, AppConfig.STRATEGY_PRIMARY_ONLY, backupSecret).backupProfile(),
                only.dispatchStrategy);
        assertFalse(corrected.shouldRetryAfter(only));
        assertNull(config(true, false, AppConfig.STRATEGY_ALL, "").validateForForwarding());
        for (String strategy : new String[]{AppConfig.STRATEGY_FAILOVER, AppConfig.STRATEGY_ALL}) {
            AppConfig active = config(true, true, strategy, null);
            assertTrue(active.validateForForwarding().contains("备用通道"));
        }
    }

    @Test
    public void addressOnlyChangesReleaseWaitingRowsWithoutChangingLogin() {
        AppConfig old = config(true, true, AppConfig.STRATEGY_FAILOVER, backupSecret);
        SmtpProfile primary = old.primaryProfile();
        SmtpProfile backup = old.backupProfile();
        AppConfig newSender = old.withMail(addressing(primary, "new@example.invalid", old.recipient),
                true, backup, old.dispatchStrategy);
        AppConfig newRecipient = old.withMail(addressing(primary, old.fromAddress, "new@example.invalid"),
                true, backup, old.dispatchStrategy);
        AppConfig newBackup = old.withMail(primary, true,
                addressing(backup, old.backupFromAddress, "new@example.invalid"), old.dispatchStrategy);
        for (AppConfig updated : new AppConfig[]{newSender, newRecipient, newBackup}) {
            assertTrue(updated.deliveryChangedFrom(old));
            assertTrue(updated.shouldRetryAfter(old));
            assertTrue(updated.primaryProfile().sameLogin(primary));
            assertTrue(updated.backupProfile().sameLogin(backup));
        }
        assertFalse(old.shouldRetryAfter(old));
    }

    @Test
    public void strategyBackupAndResumeReleaseWaitingRowsWhileDisabledEditsStayPaused() {
        AppConfig old = config(true, true, AppConfig.STRATEGY_FAILOVER, backupSecret);
        assertTrue(config(true, true, AppConfig.STRATEGY_ALL, backupSecret).shouldRetryAfter(old));
        assertTrue(config(true, false, old.dispatchStrategy, backupSecret).shouldRetryAfter(old));
        AppConfig paused = config(false, true, old.dispatchStrategy, backupSecret);
        assertTrue(old.shouldRetryAfter(paused));
        assertFalse(paused.withMail(old.primaryProfile(), false, old.backupProfile(),
                AppConfig.STRATEGY_PRIMARY_ONLY).shouldRetryAfter(paused));
    }

    @Test
    public void noticesDistinguishPausedInvalidAndHealthyWithoutLeakingProfileFields() {
        AppConfig active = config(true, true, AppConfig.STRATEGY_ALL, backupSecret);
        assertEquals("", DeliveryNotice.summary(active, 1, false, 0, 0, ""));
        AppConfig paused = config(false, true, AppConfig.STRATEGY_ALL, backupSecret);
        assertTrue(DeliveryNotice.summary(paused, 2, false, 0, 0, "").contains("自动转发已暂停"));
        AppConfig broken = config(true, true, AppConfig.STRATEGY_ALL, null);
        long until = 1_700_000_000_000L;
        String warning = DeliveryNotice.summary(broken, 450, true, until, until + 1000L, "接收异常累计");
        assertTrue(warning.contains("450 条待发消息"));
        assertTrue(warning.contains("无法解密"));
        assertTrue(warning.contains("上限"));
        assertTrue(warning.contains("主通道认证失败"));
        assertTrue(warning.contains("备用通道认证失败"));
        assertTrue(warning.contains(EmailFormatter.formatTime(until)));
        assertTrue(warning.contains(EmailFormatter.formatTime(until + 1000L)));
        assertTrue(warning.contains("接收异常累计"));
        assertFalse(warning.contains(".invalid"));
        assertFalse(warning.contains(primarySecret));
        assertFalse(warning.contains("sample"));
    }
}
