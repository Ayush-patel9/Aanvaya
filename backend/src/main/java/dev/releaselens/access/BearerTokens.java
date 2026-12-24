package dev.releaselens.access;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Pattern;

public final class BearerTokens {
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SCHEME = "Bearer ";

    private BearerTokens() {
    }

    public static String generate() {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        return HexFormat.of().formatHex(random);
    }

    public static byte[] digest(String token) {
        if (!TOKEN.matcher(token).matches()) {
            throw new IllegalArgumentException("Expected a 64-character lowercase hexadecimal token");
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public static boolean matches(String authorization, byte[] expectedDigest) {
        if (authorization == null
                || authorization.length() != SCHEME.length() + 64
                || !authorization.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
            return false;
        }
        String token = authorization.substring(SCHEME.length());
        return TOKEN.matcher(token).matches() && MessageDigest.isEqual(expectedDigest, digest(token));
    }
}
