package in.apnidukan.salon;

import in.apnidukan.common.context.ShopChangeListener;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "No number for customers, no new online bookings", with the policy in force (28 Dec 2026): a new salon from its approval, one that was
 * live before from 4 Jan 2027, seven days later, though the setting names an earlier day.
 */
class NumberNeededIntegrationTest extends SalonPageTestBase {

    private static final Instant ITS_DAY = Instant.parse("2027-01-03T18:30:00Z");   // midnight in India

    @DynamicPropertySource
    static void inForce(DynamicPropertyRegistry registry) {
        registry.add("app.policy.partner-version", () -> "2026-12-28");
        registry.add("app.policy.number-needed-from", () -> "2026-12-30");
    }

    @Autowired List<ShopChangeListener> listeners;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void aSalonLiveBeforeGoesOnUntilItsDayAndThenOnlyWithANumber() {
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?)", salon);
        assertThat(field(mine(), "bookings")).isEqualTo("STOP_ON_A_DAY");
        assertThat(field(mine(), "stopsOn")).isEqualTo("2027-01-04");
        assertThat(field(mine(), "needsAnswer")).isEqualTo(true);
        assertThat(listed()).isTrue();
        Object booking = ok(book("2027-01-05T06:30:00Z"));
        ok(put("/me/saved-salons/" + salon, null, asha));

        CLOCK.set(ITS_DAY.minus(Duration.ofSeconds(1)));
        assertThat(listed()).isTrue();
        CLOCK.set(ITS_DAY);
        assertThat(field(mine(), "bookings")).isEqualTo("STOPPED");
        assertThat(field(mine(), "stopsOn")).isNull();
        assertThat(listed()).isFalse();
        Object page = ok(get("/salons/" + salon, asha));
        assertThat(field(page, "notTakingBookings")).as("its page opens, and says so").isEqualTo(true);
        assertThat(field(page, "name")).isEqualTo("New Look");
        assertThat(field(((List<?>) field(ok(get("/me/saved-salons", asha)), "salons")).get(0), "state")).isEqualTo("NOT_TAKING_BOOKINGS");
        assertThat(book("2027-01-06T06:30:00Z").code()).isEqualTo("SALON_NOT_BOOKABLE");
        assertThat(field(ok(get("/bookings/" + field(booking, "id"), asha)), "status")).as("stays").isEqualTo("CONFIRMED");

        // As soon as there is one it takes bookings again
        agree(owner, "2026-12-28");
        assertThat(listed()).as("agreed, but which?").isFalse();
        Object mine = ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        assertThat(field(mine, "shown")).isEqualTo(true);
        assertThat(field(mine, "bookings")).isEqualTo("ON");
        assertThat(listed()).isTrue();
        assertThat(field(ok(get("/salons/" + salon, asha)), "notTakingBookings")).isEqualTo(false);
        ok(book("2027-01-06T06:30:00Z"));

        // Another one instead: the old one shows until that is confirmed, and bookings go on
        ok(put("/salon/public-number", map("number", "040 2345 6789", "landline", true), owner));
        assertThat(listed()).isTrue();
        assertThat(field(mine(), "bookings")).isEqualTo("ON");

        // Its next owner has said nothing yet
        jdbc.update("UPDATE shop_members SET user_id = ? WHERE shop_id = ?", person(), salon);
        assertThat(listed()).isFalse();
    }

    @Test
    void aNewSalonNeedsOneFromItsApproval() {
        inTransaction(l -> l.approved(salon));
        assertThat(count("salon_number_grace")).as("the policy is in force").isZero();
        assertThat(field(mine(), "bookings")).isEqualTo("STOPPED");
        assertThat(listed()).isFalse();
        assertThat(book("2026-12-31T06:30:00Z").code()).isEqualTo("SALON_NOT_BOOKABLE");
        // "Show my number" of before isn't an answer
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        jdbc.update("UPDATE salon_services SET return_after_days = 21 WHERE shop_id = ?", salon);
        ok(put("/salon/cards/NEXT_VISIT", map("design", 2, "line", "SOON", "showPhone", true), owner));
        assertThat(field(ok(get("/salons/" + salon, asha)), "publicPhone")).isNull();

        // A landline waits for our call; the number he signs in with is there at once, with his yes to the policy
        ok(put("/salon/public-number", map("number", "040 2345 6789", "landline", true), owner));
        agree(owner, "2026-12-28");
        assertThat(listed()).isFalse();
        ok(post("/admin/salon-checks/numbers/" + salon + "/confirm", map("number", "04023456789"), support));
        assertThat(listed()).isTrue();
        assertThat(field(ok(get("/salons/" + salon, asha)), "publicPhone")).isEqualTo("04023456789");
        ok(book("2026-12-31T06:30:00Z"));
    }

    @Test
    void takenBackByAMessageToUsItIsAsWithoutOneUntilHeChoosesAgain() throws Exception {
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?)", salon);   // live before: it would go on until its day
        agree(owner, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        ok(put("/salon/public-number", map("number", "040 2345 6789", "landline", true), owner));
        Object booking = ok(book("2026-12-31T06:30:00Z"));
        String path = "/admin/salon-checks/numbers/" + salon + "/take-off";
        Object number = field(ok(get("/admin/salon-checks/salons/" + salon + "/page", support)), "number");
        assertThat(field(number, "shown")).isEqualTo(phone(owner));
        assertThat(field(number, "waiting")).isEqualTo(Map.of("number", "04023456789", "landline", true));
        assertThat(post(path, map("number", phone(owner), "note", "x"), owner).status()).isEqualTo(403);
        assertThat(post(path, map("number", phone(owner)), support).status()).isEqualTo(400);
        assertThat(post(path, map("number", "9848000000", "note", "x"), support).code()).isEqualTo("NUMBER_CHANGED");

        // Two of our team at the same moment: one of them did it
        java.util.concurrent.Callable<Reply> tap = () -> post(path, map("number", phone(owner), "note", "Wrote to us, CLZ-1042"), support);
        List<Reply> both = together(tap, tap);
        assertThat(both).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
        assertThat(both).filteredOn(r -> r.status() == 409).extracting(Reply::code).containsExactly("NUMBER_CHANGED");
        Object off = field(both.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().body(), "number");
        assertThat(field(off, "shown")).isNull();
        assertThat(field(off, "waiting")).isNull();
        assertThat(field(off, "takenBack")).isEqualTo(true);
        assertThat(field(off, "bookings")).isEqualTo("STOPPED");

        assertThat(field(ok(get("/salons/" + salon, asha)), "publicPhone")).isNull();
        assertThat(listed()).isFalse();
        assertThat(book("2026-12-31T08:30:00Z").code()).isEqualTo("SALON_NOT_BOOKABLE");
        Object his = ok(get("/bookings/" + field(booking, "id"), asha));
        assertThat(field(his, "status")).isEqualTo("CONFIRMED");
        assertThat(field(his, "publicPhone")).as("nowhere").isNull();
        Object mine = mine();
        assertThat(field(mine, "takenBack")).isEqualTo(true);
        assertThat(field(mine, "needsAnswer")).isEqualTo(true);
        assertThat(field(mine, "bookings")).isEqualTo("STOPPED");
        assertThat(told(owner)).filteredOn(t -> !t.startsWith("SALON_NEW_BOOKING")).containsExactly("SALON_NUMBER_OFF|Your number is off your salon's page|As you asked us. New online bookings have "
                + "stopped; bookings already made stay. Choose a number and they start again.");
        assertThat(jdbc.queryForMap("SELECT decision, by_user, note FROM salon_page_decisions")).isEqualTo(Map.of("decision", "TAKEN_BACK",
                "by_user", support, "note", "Wrote to us, CLZ-1042"));
        assertThat(notices.runOnce()).as("he isn't asked for one").isZero();
        assertThat(jdbc.queryForList("SELECT 1 FROM salon_public_numbers WHERE number IS NOT NULL OR next_number IS NOT NULL OR same")).isEmpty();

        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        assertThat(field(mine(), "takenBack")).isEqualTo(false);
        assertThat(listed()).isTrue();
        ok(book("2026-12-31T08:30:00Z"));
    }

    @Autowired in.apnidukan.salon.service.NumberNotices notices;

    @Test
    void theOldShowMyNumberCanBeTakenBackToo() {
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?)", salon);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        jdbc.update("UPDATE salon_services SET return_after_days = 21 WHERE shop_id = ?", salon);
        ok(put("/salon/cards/NEXT_VISIT", map("design", 2, "line", "SOON", "showPhone", true), owner));
        assertThat(field(ok(get("/salons/" + salon, asha)), "publicPhone")).isEqualTo(phone(owner));
        ok(post("/admin/salon-checks/numbers/" + salon + "/take-off", map("number", phone(owner), "note", "By chat"), support));
        assertThat(field(ok(get("/salons/" + salon, asha)), "publicPhone")).isNull();
        assertThat(listed()).isFalse();
    }

    @Test
    void whoeverBooksSeesTheNumberAlsoAfterAHundredSalons() {
        agree(owner, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        for (int i = 0; i < 100; i++) {
            limits.tryAddDistinct("owner-numbers:" + asha, UUID.randomUUID().toString(), 100, Duration.ofDays(1));
        }
        assertThat(field(ok(get("/salons/" + salon, asha)), "publicPhone")).isEqualTo(phone(owner));
    }

    /** Nikhil's S1: a script that has read the list can't open every salon's page for its number. */
    @Test
    void twoHundredSalonsPagesADayAndTheSameOneAgainIsFree() {
        String page = "/salons/" + salon;
        ok(get(page, asha));
        for (int i = 0; i < 199; i++) {
            assertThat(limits.tryAddDistinct("salon-pages:" + asha, UUID.randomUUID().toString(), 200, Duration.ofDays(1))).isTrue();
        }
        ok(get(page, asha));
        UUID other = person();
        for (int i = 0; i < 200; i++) {
            limits.tryAddDistinct("salon-pages:" + other, UUID.randomUUID().toString(), 200, Duration.ofDays(1));
        }
        Reply over = get(page, other);
        assertThat(over.status()).isEqualTo(429);
        assertThat(over.code()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(over.text()).doesNotContain(phone(owner));
    }

    @Autowired in.apnidukan.common.security.RateLimiter limits;

    private Object mine() {
        return ok(get("/salon/public-number", owner));
    }

    /** In both lists, the city's and the one of older apps, and in their counts; or in none. */
    private boolean listed() {
        Map<String, Object> at = jdbc.queryForMap("SELECT latitude, longitude FROM shops WHERE id = ?", salon);
        String here = "?lat=" + at.get("latitude") + "&lng=" + at.get("longitude");
        boolean city = has((List<?>) field(ok(get("/salons/list" + here, asha)), "salons"));
        assertThat(has((List<?>) get("/salons" + here, asha).body())).isEqualTo(city);
        assertThat(((Number) field(ok(get("/salons/list/count" + here, asha)), "count")).intValue()).isEqualTo(city ? 1 : 0);
        return city;
    }

    private boolean has(List<?> salons) {
        return salons.stream().anyMatch(s -> salon.toString().equals(field(s, "id")));
    }

    private Reply book(String at) {
        return http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(asha));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(map("salonId", salon, "serviceIds", List.of(haircut),
                "startAt", at)).exchange((rq, res) -> read(res));
    }

    private void inTransaction(java.util.function.Consumer<ShopChangeListener> what) {
        new TransactionTemplate(transactions).executeWithoutResult(s -> listeners.forEach(what));
    }
}
