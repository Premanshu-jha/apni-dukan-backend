package in.apnidukan.salon;

import in.apnidukan.salon.service.SalonPageCleanupJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** "Your booking was ₹200. Did you pay more?": when it is asked, who may know the answer, and when our team sees a salon. */
class PriceAnswersIntegrationTest extends SalonPageTestBase {

    @Autowired SalonPageCleanupJob cleanup;
    private int visits;

    @Test
    void itIsAskedWithTheRatingAndOnlyTheCustomerReadsHisAnswer() {
        UUID visit = visit(asha, 20_000, false);
        assertThat(question(visit)).isEqualTo(map("pricePaise", 20_000, "answer", null));
        Object rated = ok(rate(visit, asha, "YES"));
        assertThat(field(field(rated, "priceQuestion"), "answer")).isEqualTo("YES");
        ok(rate(visit, asha, "YES"));   // a double tap
        assertThat(count("salon_price_answers")).isEqualTo(1);
        ok(rate(visit, asha, "ADDED_SERVICE"));
        assertThat(field(question(visit), "answer")).isEqualTo("ADDED_SERVICE");
        // Tapped again: taken off. An older app never sends it
        ok(rate(visit, asha, null));
        assertThat(count("salon_price_answers")).isZero();
        ok(rate(visit, asha, "YES"));

        // The salon reads the rating and nothing of this
        Reply ratings = get("/salon/ratings", owner);
        assertThat(ratings.status()).isEqualTo(200);
        assertThat(ratings.text()).doesNotContain("paidMore").doesNotContain("priceQuestion").doesNotContain("YES");
        assertThat(jdbc.queryForList("SELECT title || body FROM notification_jobs WHERE user_id = ?", String.class, owner))
                .noneMatch(t -> t.contains("paid more"));
        assertThat(rate(visit, asha, "PERHAPS").status()).isEqualTo(400);
    }

    @Test
    void itIsNotAskedWhereNoOnePriceWasSaid() {
        UUID from = visit(asha, 20_000, true);
        assertThat(question(from)).isNull();
        ok(rate(from, asha, "YES"));   // sent all the same: nothing is kept
        assertThat(count("salon_price_answers")).isZero();
        UUID free = visit(asha, 0, false);
        assertThat(question(free)).isNull();
        UUID coming = visit(asha, 20_000, false);
        jdbc.update("UPDATE appointments SET status = 'NO_SHOW' WHERE id = ?", coming);
        assertThat(question(coming)).isNull();
        UUID old = visit(asha, 20_000, false);
        CLOCK.advance(Duration.ofDays(15));
        assertThat(question(old)).as("too late to rate").isNull();
    }

    @Test
    void ourTeamSeesASalonFromThreePeopleAndOneInTen() {
        UUID ben = person();
        yes(asha);
        yes(asha);
        yes(ben);
        assertThat(team()).as("three answers of two people").isEmpty();
        yes(person());
        Object one = team().get(0);
        assertThat(field(one, "people")).isEqualTo(3);
        assertThat(field(one, "yes")).isEqualTo(4);
        assertThat(field(one, "answers")).isEqualTo(4);
        assertThat((List<?>) field(one, "visits")).hasSize(4);
        assertThat(one.toString()).as("never who said it").doesNotContain(asha.toString()).doesNotContain(ben.toString());
        assertThat(field(ok(get("/admin/salon-checks/counts", support)), "prices")).isEqualTo(1);

        for (int i = 0; i < 36; i++) {
            answer(person(), "NO");
        }
        assertThat(team()).as("4 of 40").hasSize(1);
        answer(person(), "ADDED_SERVICE");
        assertThat(team()).as("4 of 41").isEmpty();
        assertThat(get("/admin/salon-checks/prices", owner).status()).isEqualTo(403);
        assertThat(get("/admin/salon-checks/prices", asha).status()).isEqualTo(403);
    }

    @Test
    void askedExplainedAndLater() {
        yes(asha);
        yes(person());
        yes(person());
        String path = "/admin/salon-checks/prices/" + salon;
        Object asked = ((List<?>) ok(post(path, map("step", "ASKED", "note", "Wrote to him"), support))).get(0);
        assertThat(field(asked, "askedAt")).isEqualTo("2026-12-30T06:30:00Z");
        assertThat(post(path, map("step", "ASKED"), support).code()).isEqualTo("PRICES_OVER");
        assertThat((List<?>) ok(post(path, map("step", "LATER"), support))).isEmpty();
        CLOCK.advance(Duration.ofDays(29));
        yes(asha);
        yes(person());
        yes(person());
        assertThat(team()).isEmpty();
        CLOCK.advance(Duration.ofDays(1).plusSeconds(1));
        assertThat(team()).hasSize(1);
        assertThat((List<?>) ok(post(path, map("step", "EXPLAINED", "note", "He raised his prices"), support))).isEmpty();
        assertThat(told(owner)).as("he was never asked since").isEmpty();
        CLOCK.advance(Duration.ofMinutes(1));
        yes(asha);
        yes(person());
        assertThat(team()).as("only the new ones count").isEmpty();
        yes(person());
        Object again = team().get(0);
        assertThat(field(again, "yes")).isEqualTo(3);
        assertThat(((List<?>) field(again, "earlier")).stream().map(d -> field(d, "decision")).toList())
                .isEqualTo(List.of("EXPLAINED", "LATER", "ASKED"));
    }

    @Test
    void theSalonHearsThatItIsSettledOnlyWhenWeHadAsked() {
        yes(asha);
        yes(person());
        yes(person());
        String path = "/admin/salon-checks/prices/" + salon;
        ok(post(path, map("step", "ASKED"), support));
        assertThat(told(owner)).as("our question is the chat's own message").isEmpty();
        ok(post(path, map("step", "EXPLAINED", "note", "Long hair costs more"), support));
        assertThat(told(owner)).containsExactly("SALON_PRICE_SETTLED|Your prices: this is settled|Thank you for your answer about what customers "
                + "paid. There's nothing more to do.");
    }

    @Test
    void answersGoAfterNinetyDaysAndOnlyThirtyCount() {
        yes(asha);
        yes(person());
        yes(person());
        CLOCK.advance(Duration.ofDays(31));
        assertThat(team()).isEmpty();
        cleanup.runOnce();
        assertThat(count("salon_price_answers")).isEqualTo(3);
        CLOCK.advance(Duration.ofDays(60));
        cleanup.runOnce();
        assertThat(count("salon_price_answers")).isZero();
    }

    // ---------- helpers ----------

    private void yes(UUID who) {
        answer(who, "YES");
    }

    private void answer(UUID who, String what) {
        ok(rate(visit(who, 20_000, false), who, what));
    }

    /** Completed an hour ago. */
    private UUID visit(UUID who, long paise, boolean from) {
        UUID id = UUID.randomUUID();
        Instant end = CLOCK.instant().minus(Duration.ofHours(1)).minus(Duration.ofMinutes(31L * visits));
        Instant start = end.minus(Duration.ofMinutes(30));
        jdbc.update("INSERT INTO appointments (id, booking_no, shop_id, staff_id, customer_id, kind, status, starts_at, ends_at, start_code, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'BOOKING', 'COMPLETED', ?, ?, '1234', ?, ?, ?)", id,
                "P" + "%06d".formatted(++visits), salon, lakshmi, who, Timestamp.from(start), Timestamp.from(end), who, Timestamp.from(start),
                Timestamp.from(end));
        jdbc.update("INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, price_paise, price_is_from) "
                + "VALUES (?, 0, ?, 'Haircut', 30, ?, ?)", id, haircut, paise, from);
        return id;
    }

    private Reply rate(UUID visit, UUID who, String paidMore) {
        Map<String, Object> body = map("stars", 4);
        if (paidMore != null) {
            body.put("paidMore", paidMore);
        }
        return post("/bookings/" + visit + "/rating", body, who);
    }

    private Object question(UUID visit) {
        return field(ok(get("/bookings/" + visit, asha)), "priceQuestion");
    }

    private List<?> team() {
        return (List<?>) ok(get("/admin/salon-checks/prices", support));
    }
}
