package hashing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 helpers shared by workers and the coordinator.
 *
 * Requirement 1 of the project: MessageDigest is not thread-safe, so every
 * thread keeps its own instance in a ThreadLocal instead of sharing (and
 * synchronizing on) one object.
 */
public final class HashingService {

    private HashingService() {
    }

    /** One SHA-256 digest instance per calling thread (Requirement 1). */
    public static final ThreadLocal<MessageDigest> DIGEST = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    });

    /** Parses a 64-char hex SHA-256 string into raw bytes. */
    public static byte[] targetToBytes(String target) {
        if (target.length() != 64) {
            throw new IllegalArgumentException("SHA-256 hash must contain 64 target characters.");
        }
        return HexFormat.of().parseHex(target);
    }

    /** True if sha256(password) equals targetHash (constant-time compare). */
    public static boolean matches(String password, byte[] targetHash) {
        return MessageDigest.isEqual(sha256(password), targetHash);
    }

    /**
     * Computes the raw SHA-256 digest of a password.
     *
     * Note: reset() before every use is mandatory - MessageDigest
     * accumulates all previous update()/digest() input from that thread,
     * so without a reset each hash would be computed over all previously
     * hashed text as well.
     */
    public static byte[] sha256(String password) {
        MessageDigest digest = DIGEST.get();
        digest.reset();
        return digest.digest(password.getBytes(StandardCharsets.US_ASCII));
    }

    /** Encodes raw bytes as a lowercase hex string. */
    public static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
