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
        Map<String, MaskingRule> ruleByField = new LinkedHashMap<>();
        Map<String, Integer> matchCounts = new LinkedHashMap<>();
        for (MaskingRule rule : rules) {
            if (rule.getField() != null && rule.getStrategy() != null) {
                ruleByField.put(rule.getField(), rule);
                matchCounts.put(rule.getField(), 0);
            }
        }
        if (ruleByField.isEmpty()) {
            return new MaskingResult(rows, List.of());
        }

        List<Map<String, Object>> maskedRows = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            for (Map.Entry<String, MaskingRule> entry : ruleByField.entrySet()) {
                String field = entry.getKey();
                if (copy.containsKey(field) && copy.get(field) != null) {
                    String raw = String.valueOf(copy.get(field));
                    copy.put(field, maskValue(raw, entry.getValue()));
                    matchCounts.compute(field, (k, v) -> v == null ? 1 : v + 1);
                }
            }
            maskedRows.add(copy);
        }

        List<MaskingDiagnostic> diagnostics = new ArrayList<>();
        for (Map.Entry<String, MaskingRule> entry : ruleByField.entrySet()) {
            diagnostics.add(MaskingDiagnostic.builder()
                    .field(entry.getKey())
                    .strategy(entry.getValue().getStrategy())
                    .matchedRows(matchCounts.getOrDefault(entry.getKey(), 0))
                    .build());
        }
        return new MaskingResult(maskedRows, diagnostics);
    }

    public String maskValue(String raw, MaskingRule rule) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        return switch (rule.getStrategy().toUpperCase()) {
            case "MOBILE_PHONE" -> DesensitizedUtil.mobilePhone(raw);
            case "ID_CARD" -> DesensitizedUtil.idCardNum(raw, 4, 4);
            case "EMAIL" -> DesensitizedUtil.email(raw);
            case "BANK_CARD" -> DesensitizedUtil.bankCard(raw);
            case "CHINESE_NAME" -> DesensitizedUtil.chineseName(raw);
            case "FIXED_PHONE" -> DesensitizedUtil.fixedPhone(raw);
            case "ADDRESS" -> DesensitizedUtil.address(raw, Math.min(8, raw.length() / 2));
            case "FULL_MASK" -> "******";
            case "REGEX" -> {
                if (rule.getRegexPattern() == null) {
                    yield "******";
                }
                String repl = rule.getRegexReplacement() != null ? rule.getRegexReplacement() : "***";
                yield Pattern.compile(rule.getRegexPattern()).matcher(raw).replaceAll(repl);
            }
            default -> "******";
        };
    }
}
