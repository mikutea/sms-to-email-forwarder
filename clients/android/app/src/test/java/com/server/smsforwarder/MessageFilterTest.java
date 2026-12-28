package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class MessageFilterTest {
    @Test
    public void emptyAllowlistAllowsAnySender() {
        assertTrue(MessageFilter.senderAllowed("10690000", ""));
    }

    @Test
    public void allowlistAcceptsChineseCountryPrefix() {
        assertTrue(MessageFilter.senderAllowed("+86 138-0013-8000", "13800138000"));
    }

    @Test
    public void allowlistRejectsUnknownSender() {
        assertFalse(MessageFilter.senderAllowed("10690001", "10690000\n10086"));
    }

    @Test
    public void detectsChineseOtpOnlyWhenKeywordAndCodeExist() {
        assertTrue(MessageFilter.isLikelyOtp("您的验证码为 482913，五分钟内有效。"));
        assertFalse(MessageFilter.isLikelyOtp("订单金额为 482913 元。"));
        assertFalse(MessageFilter.isLikelyOtp("验证码将在另一台设备显示。"));
    }

    @Test
    public void detectsEnglishOtp() {
        assertTrue(MessageFilter.isLikelyOtp("Your verification code is 471922."));
    }

    @Test
    public void extractsWholeMixedTokensAndPreservesCase() {
        assertEquals("A1b2C3", MessageFilter.extractOtp("2026年，您的验证码为【A1b2C3】。"));
        assertEquals("482913", MessageFilter.extractOtp("本次校验码是 482913，请勿转发。"));
        assertEquals("2B6g", MessageFilter.extractOtp("Your OTP code is: 2B6g"));
        assertEquals("432198", MessageFilter.extractOtp("432198 is your one-time password."));
        assertEquals("xy77", MessageFilter.extractOtp("xy77 是您的动态码"));
        assertEquals("a1234", MessageFilter.extractOtp("验证码 a1234，确认验证码 a1234"));
        assertTrue(MessageFilter.isLikelyOtp("Your security code is t7T2"));
    }

    @Test
    public void noArbitraryNumberOrWordCanBecomeAForwardedCode() {
        assertNull(MessageFilter.extractOtp(null));
        assertNull(MessageFilter.extractOtp("2026 年的账单编号 202612"));
        assertNull(MessageFilter.extractOtp("2026 年的验证码将在另一台设备显示"));
        assertNull(MessageFilter.extractOtp("验证码详见应用，订单号 123456"));
        assertNull(MessageFilter.extractOtp("verification code is pending"));
        assertNull(MessageFilter.extractOtp("OTP 123"));
        assertNull(MessageFilter.extractOtp("OTP A123456789Z"));
        assertNull(MessageFilter.extractOtp("OTP 123456789"));
        assertNull(MessageFilter.extractOtp("OTP 1111 and OTP 2222"));
    }

    @Test(timeout = 2000L)
    public void repeatedLabelsDoNotScanTheWholeBodyForEachMatch() {
        assertNull(MessageFilter.extractOtp("验证码".repeat(20_000)));
    }

    @Test
    public void otpCanBeForwardedWhenFilterDisabled() {
        assertEquals(
                MessageFilter.Decision.FORWARD,
                MessageFilter.decide("10086", "验证码 123456", "", false));
    }

    @Test
    public void otpIsSkippedWhenFilterEnabled() {
        assertEquals(
                MessageFilter.Decision.POSSIBLE_OTP,
                MessageFilter.decide("10086", "验证码 123456", "", true));
    }
}

