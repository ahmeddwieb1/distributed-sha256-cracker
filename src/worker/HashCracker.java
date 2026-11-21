package worker;

import hashing.HashingService;
import hashing.PasswordGenerator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;

import static hashing.HashingService.DIGEST;

/**
 * Searches a range of password indexes for a matching SHA-256 hash.
 */
public final class HashCracker {

    private HashCracker() {
    }
    /**
     * Each worker searches its assigned range.
     *
     * @return the matching password, or {@code null} if this range has no match
     */
    public static String searchRange(long start, long end, byte[] targetHash, AtomicBoolean found, AtomicBoolean cancelled) {
        MessageDigest digest = DIGEST.get();
        for (long i = start; i < end; i++) {
            if (found.get() || cancelled.get() || Thread.currentThread().isInterrupted()) {
                return null;
            }
            String password = PasswordGenerator.indexToPassword(i, PasswordGenerator.PASSWORD_LENGTH);
            if (HashingService.matches(password, targetHash)) {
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
