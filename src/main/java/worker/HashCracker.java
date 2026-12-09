package worker;

import hashing.HashingService;
import hashing.PasswordGenerator;

import java.util.concurrent.atomic.AtomicBoolean;

import static hashing.HashingService.DIGEST;

/**
 * The inner hash loop of the worker: brute-forces one slice of the
 * candidate index space and reports the first password whose SHA-256
 * matches the target.
 *
 * All state is passed in, so the class itself is a stateless namespace
 * for static helpers and fully thread-safe - any number of threads can
 * call {@link #searchRange} concurrently.
 */
public final class HashCracker {

    /** Utility class - no instances. */
    private HashCracker() {
    }

    /**
     * Searches candidate indexes {@code [start, end)} for the target hash.
     *
     * Each index maps to exactly one password string (see
     * {@link PasswordGenerator#indexToPassword}), so scanning the whole
     * keyspace exhaustively covers every possible password of the given
     * charset and length.
     *
     * Stops early (returns null) as soon as another thread has
     * {@code found} the password, the chunk was cancelled, or the thread
     * was interrupted - so a found password costs at most one extra
     * candidate of work across the whole worker.
     *
     * @param start     first index (inclusive)
     * @param end       last index (exclusive)
     * @param generator the keyspace (charset + length) that decodes indexes
     * @param targetHash raw SHA-256 bytes the candidates are compared against
     * @param found     shared flag; set by the winning thread, read as a stop condition
     * @param cancelled shared cooperative cancellation flag
     * @return the matching password if this thread claims it, else null
     */
    public static String searchRange(long start, long end, PasswordGenerator generator,
                                     byte[] targetHash, AtomicBoolean found, AtomicBoolean cancelled) {
        for (long i = start; i < end; i++) {
            // Cooperative exit checks - cheap, and done every iteration so
            // cancellation/found stops within one hash (~microseconds).
            if (found.get() || cancelled.get() || Thread.currentThread().isInterrupted()) {
                return null;
            }
            String password = generator.indexToPassword(i);
            if (HashingService.matches(password, targetHash)) {
                // Exactly one thread claims the result (atomic CAS);
                // the other(s) see found=true and return null.
                if (found.compareAndSet(false, true)) {
                    return password;
                }
                return null;
            }
        }
        return null;
    }
}
