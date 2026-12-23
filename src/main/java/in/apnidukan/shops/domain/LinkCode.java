package in.apnidukan.shops.domain;

import java.security.SecureRandom;

/**
 * The code in a shop's short public link: {@value #LENGTH} random letters and digits, without those that look alike (0, o,
 * 1, l). Never made from the shop's number, so nobody can count through the shops. The database makes them the same way
 * for rows it is given without one (new_link_code, V288).
 */
public final class LinkCode {

    public static final int LENGTH = 7;
    static final String LETTERS = "23456789abcdefghijkmnpqrstuvwxyz";
    private static final SecureRandom RANDOM = new SecureRandom();

    private LinkCode() {
    }

    public static String random() {
        StringBuilder code = new StringBuilder(LENGTH);
        for (int i = 0; i < LENGTH; i++) {
            code.append(LETTERS.charAt(RANDOM.nextInt(LETTERS.length())));
        }
        return code.toString();
    }
}
