package com.dataapi.common.masking;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MaskingServiceTest {

    private final MaskingService maskingService = new MaskingService();

    @Test
    void regexRuleWithoutMatchLeavesValueUntouchedAndIsNotCountedAsMatched() {
        MaskingService.MaskingRule rule = MaskingService.MaskingRule.builder()
                .field("phone")
                .strategy("REGEX")
                .regexPattern("^1\\d{10}$")
                .regexReplacement("***")
                .build();

        MaskingService.MaskingResult result = maskingService.apply(
                List.of(Map.of("phone", "not-a-phone")), List.of(rule));

        assertThat(result.getRows().get(0).get("phone")).isEqualTo("not-a-phone");
        assertThat(result.getDiagnostics()).singleElement()
                .satisfies(diagnostic -> assertThat(diagnostic.getMatchedRows()).isZero());
    }

    @Test
    void regexRuleWithMatchMasksValueAndCountsIt() {
        MaskingService.MaskingRule rule = MaskingService.MaskingRule.builder()
                .field("phone")
                .strategy("REGEX")
                .regexPattern("^1\\d{10}$")
                .regexReplacement("***")
                .build();

        MaskingService.MaskingResult result = maskingService.apply(
                List.of(Map.of("phone", "13800138000")), List.of(rule));

        assertThat(result.getRows().get(0).get("phone")).isEqualTo("***");
        assertThat(result.getDiagnostics()).singleElement()
                .satisfies(diagnostic -> assertThat(diagnostic.getMatchedRows()).isEqualTo(1));
    }

    @Test
    void legacyInvalidRegexFailsClosedInsteadOfLeakingRawValue() {
        MaskingService.MaskingRule rule = MaskingService.MaskingRule.builder()
                .field("phone")
                .strategy("REGEX")
                .regexPattern("[")
                .regexReplacement("***")
                .build();

        MaskingService.MaskingResult result = maskingService.apply(
                List.of(Map.of("phone", "13800138000")), List.of(rule));

        assertThat(result.getRows().get(0).get("phone")).isEqualTo("******");
        assertThat(result.getDiagnostics()).singleElement()
                .satisfies(diagnostic -> assertThat(diagnostic.getMatchedRows()).isEqualTo(1));
    }
}
