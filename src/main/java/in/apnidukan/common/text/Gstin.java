package in.apnidukan.common.text;

import java.util.regex.Pattern;

/**
 * The form of a GST number (GSTIN): 15 characters, a known state code and the right check character. Whose number it is
 * isn't checked. Its 3rd to 12th characters are the PAN of the person or business it was given to.
 */
public final class Gstin {

    private static final Pattern FORM = Pattern.compile("[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]");
    /** The check character's alphabet: '0'-'9' are 0-9, 'A'-'Z' are 10-35. */
    private static final String CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    private Gstin() {
    }

    /** @param value upper-case, without spaces */
    public static boolean valid(String value) {
        return FORM.matcher(value).matches() && validState(value) && checkChar(value) == value.charAt(14);
    }

    /** State codes 01-38, plus 97 (other territory) and 99 (centre jurisdiction). */
    private static boolean validState(String gstin) {
        int state = Integer.parseInt(gstin.substring(0, 2));
        return (state >= 1 && state <= 38) || state == 97 || state == 99;
    }

    /**
     * The 15th character of a GSTIN is calculated from the first 14 (the government's "Luhn mod 36" rule).
     * A typo in any one character gives a different answer, so a mistyped GSTIN is caught here.
     * Example: for 27AAPFU0939F1ZV the first 14 characters give 'V', which matches the 15th, so it is valid.
     */
    public static char checkChar(String gstin) {
        int sum = 0;
        for (int position = 0; position < 14; position++) {
            int value = CHARS.indexOf(gstin.charAt(position));
            int weight = (position % 2 == 0) ? 1 : 2;                   // 1st x1, 2nd x2, 3rd x1, 4th x2, ...
            sum += addDigitsInBase36(value * weight);
        }
        int checkValue = (36 - sum % 36) % 36;   // what must be added to sum to reach a multiple of 36
        return CHARS.charAt(checkValue);
    }

    /** Adds the two "digits" of a number written in base 36, e.g. 70 = 1 x 36 + 34, so it becomes 1 + 34 = 35. */
    private static int addDigitsInBase36(int number) {
        return number / 36 + number % 36;
    }
}
