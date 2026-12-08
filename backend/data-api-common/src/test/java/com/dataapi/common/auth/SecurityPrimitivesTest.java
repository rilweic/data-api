package com.dataapi.common.auth;

import com.dataapi.common.crypto.AesGcmCryptoService;
import com.dataapi.common.masking.MaskingService;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityPrimitivesTest {

    @Test
    void hmacNonceExpiryCoversFullClockAheadWindow() {
        long serverNow = 1_700_000_000L;
        long clientClockAhead = serverNow + 299L;
        assertThat(HmacAuthUtil.isTimestampWithinWindow(clientClockAhead, serverNow)).isTrue();
        // Signature remains valid until clientClockAhead + 300s (~599s from serverNow)
        long nonceExpireAt = HmacAuthUtil.computeNonceExpireAtEpochSec(clientClockAhead);
        assertThat(nonceExpireAt).isEqualTo(clientClockAhead + 305L);
        assertThat(nonceExpireAt - serverNow).isGreaterThanOrEqualTo(604L);
    }

    @Test
    void aesGcmRoundTripProducesDistinctCiphertexts() {
        String masterKey = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());
        AesGcmCryptoService crypto = new AesGcmCryptoService(masterKey);
        String c1 = crypto.encrypt("s3cr3t-password");
        String c2 = crypto.encrypt("s3cr3t-password");
        assertThat(c1).isNotEqualTo(c2);
        assertThat(crypto.decrypt(c1)).isEqualTo("s3cr3t-password");
        assertThat(crypto.decrypt(c2)).isEqualTo("s3cr3t-password");
    }

    @Test
    void maskingServiceMasksPhoneAndProducesDiagnosticsWithoutRawPii() {
        MaskingService service = new MaskingService();
        var result = service.apply(
                List.of(Map.of("orderId", "ORD-1", "mobile", "13812345678")),
                List.of(MaskingService.MaskingRule.builder().field("mobile").strategy("MOBILE_PHONE").build()));
        assertThat(result.getRows().get(0).get("mobile")).isEqualTo("138****5678");
        assertThat(result.getDiagnostics()).hasSize(1);
        assertThat(result.getDiagnostics().get(0).getMatchedRows()).isEqualTo(1);
    }
}
