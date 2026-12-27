package in.apnidukan.salon;

import in.apnidukan.salon.repo.FormerPersonStore;
import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.EarlierSlotAlerts;
import in.apnidukan.salon.service.TestPictures;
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
    @Autowired EarlierSlotAlerts earlierSlots;
    @Autowired FormerPersonStore formers;
    @Autowired javax.sql.DataSource database;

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
        return book(asha, with, at);
    }

    private String book(UUID who, UUID with, Instant at) {
        Map<String, Object> body = map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at.toString());
        if (with != null) {
            body.put("staffId", with);
        }
        return (String) field(ok(http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(who));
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
        assertThat(changes()).anyMatch(t -> t.endsWith("New Look says you agreed that Ravi will serve you on Wed 30 Dec, 5:00 PM. If you didn't "
                + "agree, cancel free, or tell us in a chat."));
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
    void aNewTimeIsNoYesToRaviAndGoesBackToTheOneSheChoseWhenItCan() {
        ok(give(ravi, true, owner));
        assertThat(field(mine(), "womanNotTold")).isEqualTo(true);
        // Without a person, and as today's app sends it: with whom it is
        for (UUID sent : new UUID[] {null, ravi}) {
            Object back = ok(sent == null ? move("startAt", START.plus(Duration.ofMinutes(30)).toString())
                    : move("startAt", START.plus(Duration.ofMinutes(60)).toString(), "staffId", sent));
            assertThat(field(field(back, "barber"), "name")).isEqualTo("Lakshmi");
            assertThat(field(back, "barberChanged")).isEqualTo(false);
            assertThat(field(back, "womanNotTold")).isEqualTo(false);
            ok(give(ravi, true, owner));
        }
        // Both women are busy then: it moves with Ravi, and nothing was accepted
        Instant four = START.minus(Duration.ofHours(1));
        for (UUID who : List.of(lakshmi, fatima)) {
            ok(post("/salon/staff/" + who + "/blocks", map("type", "BREAK", "startAt", four.toString(), "endAt",
                    four.plusSeconds(1800).toString()), owner));
        }
        Object moved = ok(move("startAt", four.toString(), "staffId", ravi));
        assertThat(field(moved, "barberChanged")).isEqualTo(true);
        assertThat(field(moved, "womanNotTold")).isEqualTo(true);
        assertThat(field(moved, "lateCancelFrom")).isEqualTo(four.toString());
        assertThat(field(field(moved, "barber"), "name")).isEqualTo("Ravi");
        assertThat(field(moved, "salonSaysYes")).isEqualTo(true);
        assertThat(field(field(moved, "requestedBarber"), "name")).isEqualTo("Lakshmi");
        // By name he is the customer's own choice
        Object chosen = ok(move("startAt", START.plus(Duration.ofHours(2)).toString(), "staffId", ravi, "byName", true));
        assertThat(field(chosen, "barberChanged")).isEqualTo(false);
        assertThat(field(chosen, "womanNotTold")).isEqualTo(false);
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

    // ---------- "Is this still the same person?" ----------

    private Object profile(UUID who) {
        return ((List<?>) ok(get("/salon/staff", owner))).stream().filter(s -> who.toString().equals(field(s, "id"))).findFirst().orElseThrow();
    }

    /** @param same null: an app from before the question */
    private Reply rename(UUID who, String name, Boolean same) {
        Map<String, Object> body = map("version", field(profile(who), "version"), "name", name);
        if (same != null) {
            body.put("samePerson", same);
        }
        return call(HttpMethod.PATCH, "/salon/staff/" + who, body, owner);
    }

    private static final String NOW_RAJU = "BOOKING_YOUR_BARBER_CHANGED|Someone else will serve you|You asked for Lakshmi at New Look. Your booking "
            + "on Wed 30 Dec, 5:00 PM is now with Raju. The salon hasn't told us that Raju is a woman. You can keep it, move it or cancel it.";

    @Test
    void theSamePersonWithACorrectedNameChangesNothingForAnybody() {
        assertThat(field(profile(lakshmi), "askSamePerson")).isEqualTo(true);
        assertThat(field(profile(ravi), "askSamePerson")).isEqualTo(false);
        Object saved = ok(rename(lakshmi, "Laxmi", true));
        assertThat(field(saved, "womanTickEnded")).isEqualTo(false);
        assertThat(field(saved, "woman")).isEqualTo(true);
        assertThat(told(asha)).noneMatch(t -> t.startsWith("BOOKING_YOUR_BARBER_CHANGED"));
        Object seen = mine();
        assertThat(field(seen, "barberChanged")).isEqualTo(false);
        assertThat(field(field(seen, "requestedBarber"), "name")).isEqualTo("Laxmi");
        assertThat(jdbc.queryForObject("SELECT detail FROM appointment_events WHERE event = 'SAME_PERSON'", String.class))
                .isEqualTo(lakshmi + ": 1 -> 1");
        // Only other capitals or spaces: no question, whatever is sent
        ok(rename(lakshmi, "LAXMI", false));
        ok(rename(lakshmi, "Lax mi", null));
        assertThat(person(lakshmi)).isEqualTo(1);
        assertThat(count("salon_staff_former")).isZero();
        assertThat(field(profile(lakshmi), "woman")).isEqualTo(true);
        assertThat(field(mine(), "barberChanged")).isEqualTo(false);
    }

    @Test
    void somebodyElseUnderHerProfileIsToldAndTheCustomerCancelsFree() {
        // Not said (an older app): nothing is guessed, nothing is saved
        Reply unsaid = rename(lakshmi, "Raju", null);
        assertThat(unsaid.status()).as(unsaid.text()).isEqualTo(409);
        assertThat(unsaid.code()).isEqualTo("SAME_PERSON_NEEDED");
        assertThat(field(profile(lakshmi), "name")).isEqualTo("Lakshmi");
        assertThat(field(profile(lakshmi), "woman")).isEqualTo(true);
        assertThat(changes()).isEmpty();
        assertThat(field(mine(), "barberChanged")).isEqualTo(false);

        Object saved = ok(rename(lakshmi, "Raju", false));
        assertThat(field(saved, "womanTickEnded")).isEqualTo(true);
        assertThat(changes()).containsExactly(NOW_RAJU);
        Object seen = mine();
        assertThat(field(seen, "barberChanged")).isEqualTo(true);
        assertThat(field(field(seen, "barber"), "name")).isEqualTo("Raju");
        assertThat(field(field(seen, "requestedBarber"), "name")).isEqualTo("Lakshmi");
        assertThat(field(seen, "lateCancelFrom")).isEqualTo(START.toString());
        assertThat(field(seen, "salonSaysYes")).as("the salon didn't say so").isEqualTo(false);
        assertThat(field(field(seen, "cantFind"), "wontCount")).isEqualTo(true);
        CLOCK.set(START.minus(Duration.ofMinutes(5)));
        assertThat(field(ok(post("/bookings/" + booking + "/cancel", null, asha)), "countedAsLate")).isEqualTo(false);
        assertThat(strikes()).isZero();
    }

    @Test
    void missingItNeverCountsUntilTheyKeepThePersonWhoIsThereNow() {
        ok(rename(lakshmi, "Raju", false));
        CLOCK.set(START.plus(Duration.ofMinutes(11)));
        assertThat(ends.runOnce()).isEqualTo(1);
        assertThat(field(mine(), "status")).isEqualTo("NO_SHOW");
        assertThat(strikes()).isZero();
        assertThat(told(asha)).anyMatch(t -> t.startsWith("CANT_FIND_NOT_COUNTED")).noneMatch(t -> t.startsWith("BOOKING_NO_SHOW"));

        CLOCK.set(NOW);
        booking = book(fatima, START.plus(Duration.ofDays(1)));
        ok(rename(fatima, "Suresh", false));
        Object kept = ok(post("/bookings/" + booking + "/keep-barber", map("barberId", fatima), asha));
        assertThat(field(kept, "barberChanged")).isEqualTo(false);
        assertThat(field(field(kept, "cantFind"), "wontCount")).isEqualTo(false);
        CLOCK.set(START.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(11)));
        assertThat(ends.runOnce()).isEqualTo(1);
        assertThat(strikes()).isEqualTo(1);
    }

    /** The tick off first, the name after it: no way around. And once more another one: she kept Raju, not Suresh. */
    @Test
    void takingTheTickOffFirstHidesNothingAndEachNewPersonIsToldOf() {
        women(fatima);
        assertThat(field(profile(lakshmi), "woman")).isEqualTo(false);
        assertThat(field(profile(lakshmi), "askSamePerson")).as("somebody chose her").isEqualTo(true);
        assertThat(rename(lakshmi, "Raju", null).code()).isEqualTo("SAME_PERSON_NEEDED");
        assertThat(field(ok(rename(lakshmi, "Raju", false)), "womanTickEnded")).isEqualTo(false);
        assertThat(changes()).containsExactly(NOW_RAJU);
        ok(post("/bookings/" + booking + "/keep-barber", map("barberId", lakshmi), asha));
        ok(rename(lakshmi, "Suresh", false));
        assertThat(field(mine(), "barberChanged")).isEqualTo(true);
        assertThat(field(field(mine(), "requestedBarber"), "name")).isEqualTo("Lakshmi");
        assertThat(changes()).hasSize(2).anyMatch(t -> t.contains("You asked for Lakshmi") && t.contains("is now with Suresh"));
    }

    @Test
    void theSalonAsksBeforeItGivesItToWhoeverHasHerProfileNow() {
        ok(rename(lakshmi, "Raju", false));
        Object onTheBoard = ((List<?>) field(column(lakshmi), "appointments")).get(0);
        assertThat(field(onTheBoard, "requestedStaffId")).as("whom they asked for isn't there").isNull();
        assertThat(field(onTheBoard, "choseWoman")).isEqualTo(true);
        ok(give(fatima, null, owner));
        assertThat(changes()).anyMatch(t -> t.contains("You asked for Lakshmi") && t.contains("is now with Fatima"));
        assertThat(give(lakshmi, null, owner).code()).isEqualTo("ASK_CUSTOMER_FIRST");
        // With another woman, and she becomes somebody else too
        ok(rename(fatima, "Suresh", false));
        assertThat(field(field(mine(), "barber"), "name")).isEqualTo("Suresh");
        assertThat(field(field(mine(), "requestedBarber"), "name")).isEqualTo("Lakshmi");
        CLOCK.set(START.plus(Duration.ofMinutes(11)));
        ends.runOnce();
        assertThat(strikes()).isZero();
    }

    @Test
    void movedWithoutAPersonItGoesToAWomanAndByNameHeIsTheirOwnChoice() {
        ok(rename(lakshmi, "Raju", false));
        Object moved = ok(move("startAt", START.plus(Duration.ofHours(1)).toString()));
        assertThat(field(field(moved, "barber"), "name")).isEqualTo("Fatima");
        assertThat(field(moved, "barberChanged")).as("Fatima isn't Lakshmi").isEqualTo(true);
        assertThat(field(moved, "womanNotTold")).isEqualTo(false);
        assertThat(field(moved, "choseWoman")).isEqualTo(true);
        ok(post("/bookings/" + booking + "/cancel", null, asha));

        ok(rename(lakshmi, "Lakshmi", true));
        women(lakshmi, fatima);
        booking = book(lakshmi, START);
        ok(rename(lakshmi, "Raju", false));
        ok(post("/salon/staff/" + fatima + "/blocks", map("type", "BREAK", "startAt", START.plusSeconds(3600).toString(), "endAt",
                START.plusSeconds(5400).toString()), owner));
        Object sentByTheApp = ok(move("startAt", START.plus(Duration.ofHours(1)).toString(), "staffId", lakshmi));
        assertThat(field(sentByTheApp, "barberChanged")).isEqualTo(true);
        assertThat(field(sentByTheApp, "womanNotTold")).isEqualTo(true);
        assertThat(field(field(sentByTheApp, "requestedBarber"), "name")).isEqualTo("Lakshmi");
        Object chosen = ok(move("startAt", START.plus(Duration.ofHours(2)).toString(), "staffId", lakshmi, "byName", true, "person", person(lakshmi)));
        assertThat(field(field(chosen, "requestedBarber"), "name")).isEqualTo("Raju");
        assertThat(field(chosen, "barberChanged")).isEqualTo(false);
        assertThat(field(chosen, "choseWoman")).isEqualTo(false);
    }

    /** "Move to 3:00 PM": with whom she chose, or a woman, and the message names that person. Never Ravi, whom she hasn't accepted. */
    @Test
    void anEarlierTimeIsOfferedWithAWomanAndTheMoveBooksThatWoman() throws Exception {
        ok(put("/bookings/" + booking + "/earlier-alert", map("on", true), asha));
        Instant three = START.minus(Duration.ofHours(2));
        ok(post("/salon/staff/" + lakshmi + "/blocks", map("type", "BREAK", "startAt", three.toString(), "endAt",
                three.plusSeconds(1800).toString()), owner));
        ok(give(ravi, true, owner));
        for (UUID freed : List.of(ravi, fatima)) {
            UUID other = person();
            String theirs = book(other, freed, three);
            ok(post("/bookings/" + theirs + "/cancel", null, other));
            assertThat(earlierSlots.awaitIdle(Duration.ofSeconds(20))).isTrue();
            assertThat(told(asha).stream().filter(t -> t.startsWith("BOOKING_EARLIER_SLOT"))).as(freed.toString()).hasSize(freed.equals(ravi) ? 0 : 1)
                    .allMatch(t -> t.contains("3:00 PM with Fatima just opened up"));
        }
        assertThat(jdbc.queryForObject("SELECT url FROM notification_jobs WHERE type = 'BOOKING_EARLIER_SLOT' AND channel = 'PUSH'", String.class))
                .isEqualTo("/bookings/" + booking + "?earlier=" + three + "&with=" + fatima + "&person=1");
        Object moved = ok(move("startAt", three.toString(), "staffId", ravi));   // today's app
        assertThat(field(field(moved, "barber"), "name")).isEqualTo("Fatima");
        assertThat(field(moved, "barberChanged")).isEqualTo(true);
        Object named = ok(move("startAt", three.toString(), "staffId", fatima, "byName", true));   // the new one's button
        assertThat(field(named, "barberChanged")).isEqualTo(false);
    }

    @Test
    void somebodyElseHasNeitherHerFaceNorWhatSheIsBestAt() throws Exception {
        for (Boolean said : new Boolean[] {true, false}) {
            Object file = field(ok(upload("STAFF_PHOTO", owner, TestPictures.jpeg(1))), "id");
            ok(put("/salon/staff/" + lakshmi + "/photo", map("fileId", file), owner));
            ok(put("/salon/staff/" + lakshmi + "/best-at", map("version", field(profile(lakshmi), "version"), "serviceIds", List.of(haircut)),
                    owner));
            assertThat(field(field(mine(), "barber"), "photoUrl")).isNotNull();
            boolean gone = Boolean.FALSE.equals(said);
            Object saved = ok(rename(lakshmi, gone ? "Raju" : "Laxmi", said));
            for (Object shown : List.of(saved, profile(lakshmi))) {
                assertThat(field(shown, "photoFileId")).as("said " + said).isEqualTo(gone ? null : file);
                assertThat((List<?>) field(shown, "bestAt")).hasSize(gone ? 0 : 1);
            }
            assertThat(field(field(mine(), "barber"), "photoUrl") == null).isEqualTo(gone);
            Object choice = ((List<?>) field(ok(get("/salons/" + salon + "/barbers?services=" + haircut, asha)), "barbers")).stream()
                    .filter(b -> lakshmi.toString().equals(field(b, "id"))).findFirst().orElseThrow();
            assertThat(field(choice, "photoUrl") == null).isEqualTo(gone);
            assertThat(count("staff_services WHERE staff_id = '" + lakshmi + "' AND best_at")).isEqualTo(gone ? 0 : 1);
            assertThat(count("files WHERE id = '" + file + "'")).as("the salon's file, as a replaced one").isEqualTo(1);
        }
        assertThat(field(mine(), "womanNotTold")).isEqualTo(true);
        women(lakshmi, fatima);   // the new one is a woman too, and said yes
        assertThat(field(mine(), "womanNotTold")).isEqualTo(false);
        assertThat(field(mine(), "barberChanged")).isEqualTo(true);
    }

    // ---------- which person ----------

    /** As the salon's page has it: the number beside the name. */
    private int person(UUID who) {
        return (Integer) field(card(who), "person");
    }

    private Object card(UUID who) {
        return ((List<?>) field(ok(get("/salons/" + salon + "/barbers?services=" + haircut, asha)), "barbers")).stream()
                .filter(b -> who.toString().equals(field(b, "id"))).findFirst().orElseThrow();
    }

    private void unanswered(Object booking, String with) {
        assertThat(field(field(booking, "barber"), "name")).isEqualTo(with);
        assertThat(field(booking, "barberChanged")).isEqualTo(true);
        assertThat(field(field(booking, "requestedBarber"), "name")).isEqualTo("Lakshmi");
        assertThat(field(field(booking, "requestedBarber"), "person")).isEqualTo(1);
        assertThat(field(booking, "lateCancelFrom")).isEqualTo(field(booking, "startsAt"));
    }

    private Reply changed(Reply r, UUID who, int now, String name) {
        assertThat(r.status()).as(r.text()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("PERSON_CHANGED");
        assertThat(r.details()).isEqualTo(Map.of("staffId", who.toString(), "person", now, "name", name));
        return r;
    }

    private Reply tryToBook(UUID with, Integer person, Instant at) {
        Map<String, Object> body = map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at.toString(), "staffId", with);
        if (person != null) {
            body.put("person", person);
        }
        return http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(asha));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(MediaType.APPLICATION_JSON).body(body).exchange((rq, res) -> read(res));
    }

    /** Sneha's L1: she leaves, so the salon gives her bookings away first and puts the new name on her profile after it. */
    @Test
    void givenAwayFirstAndThenRenamedNobodyTakesTheNewOneForWhomSheAskedFor() {
        ok(give(ravi, true, owner));
        ok(rename(lakshmi, "Raju", false));
        unanswered(mine(), "Ravi");
        assertThat(field(card(lakshmi), "name")).isEqualTo("Raju");
        assertThat(person(lakshmi)).isEqualTo(2);
        assertThat(person(fatima)).isEqualTo(1);

        // An app from before: "Another time with Lakshmi", and the earlier time's button
        Instant at = START.plus(Duration.ofMinutes(30));
        unanswered(ok(move("startAt", at.toString(), "staffId", lakshmi)), "Fatima");
        ok(give(ravi, true, owner));
        at = at.plus(Duration.ofMinutes(30));
        unanswered(ok(move("startAt", at.toString(), "staffId", lakshmi, "byName", true)), "Fatima");
        ok(give(ravi, true, owner));
        // The number of whom she saw, on any path
        changed(move("startAt", START.toString(), "staffId", lakshmi, "person", 1, "byName", true), lakshmi, 2, "Raju");
        changed(move("startAt", START.toString(), "staffId", lakshmi, "person", 1), lakshmi, 2, "Raju");
        assertThat(field(mine(), "startsAt")).as("nothing moved").isEqualTo(at.toString());
        // No woman is free: it stays with Ravi, never Raju by himself
        Instant four = START.minus(Duration.ofHours(1));
        ok(post("/salon/staff/" + fatima + "/blocks", map("type", "BREAK", "startAt", four.toString(), "endAt",
                four.plusSeconds(1800).toString()), owner));
        unanswered(ok(move("startAt", four.toString(), "staffId", lakshmi)), "Ravi");
        // Raju's number without her tap is no choice either; with it he is
        unanswered(ok(move("startAt", START.toString(), "staffId", lakshmi, "person", 2)), "Fatima");
        Object chosen = ok(move("startAt", four.toString(), "staffId", lakshmi, "person", 2, "byName", true));
        assertThat(field(chosen, "barberChanged")).isEqualTo(false);
        assertThat(field(field(chosen, "requestedBarber"), "name")).isEqualTo("Raju");
        assertThat(field(field(chosen, "requestedBarber"), "person")).isEqualTo(2);
    }

    @Test
    void aPageLeftOpenBooksNobodySheDidntSee() {
        ok(post("/bookings/" + booking + "/cancel", null, asha));
        ok(rename(lakshmi, "Laxmi", true));
        assertThat(person(lakshmi)).as("a corrected name is the same person").isEqualTo(1);
        ok(rename(lakshmi, "Raju", false));
        int before = count("appointments");
        changed(tryToBook(lakshmi, 1, START), lakshmi, 2, "Raju");
        assertThat(count("appointments")).isEqualTo(before);
        booking = (String) field(ok(tryToBook(lakshmi, 2, START)), "id");
        assertThat(field(field(mine(), "requestedBarber"), "person")).isEqualTo(2);
        assertThat(field(mine(), "choseWoman")).isEqualTo(false);
        // An app from before can't say whom it showed: as always
        assertThat(tryToBook(lakshmi, null, START.plus(Duration.ofHours(1))).status()).isEqualTo(201);
    }

    @Test
    void keepingItKeepsOnlyThePersonSheRead() {
        ok(rename(lakshmi, "Raju", false));
        ok(rename(lakshmi, "Suresh", false));
        String keep = "/bookings/" + booking + "/keep-barber";
        changed(post(keep, map("barberId", lakshmi, "person", 2), asha), lakshmi, 3, "Suresh");
        unanswered(mine(), "Suresh");
        assertThat(field(ok(post(keep, map("barberId", lakshmi, "person", 3), asha)), "barberChanged")).isEqualTo(false);
        assertThat(jdbc.queryForList("SELECT person_no || name FROM salon_staff_former ORDER BY person_no", String.class))
                .containsExactly("1Lakshmi", "2Raju");
    }

    /** W4: somebody's open read of salon_staff, and then V324 comes. */
    @Test
    void theMigrationNeverHoldsABookingUpBehindAnOpenRead() throws Exception {
        String sql;
        try (var in = getClass().getResourceAsStream("/db/migration/V324__which_person.sql")) {
            String file = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            sql = file.substring(file.indexOf("DO $$"), file.indexOf("END $$;") + 7);
        }
        try (java.sql.Connection reads = database.getConnection(); java.sql.Connection migrates = database.getConnection()) {
            reads.setAutoCommit(false);
            migrates.setAutoCommit(false);
            try (java.sql.Statement st = reads.createStatement()) {
                st.execute("SELECT count(*) FROM salon_staff");
            }
            java.util.concurrent.CompletableFuture<Void> job = java.util.concurrent.CompletableFuture.runAsync(() -> {
                try (java.sql.Statement st = migrates.createStatement()) {
                    st.execute("SET LOCAL statement_timeout = 0");
                    st.execute(sql);
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            long slowest = 0;
            long until = System.nanoTime() + Duration.ofMillis(1_800).toNanos();
            while (System.nanoTime() < until) {
                long began = System.nanoTime();
                jdbc.queryForList("SELECT s.id FROM salon_staff s JOIN appointments a ON a.staff_id = s.id");
                slowest = Math.max(slowest, System.nanoTime() - began);
            }
            assertThat(Duration.ofNanos(slowest).toMillis()).as("with one open read it was 2.5 seconds").isLessThan(1_000);
            assertThat(job).as("it waits for the reader").isNotDone();
            reads.commit();
            job.get(10, java.util.concurrent.TimeUnit.SECONDS);
            migrates.rollback();
        }
    }

    /** "Book again with Lakshmi": the visit was hers, whoever has the profile now. */
    @Test
    void aVisitOfBeforeStaysWithWhomItWas() {
        String visit = booking;
        jdbc.update("UPDATE appointments SET status = 'COMPLETED', starts_at = starts_at - interval '2 days', ends_at = ends_at - interval '2 days' "
                + "WHERE id = ?::uuid", visit);
        String cancelled = book(lakshmi, START.plus(Duration.ofDays(1)));
        ok(post("/bookings/" + cancelled + "/cancel", null, asha));
        CLOCK.advance(Duration.ofMinutes(1));
        ok(rename(lakshmi, "Raju", false));
        for (String id : List.of(visit, cancelled)) {
            Object b = ok(get("/bookings/" + id, asha));
            for (String who : List.of("barber", "requestedBarber")) {
                assertThat(field(field(b, who), "name")).as(id + who).isEqualTo("Lakshmi");
                assertThat(field(field(b, who), "person")).isEqualTo(1);
            }
            assertThat(field(b, "barberChanged")).isEqualTo(false);
        }
        formers.wipe(salon, "Barber");   // the salon closes
        assertThat(jdbc.queryForList("SELECT DISTINCT name FROM salon_staff_former", String.class)).containsExactly("Barber");
    }

    @Test
    void theNewPersonAndABookingOrAMoveAtTheSameMoment() throws Exception {
        ok(post("/bookings/" + booking + "/cancel", null, asha));
        for (int i = 0; i < 6; i++) {
            boolean move = i % 2 == 1;
            jdbc.update("DELETE FROM notification_jobs");
            jdbc.update("DELETE FROM appointment_services");
            jdbc.update("DELETE FROM appointment_events");
            jdbc.update("DELETE FROM appointments");
            redis.delete("rl:booking-changes:" + asha);
            if (move) {
                booking = book(fatima, START);
            }
            int seen = person(lakshmi);
            String name = "Raju " + (char) ('A' + i);
            Instant at = START.plus(Duration.ofHours(1));
            List<Reply> both = together(() -> rename(lakshmi, name, false), () -> move ? move("startAt", at.toString(), "staffId", lakshmi, "person",
                    seen, "byName", true) : tryToBook(lakshmi, seen, at));
            ok(both.get(0));
            Reply hers = both.get(1);
            if (hers.status() < 300) {
                booking = (String) field(hers.body(), "id");
                assertThat(field(field(mine(), "requestedBarber"), "name")).as("whom she saw").isEqualTo("Lakshmi");
                assertThat(field(mine(), "barberChanged")).isEqualTo(true);
                assertThat(changes()).as("and she is told").hasSize(1);
            } else {
                assertThat(hers.code()).as(hers.text()).isIn("PERSON_CHANGED", "TRY_AGAIN");
            }
            ok(rename(lakshmi, "Lakshmi", true));
            women(lakshmi, fatima);
        }
    }

    /** Two servers: whoever is first, nobody who chose Lakshmi is with somebody else without knowing. */
    @Test
    void aBookingOrAMoveAtTheMomentOfTheNewNameIsToldOrRefused() throws Exception {
        for (int i = 0; i < 4; i++) {
            ok(post("/bookings/" + booking + "/cancel", null, asha));
            jdbc.update("DELETE FROM notification_jobs");
            String name = "Raju " + (char) ('A' + i);
            Instant at = START.plus(Duration.ofHours(1));
            Map<String, Object> body = map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at.toString(), "staffId", lakshmi);
            List<Reply> both = together(() -> rename(lakshmi, name, false), () -> http.post().uri("/bookings").headers(h -> {
                h.setBearerAuth(token(asha));
                h.set("Idempotency-Key", UUID.randomUUID().toString());
            }).contentType(MediaType.APPLICATION_JSON).body(body).exchange((rq, res) -> read(res)));
            ok(both.get(0));
            if (both.get(1).status() == 201) {
                booking = (String) field(both.get(1).body(), "id");
                // Told, or booked after the new name was there, with nobody who is said to be a woman
                assertThat(field(mine(), "choseWoman")).isEqualTo(!changes().isEmpty());
                ok(post("/bookings/" + booking + "/cancel", null, asha));
            } else {
                assertThat(both.get(1).status()).as(both.get(1).text()).isEqualTo(409);
            }
            ok(rename(lakshmi, "Lakshmi", true));
            women(lakshmi, fatima);
            CLOCK.set(NOW.plus(Duration.ofHours(1)));
            booking = book(lakshmi, START);
        }
    }

    @Test
    void givingItToHerAtTheMomentSheBecomesSomebodyElse() throws Exception {
        for (int i = 0; i < 5; i++) {
            jdbc.update("DELETE FROM notification_jobs");
            String name = "Suresh " + (char) ('A' + i);
            List<Reply> both = together(() -> rename(fatima, name, false), () -> give(fatima, null, helper));
            ok(both.get(0));
            Reply given = both.get(1);
            assertThat(given.status() == 200 || List.of("ASK_CUSTOMER_FIRST", "TRY_AGAIN").contains(given.code())).as(given.text()).isTrue();
            if (given.status() == 200) {   // before the new name: told of that too
                assertThat(changes()).anyMatch(t -> t.contains("is now with " + name));
                ok(give(lakshmi, null, owner));
            }
            ok(rename(fatima, "Fatima", true));
            women(lakshmi, fatima);
        }
    }

    /** The free times when moving it on its own day. */
    private List<String> times(String more) {
        Object slots = ok(get("/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-30&moving=" + booking + more, asha));
        return ((List<?>) field(slots, "starts")).stream().map(s -> String.valueOf(field(s, "startAt"))).toList();
    }
}
