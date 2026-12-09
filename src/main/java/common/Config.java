package common;

/**
 * The run definition shared by BOTH coordinator (Main) and workers.
 *
 * Per the PDF, "the coordinator accepts a target hash, a character set,
 * and a password length L" as inputs. All three live here:
 *
 * - {@code targetHash} - SHA-256 hex digest of the secret (64 chars)
 * - {@code charset}    - alphabet candidates are built from (default a-z0-9)
 * - {@code length}     - password length L (default 5)
 *
 * {@code Main} defines them as constants (the single place to edit for
 * a run); the coordinator forwards the config to every worker in the
 * REGISTER_ACK, so the worker needs no local per-run data. The constants
 * here are the standard test vectors from the project sheet.
 *
 * Instances are immutable and thread-safe.
 */
public final class Config {

    /** Project default charset (N = 36, "base-36"), lower-case. */
    public static final String CHARSET_DEFAULT = "abcdefghijklmnopqrstuvwxyz0123456789";

    /** Project default password length L. */
    public static final int LENGTH_DEFAULT = 5;

    /** SHA-256 of "aaaaa" - test vector: first index (0). */
    public static final String TARGET_AAAAA = "ed968e840d10d2d313a870bc131a4e2c311d7ad09bdf32b3418147221f51a6e2";

    /** SHA-256 of "z9x2a" - test vector: medium run. */
    public static final String TARGET_Z9X2A = "4bb69746315810346f5e4262a0c4e3bc5ee6e609625c9afee2b32b9e06fbd75f";

    /** SHA-256 of "99999" - test vector: last index of L=5 (the default run). */
    public static final String TARGET_99999 = "fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145";

    /** SHA-256 of "imcq6" - extra vector from the original code. */
    public static final String TARGET_IMCQ6 = "ae3c6b853e2ceac1b0a05b70a394d5076cc0045afe455a6c0b11a8e619d60d96";

    /** 64 zeros: matches no password - test vector: exhaustion (NOT FOUND). */
    public static final String TARGET_NOT_FOUND = "0000000000000000000000000000000000000000000000000000000000000000";

    /** Target SHA-256 digest, 64-char lowercase hex. */
    private final String targetHash;
    /** Character set candidates are drawn from. */
    private final String charset;
    /** Password length L. */
    private final int length;

    public Config(String targetHash, String charset, int length) {
        if (targetHash == null || !targetHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("targetHash must be 64 lowercase hex chars");
        }
        if (charset == null || charset.isEmpty()) {
            throw new IllegalArgumentException("Char set must not be empty");
        }
        if (length <= 0) {
            throw new IllegalArgumentException("Length must be positive");
        }
        this.targetHash = targetHash;
        this.charset = charset;
        this.length = length;
    }

    public String getTargetHash() {
        return targetHash;
    }

    public String getCharset() {
        return charset;
    }

    public int getLength() {
        return length;
    }

    /** Keyspace size: N^L (charset size to the power of L). */
    public long totalCombinations() {
        long total = 1;
        for (int i = 0; i < length; i++) {
            total *= charset.length();
        }
        return total;
    }

    @Override
    public String toString() {
        return "Config{targetHash='" + targetHash + "', charset='" + charset
                + "', length=" + length + ", totalCombinations=" + totalCombinations() + '}';
    }
}
