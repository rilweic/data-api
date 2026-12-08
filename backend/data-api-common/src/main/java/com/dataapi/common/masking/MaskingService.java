package com.dataapi.common.masking;

import cn.hutool.core.util.DesensitizedUtil;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Applies Masking Rules to query result rows before returning to consumers or Dry-Run callers.
 * Dry-Run always outputs masked values + diagnostic metadata, never raw PII.
 */
public class MaskingService {

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MaskingRule {
        /** Field name in row map */
        private String field;
        /** MOBILE_PHONE, ID_CARD, EMAIL, BANK_CARD, CHINESE_NAME, FIXED_PHONE, ADDRESS, REGEX, FULL_MASK */
        private String strategy;
        /** Optional regex pattern when strategy == REGEX */
        private String regexPattern;
        /** Optional replacement when strategy == REGEX */
        private String regexReplacement;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MaskingDiagnostic {
        private String field;
        private String strategy;
        private int matchedRows;
    }

    @Data
    @AllArgsConstructor
    public static class MaskingResult {
        private List<Map<String, Object>> rows;
        private List<MaskingDiagnostic> diagnostics;
    }

    public MaskingResult apply(List<Map<String, Object>> rows, List<MaskingRule> rules) {
        if (rows == null || rows.isEmpty() || rules == null || rules.isEmpty()) {
            return new MaskingResult(rows == null ? List.of() : rows, List.of());
        }
        Map<String, MaskingRule> ruleByFieldLower = new LinkedHashMap<>();
        Map<String, Pattern> regexByFieldLower = new LinkedHashMap<>();
        Map<String, Integer> matchCounts = new LinkedHashMap<>();
        for (MaskingRule rule : rules) {
            if (rule.getField() != null && rule.getStrategy() != null) {
                String key = rule.getField().toLowerCase(java.util.Locale.ROOT);
                ruleByFieldLower.putIfAbsent(key, rule);
                matchCounts.putIfAbsent(rule.getField(), 0);
                if ("REGEX".equalsIgnoreCase(rule.getStrategy())) {
                    regexByFieldLower.putIfAbsent(key, compileRegex(rule.getRegexPattern()));
                }
            }
        }
        if (ruleByFieldLower.isEmpty()) {
            return new MaskingResult(rows, List.of());
        }

        List<Map<String, Object>> maskedRows = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            for (Map.Entry<String, Object> cell : copy.entrySet()) {
                if (cell.getKey() == null || cell.getValue() == null) {
                    continue;
                }
                String key = cell.getKey().toLowerCase(java.util.Locale.ROOT);
                MaskingRule rule = ruleByFieldLower.get(key);
                if (rule == null) {
                    continue;
                }
                String raw = String.valueOf(cell.getValue());
                if (raw.isEmpty()) {
                    continue;
                }
                String masked;
                if ("REGEX".equalsIgnoreCase(rule.getStrategy())) {
                    masked = maskRegex(raw, regexByFieldLower.get(key), rule.getRegexReplacement());
                } else {
                    masked = maskValue(raw, rule);
                }
                if (masked == null) {
                    // REGEX rule did not match this value: nothing was masked, so it must not count as a hit.
                    continue;
                }
                cell.setValue(masked);
                matchCounts.merge(rule.getField(), 1, Integer::sum);
            }
            maskedRows.add(copy);
        }

        List<MaskingDiagnostic> diagnostics = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : matchCounts.entrySet()) {
            MaskingRule rule = ruleByFieldLower.get(entry.getKey().toLowerCase(java.util.Locale.ROOT));
            diagnostics.add(MaskingDiagnostic.builder()
                    .field(entry.getKey())
                    .strategy(rule != null ? rule.getStrategy() : null)
                    .matchedRows(entry.getValue())
                    .build());
        }
        return new MaskingResult(maskedRows, diagnostics);
    }

    public String maskValue(String raw, MaskingRule rule) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String strategy = rule.getStrategy() == null
                ? ""
                : rule.getStrategy().toUpperCase(java.util.Locale.ROOT);
        return switch (strategy) {
            case "MOBILE_PHONE" -> DesensitizedUtil.mobilePhone(raw);
            case "ID_CARD" -> DesensitizedUtil.idCardNum(raw, 4, 4);
            case "EMAIL" -> DesensitizedUtil.email(raw);
            case "BANK_CARD" -> DesensitizedUtil.bankCard(raw);
            case "CHINESE_NAME" -> DesensitizedUtil.chineseName(raw);
            case "FIXED_PHONE" -> DesensitizedUtil.fixedPhone(raw);
            case "ADDRESS" -> DesensitizedUtil.address(raw, Math.min(8, raw.length() / 2));
            case "FULL_MASK" -> "******";
            case "REGEX" -> {
                String masked = maskRegex(raw, compileRegex(rule.getRegexPattern()), rule.getRegexReplacement());
                yield masked != null ? masked : raw;
            }
            default -> "******";
        };
    }

    private static Pattern compileRegex(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(pattern);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Returns the masked value, or {@code null} when the regex does not match and nothing was replaced.
     * An invalid/blank pattern is masked fully so a malformed rule can never leak raw values.
     */
    private static String maskRegex(String raw, Pattern pattern, String replacement) {
        if (pattern == null) {
            return "******";
        }
        java.util.regex.Matcher matcher = pattern.matcher(raw);
        if (!matcher.find()) {
            return null;
        }
        return matcher.replaceAll(replacement != null ? replacement : "***");
    }
}
