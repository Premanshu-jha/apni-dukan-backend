package in.apnidukan.helpdesk.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** By when support should call back, around midnight India time (re-check panel, row 21R.15). */
class CallbackDueTest {

    @Test
    void aCallBackAskedAtFivePastMidnightIsDueAtTenThatSameIndiaMorning() {
        // 12:05 AM on 18 Dec, India time, is still 17 Dec in UTC
        Instant asked = Instant.parse("2026-12-17T18:35:00Z");
        assertThat(CallbackService.dueBy(asked)).isEqualTo(Instant.parse("2026-12-18T04:30:00Z"));
        assertThat(CallbackService.inCallHours(asked)).isFalse();   // the app says "after 10 AM"
        // 11:55 PM the evening before: the same 10 AM
        assertThat(CallbackService.dueBy(Instant.parse("2026-12-17T18:25:00Z")))
                .isEqualTo(Instant.parse("2026-12-18T04:30:00Z"));
    }

    @Test
    void askedASecondBeforeTenItIsDueAtTenThatDayAndAskedAtTenTheNextMorning() {
        // G1: 9:59:59 AM on 18 Dec, India time: due 10:00 the same day; 10:00:00: due 10:00 on the 19th
        assertThat(CallbackService.dueBy(Instant.parse("2026-12-18T04:29:59Z")))
                .isEqualTo(Instant.parse("2026-12-18T04:30:00Z"));
        assertThat(CallbackService.dueBy(Instant.parse("2026-12-18T04:30:00Z")))
                .isEqualTo(Instant.parse("2026-12-19T04:30:00Z"));
    }
}
