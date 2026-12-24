package in.apnidukan.salon.domain;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether somebody typed a phone number into an address: ten digits together or in groups, such as "98480 12345",
 * "+91-98480-12345" or "040 2345 6789", in any script. A door number ("8-2-293/82/A") or a PIN code isn't one: written in
 * groups, a phone number has none of a single digit but a 0 in front.
 */
public final class PhoneInText {

    private static final Pattern GROUPS = Pattern.compile("\\p{Nd}+(?:[\\s.()-]{1,3}\\p{Nd}+)*");
    private static final Pattern BETWEEN = Pattern.compile("[^\\p{Nd}]+");
    private static final Pattern PHONE = Pattern.compile("(?:0|91|091|0091)?[6-9][0-9]{9}|0[1-9][0-9]{9}");

    private PhoneInText() {
    }

    public static boolean in(String text) {
        Matcher m = GROUPS.matcher(text);
        while (m.find()) {
            String[] groups = BETWEEN.split(m.group());
            // Any of the groups may begin it: "Flat 12 98480 12345"
            for (int from = 0; from < groups.length; from++) {
                StringBuilder digits = new StringBuilder();
                for (int i = from; i < groups.length && digits.length() < 14; i++) {
                    String group = ascii(groups[i]);
                    if (group.length() == 1 && !(i == from && "0".equals(group))) {
                        break;
                    }
                    digits.append(group);
                    if (PHONE.matcher(digits).matches()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String ascii(String digits) {
        StringBuilder out = new StringBuilder();
        digits.codePoints().forEach(c -> out.append(Character.digit(c, 10)));
        return out.toString();
    }
}
