import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Searches a range of password indexes for a matching SHA-256 hash.
 */
public final class HashCracker {

    // Each worker thread gets its own SHA-256 instance.
    private static final ThreadLocal<MessageDigest> DIGEST = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    });

    private HashCracker() {
    }

    // Convert target string to raw bytes once.
    public static byte[] targetToBytes(String target) {
        if (target.length() != 64) {
            throw new IllegalArgumentException("SHA-256 hash must contain 64 target characters.");
        }
        return HexFormat.of().parseHex(target);
    }

    /**
     * Each worker searches its assigned range.
     *
     * @return the matching password, or {@code null} if this range has no match
     */
    public static String searchRange(long start, long end, byte[] targetHash, AtomicBoolean found) {
        MessageDigest digest = DIGEST.get();
        for (long i = start; i < end; i++) {
            // Stop if another worker found the result.
            if (found.get()) {
                return null;
            }
            String password = PasswordGenerator.indexToPassword(i, PasswordGenerator.PASSWORD_LENGTH);
            byte[] hash = digest.digest(password.getBytes(StandardCharsets.US_ASCII));
            if (MessageDigest.isEqual(hash, targetHash)) {
                // Only one worker can claim the result.
                if (found.compareAndSet(false, true)) {
                    return password;
                }
                return null;
            }
        }
        return null;
    }
}
