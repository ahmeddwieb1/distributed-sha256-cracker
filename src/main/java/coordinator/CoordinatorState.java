package coordinator;

import java.util.concurrent.atomic.AtomicReference;

public class CoordinatorState {

    private final AtomicReference<String> foundPassword = new AtomicReference<>();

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
}
