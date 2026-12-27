package in.apnidukan.salon;

import in.apnidukan.support.TestData;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** "Salon checks" for our team: every list goes on after its 50, a salon is found by its number, and what its page says. */
class SalonChecksIntegrationTest extends SalonPageTestBase {

    private static final String CHECKS = "/admin/salon-checks/";

    /** 51 others like "New Look", the first the oldest. */
    private List<UUID> others() {
        List<UUID> out = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            UUID id = UUID.randomUUID();
            TestData.salon(jdbc, id, person());
            jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, name = ? WHERE id = ?", "Salon " + i, id);
            out.add(id);
        }
        return out;
    }

    private List<Object> page(String list, int page, String key) {
        Object body = ok(get(CHECKS + list + "?page=" + page, support));
        List<?> rows = body instanceof List<?> l ? l : (List<?>) field(body, "photos");
        return rows.stream().map(r -> field(r, key)).map(Object.class::cast).toList();
    }

    /** Fifty, then the last, then none; nothing twice. Without page: the first. */
    private void twoPages(String list, String key) {
        List<Object> first = page(list, 1, key);
        List<Object> second = page(list, 2, key);
        assertThat(first).as(list).hasSize(50);
        assertThat(second).as(list).hasSize(1);
        assertThat(new HashSet<>(first)).as(list).hasSize(50).doesNotContainAnyElementsOf(second);
        assertThat(page(list, 3, key)).as(list).isEmpty();
        assertThat(ok(get(CHECKS + list, support))).as(list).isEqualTo(ok(get(CHECKS + list + "?page=1", support)));
    }

    /** Nikhil's S7: nobody reads it before it shows, so our team can take it off. */
    @Test
    void wordsAboutTheWayThatArentRightComeOffAndCantComeBack() {
        ok(put("/salon/page/landmark", map("version", 0, "landmark", "Next to Raju's, who cheats"), owner));
        String path = "/admin/salon-checks/salons/" + salon + "/landmark/take-off";
        assertThat(post(path, map("landmark", "Next to Raju's, who cheats", "note", "An insult"), owner).status()).isEqualTo(403);
        assertThat(post(path, map("landmark", "Something else", "note", "An insult"), support).code()).isEqualTo("LANDMARK_CHANGED");
        assertThat(field(ok(post(path, map("landmark", "Next to Raju's, who cheats", "note", "An insult"), support)), "landmark")).isNull();
        assertThat(field(ok(get("/salons/" + salon, asha)), "landmark")).isNull();
        assertThat(told(owner)).last().isEqualTo("SALON_LANDMARK_OFF|We took \"How to find us\" off your page|Write only what is near your "
                + "door.");
        Object mine = ok(get("/salon/page", owner));
        assertThat(put("/salon/page/landmark", map("version", field(mine, "version"), "landmark", "next to raju's, who cheats"), owner).code())
                .isEqualTo("LANDMARK_TAKEN_OFF");
        ok(put("/salon/page/landmark", map("version", field(mine, "version"), "landmark", "Next to the bank"), owner));
        assertThat(field(((java.util.List<?>) ok(get("/admin/salon-checks/salons/" + salon + "/decisions", support))).get(0), "about"))
                .isEqualTo("LANDMARK");
    }

    @Test
    void everyListGoesOnAfterFifty() {
        int i = 0;
        for (UUID shop : others()) {
            String at = "timestamptz '2026-12-01 00:00Z' + interval '" + i++ + " minutes'";
            UUID who = jdbc.queryForObject("SELECT user_id FROM shop_members WHERE shop_id = ?", UUID.class, shop);
            UUID cut = service(shop, "Haircut", 20_000, 0);
            // A landline to call, "women staff" hidden, own words for a person
            jdbc.update("INSERT INTO salon_public_numbers (shop_id, owner_id, next_number, next_landline, next_at, answered_at) VALUES (?, ?, "
                    + "'04023456789', true, " + at + ", now())", shop, who);
            UUID check = UUID.randomUUID();
            jdbc.update("INSERT INTO salon_page_checks (id, shop_id, owner_id, words_print, state, why_person, due_at, created_at, person_since) "
                    + "VALUES (?, ?, ?, 'x', 'PERSON', 'SPEAKS', now(), now(), " + at + ")", check, shop, who);
            jdbc.update("INSERT INTO salon_pages (shop_id, next_words, next_check, women_hidden_at, updated_by, updated_at) VALUES (?, 'Our words', "
                    + "?, " + at + ", ?, now())", shop, check, who);
            // A photo its check left to a person: the more there are, the more the order matters
            UUID photo = UUID.randomUUID();
            UUID photoCheck = UUID.randomUUID();
            jdbc.update("INSERT INTO salon_page_checks (id, shop_id, owner_id, photo, state, why_person, due_at, created_at, person_since) "
                    + "VALUES (?, ?, ?, ?, 'PERSON', 'SPEAKS', now(), now(), " + at + ")", photoCheck, shop, who, photo);
            jdbc.update("INSERT INTO salon_work_photos (id, shop_id, owner_id, file_id, print, service_id, state, check_id, place, agreed_at, "
                    + "created_at) VALUES (?, ?, ?, ?, 'x', ?, 'CHECKING', ?, 0, now(), now())", photo, shop, who, UUID.randomUUID(), cut, photoCheck);
        }
        for (int n = 0; n < 51; n++) {
            jdbc.update("INSERT INTO salon_page_decisions (shop_id, about, decision, by_user, note, at) VALUES (?, 'WOMEN', 'BACK', ?, ?, now())",
                    salon, support, "Note " + n);
        }
        twoPages("numbers", "shopId");
        twoPages("words", "id");
        twoPages("women-staff", "shopId");
        twoPages("photos", "id");
        twoPages("salons/" + salon + "/decisions", "note");
        assertThat(page("numbers", 2, "salonName")).as("the one that came last").containsExactly("Salon 50");
        assertThat(page("photos", 2, "salonName")).containsExactly("Salon 50");

        jdbc.update("UPDATE salon_work_photos SET state = 'REFUSED', reason = 'OTHER'");
        jdbc.update("UPDATE salon_page_checks SET state = 'REFUSED', reason = 'OTHER', decided_by = 'TEAM', decided_at = timestamptz "
                + "'2026-12-29 00:00Z' WHERE photo IS NOT NULL");
        twoPages("photos/taken-off", "id");

        for (String bad : List.of("0", "-1", "1001", "x")) {
            assertThat(get(CHECKS + "words?page=" + bad, support).status()).as(bad).isEqualTo(400);
        }
        assertThat(get(CHECKS + "words?page=2", owner).status()).isEqualTo(403);
    }

    @Test
    void salonsWhereCustomersPaidMoreGoOnToo() {
        List<UUID> shops = others();
        List<UUID> people = List.of(asha, person(), person());
        for (UUID shop : shops) {
            UUID with = staff(shop, "Ravi");
            for (UUID who : people) {
                UUID visit = UUID.randomUUID();
                jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, ends_at, status, "
                        + "created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, ?, '1234', timestamptz '2026-12-20 06:00Z', timestamptz "
                        + "'2026-12-20 06:30Z', 'NO_SHOW', ?, now(), now())", visit, shop, with, who, "SB" + visit.toString().substring(0, 6), who);
                jdbc.update("INSERT INTO salon_price_answers (appointment_id, shop_id, customer_id, answer, at) VALUES (?, ?, ?, 'YES', "
                        + "timestamptz '2026-12-29 06:00Z')", visit, shop, who);
            }
        }
        twoPages("prices", "shopId");
    }

    @Test
    void aSalonIsFoundByItsNumberAndItsPageRead() {
        Long code = jdbc.queryForObject("SELECT shop_code FROM shops WHERE id = ?", Long.class, salon);
        Object found = ok(get(CHECKS + "salons?code=" + code, support));
        assertThat(field(found, "shopId")).isEqualTo(salon.toString());
        assertThat(field(found, "salonName")).isEqualTo("New Look");
        assertThat(field(found, "status")).isEqualTo("APPROVED");
        assertThat(get(CHECKS + "salons?code=999999999", support).code()).isEqualTo("SALON_NOT_FOUND");
        assertThat(get(CHECKS + "salons?code=New", support).status()).isEqualTo(400);
        assertThat(get(CHECKS + "salons?code=" + code, owner).status()).isEqualTo(403);

        ok(put("/salon/page/says", map("version", 0, "readyLine", "ready3"), owner));
        ok(put("/salon/page/known-for", map("version", 1, "serviceIds", List.of(facial)), owner));
        ok(put("/salon/page/landmark", map("version", 2, "landmark", "Next to the bank"), owner));
        Object page = ok(get(CHECKS + "salons/" + salon + "/page", support));
        assertThat(field(page, "shopCode")).isEqualTo(code.intValue());
        assertThat(field(page, "readyLine")).isEqualTo("ready3");
        assertThat(field(page, "knownFor")).isEqualTo(List.of("Facial"));
        assertThat(field(page, "landmark")).isEqualTo("Next to the bank");
        assertThat(field(page, "womenStaff")).isEqualTo("OFF");
        assertThat(field(page, "newWords")).isNull();
        assertThat(field(field(page, "number"), "shown")).isNull();
        assertThat(get(CHECKS + "salons/" + salon + "/page", asha).status()).isEqualTo(403);
        assertThat(get(CHECKS + "salons/" + UUID.randomUUID() + "/page", support).code()).isEqualTo("SALON_NOT_FOUND");
    }
}
