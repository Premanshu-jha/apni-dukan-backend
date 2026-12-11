package in.apnidukan.helpdesk.service;

import in.apnidukan.common.error.ApiException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** "New ticket from an email": when the email arrived, and the fingerprint that tells an edited resend apart. */
class FromEmailRulesTest {

    private static final Instant NOW = Instant.parse("2026-12-11T06:30:00Z");

    @Test
    void arrivedAtIsRequiredNotInTheFutureAndAtMostSevenDaysBack() {
        assertThat(TicketService.arrivedAt(NOW.minus(Duration.ofDays(7)), NOW)).isEqualTo(NOW.minus(Duration.ofDays(7)));
        assertThat(TicketService.arrivedAt(NOW.plus(Duration.ofMinutes(5)), NOW)).isEqualTo(NOW);   // a fast clock
        for (Instant bad : new Instant[] {null, NOW.plus(Duration.ofMinutes(6)),
                NOW.minus(Duration.ofDays(7)).minusSeconds(1)}) {
            assertThatThrownBy(() -> TicketService.arrivedAt(bad, NOW)).as(String.valueOf(bad))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getCode()).isEqualTo("VALIDATION_FAILED");
                        assertThat(e.getDetails()).containsKey("arrivedAt");
                    });
        }
    }

    @Test
    void theFingerprintChangesWithEveryFieldButNotWithTheFilesOrder() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        String base = TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram", "Refund", "Text", NOW,
                List.of(a, b));
        assertThat(base).hasSize(64);
        assertThat(TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram", "Refund", "Text", NOW,
                List.of(b, a))).isEqualTo(base);
        assertThat(TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram", "Refund", "Text",
                NOW.plusSeconds(20), List.of(a, b))).as("the same minute").isEqualTo(base);
        for (String other : List.of(
                TicketService.fingerprint("w@gmail.com", "9876543210", false, "Vikram", "Refund", "Text", NOW,
                        List.of(a, b)),
                TicketService.fingerprint("v@gmail.com", null, false, "Vikram", "Refund", "Text", NOW, List.of(a, b)),
                TicketService.fingerprint(null, "9876543210", false, "Vikram", "Refund", "Text", NOW, List.of(a, b)),
                TicketService.fingerprint("v@gmail.com", "9876543210", true, "Vikram", "Refund", "Text", NOW,
                        List.of(a, b)),
                TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram S", "Refund", "Text", NOW,
                        List.of(a, b)),
                TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram", "", "Text", NOW,
                        List.of(a, b)),
                TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram", "Refund", "Text!", NOW,
                        List.of(a, b)),
                TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram", "Refund", "Text",
                        NOW.plus(Duration.ofMinutes(1)), List.of(a, b)),
                TicketService.fingerprint("v@gmail.com", "9876543210", false, "Vikram", "Refund", "Text", NOW,
                        List.of(a)))) {
            assertThat(other).isNotEqualTo(base);
        }
    }
}
