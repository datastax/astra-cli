package com.dtsx.astra.cli.utils;

import lombok.experimental.UtilityClass;
import lombok.val;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Reads claims of a JWT without verifying the token. This is only used to tell the user their login has run out;
 * the server remains the authority on whether a token is valid.
 */
@UtilityClass
public class JwtUtils {

    /** The {@code aud} claim of {@code token}, whether it is a string or an array. Empty when {@code token} is not a readable JWT. */
    public static List<String> audiences(String token) {
        val parts = token.split("\\.");

        if (parts.length != 3) {
            return List.of();
        }

        try {
            val payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            val aud = JsonUtils.readTree(payload).path("aud");
            val result = new ArrayList<String>();

            if (aud.isTextual()) {
                result.add(aud.asText());
            } else if (aud.isArray()) {
                aud.forEach(a -> { if (a.isTextual()) result.add(a.asText()); });
            }
            return result;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** True only when {@code token} is a JWT whose numeric {@code exp} claim is at or before {@code now}. */
    public static boolean isExpired(String token, Instant now) {
        return expiresAt(token).filter(exp -> !exp.isAfter(now)).isPresent();
    }

    /** The numeric {@code exp} claim of {@code token}. Empty when {@code token} is not a readable JWT or has no such claim. */
    public static Optional<Instant> expiresAt(String token) {
        val parts = token.split("\\.");

        if (parts.length != 3) {
            return Optional.empty();
        }

        try {
            val payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            val exp = JsonUtils.readTree(payload).path("exp");

            return exp.isNumber() ? Optional.of(Instant.ofEpochSecond(exp.asLong())) : Optional.empty();
        } catch (Exception e) {
            // not a JWT we can read, so there's nothing to say about its expiry
            return Optional.empty();
        }
    }
}
