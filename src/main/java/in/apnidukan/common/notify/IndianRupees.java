package in.apnidukan.common.notify;

/**
 * Whole rupees as the messages write them, with Indian grouping and 0-9 digits in every language: 499, 1,999,
 * 12,450, 1,00,000, 12,34,567 (the last three digits, then pairs). The "₹" is the text's own.
 */
public final class IndianRupees {

    private IndianRupees() {
    }

    public static String format(long rupees) {
        if (rupees < 0) {
            return "-" + format(-rupees);
        }
        String digits = Long.toString(rupees);
        if (digits.length() <= 3) {
            return digits;
        }
        String last3 = digits.substring(digits.length() - 3);
        String rest = digits.substring(0, digits.length() - 3);
        StringBuilder out = new StringBuilder();
        int first = rest.length() % 2;
        if (first == 1) {
            out.append(rest, 0, 1);
        }
        for (int i = first; i < rest.length(); i += 2) {
            if (!out.isEmpty()) {
                out.append(',');
            }
            out.append(rest, i, i + 2);
        }
        return out.append(',').append(last3).toString();
    }
}
