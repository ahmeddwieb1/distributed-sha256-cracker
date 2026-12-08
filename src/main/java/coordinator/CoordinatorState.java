package coordinator;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Global, lock-free run state shared by all coordinator threads.
 *
 * Holds two one-shot facts: the password found by the cluster (at most
 * one can ever win) and the terminal {@link RunOutcome} of the run
 * (FOUND or NOT_FOUND). Both are published with compareAndSet, so
 * concurrent workers can race to record a result without any external
 * synchronization - losing threads simply observe the winner.
 *
 * Note: this object doubles as the monitor for {@link ClientHandler}
 * state updates (synchronized blocks), but its own fields are safe to
 * read without the lock.
 */
public class CoordinatorState {

    /** First password recorded as matching the target; null until found. */
    private final AtomicReference<String> foundPassword = new AtomicReference<>();
    /** Terminal outcome of the run; null while the run is in flight. */
    private final AtomicReference<RunOutcome> outcome = new AtomicReference<>();

    /**
     * Records a found password. Returns true only for the caller that
     * actually published it (atomic transition from "not found").
     */
    public boolean reportPassword(String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Password is required");
        }
        return foundPassword.compareAndSet(null, password);
    }

    /** The found password, or null if the run has not found one yet. */
    public String getFoundPassword() {
        return foundPassword.get();
    }

    /** True once any worker has reported (and the coordinator verified) a match. */
    public boolean isPasswordFound() {
        return foundPassword.get() != null;
    }

    /**
     * Records the terminal outcome of the run. Returns true only for the
     * thread that transitions the first time, so completion processing runs
     * exactly once.
     */
    public boolean setOutcome(RunOutcome runOutcome) {
        return outcome.compareAndSet(null, runOutcome);
    }

    public RunOutcome getOutcome() {
        return outcome.get();
    }
}
