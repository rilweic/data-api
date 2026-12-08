package com.dataapi.common.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * HMAC-SHA256 request signing & verification with full clock-skew replay window expiry (ADR-0008).
 */
public final class HmacAuthUtil {

    public static final long CLOCK_SKEW_SECONDS = 300L;
    public static final long NONCE_SAFETY_BUFFER_SECONDS = 5L;

    private HmacAuthUtil() {
    }

    public static String canonicalPayload(String httpMethod,
                                          String canonicalPath,
                                          Map<String, String> queryParams,
                                          byte[] bodyBytes,
                                          long timestampEpochSec,
                                          String nonce) {
        String sortedQuery = "";
        if (queryParams != null && !queryParams.isEmpty()) {
            TreeMap<String, String> sorted = new TreeMap<>(queryParams);
            sortedQuery = sorted.entrySet().stream()
                    .map(e -> e.getKey() + "=" + (e.getValue() == null ? "" : e.getValue()))
                    .collect(Collectors.joining("&"));
        }
        String bodySha256 = sha256Hex(bodyBytes == null ? new byte[0] : bodyBytes);
        return httpMethod.toUpperCase() + "\n"
                + canonicalPath + "\n"
                + sortedQuery + "\n"
                + bodySha256 + "\n"
                + timestampEpochSec + "\n"
                + nonce;
    }

    public static String sign(String secret, String canonicalPayload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] rawHmac = mac.doFinal(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(rawHmac);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", e);
        }
    }

    public static boolean verify(String secret, String canonicalPayload, String providedSignature) {
        if (secret == null || providedSignature == null) {
            return false;
        }
        String expected = sign(secret, canonicalPayload);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                providedSignature.toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    public static boolean isTimestampWithinWindow(long requestTimestampEpochSec, long serverNowEpochSec) {
        return Math.abs(serverNowEpochSec - requestTimestampEpochSec) <= CLOCK_SKEW_SECONDS;
    }

    /**
     * Because ±300s clock skew allows a clock-ahead (+299s) request to remain valid for nearly 600s,
     * Nonce MUST stay stored until requestTimestamp + 300s + 5s buffer (ADR-0008).
     */
    public static long computeNonceExpireAtEpochSec(long requestTimestampEpochSec) {
        return requestTimestampEpochSec + CLOCK_SKEW_SECONDS + NONCE_SAFETY_BUFFER_SECONDS;
    }

    public static String sha256Hex(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 hashing failed", e);
        }
    }
}
