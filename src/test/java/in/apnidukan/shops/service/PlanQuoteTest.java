package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.Plan;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/** The upgrade's pro-rated difference: Premanshu's rule, rounded down to the rupee (spec section 2's table). */
class PlanQuoteTest {

    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    /** Paid 29 Nov 2026, next payment 29 Dec 2026 at 10:00 India time (a 30-day month). */
    private static final Instant NEXT = at(LocalDate.of(2026, 12, 29), "10:00");

    private static Instant at(LocalDate day, String hhmm) {
        return day.atTime(LocalTime.parse(hhmm)).atZone(INDIA).toInstant();
    }

    @Test
    void theDesignsFourRowsComeOutAsDrawn() {
        Instant dec16 = at(LocalDate.of(2026, 12, 16), "15:00");
        PlanQuote growPro = PlanQuote.of(Plan.GROW, Plan.PRO, NEXT, dec16);
        assertThat(growPro).isEqualTo(new PlanQuote(433, 1000, 13, 30, "433.33"));
        assertThat(growPro.amountPaise()).isEqualTo(43_300);
        assertThat(PlanQuote.of(Plan.START, Plan.GROW, NEXT, dec16)).isEqualTo(new PlanQuote(216, 500, 13, 30,
                "216.67"));
        assertThat(PlanQuote.of(Plan.START, Plan.PRO, NEXT, dec16)).isEqualTo(new PlanQuote(650, 1500, 13, 30,
                "650.00"));
        // The last day a change can start (27 Dec): 2 days left
        assertThat(PlanQuote.of(Plan.GROW, Plan.PRO, NEXT, at(LocalDate.of(2026, 12, 27), "08:00")))
                .isEqualTo(new PlanQuote(66, 1000, 2, 30, "66.67"));
    }

    @Test
    void daysCountInIndiaTimeSoMidnightIsOneDayLessAndTheAmountNeverRoundsUp() {
        // 23:59 on 16 Dec and 00:01 on 17 Dec, India time: 13 then 12 days (a quote is kept with its checkout, so a
        // checkout opened before midnight still charges the 13 days it showed)
        assertThat(PlanQuote.of(Plan.GROW, Plan.PRO, NEXT, at(LocalDate.of(2026, 12, 16), "23:59")).daysLeft())
                .isEqualTo(13);
        PlanQuote after = PlanQuote.of(Plan.GROW, Plan.PRO, NEXT, at(LocalDate.of(2026, 12, 17), "00:01"));
        assertThat(after).isEqualTo(new PlanQuote(400, 1000, 12, 30, "400.00"));
        // 999.99... never becomes 1000: 1000 × 29 ÷ 30 = 966.67 → 966
        assertThat(PlanQuote.of(Plan.GROW, Plan.PRO, NEXT, at(LocalDate.of(2026, 11, 30), "09:00")).amountRupees())
                .isEqualTo(966);
    }

    @Test
    void theMonthIsItsOwnLength() {
        // Next 31 Jan: 31 days (31 Dec to 31 Jan); next 1 Mar 2027: 28 days (1 Feb to 1 Mar)
        Instant jan31 = at(LocalDate.of(2027, 1, 31), "10:00");
        assertThat(PlanQuote.of(Plan.START, Plan.GROW, jan31, at(LocalDate.of(2027, 1, 30), "10:00")))
                .isEqualTo(new PlanQuote(16, 500, 1, 31, "16.13"));
        Instant mar1 = at(LocalDate.of(2027, 3, 1), "10:00");
        assertThat(PlanQuote.of(Plan.START, Plan.PRO, mar1, at(LocalDate.of(2027, 2, 27), "10:00")))
                .isEqualTo(new PlanQuote(107, 1500, 2, 28, "107.14"));
    }

    @Test
    void aDowngradeOrTheSamePriceCostsNothingNow() {
        Instant dec16 = at(LocalDate.of(2026, 12, 16), "15:00");
        assertThat(PlanQuote.of(Plan.PRO, Plan.START, NEXT, dec16).amountRupees()).isZero();
        assertThat(PlanQuote.of(Plan.GROW, Plan.GROW, NEXT, dec16).amountRupees()).isZero();
        assertThat(PlanQuote.of(Plan.PRO, Plan.GROW, NEXT, dec16).exact()).isEqualTo("0.00");
    }

    @Test
    void theSmallestUpgradeThatCanStartIsStillMoreThanZero() {
        // No change starts within 25 hours of the next charge: the last start leaves at least 1 day (31-day month)
        Instant jan31 = at(LocalDate.of(2027, 1, 31), "10:00");
        PlanQuote q = PlanQuote.of(Plan.START, Plan.GROW, jan31, jan31.minus(PlanRules.CHANGE_CLOSES_BEFORE));
        assertThat(q.daysLeft()).isEqualTo(1);
        assertThat(q.amountRupees()).isEqualTo(16);
    }
}
