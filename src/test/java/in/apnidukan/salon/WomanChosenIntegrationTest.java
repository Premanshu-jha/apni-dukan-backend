package in.apnidukan.salon;

import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A booking whose customer chose a woman. Asha has a haircut at 5:00 PM in India (11:30 UTC) on 30 Dec 2026 with Lakshmi, whom customers
 * see as "Woman"; so they see Fatima. Ravi works there too.
 */
class WomanChosenIntegrationTest extends SalonPageTestBase {

    private static final Instant START = Instant.parse("2026-12-30T11:30:00Z");

    @Autowired AutoEndJob ends;

    private UUID fatima;
    private UUID helper;
    private String booking;

    @BeforeEach
    void womenStaff() {
        fatima = staff(salon, "Fatima", haircut, facial);
        helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        jdbc.update("UPDATE users SET name = 'Asha' WHERE id = ?", asha);
        women(lakshmi, fatima);
        booking = book(lakshmi, START);
        CLOCK.set(NOW.plus(Duration.ofMinutes(20)));   // cancelling isn't free any more for being new
    }

    private void women(UUID... who) {
        Object page = ok(get("/salon/page", owner));
        ok(put("/salon/page/good-to-know", map("version", field(page, "version"), "goodToKnow", List.of(), "womenStaff",
                map("staffIds", List.of(who), "saidYes", true)), owner));
    }

    private String book(UUID with, Instant at) {
        Map<String, Object> body = map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at.toString());
        if (with != null) {
            body.put("staffId", with);
        }
        return (String) field(ok(http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(asha));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(MediaType.APPLICATION_JSON).body(body).exchange((rq, res) -> read(res))), "id");
    }

    private Reply give(UUID to, Boolean saidYes, UUID by) {
        Map<String, Object> body = map("staffId", to);
        if (saidYes != null) {
            body.put("customerSaidYes", saidYes);
        }
        return post("/salon/appointments/" + booking + "/reassign", body, by);
    }

    private Object mine() {
        return ok(get("/bookings/" + booking, asha));
    }

    private Reply move(Object... body) {
        return post("/bookings/" + booking + "/reschedule", map(body), asha);
    }

    private String with() {
        return String.valueOf(field(field(mine(), "barber"), "id"));
    }

    private List<String> changes() {
        return told(asha).stream().filter(t -> t.startsWith("BOOKING_YOUR_BARBER_CHANGED")).toList();
    }

    private int strikes() {
        return count("customer_strikes WHERE customer_id = '" + asha + "'");
    }

    /** The day's columns by person, and the booking in one of them. */
    private Object column(UUID who) {
        return ((List<?>) field(ok(get("/salon/day", owner)), "barbers")).stream().filter(b -> who.toString().equals(field(b, "staffId")))
                .findFirst().orElseThrow();
    }

    @Test
    void anotherWomanAsTodayAManOnlyAfterTheSalonAsked() {
        assertThat(field(mine(), "choseWoman")).isEqualTo(true);
        assertThat(field(column(fatima), "woman")).isEqualTo(true);
        assertThat(field(column(ravi), "woman")).isEqualTo(false);
        assertThat(field(((List<?>) field(column(lakshmi), "appointments")).get(0), "choseWoman")).isEqualTo(true);

        // An app from before this, and one that says no
        for (Boolean said : new Boolean[] {null, false}) {
            Reply asks = give(ravi, said, owner);
            assertThat(asks.status()).isEqualTo(409);
            assertThat(asks.code()).isEqualTo("ASK_CUSTOMER_FIRST");
        }
        assertThat(with()).isEqualTo(lakshmi.toString());
        assertThat(changes()).isEmpty();

        ok(give(fatima, null, owner));
        assertThat(changes()).containsExactly("BOOKING_YOUR_BARBER_CHANGED|Someone else will serve you|You asked for Lakshmi at New Look. Your "
                + "booking on Wed 30 Dec, 5:00 PM is now with Fatima. You can keep it, move it or cancel it.");
        assertThat(field(mine(), "salonSaysYes")).isEqualTo(false);
        ok(give(lakshmi, null, helper));   // back to the one they asked for

        ok(give(ravi, true, helper));
        Object given = mine();
        assertThat(field(given, "salonSaysYes")).isEqualTo(true);
        assertThat(field(field(given, "cantFind"), "wontCount")).as("nothing was sent").isEqualTo(true);
        assertThat(field(given, "barberChanged")).isEqualTo(true);
        assertThat(field(given, "lateCancelFrom")).isEqualTo(START.toString());
        assertThat(changes()).anyMatch(t -> t.endsWith("New Look says you agreed that Ravi will serve you on Wed 30 Dec, 5:00 PM. Not right? "
                + "Cancel free, or tell us in a chat."));
        assertThat(jdbc.queryForMap("SELECT by_user, detail FROM appointment_events WHERE event = 'CUSTOMER_SAID_YES'"))
                .isEqualTo(Map.of("by_user", helper, "detail", ravi.toString()));

        // The yes was about Ravi, nobody else
        UUID suresh = staff(salon, "Suresh", haircut);
        assertThat(give(suresh, null, owner).code()).isEqualTo("ASK_CUSTOMER_FIRST");
        ok(give(lakshmi, null, owner));
        assertThat(field(mine(), "salonSaysYes")).isEqualTo(false);
        assertThat(give(ravi, null, owner).code()).isEqualTo("ASK_CUSTOMER_FIRST");
    }

    @Test
    void aMarkTakenBackOrHiddenCountsAtOnce() {
        women(lakshmi);
        assertThat(field(column(fatima), "woman")).isEqualTo(false);
        assertThat(give(fatima, null, owner).code()).isEqualTo("ASK_CUSTOMER_FIRST");
        assertThat(with()).isEqualTo(lakshmi.toString());

        women(lakshmi, fatima);
        ok(post("/admin/salon-checks/women-staff/" + salon + "/hide", map("words", "Only men there"), support));
        assertThat(give(fatima, null, owner).code()).isEqualTo("ASK_CUSTOMER_FIRST");
        ok(post("/admin/salon-checks/women-staff/" + salon + "/take-off", map("note", "He said so"), support));
        assertThat(field(mine(), "choseWoman")).as("it stays what the customer chose").isEqualTo(true);
        assertThat(give(ravi, null, owner).code()).isEqualTo("ASK_CUSTOMER_FIRST");
        ok(give(fatima, true, owner));
        ok(give(lakshmi, null, owner));   // the one they asked for, whatever became of her mark
    }

    @Test
    void timeOffAndSwitchingHerOffWaitUntilTheBookingWasSeenTo() {
        Reply leave = post("/salon/staff/" + lakshmi + "/blocks", map("type", "LEAVE", "startAt", START.minusSeconds(3600).toString(),
                "endAt", START.plusSeconds(7200).toString()), owner);
        assertThat(leave.code()).isEqualTo("BLOCK_CONFLICTS");
        Object version = ((List<?>) ok(get("/salon/staff", owner))).stream().filter(s -> lakshmi.toString().equals(field(s, "id")))
                .map(s -> field(s, "version")).findFirst().orElseThrow();
        assertThat(call(HttpMethod.PATCH, "/salon/staff/" + lakshmi, map("version", version, "active", false), owner).code())
                .isEqualTo("STAFF_HAS_BOOKINGS");
        assertThat(with()).isEqualTo(lakshmi.toString());
        assertThat(count("salon_women_staff WHERE staff_id = '" + lakshmi + "'")).isEqualTo(1);
    }

    @Test
    void theCustomerMayCancelOrMissItAndItNeverCounts() {
        ok(give(ravi, true, owner));
        CLOCK.set(START.minus(Duration.ofMinutes(5)));
        Object cancelled = ok(post("/bookings/" + booking + "/cancel", null, asha));
        assertThat(field(cancelled, "countedAsLate")).isEqualTo(false);
        assertThat(strikes()).isZero();

        CLOCK.set(NOW.plus(Duration.ofDays(1)));
        Instant later = START.plus(Duration.ofDays(1));
        for (boolean byHand : new boolean[] {false, true}) {
            booking = book(lakshmi, later);
            ok(give(ravi, true, owner));
            CLOCK.set(later.plus(Duration.ofMinutes(11)));
            if (byHand) {
                ok(post("/salon/appointments/" + booking + "/no-show", null, owner));
            } else {
                assertThat(ends.runOnce()).isEqualTo(1);
            }
            assertThat(field(mine(), "status")).isEqualTo("NO_SHOW");
            assertThat(field(mine(), "salonSaysYes")).isEqualTo(true);
            later = later.plus(Duration.ofMinutes(60));
        }
        assertThat(strikes()).isZero();
        assertThat(told(asha).stream().filter(t -> t.startsWith("CANT_FIND_NOT_COUNTED"))).hasSize(2)
                .first().asString().endsWith("New Look had given your booking at 5:00 PM to someone else, so it doesn't count as missed.");
        assertThat(told(asha)).noneMatch(t -> t.startsWith("BOOKING_NO_SHOW"));
    }

    @Test
    void onceTheyKeepItTheOrdinaryRulesCount() {
        ok(give(ravi, true, owner));
        Object kept = ok(post("/bookings/" + booking + "/keep-barber", map("barberId", ravi), asha));
        assertThat(field(kept, "salonSaysYes")).isEqualTo(false);
        CLOCK.set(START.plus(Duration.ofMinutes(11)));
        ends.runOnce();
        assertThat(strikes()).isEqualTo(1);
    }

    @Test
    void movingItNeverLandsWithAManByItself() {
        Instant six = START.plus(Duration.ofHours(1));
        // Lakshmi and Fatima are busy at 6:00 PM, Ravi isn't
        for (UUID who : List.of(lakshmi, fatima)) {
            ok(post("/salon/staff/" + who + "/blocks", map("type", "BREAK", "startAt", six.toString(), "endAt",
                    six.plusSeconds(1800).toString()), owner));
        }
        Reply refused = move("startAt", six.toString());
        assertThat(refused.code()).isEqualTo("SLOT_TAKEN");
        assertThat(times("")).doesNotContain(six.toString()).contains(six.plusSeconds(1800).toString());
        assertThat(times("&anyone=true")).contains(six.toString());

        // Another woman is free: she is the one asked for now
        Instant seven = START.plus(Duration.ofHours(2));
        ok(post("/salon/staff/" + lakshmi + "/blocks", map("type", "BREAK", "startAt", seven.toString(), "endAt",
                seven.plusSeconds(1800).toString()), owner));
        Object moved = ok(move("startAt", seven.toString()));
        assertThat(field(field(moved, "barber"), "name")).isEqualTo("Fatima");
        assertThat(field(moved, "choseWoman")).isEqualTo(true);
        assertThat(field(moved, "barberChanged")).isEqualTo(false);
        assertThat(give(ravi, null, owner).code()).isEqualTo("ASK_CUSTOMER_FIRST");

        // They tapped "Anyone" themselves
        Object anyone = ok(move("startAt", six.toString(), "anyone", true));
        assertThat(field(field(anyone, "barber"), "name")).isEqualTo("Ravi");
        assertThat(field(anyone, "choseWoman")).isEqualTo(false);
        assertThat(field(anyone, "requestedBarber")).isNull();
    }

    @Test
    void movedWithRaviAfterTheSalonGaveItToHimItStaysTheSame() {
        ok(give(ravi, true, owner));
        Object moved = ok(move("startAt", START.plus(Duration.ofHours(1)).toString()));
        assertThat(field(field(moved, "barber"), "name")).isEqualTo("Ravi");
        assertThat(field(moved, "salonSaysYes")).isEqualTo(true);
        assertThat(field(field(moved, "requestedBarber"), "name")).isEqualTo("Lakshmi");
        // By name he is the customer's own choice
        Object chosen = ok(move("startAt", START.plus(Duration.ofHours(2)).toString(), "staffId", ravi));
        assertThat(field(chosen, "choseWoman")).isEqualTo(false);
        assertThat(field(chosen, "salonSaysYes")).isEqualTo(false);
    }

    @Test
    void anyoneOrAManChosenIsAnOrdinaryBooking() {
        ok(post("/bookings/" + booking + "/cancel", null, asha));
        for (UUID chosen : new UUID[] {null, ravi}) {
            booking = book(chosen, START);
            assertThat(field(mine(), "choseWoman")).isEqualTo(false);
            UUID other = with().equals(ravi.toString()) ? fatima : ravi;
            ok(give(other, null, owner));
            assertThat(field(mine(), "salonSaysYes")).isEqualTo(false);
            ok(post("/bookings/" + booking + "/cancel", null, asha));
        }
    }

    @Test
    void takingHerMarkBackAndGivingItAtTheSameMoment() throws Exception {
        for (int i = 0; i < 5; i++) {
            Object page = ok(get("/salon/page", owner));
            List<Reply> both = together(() -> put("/salon/page/good-to-know", map("version", field(page, "version"), "goodToKnow", List.of(),
                    "womenStaff", map("staffIds", List.of(lakshmi))), owner), () -> give(fatima, null, helper));
            ok(both.get(0));
            boolean given = both.get(1).status() == 200;
            assertThat(given || List.of("ASK_CUSTOMER_FIRST", "TRY_AGAIN").contains(both.get(1).code())).as(both.get(1).text()).isTrue();
            assertThat(with()).isEqualTo(given ? fatima.toString() : lakshmi.toString());
            if (given) {
                ok(give(lakshmi, null, owner));
            }
            women(lakshmi, fatima);
        }
    }

    @Test
    void cancellingAndGivingAtTheSameMomentLeavesOneTruth() throws Exception {
        List<Reply> both = together(() -> post("/bookings/" + booking + "/cancel", null, asha), () -> give(ravi, true, owner));
        ok(both.get(0));
        assertThat(both.get(1).status()).isIn(200, 409);
        assertThat(field(mine(), "status")).isEqualTo("CANCELLED_BY_CUSTOMER");
        assertThat(field(mine(), "salonSaysYes")).isEqualTo(false);
        assertThat(strikes()).isZero();
        assertThat(changes()).hasSize(both.get(1).status() == 200 ? 1 : 0);
    }

    /** The free times when moving it on its own day. */
    private List<String> times(String more) {
        Object slots = ok(get("/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-30&moving=" + booking + more, asha));
        return ((List<?>) field(slots, "starts")).stream().map(s -> String.valueOf(field(s, "startAt"))).toList();
    }
}
