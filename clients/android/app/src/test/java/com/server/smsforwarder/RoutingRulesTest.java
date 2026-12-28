package com.server.smsforwarder;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Calendar;

public final class RoutingRulesTest {
    private static RuleConfig rules(
            String mode,
            String allow,
            String block,
            String include,
            String exclude,
            String regex,
            boolean includeAll,
            int simSlot,
            String contentMode) {
        return new RuleConfig(
                mode,
                allow,
                block,
                include,
                exclude,
                regex,
                includeAll,
                simSlot,
                false,
                0,
                0,
                0x7f,
                contentMode);
    }

    @Test
    public void blacklistWinsBeforeOtherMatches() {
        RuleConfig config = rules(
                RuleConfig.MODE_ALL,
                "1069*",
                "10690001",
                "",
                "",
                "",
                false,
                -1,
                RuleConfig.CONTENT_FULL);
        assertEquals(
                MessageFilter.Decision.SENDER_BLOCKED,
                MessageFilter.decide("10690001", "普通短信", 0, 1L, config));
    }

    @Test
    public void otpOnlyAndSimRoutingMustBothMatch() {
        RuleConfig config = rules(
                RuleConfig.MODE_OTP_ONLY,
                "",
                "",
                "",
                "",
                "",
                false,
                1,
                RuleConfig.CONTENT_CODE_ONLY);
        assertEquals(
                MessageFilter.Decision.SIM_NOT_MATCHED,
                MessageFilter.decide("10086", "验证码 123456", 0, 1L, config));
        assertEquals(
                MessageFilter.Decision.FORWARD,
                MessageFilter.decide("10086", "验证码 123456", 1, 1L, config));
        assertEquals("验证码：123456", MessageFilter.transformBody("验证码 123456", config));
    }

    @Test
    public void unknownSlotIsDistinctFromWrongSlotForExplicitRules() {
        RuleConfig restricted = rules(RuleConfig.MODE_ALL, "", "", "", "", "",
                false, 0, RuleConfig.CONTENT_FULL);
        assertEquals(MessageFilter.Decision.SIM_UNKNOWN,
                MessageFilter.decide("SYNTHETIC", "sample", -1, 1L, restricted));
        assertEquals(MessageFilter.Decision.SIM_NOT_MATCHED,
                MessageFilter.decide("SYNTHETIC", "sample", 1, 1L, restricted));
        RuleConfig any = rules(RuleConfig.MODE_ALL, "", "", "", "", "",
                false, -1, RuleConfig.CONTENT_FULL);
        assertEquals(MessageFilter.Decision.FORWARD,
                MessageFilter.decide("SYNTHETIC", "sample", -1, 1L, any));
    }

    @Test
    public void localScheduleRespectsStartAndEndAndPreviousWeekday() {
        Calendar local = Calendar.getInstance();
        local.clear();
        local.set(2026, Calendar.JANUARY, 12, 9, 5); // Monday
        RuleConfig daytime = new RuleConfig(RuleConfig.MODE_ALL, "", "", "", "", "",
                false, -1, true, 540, 1080, 1, RuleConfig.CONTENT_FULL);
        assertEquals(MessageFilter.Decision.FORWARD,
                MessageFilter.decide("SYNTHETIC", "sample", -1, local.getTimeInMillis(), daytime));
        local.add(Calendar.MINUTE, -10);
        assertEquals(MessageFilter.Decision.OUTSIDE_SCHEDULE,
                MessageFilter.decide("SYNTHETIC", "sample", -1, local.getTimeInMillis(), daytime));
        RuleConfig overnight = new RuleConfig(RuleConfig.MODE_ALL, "", "", "", "", "",
                false, -1, true, 22 * 60, 9 * 60, 1 << 6, RuleConfig.CONTENT_FULL);
        assertEquals(MessageFilter.Decision.FORWARD,
                MessageFilter.decide("SYNTHETIC", "sample", -1, local.getTimeInMillis(), overnight));
        local.add(Calendar.MINUTE, 5);
        assertEquals(MessageFilter.Decision.OUTSIDE_SCHEDULE,
                MessageFilter.decide("SYNTHETIC", "sample", -1, local.getTimeInMillis(), overnight));
        assertEquals(MessageFilter.Decision.FORWARD,
                MessageFilter.decide("SYNTHETIC", "sample", -1, local.getTimeInMillis(), daytime));
    }

    @Test
    public void otpIncludesMixedCodesAndExclusionFailsClosedOnAmbiguity() {
        RuleConfig only = rules(RuleConfig.MODE_OTP_ONLY, "", "", "", "", "",
                false, -1, RuleConfig.CONTENT_CODE_ONLY);
        RuleConfig exclude = rules(RuleConfig.MODE_NON_OTP, "", "", "", "", "",
                false, -1, RuleConfig.CONTENT_FULL);
        String mixed = "OTP example A1B2C3";
        assertEquals(MessageFilter.Decision.FORWARD,
                MessageFilter.decide("SYNTHETIC", mixed, -1, 1L, only));
        assertEquals(MessageFilter.Decision.POSSIBLE_OTP,
                MessageFilter.decide("SYNTHETIC", mixed, -1, 1L, exclude));
        assertEquals("验证码：A1B2C3", MessageFilter.transformBody(mixed, only));
        assertEquals("验证码：123456",
                MessageFilter.transformBody("2026 fixture OTP 123456", only));
        String ambiguous = "验证码为 111111，验证码为 222222";
        assertEquals(MessageFilter.Decision.MODE_NOT_MATCHED,
                MessageFilter.decide("SYNTHETIC", ambiguous, -1, 1L, only));
        assertEquals(MessageFilter.Decision.POSSIBLE_OTP,
                MessageFilter.decide("SYNTHETIC", ambiguous, -1, 1L, exclude));
        assertEquals("（未识别到验证码）", MessageFilter.transformBody(ambiguous, only));
        assertEquals("（未识别到验证码）", MessageFilter.transformBody("订单号 778899", only));
    }

    @Test
    public void includeAllAndExcludeAreDeterministic() {
        RuleConfig config = rules(
                RuleConfig.MODE_MATCH,
                "",
                "",
                "取件码,驿站",
                "广告",
                "\\d{4,8}",
                true,
                -1,
                RuleConfig.CONTENT_MASKED);
        assertEquals(
                MessageFilter.Decision.FORWARD,
                MessageFilter.decide("菜鸟", "驿站取件码 7788", 0, 1L, config));
        assertEquals(
                MessageFilter.Decision.BODY_BLOCKED,
                MessageFilter.decide("菜鸟", "广告：驿站取件码 7788", 0, 1L, config));
        assertEquals("驿站取件码 ••••", MessageFilter.transformBody("驿站取件码 7788", config));
    }

    @Test(timeout = 1000L)
    public void userRegexUsesLinearTimeEngineForAdversarialInput() {
        RuleConfig config = rules(
                RuleConfig.MODE_MATCH,
                "",
                "",
                "",
                "",
                "(a+)+$",
                false,
                -1,
                RuleConfig.CONTENT_FULL);
        String nearMatch = "a".repeat(20_000) + "!";
        assertEquals(
                MessageFilter.Decision.BODY_NOT_MATCHED,
                MessageFilter.decide("10086", nearMatch, 0, 1L, config));
    }
}
