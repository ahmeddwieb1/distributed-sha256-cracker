package coordinator;

/**
 * Terminal outcome of a run. The coordinator transitions to a run outcome
 * exactly once: either the target password was found, or the whole keyspace
 * was searched without a match.
 */
public record RunOutcome(boolean found, String password) {

    public static final RunOutcome NOT_FOUND = new RunOutcome(false, null);

    public static RunOutcome found(String password) {
        return new RunOutcome(true, password);
    }
}
