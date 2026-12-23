package in.apnidukan.salon.domain;

import in.apnidukan.common.text.Gstin;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A salon's saved answer about its registration (salon_registrations, V286).
 * @param number     for GST, Udyam and a company; null otherwise
 * @param askAgainAt when "not sure" is asked again; null otherwise
 */
public record SalonRegistration(RegistrationKind kind, String number, Instant answeredAt, Instant askAgainAt) {

    private static final Pattern NOT_WRITTEN = Pattern.compile("[\\s\\p{Z}\\p{Cf}\\p{Pd}]+");
    private static final Pattern UDYAM = Pattern.compile("(UDYAM)([A-Z]{2})([0-9]{2})([0-9]{7})");
    /** A company's CIN: listed or not, industry, state, year, kind of company, number. */
    private static final Pattern CIN = Pattern.compile("[LU][0-9]{5}[A-Z]{2}(18|19|20)[0-9]{2}[A-Z]{3}[0-9]{6}");
    /** An LLP's LLPIN. */
    private static final Pattern LLPIN = Pattern.compile("([A-Z]{3})([0-9]{4})");

    /**
     * The number as it is written on the paper, from what was typed (small letters, spaces and dashes don't matter);
     * empty when it can't be one. Only its form: nobody is asked whose it is.
     */
    public static Optional<String> number(RegistrationKind kind, String typed) {
        String v = typed == null ? "" : NOT_WRITTEN.matcher(typed).replaceAll("").toUpperCase(Locale.ROOT);
        return switch (kind) {
            case GST -> Optional.of(v).filter(Gstin::valid);
            case UDYAM -> Optional.of(UDYAM.matcher(v)).filter(Matcher::matches)
                    .map(m -> m.replaceAll("$1-$2-$3-$4"));
            case COMPANY -> CIN.matcher(v).matches() ? Optional.of(v)
                    : Optional.of(LLPIN.matcher(v)).filter(Matcher::matches)
                            .map(m -> m.replaceAll("$1-$2"));
            case TRADE_LICENCE, SHOP_REGISTRATION, NONE, NOT_SURE -> Optional.empty();
        };
    }

    /** Without the number: it never goes into a log. */
    @Override
    public String toString() {
        return "SalonRegistration[" + kind + "]";
    }
}
