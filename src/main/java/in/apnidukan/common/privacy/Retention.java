package in.apnidukan.common.privacy;

import java.time.Duration;

/**
 * How long personal data taken out of use, and the logs of processing, are kept before they are erased: the DPDP
 * Rules (rule 8(3)) ask for at least one year from the processing. 366 days, so a leap year never makes it a day
 * short; erasing a day later than the minimum is allowed. Not a setting: shortening it would break the rule.
 */
public final class Retention {

    public static final Duration KEEP = Duration.ofDays(366);

    /** What a text field holding personal data says once it is taken out of use (a closed shop's owner and address). */
    public static final String REMOVED = "Removed";

    private Retention() {
    }
}
