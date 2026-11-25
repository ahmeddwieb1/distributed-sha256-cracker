package hashing;

public final class PasswordGenerator {

    public static final String CHARSET = "abcdefghijklmnopqrstuvwxyz0123456789";

    public static final int CHARSET_SIZE = CHARSET.length();

    public static final int PASSWORD_LENGTH = 5;

    public static final long TOTAL_COMBINATIONS = (long) Math.pow(CHARSET_SIZE, PASSWORD_LENGTH);

    private PasswordGenerator() {
    }

    /**
     * Generates candidate passwords from numeric indexes.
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
        PasswordGenerator passwordGenerator = new PasswordGenerator();
        System.out.println(passwordGenerator.indexToPassword(14000000, PASSWORD_LENGTH));
    }
}
