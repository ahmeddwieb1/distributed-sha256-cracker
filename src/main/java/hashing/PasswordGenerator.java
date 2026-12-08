package hashing;

/**
 * Maps between candidate indexes and password strings.
 *
 * The keyspace of all strings of {@link #PASSWORD_LENGTH} characters
 * over {@link #CHARSET} (size N) is enumerated as mixed-radix (base-N
 * odometer) numbers: candidate index {@code i} in {@code [0, N^L)} is
 * the base-N representation of {@code i}, with the first charset
 * character as the least-significant digit.
 *
 * With the default settings this means index 0 -> "aaaaa" and index
 * N^L-1 -> "99999", i.e. the first and last strings the cluster will
 * ever try - the two boundary test vectors from the project sheet.
 *
 * Stateless and thread-safe: one copy is shared by all worker threads.
 */
public final class PasswordGenerator {

    /** Alphabet the candidates are built from (36 chars, "base-36"). */
    public static final String CHARSET = "abcdefghijklmnopqrstuvwxyz0123456789";

    /** Number of characters per candidate (the password length L). */
    public static final int PASSWORD_LENGTH = 5;

    /** Size of the alphabet, N - the base of the odometer. */
    public static final int CHARSET_SIZE = CHARSET.length();

    /** Total candidates, N^L - the full keyspace size. */
    public static final long TOTAL_COMBINATIONS = (long) Math.pow(CHARSET_SIZE, PASSWORD_LENGTH);

    /** Utility class - no instances. */
    private PasswordGenerator() {
    }

    /**
     * Decodes a candidate index into its password string (base-N
     * odometer, least-significant digit first).
     *
     * @param num    candidate index, {@code 0 <= num < N^length}
     * @param length number of characters to generate
     */
    public static String indexToPassword(long num, int length) {
        char[] password = new char[length];
        for (int i = length - 1; i >= 0; i--) {
            password[i] = CHARSET.charAt((int) (num % CHARSET_SIZE));
            num /= CHARSET_SIZE;
        }
        return new String(password);
    }
    public static void main(String[] args) throws Exception {
        System.out.println(PasswordGenerator.indexToPassword(14000000, PASSWORD_LENGTH));
    }
}
