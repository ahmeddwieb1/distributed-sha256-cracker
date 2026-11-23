package hashing;


import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class HashingService {

    // Each worker thread gets its own SHA-256 instance.
    public static final ThreadLocal<MessageDigest> DIGEST = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    });
    // Convert target string to raw bytes once.
    public static byte[] targetToBytes(String target) {
        if (target.length() != 64) {
            throw new IllegalArgumentException("SHA-256 hash must contain 64 target characters.");
        }
        return HexFormat.of().parseHex(target);
    }

    public static boolean matches(String candidate, byte[] targetHash) {
        byte[] hash = DIGEST.get().digest(
                candidate.getBytes(StandardCharsets.US_ASCII)
        );

        return MessageDigest.isEqual(hash, targetHash);
    }
}