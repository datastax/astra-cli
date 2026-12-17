package com.dtsx.astra.cli.unit.utils;

import com.dtsx.astra.cli.utils.JwtUtils;
import lombok.val;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

public class JwtUtilsTest {
    private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);

    public static String jwtWithPayload(String payloadJson) {
        val enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8))
            + "." + enc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8))
            + ".sig";
    }

    @Test
    void token_is_expired_at_and_after_exp_but_not_before() {
        val token = jwtWithPayload("{\"exp\":1800000000}");

        assertThat(JwtUtils.isExpired(token, NOW.minusSeconds(1))).isFalse();
        assertThat(JwtUtils.isExpired(token, NOW)).isTrue();
        assertThat(JwtUtils.isExpired(token, NOW.plusSeconds(1))).isTrue();
    }

    @Test
    void audiences_reads_a_string_or_an_array_aud() {
        assertThat(JwtUtils.audiences(jwtWithPayload("{\"aud\":\"https://a/mcp\"}"))).containsExactly("https://a/mcp");
        assertThat(JwtUtils.audiences(jwtWithPayload("{\"aud\":[\"https://a/mcp\",\"https://b\"]}"))).containsExactly("https://a/mcp", "https://b");
    }

    @Test
    void audiences_is_empty_when_there_is_nothing_readable() {
        assertThat(JwtUtils.audiences(jwtWithPayload("{\"sub\":\"u\"}"))).isEmpty();
        assertThat(JwtUtils.audiences(jwtWithPayload("{\"aud\":5}"))).isEmpty();
        assertThat(JwtUtils.audiences("eyJhbGciOiJSUzI1NiJ9.not-base64!.sig")).isEmpty();
        assertThat(JwtUtils.audiences("AstraCS:abcdefghijklmnopqrstuvwx:0123456789")).isEmpty();
    }

    @Test
    void expiresAt_reads_a_numeric_exp() {
        assertThat(JwtUtils.expiresAt(jwtWithPayload("{\"exp\":1800000000}"))).hasValue(NOW);
    }

    @Test
    void expiresAt_is_empty_when_there_is_no_readable_exp() {
        assertThat(JwtUtils.expiresAt(jwtWithPayload("{\"sub\":\"u\"}"))).isEmpty();
        assertThat(JwtUtils.expiresAt(jwtWithPayload("{\"exp\":\"soon\"}"))).isEmpty();
        assertThat(JwtUtils.expiresAt(jwtWithPayload("{\"exp\":1e300}"))).isEmpty();
        assertThat(JwtUtils.expiresAt("eyJhbGciOiJSUzI1NiJ9.not-base64!.sig")).isEmpty();
        assertThat(JwtUtils.expiresAt("AstraCS:abcdefghijklmnopqrstuvwx:0123456789")).isEmpty();
    }

    @Test
    void tokens_without_a_readable_exp_are_never_considered_expired() {
        assertThat(JwtUtils.isExpired(jwtWithPayload("{\"sub\":\"u\"}"), NOW)).isFalse();
        assertThat(JwtUtils.isExpired(jwtWithPayload("{\"exp\":\"soon\"}"), NOW)).isFalse();
        assertThat(JwtUtils.isExpired(jwtWithPayload("{\"exp\":1e300}"), NOW)).isFalse();
        assertThat(JwtUtils.isExpired("eyJhbGciOiJSUzI1NiJ9.not-base64!.sig", NOW)).isFalse();
        assertThat(JwtUtils.isExpired("AstraCS:abcdefghijklmnopqrstuvwx:0123456789", NOW)).isFalse();
    }

}
