package com.dataapi.common.masking;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import com.dataapi.common.masking.MaskingService.MaskingRule;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validates masking rule definitions before they are stored or executed.
 * Invalid regex patterns used to fail only when a row happened to contain the field,
 * which could silently return unmasked PII; validation now fails at draft/publish time.
 */
public final class MaskingRuleValidator {

    public static final Set<String> SUPPORTED_STRATEGIES = Set.of(
            "MOBILE_PHONE", "ID_CARD", "EMAIL", "BANK_CARD", "CHINESE_NAME",
            "FIXED_PHONE", "ADDRESS", "FULL_MASK", "REGEX");

    private MaskingRuleValidator() {
    }

    public static void validate(List<MaskingRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        for (MaskingRule rule : rules) {
            if (rule == null) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "masking_rules 不能包含空规则");
            }
            String field = rule.getField();
            if (field == null || field.isBlank()) {
                throw new BusinessException(ErrorCode.PARAM_INVALID, "Masking Rule 必须指定 field");
            }
            String normalized = field.trim();
            if (normalized.length() > 64 || !normalized.matches("[A-Za-z0-9_]+")) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "Masking Rule field 只能包含字母、数字、下划线且不超过 64 字符: " + field);
            }
            if (!seen.add(normalized.toLowerCase(Locale.ROOT))) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "Masking Rule field 重复: " + field);
            }
            String strategy = rule.getStrategy() == null ? "" : rule.getStrategy().toUpperCase(Locale.ROOT);
            if (!SUPPORTED_STRATEGIES.contains(strategy)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "不支持的 Masking 策略: " + rule.getStrategy());
            }
            if ("REGEX".equals(strategy)) {
                String pattern = rule.getRegexPattern();
                if (pattern == null || pattern.isBlank()) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "REGEX Masking Rule 必须提供 regexPattern: " + field);
                }
                if (pattern.length() > 512) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "REGEX Masking 模式不能超过 512 字符: " + field);
                }
                try {
                    Pattern.compile(pattern);
                } catch (PatternSyntaxException e) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "无效的 REGEX Masking 模式 [" + field + "]: " + e.getDescription());
                }
                if (rule.getRegexReplacement() != null && rule.getRegexReplacement().length() > 256) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "REGEX Masking 替换文本不能超过 256 字符: " + field);
                }
            }
        }
    }

    /**
     * Returns rule fields that are not present in the actual result columns (case-insensitive).
     */
    public static List<String> findMissingFields(List<String> columns, List<MaskingRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        List<String> missing = new ArrayList<>();
        for (MaskingRule rule : rules) {
            if (rule == null || rule.getField() == null) {
                continue;
            }
            boolean found = false;
            if (columns != null) {
                for (String column : columns) {
                    if (column != null && column.equalsIgnoreCase(rule.getField())) {
                        found = true;
                        break;
                    }
                }
            }
            if (!found) {
                missing.add(rule.getField());
            }
        }
        return missing;
    }
}
