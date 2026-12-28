package in.apnidukan.salon;

import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.LoyaltyJob;
import in.apnidukan.salon.service.WalkInContactPurgeJob;
import in.apnidukan.salon.service.WalkInRetentionJob;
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
 * "Booked by phone" (README, scenarios 70): a walk-in the salon writes down for another day. "Now" is Wednesday 30 Dec 2026, 12:00 in
 * India; customers can book until 6 January. Lakshmi and Ravi work from 9 to 9.
 */
class PhoneBookingsIntegrationTest extends SalonPageTestBase {

    static final Instant TOMORROW_11 = Instant.parse("2026-12-31T05:30:00Z");
    static final String CALLER = "9123456780";

    @Autowired AutoEndJob autoEnd;
    @Autowired LoyaltyJob loyaltyJob;
    @Autowired WalkInContactPurgeJob purge;
    @Autowired WalkInRetentionJob retention;

    // ---------- the times ----------

    @Test
    void offersEachPersonsFreeQuarterHoursOnTheDaysCustomersCanBook() {
        ok(online(TOMORROW_11, asha, ravi));
        block(ravi, "BREAK", "2026-12-31T07:30:00Z", "2026-12-31T08:30:00Z");       // 1 to 2 PM
        block(lakshmi, "LEAVE", "2026-12-30T18:30:00Z", "2026-12-31T18:30:00Z");   // all of tomorrow
        Object day = ok(times("2026-12-31", owner));
        assertThat(field(day, "date")).isEqualTo("2026-12-31");
        assertThat(field(day, "lastDate")).isEqualTo("2027-01-06");
        assertThat(starts(day, lakshmi)).as("on leave").isEmpty();
        assertThat(starts(day, ravi)).startsWith("2026-12-31T03:30:00Z", "2026-12-31T03:45:00Z")
                .endsWith("2026-12-31T15:00:00Z")   // 8:30 PM, done at 9
                .contains("2026-12-31T05:00:00Z", "2026-12-31T06:00:00Z", "2026-12-31T07:00:00Z", "2026-12-31T08:30:00Z")
                .doesNotContain("2026-12-31T05:15:00Z", "2026-12-31T05:30:00Z", "2026-12-31T05:45:00Z", "2026-12-31T07:15:00Z",
                        "2026-12-31T08:15:00Z");
        assertThat(starts(ok(times(null, owner)), ravi)).as("today, from now on").startsWith(NOW.toString());
        assertThat(starts(ok(times("2027-01-06", owner)), ravi)).isNotEmpty();
        for (String no : List.of("2027-01-07", "2026-12-29")) {
            Reply r = times(no, owner);
            assertThat(r.status()).isEqualTo(400);
            assertThat(wrong(r)).isEqualTo("date");
        }
        UUID barber = person();
        TestData.member(jdbc, salon, barber, "BARBER");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", barber, ravi);
        assertThat(times("2026-12-31", barber).code()).isEqualTo("WALK_INS_NOT_ALLOWED");
        assertThat(phoned(barber, TOMORROW_11, ravi, CALLER).code()).isEqualTo("WALK_INS_NOT_ALLOWED");
    }

    // ---------- written down ----------

    @Test
    void takesTheTimeOnlineAndStandsOnItsDayWithoutAWordToAnybody() {
        UUID barber = person();
        TestData.member(jdbc, salon, barber, "BARBER");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", barber, ravi);
        Object a = ok(phoned(owner, TOMORROW_11, ravi, CALLER));
        assertThat(field(a, "byPhone")).isEqualTo(true);
        assertThat(field(a, "kind")).isEqualTo("WALK_IN");
        assertThat(field(a, "status")).isEqualTo("CONFIRMED");
        assertThat(field(a, "guestName")).isEqualTo("Suresh");
        assertThat(field(a, "customerPhone")).isEqualTo(CALLER);
        assertThat(count("notification_jobs")).as("nobody is told").isZero();
        assertThat(count("whatsapp_messages")).isZero();
        assertThat(free(ravi)).doesNotContain(TOMORROW_11.toString());
        assertThat(online(TOMORROW_11, asha, ravi).code()).isEqualTo("SLOT_TAKEN");
        // On its day and in Bookings; its number for the owner, not for the barber
        assertThat(field(onDay("2026-12-31", owner), "customerPhone")).isEqualTo(CALLER);
        Object his = onDay("2026-12-31", barber);
        assertThat(field(his, "byPhone")).isEqualTo(true);
        assertThat(field(his, "guestName")).isEqualTo("Suresh");
        assertThat(field(his, "customerPhone")).isNull();
        Object coming = ((List<?>) ok(get("/salon/upcoming", owner))).get(0);
        assertThat(field(coming, "id")).isEqualTo(field(a, "id"));
        assertThat(field(coming, "byPhone")).isEqualTo(true);
        assertThat(field(coming, "customerPhone")).isEqualTo(CALLER);
        // A break or a closed day can't be put over it either
        assertThat(post("/salon/staff/" + ravi + "/blocks", map("type", "BREAK", "startAt", "2026-12-31T05:00:00Z", "endAt",
                "2026-12-31T06:00:00Z"), owner).code()).isEqualTo("BLOCK_CONFLICTS");
        assertThat(post("/salon/closures", map("date", "2026-12-31"), owner).code()).isEqualTo("BLOCK_CONFLICTS");
        // Without a number: nothing of the caller but the name
        Object b = ok(phoned(owner, TOMORROW_11, lakshmi, null));
        assertThat(field(b, "customerPhone")).isNull();
        assertThat(count("walk_in_contacts")).isEqualTo(1);
    }

    @Test
    void neverOverABookingABreakOrLeaveNorOutsideHoursOrDays() {
        ok(online(TOMORROW_11, asha, ravi));
        block(ravi, "BREAK", "2026-12-31T07:30:00Z", "2026-12-31T08:30:00Z");
        block(lakshmi, "LEAVE", "2026-12-30T18:30:00Z", "2026-12-31T18:30:00Z");
        assertThat(phoned(owner, TOMORROW_11, ravi, null).code()).isEqualTo("BARBER_BUSY");
        assertThat(phoned(owner, TOMORROW_11.minus(Duration.ofMinutes(15)), ravi, null).code()).isEqualTo("BARBER_BUSY");
        assertThat(phoned(owner, Instant.parse("2026-12-31T07:30:00Z"), ravi, null).code()).isEqualTo("BARBER_BUSY");
        assertThat(phoned(owner, TOMORROW_11, lakshmi, null).code()).isEqualTo("BARBER_BUSY");
        assertThat(phoned(owner, NOW.minus(Duration.ofMinutes(15)), ravi, null).code()).isEqualTo("WALK_IN_TIME_PASSED");
        assertThat(phoned(owner, Instant.parse("2026-12-31T15:15:00Z"), ravi, null).code()).as("8:45 PM, open till 9").isEqualTo("OUTSIDE_WINDOW");
        assertThat(phoned(owner, TOMORROW_11.plus(Duration.ofMinutes(35)), ravi, null).code()).isEqualTo("OUTSIDE_WINDOW");
        assertThat(phoned(owner, Instant.parse("2027-01-07T05:30:00Z"), ravi, null).code()).isEqualTo("OUTSIDE_WINDOW");
        assertThat(count("appointments WHERE by_phone")).isZero();
        ok(phoned(owner, Instant.parse("2027-01-06T05:30:00Z"), ravi, null));
        // What a booking by phone needs
        Instant at = TOMORROW_11.plus(Duration.ofHours(4));
        assertThat(wrong(add(owner, UUID.randomUUID(), body(at, ravi, "name", null)))).isEqualTo("name");
        assertThat(wrong(add(owner, UUID.randomUUID(), body(at, ravi, "startAt", null)))).isEqualTo("startAt");
        assertThat(wrong(add(owner, UUID.randomUUID(), body(at, ravi, "phone", CALLER, "whatsappOk", true, "waWords", "2026-12-25")))).isEqualTo("whatsappOk");
        assertThat(add(owner, UUID.randomUUID(), body(at, ravi, "phone", "12345")).code()).isEqualTo("INVALID_PHONE");
        assertThat(add(owner, UUID.randomUUID(), body(at, ravi, "expectedPricePaise", 1)).code()).isEqualTo("PRICE_CHANGED");
        // Without the mark, a later time is still today's only
        Reply walkIn = add(owner, UUID.randomUUID(), body(at, ravi, "byPhone", null));
        assertThat(wrong(walkIn)).isEqualTo("startAt");
    }

    @Test
    void ofTwoAtTheSameMomentOnlyOneGetsTheTime() throws Exception {
        for (int i = 0; i < 6; i++) {
            Instant at = TOMORROW_11.plus(Duration.ofHours(i));
            UUID customer = person();
            List<Reply> two = i % 3 == 0 ? together(() -> online(at, customer, ravi), () -> phoned(owner, at, ravi, CALLER))
                    : i % 3 == 1 ? together(() -> phoned(owner, at, ravi, null), () -> phoned(owner, at, ravi, CALLER))
                    : together(() -> post("/salon/staff/" + ravi + "/blocks", map("type", "BREAK", "startAt", at.toString(), "endAt",
                            at.plus(Duration.ofMinutes(30)).toString()), owner), () -> phoned(owner, at, ravi, null));
            assertThat(two.stream().filter(r -> r.status() < 300)).as(two.toString()).hasSize(1);
            assertThat(two.stream().filter(r -> r.status() >= 300)).allSatisfy(r -> assertThat(r.status()).as(r.text()).isEqualTo(409));
        }
        assertThat(count("appointments WHERE status IN ('CONFIRMED', 'BLOCKED')")).isEqualTo(6);
    }

    @Test
    void aRetryIsTheSameOneAndTheSameKeyForAnotherTimeIsRefused() throws Exception {
        UUID key = UUID.randomUUID();
        Map<String, Object> body = body(TOMORROW_11, ravi, "phone", CALLER);
        List<Reply> both = together(() -> add(owner, key, body), () -> add(owner, key, body));
        assertThat(field(ok(both.get(0)), "id")).isEqualTo(field(ok(both.get(1)), "id"));
        assertThat(count("appointments WHERE by_phone")).isEqualTo(1);
        assertThat(add(owner, key, body(TOMORROW_11.plus(Duration.ofHours(1)), ravi, "phone", CALLER)).code())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(add(owner, key, body(TOMORROW_11, ravi, "phone", CALLER, "byPhone", null)).code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    // ---------- what becomes of it ----------

    @Test
    void oneTapGivesTheTimeBackAndNothingOfTheCallerStays() {
        String id = (String) field(ok(phoned(owner, TOMORROW_11, ravi, CALLER)), "id");
        assertThat(free(ravi)).doesNotContain(TOMORROW_11.toString());
        Object off = ok(post("/salon/appointments/" + id + "/cancel", map("reason", "Taken off"), owner));
        assertThat(field(off, "status")).isEqualTo("CANCELLED_BY_SALON");
        assertThat(field(off, "customerPhone")).isNull();
        assertThat(free(ravi)).contains(TOMORROW_11.toString());
        assertThat(count("walk_in_contacts")).isZero();
        assertThat(count("appointments WHERE guest_name IS NOT NULL")).isZero();
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("notification_jobs")).isZero();
        ok(online(TOMORROW_11, asha, ravi));
    }

    @Test
    void whoComesCountsAsAWalkInDoesInTheDayTheMoneyAndLoyalty() {
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'PRO', now()) ON CONFLICT (shop_id) DO UPDATE SET plan = 'PRO'",
                salon);
        loyaltyJob.runOnce();
        jdbc.update("INSERT INTO loyalty_settings (shop_id, pro_from, updated_at) VALUES (?, ?, now()) ON CONFLICT (shop_id) DO NOTHING", salon,
                Timestamp.from(NOW.minus(Duration.ofDays(60))));
        jdbc.update("INSERT INTO loyalty_rewards (id, shop_id, who, percent, status, earned_at) VALUES (?, ?, ?, 50, 'EARNED', ?)",
                UUID.randomUUID(), salon, "P" + CALLER, Timestamp.from(NOW.minus(Duration.ofDays(4))));
        // Its price, before it is written down and after: with the reward of that number, as at the counter
        Object prices = ok(post("/salon/walk-ins/prices", map("phone", CALLER, "at", TOMORROW_11.toString()), owner));
        assertThat(((List<?>) field(prices, "prices")).stream().map(p -> field(p, "pricePaise"))).contains(10_000);
        String id = (String) field(ok(add(owner, UUID.randomUUID(), body(TOMORROW_11, ravi, "phone", CALLER, "expectedPricePaise", 10_000))), "id");
        assertThat(count("loyalty_rewards WHERE status = 'HELD'")).isEqualTo(1);
        CLOCK.set(TOMORROW_11.minus(Duration.ofMinutes(16)));
        assertThat(post("/salon/appointments/" + id + "/start", map(), owner).code()).as("too early").isEqualTo("WRONG_STATUS");
        CLOCK.set(TOMORROW_11);
        assertThat(field(ok(post("/salon/appointments/" + id + "/start", map(), owner)), "status")).isEqualTo("IN_SERVICE");
        CLOCK.set(TOMORROW_11.plus(Duration.ofMinutes(25)));
        Object done = ok(post("/salon/appointments/" + id + "/finish", null, owner));
        assertThat(field(done, "customerPhone")).as("no longer needed").isNull();
        Object history = ok(get("/salon/history?from=2026-12-31&to=2026-12-31", owner));
        assertThat(field(history, "completedPaise")).isEqualTo(10_000);
        CLOCK.set(TOMORROW_11.plus(Duration.ofMinutes(40)));
        loyaltyJob.runOnce();
        assertThat(count("loyalty_visits WHERE who = 'P" + CALLER + "'")).isEqualTo(1);
        assertThat(count("walk_in_contacts")).as("kept as a walk-in's: 12 months").isEqualTo(1);
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("whatsapp_messages")).as("no yes, no thank-you").isZero();
    }

    @Test
    void whoDoesntComeIsForgottenTheNextDayHoweverLongAgoTheyPhoned() {
        Instant day = Instant.parse("2027-01-06T05:30:00Z");
        ok(phoned(owner, day, ravi, CALLER));
        CLOCK.set(day.plus(Duration.ofMinutes(11)));
        autoEnd.runOnce();
        assertThat(count("appointments WHERE status = 'NO_SHOW'")).isEqualTo(1);
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("notification_jobs")).isZero();
        assertThat(purge.runOnce()).as("the day isn't over").isZero();
        CLOCK.set(Instant.parse("2027-01-06T18:31:00Z"));
        assertThat(purge.runOnce()).isEqualTo(1);
        assertThat(count("walk_in_contacts")).isZero();
        assertThat(count("appointments WHERE guest_name IS NOT NULL")).isZero();
    }

    /** README, "Database changes", G9: after an older server ran for more than 3 days. It is run as it stands there. */
    @Test
    void theStatementOfTheReadmeTakesTheNumbersOfCallersWhoDidntComeAndNoOthers() throws Exception {
        String readme = java.nio.file.Files.readString(java.nio.file.Path.of("README.md"));
        String from = readme.substring(readme.indexOf("**For G9"));
        int start = from.indexOf("```sql\n") + 7;
        String sql = from.substring(start, from.indexOf("```", start)).replace("now()", "timestamptz '2027-01-10T04:00:00Z'").replace(";", "");
        Instant day = Instant.parse("2027-01-06T05:30:00Z");
        ok(phoned(owner, day, ravi, CALLER));
        String came = (String) field(ok(phoned(owner, day.plus(Duration.ofHours(1)), ravi, "9848000077")), "id");
        jdbc.update("UPDATE appointments SET status = 'COMPLETED' WHERE id = ?::uuid", came);
        assertThat(jdbc.queryForObject(sql, Integer.class)).as("still to come").isZero();
        CLOCK.set(day.plus(Duration.ofMinutes(11)));
        autoEnd.runOnce();
        assertThat(jdbc.queryForObject(sql, Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT appointment_id FROM walk_in_contacts", UUID.class)).containsExactly(UUID.fromString(came));
        assertThat(count("appointments WHERE status = 'NO_SHOW' AND guest_name IS NOT NULL")).isZero();
        assertThat(jdbc.queryForObject(sql, Integer.class)).as("twice").isZero();
    }

    /** Their last visit was a year ago today; what they phoned about since is no visit and keeps only itself. */
    @Test
    void theTwelveMonthsRunFromTheLastVisitNotFromACall() {
        UUID visit = UUID.randomUUID();
        Instant old = NOW.minus(Duration.ofDays(364));
        jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, guest_name, starts_at, ends_at, status, created_by, created_at, "
                + "updated_at) VALUES (?, ?, ?, 'WALK_IN', 'Suresh', ?, ?, 'COMPLETED', ?, ?, ?)", visit, salon, ravi, Timestamp.from(old),
                Timestamp.from(old.plus(Duration.ofMinutes(30))), owner, Timestamp.from(old), Timestamp.from(old));
        jdbc.update("INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, created_by, created_at) VALUES (?, ?, ?, false, ?, ?)",
                visit, salon, CALLER, owner, Timestamp.from(old));
        retention.runOnce();
        assertThat(count("walk_in_contacts")).isEqualTo(1);
        String id = (String) field(ok(phoned(owner, Instant.parse("2027-01-06T05:30:00Z"), ravi, CALLER)), "id");
        CLOCK.set(NOW.plus(Duration.ofDays(2)));
        retention.runOnce();
        assertThat(jdbc.queryForList("SELECT appointment_id FROM walk_in_contacts", UUID.class)).containsExactly(UUID.fromString(id));
        assertThat(jdbc.queryForObject("SELECT guest_name FROM appointments WHERE id = ?", String.class, visit)).isNull();
        assertThat(jdbc.queryForObject("SELECT guest_name FROM appointments WHERE id = ?::uuid", String.class, id)).isEqualTo("Suresh");
    }

    // ---------- helpers ----------

    /** The one field it was refused for. */
    private static Object wrong(Reply r) {
        assertThat(r.code()).as(r.text()).isEqualTo("VALIDATION_FAILED");
        Map<?, ?> fields = (Map<?, ?>) r.details();
        assertThat(fields.size()).as(r.text()).isEqualTo(1);
        return fields.keySet().iterator().next();
    }

    private Reply times(String date, UUID who) {
        return get("/salon/walk-ins/times?services=" + haircut + (date == null ? "" : "&date=" + date), who);
    }

    private List<String> starts(Object day, UUID who) {
        return ((List<?>) field(day, "people")).stream().filter(p -> who.toString().equals(field(p, "staffId")))
                .flatMap(p -> ((List<?>) field(p, "starts")).stream()).map(String::valueOf).toList();
    }

    /** What a customer is offered with this person on 31 December. */
    private List<String> free(UUID with) {
        return ((List<?>) field(ok(get("/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-31&staffId=" + with, asha)),
                "starts")).stream().map(x -> String.valueOf(field(x, "startAt"))).toList();
    }

    private Object onDay(String date, UUID who) {
        return ((List<?>) field(ok(get("/salon/day?date=" + date, who)), "barbers")).stream()
                .flatMap(b -> ((List<?>) field(b, "appointments")).stream()).findFirst().orElseThrow();
    }

    private void block(UUID who, String type, String from, String to) {
        ok(post("/salon/staff/" + who + "/blocks", map("type", type, "startAt", from, "endAt", to), owner));
    }

    private Map<String, Object> body(Instant at, UUID with, Object... more) {
        Map<String, Object> b = map("serviceIds", List.of(haircut), "staffId", with, "startAt", at.toString(), "byPhone", true, "name", "Suresh");
        map(more).forEach((k, v) -> {
            if (v == null) {
                b.remove(k);
            } else {
                b.put(k, v);
            }
        });
        return b;
    }

    private Reply phoned(UUID by, Instant at, UUID with, String phone) {
        return add(by, UUID.randomUUID(), body(at, with, "phone", phone));
    }

    private Reply add(UUID by, UUID key, Map<String, Object> body) {
        return keyed("/salon/walk-ins", key, body, by);
    }

    private Reply online(Instant at, UUID who, UUID with) {
        return keyed("/bookings", UUID.randomUUID(), map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at.toString(), "staffId",
                with), who);
    }

    private Reply keyed(String path, UUID key, Map<String, Object> body, UUID who) {
        return http.post().uri(path).headers(h -> {
            h.setBearerAuth(token(who));
            h.set("Idempotency-Key", key.toString());
        }).contentType(MediaType.APPLICATION_JSON).body(body).exchange((rq, res) -> read(res));
    }
}
