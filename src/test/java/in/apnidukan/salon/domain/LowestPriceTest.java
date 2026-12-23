package in.apnidukan.salon.domain;

import in.apnidukan.salon.domain.LowestPrice.Found;
import in.apnidukan.salon.domain.LowestPrice.History;
import in.apnidukan.salon.domain.LowestPrice.Span;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The lowest price of the 30 days before an offer: its six rules, and the edges of the 30 days. */
class LowestPriceTest {

    private static final UUID CUT = UUID.randomUUID();
    /** Published on Thursday 10 December 2026, 10:00 in India: the 30 days began on 10 November at midnight. */
    private static final Instant PUBLISHED = at("2026-12-10", 10, 0);
    private static final Instant SEPTEMBER = at("2026-09-01", 9, 0);

    private static Instant at(String date, int hour, int minute) {
        return LocalDate.parse(date).atTime(hour, minute).atZone(SalonTime.ZONE).toInstant();
    }

    private static Span span(UUID id, String name, long rupees, boolean active, Instant start, Instant until) {
        return new Span(id, name, rupees * 100, false, active, start, until);
    }

    private static Span cut(long rupees, Instant start, Instant until) {
        return span(CUT, "Haircut", rupees, true, start, until);
    }

    private static Found of(long listRupees, List<Span> spans, List<SalonOffer> offers, Instant liveSince) {
        return LowestPrice.of(CUT, "Haircut", listRupees * 100, new History(spans), offers, liveSince,
                PUBLISHED);
    }

    private static Found of(long listRupees, Span... spans) {
        return of(listRupees, List.of(spans), List.of(), null);
    }

    /** An offer on the haircut from before V282 (no fixed prices). */
    private static SalonOffer offer(int percent, Instant published, String lastDay, Instant ended) {
        return new SalonOffer(UUID.randomUUID(), UUID.randomUUID(), percent, false, Set.of(CUT),
                LocalDate.ofInstant(published, SalonTime.ZONE), LocalDate.parse(lastDay), 600, 720, ended, 0, published);
    }

    private static SalonOffer fixed(SalonOffer o, long rupees, Instant fixedAt) {
        return new SalonOffer(o.id(), o.shopId(), o.percentOff(), o.allServices(), o.serviceIds(), o.startsOn(),
                o.endsOn(), o.fromMin(), o.toMin(), o.endedAt(), 0, o.createdAt(),
                Map.of(CUT, new OfferPrice(CUT, 20_000, rupees * 100, false, null, false, false)), fixedAt);
    }

    // ---------- rule 1 ----------

    @Test
    void thePriceInForceWhenTheThirtyDaysBeganCountsHoweverOld() {
        Instant raised = at("2026-12-01", 9, 0);
        assertThat(of(150, cut(100, SEPTEMBER, raised), cut(150, raised, null)))
                .isEqualTo(new Found(10_000, false, true, LocalDate.of(2026, 12, 1)));
        assertThat(of(150, cut(150, SEPTEMBER, null)))
                .isEqualTo(new Found(15_000, false, true, LocalDate.of(2026, 12, 10)));
    }

    @Test
    void theThirtyDaysBeginAtMidnightInIndia() {
        assertThat(LowestPrice.windowStart(PUBLISHED)).isEqualTo(Instant.parse("2026-11-09T18:30:00Z"));
        // Just after midnight and just before the next one are the same day in India (two days in UTC)
        assertThat(LowestPrice.windowStart(at("2026-12-10", 0, 0))).isEqualTo(at("2026-11-10", 0, 0));
        assertThat(LowestPrice.windowStart(at("2026-12-10", 23, 59))).isEqualTo(at("2026-11-10", 0, 0));
        // ₹100 until exactly that midnight doesn't count; a second longer does
        Instant midnight = at("2026-11-10", 0, 0);
        assertThat(of(150, cut(100, SEPTEMBER, midnight), cut(150, midnight, null)).paise()).isEqualTo(15_000);
        Instant later = midnight.plusSeconds(1);
        assertThat(of(150, cut(100, SEPTEMBER, later), cut(150, later, null)).paise()).isEqualTo(10_000);
    }

    @Test
    void aTypingMistakeOfOneMinuteCounts() {
        Instant typed = at("2026-12-01", 9, 0);
        Instant corrected = typed.plus(Duration.ofMinutes(1));
        assertThat(of(150, cut(150, SEPTEMBER, typed), cut(15, typed, corrected), cut(150, corrected, null)).paise())
                .isEqualTo(1_500);
    }

    // ---------- rule 2 ----------

    @Test
    void timesItWasSwitchedOffDontCount() {
        Instant off = at("2026-11-01", 9, 0);
        Instant on = at("2026-12-05", 9, 0);
        // Switched off at ₹80 before the 30 days, on again at ₹120 inside them: it isn't a new one
        assertThat(of(120, cut(80, SEPTEMBER, off), span(CUT, "Haircut", 80, false, off, on), cut(120, on, null)))
                .isEqualTo(new Found(12_000, false, true, LocalDate.of(2026, 12, 10)));
    }

    // ---------- rule 3 ----------

    @Test
    void addedAgainUnderTheSameNameItIsTheSameService() {
        UUID old = UUID.randomUUID();
        Instant off = at("2026-11-20", 9, 0);
        Instant again = at("2026-12-05", 9, 0);
        Found f = of(120, span(old, "HAIRCUT", 80, true, SEPTEMBER, off), span(old, "HAIRCUT", 80, false, off, null),
                cut(120, again, null), span(UUID.randomUUID(), "Shave", 30, true, SEPTEMBER, null));
        assertThat(f).isEqualTo(new Found(8_000, false, true, LocalDate.of(2026, 11, 20)));
    }

    @Test
    void renamedItKeepsItsPrices() {
        Instant renamed = at("2026-12-01", 9, 0);
        assertThat(of(150, span(CUT, "Hair cut", 90, true, SEPTEMBER, renamed), cut(150, renamed, null)).paise())
                .isEqualTo(9_000);
    }

    // ---------- rule 4 ----------

    @Test
    void anEarlierOfferCountsFromWhenItWasPublishedUntilItEndedAtThePriceOfTheTime() {
        List<Span> spans = List.of(cut(200, SEPTEMBER, null));
        // 20% off for two hours a day, still to run: published is enough
        assertThat(of(200, spans, List.of(offer(20, at("2026-12-09", 9, 0), "2026-12-12", null)), null))
                .isEqualTo(new Found(16_000, false, true, LocalDate.of(2026, 12, 10)));
        // Ended early, an hour after it was published
        Instant first = at("2026-12-01", 9, 0);
        assertThat(of(200, spans, List.of(offer(20, first, "2026-12-08", first.plus(Duration.ofHours(1)))), null))
                .isEqualTo(new Found(16_000, false, true, LocalDate.of(2026, 12, 1)));
        // Over before the 30 days began: by its last day, or ended early
        assertThat(of(200, spans, List.of(offer(20, at("2026-11-08", 9, 0), "2026-11-09", null)), null).paise())
                .isEqualTo(20_000);
        assertThat(of(200, spans, List.of(offer(20, at("2026-11-08", 9, 0), "2026-11-20", at("2026-11-09", 23, 0))),
                null).paise()).isEqualTo(20_000);
        // Its last day was the first of the 30
        assertThat(of(200, spans, List.of(offer(20, at("2026-11-08", 9, 0), "2026-11-10", null)), null).paise())
                .isEqualTo(16_000);
        // Published at the same moment as this one, or later: not before it
        assertThat(of(200, spans, List.of(offer(20, PUBLISHED, "2026-12-12", null)), null).paise()).isEqualTo(20_000);
        // Taken off the price in force then: ₹99 less 50% was ₹50 (rounded to the nearest rupee until V282)
        Instant raised = at("2026-12-05", 9, 0);
        assertThat(of(200, List.of(cut(99, SEPTEMBER, raised), cut(200, raised, null)),
                List.of(offer(50, first, "2026-12-02", null)), null).paise()).isEqualTo(5_000);
    }

    @Test
    void anOfferWithFixedPricesCountsAtThemAndAtALowerListPriceWhileItRan() {
        Instant first = at("2026-12-01", 9, 0);
        Instant lowered = at("2026-12-02", 9, 0);
        Instant raised = at("2026-12-03", 9, 0);
        SalonOffer ran = fixed(offer(20, first, "2026-12-08", null), 160, first);
        // The list price moved to ₹300: the offer stayed ₹160
        assertThat(of(300, List.of(cut(200, SEPTEMBER, lowered), cut(300, lowered, null)), List.of(ran), null).paise())
                .isEqualTo(16_000);
        // Published before V282 and fixed on 5 December: until then it moved with the list price (₹150 less 20%)
        SalonOffer late = fixed(offer(20, first, "2026-12-08", null), 160, at("2026-12-05", 9, 0));
        assertThat(of(200, List.of(cut(200, SEPTEMBER, lowered), cut(150, lowered, raised), cut(200, raised, null)),
                List.of(late), null).paise()).isEqualTo(12_000);
        assertThat(of(200, List.of(cut(200, SEPTEMBER, lowered), cut(150, lowered, raised), cut(200, raised, null)),
                List.of(ran), null).paise()).isEqualTo(15_000);
    }

    @Test
    void anOfferOnAnotherServiceDoesntCount() {
        SalonOffer o = offer(20, at("2026-12-01", 9, 0), "2026-12-08", null);
        SalonOffer other = new SalonOffer(o.id(), o.shopId(), 20, false, Set.of(UUID.randomUUID()), o.startsOn(),
                o.endsOn(), null, null, null, 0, o.createdAt());
        assertThat(of(200, List.of(cut(200, SEPTEMBER, null)), List.of(other), null).paise()).isEqualTo(20_000);
    }

    @Test
    void theLastDayIsTheLatestOnWhichThatPriceStood() {
        Instant raised = at("2026-11-20", 9, 0);
        Instant again = at("2026-12-03", 9, 0);
        Instant now = at("2026-12-05", 9, 0);
        assertThat(of(150, cut(100, SEPTEMBER, raised), cut(150, raised, again), cut(100, again, now),
                cut(150, now, null))).isEqualTo(new Found(10_000, false, true, LocalDate.of(2026, 12, 5)));
    }

    // ---------- rule 5 ----------

    @Test
    void fromPricesCountByTheirStartingPrice() {
        Instant changed = at("2026-12-01", 9, 0);
        assertThat(of(150, cut(200, SEPTEMBER, changed), new Span(CUT, "Haircut", 15_000, true, true, changed, null)))
                .isEqualTo(new Found(15_000, true, true, LocalDate.of(2026, 12, 10)));
    }

    // ---------- rule 6, and newer services ----------

    @Test
    void onlyPricesSinceTheSalonWentLiveCount() {
        Instant raised = at("2026-11-30", 9, 0);
        Instant live = at("2026-12-01", 9, 0);
        List<Span> spans = List.of(cut(50, SEPTEMBER, raised), cut(100, raised, null));
        assertThat(of(100, spans, List.of(), live))
                .isEqualTo(new Found(10_000, false, false, LocalDate.of(2026, 12, 10)));
        // On only in the draft (off before the salon went live), added again since: new to customers
        assertThat(of(100, List.of(cut(50, SEPTEMBER, at("2026-09-10", 9, 0)), cut(100, raised, null)), List.of(),
                at("2026-10-01", 9, 0))).isEqualTo(new Found(10_000, false, false, LocalDate.of(2026, 12, 10)));
        // Live long before the 30 days: the whole of them counts
        assertThat(of(100, spans, List.of(), SEPTEMBER))
                .isEqualTo(new Found(5_000, false, true, LocalDate.of(2026, 11, 30)));
    }

    @Test
    void aServiceUnderThirtyDaysOldSaysSoAndOneWithNoTimeBeforeTheOfferHasNoLowest() {
        assertThat(of(150, cut(150, at("2026-12-05", 9, 0), null)))
                .isEqualTo(new Found(15_000, false, false, LocalDate.of(2026, 12, 10)));
        assertThat(of(150, cut(150, PUBLISHED, null))).isNull();
        assertThat(of(150)).isNull();
    }

    @Test
    void aPriceIsntLostWhenTwoServersClocksDisagree() {
        // ₹50 saved by a server 5 seconds ahead, corrected 2 seconds later on another
        Instant typed = at("2026-12-01", 9, 0);
        assertThat(of(150, cut(150, SEPTEMBER, typed), cut(50, typed.plusSeconds(5), typed.plusSeconds(2)),
                cut(150, typed.plusSeconds(2), null)).paise()).isEqualTo(5_000);
    }

    @Test
    void theHighestPriceANameHadInTheThirtyDays() {
        Instant off = at("2026-11-20", 9, 0);
        History h = new History(List.of(cut(300, SEPTEMBER, at("2026-11-01", 9, 0)),
                cut(200, at("2026-11-01", 9, 0), off), span(CUT, "Haircut", 900, false, off, null)));
        assertThat(h.highest("HAIRCUT", PUBLISHED)).isEqualTo(20_000L);
        assertThat(h.highest("Haircut", at("2026-12-25", 9, 0))).isNull();   // off for more than 30 days
        assertThat(h.highest("Shave", PUBLISHED)).isNull();
    }

    @Test
    void neverMoreThanItsPriceNow() {
        // Lowered by a server whose clock runs a second ahead
        Instant ahead = PUBLISHED.plusSeconds(1);
        assertThat(of(120, cut(150, SEPTEMBER, ahead), cut(120, ahead, null)).paise()).isEqualTo(12_000);
    }
}
