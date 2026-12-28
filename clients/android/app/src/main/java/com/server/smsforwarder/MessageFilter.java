package com.server.smsforwarder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MessageFilter {
    enum Decision {
        FORWARD,
        SENDER_NOT_ALLOWED,
        SENDER_BLOCKED,
        POSSIBLE_OTP,
        MODE_NOT_MATCHED,
        BODY_NOT_MATCHED,
        BODY_BLOCKED,
        SIM_UNKNOWN,
        SIM_NOT_MATCHED,
        OUTSIDE_SCHEDULE
    }

    private static final Pattern NUMERIC_CODE = Pattern.compile("(?<!\\d)\\d{4,8}(?!\\d)");
    // Only whole 4–8 character tokens containing a digit are candidates. Avoid disclosing
    // parts of a long reference number, an ordinary word, or an arbitrary number without a label.
    private static final Pattern CODE_TOKEN = Pattern.compile(
            "(?<![a-zA-Z0-9_])(?=[a-zA-Z0-9]{0,7}[0-9])[a-zA-Z0-9]{4,8}(?![a-zA-Z0-9_])");
    private static final Pattern OTP_KEYWORD = Pattern.compile(
            "验证码|校验码|动态码|登录码|安全码|一次性密码|动态密码"
                    + "|(?:verification|login|security|authentication)\\s*code"
                    + "|one[- ]?time(?:\\s+(?:password|passcode|code))?"
                    + "|(?<![a-z])otp(?![a-z])(?:\\s+code)?",
            Pattern.CASE_INSENSITIVE);
    private static final int MAX_CODE_GAP = 18;
    private static final String SEPARATOR = "[\\s:：=（）()【】\\[\\]“”\"'<>-]*";
    private static final Pattern AFTER_LABEL = Pattern.compile(
            SEPARATOR + "(?:(?:[为是]|is)" + SEPARATOR + ")?", Pattern.CASE_INSENSITIVE);
    private static final Pattern BEFORE_LABEL = Pattern.compile(
            SEPARATOR + "(?:(?:[是为](?:您?的)?|(?:is|as)(?:\\s+(?:your|the))?|your)"
                    + SEPARATOR + ")?", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHORT_QUALIFIER = Pattern.compile("\\s+[a-zA-Z]{1,12}\\s+");

    private MessageFilter() {
    }

    static Decision decide(String sender, String body, String allowlist, boolean skipOtp) {
        if (!senderAllowed(sender, allowlist)) {
            return Decision.SENDER_NOT_ALLOWED;
        }
        if (skipOtp && isLikelyOtp(body)) {
            return Decision.POSSIBLE_OTP;
        }
        return Decision.FORWARD;
    }

    static Decision decide(
            String sender,
            String body,
            int simSlot,
            long localReceivedAt,
            RuleConfig rules) {
        if (!rules.isActiveAt(localReceivedAt)) {
            return Decision.OUTSIDE_SCHEDULE;
        }
        if (rules.simSlot >= 0 && rules.simSlot != simSlot) {
            return simSlot < 0 ? Decision.SIM_UNKNOWN : Decision.SIM_NOT_MATCHED;
        }
        if (matchesSender(sender, rules.senderBlock)) {
            return Decision.SENDER_BLOCKED;
        }
        if (!rules.senderAllow.trim().isEmpty() && !matchesSender(sender, rules.senderAllow)) {
            return Decision.SENDER_NOT_ALLOWED;
        }

        if (RuleConfig.MODE_OTP_ONLY.equals(rules.mode) && extractOtp(body) == null) {
            return Decision.MODE_NOT_MATCHED;
        }
        if (RuleConfig.MODE_NON_OTP.equals(rules.mode) && isLikelyOtp(body)) {
            return Decision.POSSIBLE_OTP;
        }
        if (matchesAny(body, splitTokens(rules.bodyExclude))) {
            return Decision.BODY_BLOCKED;
        }

        List<String> includes = splitTokens(rules.bodyInclude);
        boolean includesMatched = includes.isEmpty()
                || (rules.includeAll ? matchesAll(body, includes) : matchesAny(body, includes));
        boolean regexMatched = rules.bodyRegex.trim().isEmpty()
                || com.google.re2j.Pattern.compile(
                        rules.bodyRegex,
                        com.google.re2j.Pattern.CASE_INSENSITIVE
                                | com.google.re2j.Pattern.DOTALL)
                        .matcher(nullToEmpty(body)).find();
        if (RuleConfig.MODE_MATCH.equals(rules.mode) && includes.isEmpty()
                && rules.bodyRegex.trim().isEmpty() && rules.senderAllow.trim().isEmpty()) {
            return Decision.BODY_NOT_MATCHED;
        }
        if (!includesMatched || !regexMatched) {
            return Decision.BODY_NOT_MATCHED;
        }
        return Decision.FORWARD;
    }

    static String transformBody(String body, RuleConfig rules) {
        String safeBody = nullToEmpty(body);
        if (RuleConfig.CONTENT_METADATA.equals(rules.contentMode)) {
            return "（已按隐私设置隐藏短信正文）";
        }
        if (RuleConfig.CONTENT_CODE_ONLY.equals(rules.contentMode)) {
            String code = extractOtp(safeBody);
            return code != null ? "验证码：" + code : "（未识别到验证码）";
        }
        if (RuleConfig.CONTENT_MASKED.equals(rules.contentMode)) {
            return safeBody.replaceAll("(?<!\\d)\\d{4,}(?!\\d)", "••••");
        }
        return safeBody;
    }

    static boolean isLikelyOtp(String body) {
        // Exclusion must remain conservative, including legacy numeric matches and ambiguous
        // messages. Inclusion and code-only output require a uniquely identifiable code.
        return body != null && OTP_KEYWORD.matcher(body).find()
                && (NUMERIC_CODE.matcher(body).find() || CODE_TOKEN.matcher(body).find());
    }

    static String extractOtp(String body) {
        if (body == null) return null;
        Matcher labels = OTP_KEYWORD.matcher(body);
        Matcher tokens = CODE_TOKEN.matcher(body).useTransparentBounds(true);
        int best = 0;
        String selected = null;
        boolean ambiguous = false;
        while (labels.find()) {
            // Inspect a fixed-size neighborhood, even on long or repetitive untrusted input.
            int reach = MAX_CODE_GAP + 8;
            tokens.region(Math.max(0, labels.start() - reach),
                    Math.min(body.length(), labels.end() + reach));
            while (tokens.find()) {
                int rank;
                if (tokens.start() >= labels.end()) {
                    String gap = body.substring(labels.end(), tokens.start());
                    if (gap.length() > MAX_CODE_GAP) continue;
                    if (AFTER_LABEL.matcher(gap).matches()) {
                        rank = 3;
                    } else if (SHORT_QUALIFIER.matcher(gap).matches()
                            && !NUMERIC_CODE.matcher(tokens.group()).matches()) {
                        rank = 1;
                    } else {
                        continue;
                    }
                } else if (tokens.end() <= labels.start()) {
                    String gap = body.substring(tokens.end(), labels.start());
                    if (gap.length() > MAX_CODE_GAP || !BEFORE_LABEL.matcher(gap).matches()) {
                        continue;
                    }
                    rank = 2;
                } else {
                    continue;
                }
                if (rank > best) {
                    best = rank;
                    selected = tokens.group();
                    ambiguous = false;
                } else if (rank == best && !tokens.group().equals(selected)) {
                    ambiguous = true;
                }
            }
        }
        return ambiguous ? null : selected;
    }

    static boolean senderAllowed(String sender, String allowlist) {
        return allowlist == null || allowlist.trim().isEmpty() || matchesSender(sender, allowlist);
    }

    private static boolean matchesSender(String sender, String rulesText) {
        String canonical = canonicalSender(sender);
        for (String rawRule : splitTokens(rulesText)) {
            String rule = rawRule.trim();
            if (rule.startsWith("re:")) {
                if (com.google.re2j.Pattern.compile(
                        rule.substring(3),
                        com.google.re2j.Pattern.CASE_INSENSITIVE)
                        .matcher(nullToEmpty(sender)).find()) {
                    return true;
                }
            } else if (rule.endsWith("*")) {
                if (canonical.startsWith(canonicalSender(rule.substring(0, rule.length() - 1)))) {
                    return true;
                }
            } else if (canonical.equals(canonicalSender(rule))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAny(String value, List<String> tokens) {
        String safe = nullToEmpty(value).toLowerCase(Locale.ROOT);
        for (String token : tokens) {
            if (safe.contains(token.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAll(String value, List<String> tokens) {
        String safe = nullToEmpty(value).toLowerCase(Locale.ROOT);
        for (String token : tokens) {
            if (!safe.contains(token.toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static List<String> splitTokens(String value) {
        List<String> result = new ArrayList<>();
        if (value == null) {
            return result;
        }
        for (String token : value.split("[\\r\\n,;，；]+")) {
            if (!token.trim().isEmpty()) {
                result.add(token.trim());
            }
        }
        return result;
    }

    private static String canonicalSender(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        String digits = trimmed.replaceAll("[^0-9]", "");
        if (!digits.isEmpty() && trimmed.matches("[+0-9()\\s.-]+")) {
            if (digits.startsWith("86") && digits.length() == 13) {
                return digits.substring(2);
            }
            return digits;
        }
        return trimmed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
