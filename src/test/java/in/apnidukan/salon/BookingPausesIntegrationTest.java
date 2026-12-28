package in.apnidukan.salon;

import in.apnidukan.salon.service.BookingPauses;
import in.apnidukan.salon.service.SalonPageCleanupJob;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A customer whose online booking is paused may delete the account; the pause stays on the number in a form nobody can read, until it ends
 * (README "Deleting an account", scenarios 72). "Now" is Wednesday 30 Dec 2026, 12:00 in India; the third miss was yesterday.
 */
class BookingPausesIntegrationTest extends SalonPageTestBase {

    static final Instant LATEST = NOW.minus(Duration.ofDays(1));
    static final Instant UNTIL = LATEST.plus(Duration.ofDays(30));

    @Autowired BookingPauses pauses;
    @Autowired SalonPageCleanupJob cleanup;

    @Test
    void theAccountGoesAndThePauseStaysOnTheNumberUntilItEnds() {
        String number = phone(asha);
        missed(asha, 3);
        assertThat(field(ok(get("/auth/me/delete", asha)), "bookingPausedUntil")).isEqualTo(UNTIL.toString());
        assertThat(field(ok(get("/auth/me/delete", asha)), "bookingPausedUntilDay")).isEqualTo(java.time.LocalDate.ofInstant(UNTIL,
                java.time.ZoneId.of("Asia/Kolkata")).toString());
        delete(asha);
        Map<String, Object> kept = jdbc.queryForMap("SELECT * FROM booking_paused_numbers");
        assertThat(kept).containsOnlyKeys("number_mark", "until");
        assertThat((String) kept.get("number_mark")).matches("[0-9a-f]{64}").doesNotContain(number);

        // Signing up again with it is no way round
        UUID again = signUp(number);
        assertThat(again).isNotEqualTo(asha);
        Reply refused = book(again);
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.code()).isEqualTo("BOOKING_BLOCKED");
        assertThat(refused.details()).isEqualTo(Map.of("until", UNTIL.toString()));
        UUID boss = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        Object seen = ok(post("/admin/salon/strikes/lookup", map("phone", number), boss));
        assertThat(field(seen, "blockedUntil")).isEqualTo(UNTIL.toString());
        assertThat(field(seen, "numberPaused")).isEqualTo(true);
        assertThat((List<?>) field(seen, "strikes")).isEmpty();
        // Nor is deleting that one too, and once more
        assertThat(field(ok(get("/auth/me/delete", again)), "bookingPausedUntil")).isEqualTo(UNTIL.toString());
        CLOCK.set(NOW.plus(Duration.ofMinutes(20)));   // the codes' limit an hour is another rule
        delete(again);
        UUID third = signUp(number);
        assertThat(book(third).code()).isEqualTo("BOOKING_BLOCKED");
        // Another number is not touched
        assertThat(book(person()).status()).isEqualTo(201);

        CLOCK.set(UNTIL.minusSeconds(1));
        cleanup.runOnce();
        assertThat(book(third).code()).isEqualTo("BOOKING_BLOCKED");
        CLOCK.set(UNTIL);
        assertThat(book(third).status()).as("over").isEqualTo(201);
        assertThat(count("booking_paused_numbers")).isEqualTo(1);
        cleanup.runOnce();
        assertThat(count("booking_paused_numbers")).as("nothing stays").isZero();
    }

    @Test
    void whoIsntPausedLeavesNothingBehind() {
        missed(asha, 2);
        assertThat(field(ok(get("/auth/me/delete", asha)), "bookingPausedUntil")).isNull();
        String number = phone(asha);
        delete(asha);
        assertThat(count("booking_paused_numbers")).isZero();
        assertThat(book(signUp(number)).status()).isEqualTo(201);
    }

    @Test
    void movingThePausedAccountToAnotherNumberLeavesThePauseOnTheOldOneToo() {
        String old = phone(asha);
        missed(asha, 3);
        moved(asha, old, "9777700001");
        assertThat(book(asha).code()).isEqualTo("BOOKING_BLOCKED");
        UUID onOld = UUID.randomUUID();
        TestData.user(jdbc, onOld, old);
        assertThat(book(onOld).code()).as("a new account with the old number").isEqualTo("BOOKING_BLOCKED");
        // And from there on to a third number: it goes along
        moved(onOld, old, "9777700002");
        assertThat(book(onOld).code()).isEqualTo("BOOKING_BLOCKED");
        // Support takes one of the three misses back: the account is free, on its own number
        UUID wrong = jdbc.queryForObject("SELECT appointment_id FROM customer_strikes LIMIT 1", UUID.class);
        jdbc.update("DELETE FROM customer_strikes WHERE appointment_id = ?", wrong);
        assertThat(book(asha).status()).isEqualTo(201);
    }

    // ---------- helpers ----------

    private void moved(UUID who, String from, String to) {
        jdbc.update("UPDATE users SET phone = ?, email = ? WHERE id = ?", to, to + "@test.in", who);
        pauses.phoneChanged(who, from, to);
    }

    /** So many missed bookings, a day apart, the last one yesterday. */
    private void missed(UUID who, int times) {
        for (int i = 0; i < times; i++) {
            UUID a = UUID.randomUUID();
            Instant at = LATEST.minus(Duration.ofDays(i));
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, ends_at, status, "
                    + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', ?, ?, 'NO_SHOW', ?, now(), now())", a, salon,
                    ravi, who, "SBM" + i, Timestamp.from(at), Timestamp.from(at.plus(Duration.ofMinutes(30))), who);
            jdbc.update("INSERT INTO customer_strikes (id, customer_id, appointment_id, kind, struck_at) VALUES (?, ?, ?, 'NO_SHOW', ?)",
                    UUID.randomUUID(), who, a, Timestamp.from(at));
        }
    }

    /** As the app does it: a code to the phone, then the deletion. */
    private void delete(UUID who) {
        String number = phone(who);
        CapturingSenders.LAST_SMS.remove(number);
        Reply sent = post("/auth/me/delete-code", null, who);
        assertThat(sent.status()).as(sent.text()).isEqualTo(202);
        Reply gone = post("/auth/me/delete", map("code", CapturingSenders.codeSentTo(CapturingSenders.LAST_SMS, number)), who);
        assertThat(gone.status()).as(gone.text()).isEqualTo(204);
    }

    private UUID signUp(String number) {
        UUID id = UUID.randomUUID();
        TestData.user(jdbc, id, number);
        return id;
    }

    private Reply book(UUID who) {
        Instant at = CLOCK.instant().plus(Duration.ofDays(1)).truncatedTo(java.time.temporal.ChronoUnit.DAYS).plus(Duration.ofHours(5))
                .plus(Duration.ofMinutes(30L * count("appointments WHERE status = 'CONFIRMED'")));
        return http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(who));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(MediaType.APPLICATION_JSON).body(map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at.toString()))
                .exchange((rq, res) -> read(res));
    }
}
