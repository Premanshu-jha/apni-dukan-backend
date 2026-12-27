package in.apnidukan.auth.service;

import in.apnidukan.common.context.NumberNeeded;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;

/**
 * {@link NumberNeeded} from two dates: the policy's version, and the day the rule starts for salons live before. They are told on
 * the day of the policy and have {@value #DAYS_TO_ANSWER} days at least, whatever that day is set to.
 */
@Component
final class NumberNeed implements NumberNeeded {

    static final int DAYS_TO_ANSWER = 7;
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final Logger log = LoggerFactory.getLogger(NumberNeed.class);

    private final String version;
    private final boolean inForce;
    private final LocalDate everybodyFrom;
    private final Clock clock;

    NumberNeed(@Value("${app.policy.partner-version}") String partnerVersion,
               @Value("${app.policy.public-number-version}") String publicNumberVersion,
               @Value("${app.policy.number-needed-from}") String neededFrom, Clock clock) {
        this.version = publicNumberVersion.strip();
        this.inForce = !version.isEmpty() && version.compareTo(partnerVersion.strip()) <= 0;
        this.everybodyFrom = version.isEmpty() || neededFrom.isBlank() ? null : from(LocalDate.parse(version),
                LocalDate.parse(neededFrom.strip()));
        this.clock = clock;
        if (inForce && everybodyFrom == null) {
            log.warn("app.policy.number-needed-from isn't set: salons live before the rule take bookings without a number for customers");
        }
    }

    /** Never earlier than {@value #DAYS_TO_ANSWER} days after the policy. */
    static LocalDate from(LocalDate policy, LocalDate wanted) {
        LocalDate first = policy.plusDays(DAYS_TO_ANSWER);
        return wanted.isBefore(first) ? first : wanted;
    }

    @Override
    public Who who() {
        if (!inForce) {
            return Who.NOBODY;
        }
        return everybodyFrom != null && !LocalDate.ofInstant(clock.instant(), INDIA).isBefore(everybodyFrom) ? Who.EVERYBODY : Who.NEW_SALONS;
    }

    @Override
    public Optional<LocalDate> everybodyFrom() {
        return inForce ? Optional.ofNullable(everybodyFrom) : Optional.empty();
    }

    @Override
    public String version() {
        return version;
    }
}
