package com.dtsx.astra.cli.utils;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

public class PkceUtils {
    public static String generateCodeVerifier() {
        // Generate a random code verifier
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String generateCodeChallenge(String codeVerifier) {
        // Generate a code challenge given a code verifier & challenge method
        byte[] bytes = codeVerifier.getBytes(StandardCharsets.US_ASCII);
        
        MessageDigest messageDigest;
        try {
            messageDigest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // This should never happen on standard JVM
            throw new IllegalStateException("Algorithm SHA-256 not available", e);
        }
        
        byte[] digest = messageDigest.digest(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }
}
