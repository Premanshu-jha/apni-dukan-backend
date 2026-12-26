package in.apnidukan.auth.service;

import in.apnidukan.common.context.NumberNeeded.Who;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/** Which salons need a number for customers on which day. */
class NumberNeedTest {

    private static final Instant NOW = Instant.parse("2027-01-04T06:00:00Z");

    @Test
    void nobodyBeforeAPolicyInForceSaysIt() {
        assertThat(at("2026-12-25", "", "2027-01-01", NOW).who()).as("no version named").isEqualTo(Who.NOBODY);
        NumberNeed notYet = at("2026-12-25", "2026-12-28", "2027-01-04", NOW);
        assertThat(notYet.who()).as("nobody can agree to it yet").isEqualTo(Who.NOBODY);
        assertThat(notYet.everybodyFrom()).isEmpty();
    }

    @Test
    void newSalonsFromThePolicyOthersFromTheirDayInIndia() {
        assertThat(at("2026-12-28", "2026-12-28", "2027-01-10", Instant.parse("2027-01-09T18:29:59Z")).who()).isEqualTo(Who.NEW_SALONS);
        assertThat(at("2026-12-28", "2026-12-28", "2027-01-10", Instant.parse("2027-01-09T18:30:00Z")).who()).isEqualTo(Who.EVERYBODY);
        assertThat(at("2027-02-01", "2026-12-28", "2027-01-10", NOW).everybodyFrom()).as("a later policy changes nothing")
                .contains(LocalDate.of(2027, 1, 10));
        assertThat(at("2026-12-28", "2026-12-28", "", Instant.parse("2028-01-01T00:00:00Z")).who()).as("no day set")
                .isEqualTo(Who.NEW_SALONS);
    }

    @Test
    void theyHaveSevenDaysAtLeast() {
        assertThat(NumberNeed.from(LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 30))).isEqualTo(LocalDate.of(2027, 1, 4));
        assertThat(NumberNeed.from(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 4))).isEqualTo(LocalDate.of(2027, 1, 4));
        assertThat(NumberNeed.from(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 5))).isEqualTo(LocalDate.of(2027, 1, 5));
    }

    private static NumberNeed at(String partner, String number, String from, Instant now) {
        return new NumberNeed(partner, number, from, Clock.fixed(now, ZoneOffset.UTC));
    }
}
