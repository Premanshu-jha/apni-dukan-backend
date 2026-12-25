package in.apnidukan.shops.domain;

import java.security.SecureRandom;
import java.util.random.RandomGenerator;

/**
 * The code in a shop's short public link: {@value #LENGTH} random letters and digits, without those that look alike (0, o,
 * 1, l). At least one is a letter: digits alone would be read as a shop's number (clozest.in/?from=). Never made from the
 * shop's number, so nobody can count through the shops. The database makes them the same way
 * for rows it is given without one (new_link_code, V288).
 */
public final class LinkCode {

    public static final int LENGTH = 7;
    static final String LETTERS = "23456789abcdefghijkmnpqrstuvwxyz";
    private static final SecureRandom RANDOM = new SecureRandom();

    private LinkCode() {
    }

    public static String random() {
        return random(RANDOM);
    }

    static String random(RandomGenerator random) {
        while (true) {
            StringBuilder code = new StringBuilder(LENGTH);
            boolean letter = false;
            for (int i = 0; i < LENGTH; i++) {
                char c = LETTERS.charAt(random.nextInt(LETTERS.length()));
                letter |= c > '9';
                code.append(c);
            }
            if (letter) {
                return code.toString();   // about one in 16,000 is digits only: made again
            }
        }
    }
}
