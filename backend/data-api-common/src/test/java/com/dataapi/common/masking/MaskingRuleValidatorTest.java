package com.dataapi.common.masking;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.masking.MaskingService.MaskingRule;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MaskingRuleValidatorTest {

    @Test
    void rejectsDuplicateFieldsIgnoringCase() {
        List<MaskingRule> rules = List.of(
                MaskingRule.builder().field("phone").strategy("MOBILE_PHONE").build(),
                MaskingRule.builder().field("Phone").strategy("FULL_MASK").build());

        assertThatThrownBy(() -> MaskingRuleValidator.validate(rules))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("重复");
    }

    @Test
    void rejectsInvalidFieldName() {
        List<MaskingRule> rules = List.of(
                MaskingRule.builder().field("phone; drop table t").strategy("MOBILE_PHONE").build());

        assertThatThrownBy(() -> MaskingRuleValidator.validate(rules))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsInvalidRegex() {
        List<MaskingRule> rules = List.of(
                MaskingRule.builder().field("card").strategy("REGEX").regexPattern("([").build());

        assertThatThrownBy(() -> MaskingRuleValidator.validate(rules))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void findMissingFieldsIgnoresCase() {
        List<MaskingRule> rules = List.of(
                MaskingRule.builder().field("PHONE").strategy("MOBILE_PHONE").build(),
                MaskingRule.builder().field("email").strategy("EMAIL").build());

        assertThat(MaskingRuleValidator.findMissingFields(List.of("phone"), rules))
                .containsExactly("email");
        assertThat(MaskingRuleValidator.findMissingFields(List.of("Phone", "EMAIL"), rules)).isEmpty();
    }

    @Test
    void maskingServiceMatchesColumnsCaseInsensitively() {
        MaskingService service = new MaskingService();

        var result = service.apply(
                List.of(Map.of("PHONE", "13812345678")),
                List.of(MaskingRule.builder().field("phone").strategy("MOBILE_PHONE").build()));

        assertThat(result.getRows().get(0).get("PHONE")).isEqualTo("138****5678");
        assertThat(result.getDiagnostics().get(0).getMatchedRows()).isEqualTo(1);
    }
}
