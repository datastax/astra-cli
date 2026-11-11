package com.dtsx.astra.cli.utils;

import lombok.val;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * Reads the {@code exp} claim of a JWT without verifying the token. This is only used to tell the user
 * their login has run out; the server remains the authority on whether a token is valid.
 */
public final class JwtUtils {
    private JwtUtils() {}

    /** True only when {@code token} is a JWT whose numeric {@code exp} claim is at or before {@code now}. */
    public static boolean isExpired(String token, Instant now) {
        val parts = token.split("\\.");

        if (parts.length != 3) {
            return false;
        }

        try {
            val payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            val exp = JsonUtils.readTree(payload).path("exp");

            return exp.isNumber() && exp.asLong() <= now.getEpochSecond();
        } catch (Exception e) {
            // not a JWT we can read, so there's nothing to say about its expiry
            return false;
        }
    }
}
