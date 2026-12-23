package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class OfferMessageHoursTest {

    @Test
    void messagesGoFromNineUntil2035InIndia() {
        assertThat(next("2026-12-31T00:00")).isEqualTo(at("2026-12-31T09:00"));
        assertThat(next("2026-12-31T08:59:59")).isEqualTo(at("2026-12-31T09:00"));
        assertThat(next("2026-12-31T09:00")).isEqualTo(at("2026-12-31T09:00"));
        assertThat(next("2026-12-31T20:34:59")).isEqualTo(at("2026-12-31T20:34:59"));
        assertThat(next("2026-12-31T20:35")).isEqualTo(at("2027-01-01T09:00"));
        assertThat(OfferMessageHours.open(at("2026-12-31T20:34:59"))).isTrue();
        assertThat(OfferMessageHours.open(at("2026-12-31T20:35"))).isFalse();
    }

    private static Instant next(String local) {
        return OfferMessageHours.next(at(local));
    }

    private static Instant at(String local) {
        return LocalDateTime.parse(local).atZone(SalonTime.ZONE).toInstant();
    }
}
