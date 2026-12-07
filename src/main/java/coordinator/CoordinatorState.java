package coordinator;

import java.util.concurrent.atomic.AtomicReference;

public class CoordinatorState {

    private final AtomicReference<String> foundPassword = new AtomicReference<>();
    private final AtomicReference<RunOutcome> outcome = new AtomicReference<>();

    public boolean reportPassword(String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("Password is required");
        }
        return foundPassword.compareAndSet(null, password);
    }

    public String getFoundPassword() {
        return foundPassword.get();
    }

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
