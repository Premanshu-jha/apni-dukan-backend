package in.apnidukan.salon.domain;

import in.apnidukan.salon.domain.CantFindMessage.Answer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The plan's numbers: 3 minutes, once in 90 days, once a booking. The visit starts at 5:00, its time is kept until 5:10. */
class CantFindMessageTest {

    private static final Instant START = Instant.parse("2026-12-30T11:30:00Z");

    private static CantFindMessage sent(Duration after, int times, Answer answer, boolean moved, Instant freeUsedFor) {
        Instant at = START.plus(after);
        return new CantFindMessage(UUID.randomUUID(), START, UUID.randomUUID(), UUID.randomUUID(), at, at, times, null, answer,
                answer == null ? null : at, null, false, moved, null, freeUsedFor);
    }

    private static CantFindMessage at(Duration after) {
        return sent(after, 1, null, false, null);
    }

    @Test
    void aMissIsFreeWhenTheSalonHadThreeMinutes() {
        assertThat(at(Duration.ofMinutes(7)).wontCount()).as("5:07:00").isTrue();
        assertThat(at(Duration.ofMinutes(7).plusMillis(1)).wontCount()).isFalse();
        assertThat(sent(Duration.ZERO, 1, Answer.WILL_CALL, false, null).wontCount()).isFalse();
    }

    @Test
    void onceInNinetyDays() {
        assertThat(sent(Duration.ZERO, 1, null, false, START.minus(Duration.ofDays(90))).wontCount()).isTrue();
        assertThat(sent(Duration.ZERO, 1, null, false, START.minus(Duration.ofDays(90)).plusSeconds(1)).wontCount()).isFalse();
    }

    @Test
    void aCancelIsFreeOnlyAfterThreeMinutesWithoutAnAnswer() {
        CantFindMessage m = at(Duration.ofMinutes(-20));
        assertThat(m.cancelWontCount(START.minus(Duration.ofMinutes(17)).minusMillis(1))).isFalse();
        assertThat(m.cancelWontCount(START.minus(Duration.ofMinutes(17)))).isTrue();
    }

    @Test
    void laterAndAgainFromThreeMinutesOnUntilTheKeptTimeEndsOnce() {
        CantFindMessage m = at(Duration.ofMinutes(2));
        Instant asked = START.plus(Duration.ofMinutes(5));
        Instant over = START.plus(Duration.ofMinutes(10));
        assertThat(m.canMoveLater(asked.minusMillis(1))).isFalse();
        assertThat(m.canMoveLater(asked)).isTrue();
        assertThat(m.canMoveLater(over)).isFalse();
        assertThat(m.canSendAgain(asked)).isTrue();
        assertThat(m.canSendAgain(over)).isFalse();
        assertThat(sent(Duration.ofMinutes(2), 1, null, true, null).canMoveLater(asked)).as("once a booking").isFalse();
        assertThat(sent(Duration.ofMinutes(2), 2, null, false, null).canSendAgain(asked)).as("twice at most").isFalse();
        assertThat(sent(Duration.ofMinutes(2), 1, Answer.COMING_OUT, false, null).canMoveLater(asked)).isFalse();
    }
}
