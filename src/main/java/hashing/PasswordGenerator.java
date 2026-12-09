package hashing;

/**
 * Maps candidate indexes to password strings for a given keyspace.
 *
 * The keyspace of all strings of {@code length} characters over
 * {@code charset} (size N) is enumerated as mixed-radix (base-N
 * odometer) numbers: candidate index {@code i} in {@code [0, N^L)}
 * is the base-N representation of {@code i} with the first charset
 * character as the LEAST-significant digit.
 *
 * With the default settings (a-z0-9, L=5) index 0 -> "aaaaa" and
 * index N^L-1 -> "99999" - the first and last strings searched and
 * the two boundary test vectors from the project sheet.
 *
 * Instances are immutable and thread-safe; one instance can be shared
 * by all worker threads of a run.
 */
public final class PasswordGenerator {

    /** Alphabet the candidates are built from. */
    private final String charset;
    /** Charset size, N - the base of the odometer. */
    private final int charsetSize;
    /** Password length L - digits per candidate. */
    private final int length;
    /** Keyspace size, N^L - the total number of possible candidates. */
    private final long totalCombinations;

    public PasswordGenerator(String charset, int length) {
        if (charset == null || charset.isEmpty()) {
            throw new IllegalArgumentException("Char set must not be empty");
        }
        if (length <= 0) {
            throw new IllegalArgumentException("Length must be positive");
        }
        this.charset = charset;
        this.length = length;
        this.charsetSize = charset.length();
        long total = 1;
        for (int i = 0; i < length; i++) {
            total *= charsetSize;
        }
        this.totalCombinations = total;
    }

    /**
     * Decodes a candidate index into its password string (base-N
     * odometer, first charset character = least-significant digit).
     *
     * @param num candidate index, must satisfy {@code 0 <= num < N^length}
     * @return the corresponding password, e.g. index 0 -> "aaaaa"
     */
    public String indexToPassword(long num) {
        char[] password = new char[length];
        for (int i = length - 1; i >= 0; i--) {
            password[i] = charset.charAt((int) (num % charsetSize));
            num /= charsetSize;
        }
        return new String(password);
    }

    /** Charset size N. */
    public int getCharsetSize() {
        return charsetSize;
    }

    /** Password length L. */
    public int getLength() {
        return length;
    }

    /** Keyspace size N^L. */
    public long getTotalCombinations() {
        return totalCombinations;
    }

    /** The charset this generator builds candidates from. */
    public String getCharset() {
        return charset;
    }
}
