package in.apnidukan.salon;

import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Which number can customers call?" end to end: customers see a number only once the owner agreed to the policy that says so (from 28
 * Dec 2026 here) and chose one that was confirmed, by a code or by our call; until then everything is as it was before.
 */
class PublicNumberIntegrationTest extends SalonPageTestBase {

    private static final String OTHER = "9848099999";

    @org.springframework.beans.factory.annotation.Autowired
    private List<in.apnidukan.common.context.ShopChangeListener> listeners;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.PlatformTransactionManager transactions;

    @Test
    void withoutAnAnswerNothingChangesAndTheSalonTakesBookings() {
        agree(owner, "2026-12-28");
        Object mine = mine();
        assertThat(field(mine, "needsAnswer")).isEqualTo(true);
        assertThat(field(mine, "signInNumber")).isEqualTo(phone(owner));
        assertThat(field(mine, "shown")).isEqualTo(false);
        assertThat(seen()).isNull();
        assertThat(field(ok(book()), "status")).isEqualTo("CONFIRMED");
        // The policy that says so isn't in force here: nothing is asked of anybody yet (NumberNeededIntegrationTest)
        assertThat(field(mine, "bookings")).isEqualTo("ON");
        assertThat(field(mine, "stopsOn")).isNull();
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s -> listeners.forEach(l ->
                l.approved(salon)));
        assertThat(count("salon_number_grace WHERE shop_id = '" + salon + "'")).as("live before the rule").isEqualTo(1);
    }

    @Test
    void theSignInNumberNeedsBothTheAnswerAndTheNewPolicy() {
        agree(owner, "2026-12-25");   // the policy of before, that promised the opposite
        Object mine = ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        assertThat(field(mine, "needsAnswer")).isEqualTo(false);
        assertThat(field(mine, "number")).isEqualTo(phone(owner));
        assertThat(field(mine, "shown")).isEqualTo(false);
        assertThat(seen()).isNull();

        agree(owner, "2026-12-28");
        assertThat(field(mine(), "shown")).isEqualTo(true);
        assertThat(seen()).isEqualTo(phone(owner));
        assertThat(field(page(), "phone")).as("older apps read this one").isEqualTo(phone(owner));
        Object booking = ok(book());
        assertThat(field(ok(get("/bookings/" + field(booking, "id"), asha)), "publicPhone")).isEqualTo(phone(owner));

        // It is the number he signs in with, whichever that is
        jdbc.update("UPDATE users SET phone = '9848011111' WHERE id = ?", owner);
        assertThat(seen()).isEqualTo("9848011111");
    }

    @Test
    void anotherNumberIsShownOnlyOnceItsCodeCame() {
        agree(owner, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        Object waiting = ok(put("/salon/public-number", map("number", "+91 98480-99999"), owner));
        assertThat(field(waiting, "waiting")).isEqualTo(Map.of("number", OTHER, "landline", false));
        assertThat(seen()).as("the old one until then").isEqualTo(phone(owner));

        Reply wrong = post("/salon/public-number/confirm", map("code", "000000".equals(code()) ? "111111" : "000000"), owner);
        assertThat(wrong.code()).isEqualTo("WRONG_CODE");
        assertThat(seen()).isEqualTo(phone(owner));
        Object done = ok(post("/salon/public-number/confirm", map("code", code()), owner));
        assertThat(field(done, "number")).isEqualTo(OTHER);
        assertThat(field(done, "sameAsSignIn")).isEqualTo(false);
        assertThat(seen()).isEqualTo(OTHER);
        assertThat(post("/salon/public-number/confirm", map("code", "123456"), owner).code()).isEqualTo("NOTHING_TO_CONFIRM");

        // The same one again sends nothing; his own typed as another is his own
        CapturingSenders.LAST_SMS.clear();
        ok(put("/salon/public-number", map("number", OTHER), owner));
        assertThat(CapturingSenders.LAST_SMS).isEmpty();
        assertThat(field(ok(put("/salon/public-number", map("number", phone(owner)), owner)), "sameAsSignIn")).isEqualTo(true);
    }

    @Test
    void aCodeIsForItsNumberAndItsOwnerOnly() {
        ok(put("/salon/public-number", map("number", OTHER), owner));
        String first = code();
        ok(put("/salon/public-number", map("number", "9848088888"), owner));   // he changed his mind
        Reply old = post("/salon/public-number/confirm", map("code", first), owner);
        assertThat(old.status()).as(old.text()).isEqualTo(400);
        UUID other = person();
        TestData.salon(jdbc, UUID.randomUUID(), other);
        assertThat(post("/salon/public-number/confirm", map("code", first), other).code()).isEqualTo("NOTHING_TO_CONFIRM");
        assertThat(field(mine(), "needsAnswer")).isEqualTo(true);
    }

    @Test
    void fiveCodesADayWhateverTheNumber() {
        for (int i = 0; i < 5; i++) {
            ok(put("/salon/public-number", map("number", "984807777" + i), owner));
        }
        Reply sixth = put("/salon/public-number", map("number", "9848077779"), owner);
        assertThat(sixth.status()).isEqualTo(429);
        assertThat(sixth.code()).isEqualTo("TOO_MANY_CODES");
        assertThat(field(field(mine(), "waiting"), "number")).as("nothing waits for a code that never came").isEqualTo("9848077774");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));   // always possible
    }

    /** Nikhil's S5: a stranger gets five of our SMS a day, not five from each account somebody makes. */
    @Test
    void fiveCodesADayToOneNumberWhoeverAsks() {
        for (int i = 0; i < 6; i++) {
            UUID who = person();
            TestData.salon(jdbc, UUID.randomUUID(), who);
            Reply r = put("/salon/public-number", map("number", OTHER), who);
            assertThat(r.status()).as("account " + i).isEqualTo(i < 5 ? 200 : 429);
            if (i == 5) {
                assertThat(r.code()).isEqualTo("TOO_MANY_CODES");
            }
        }
    }

    /** Nikhil's N4: our team isn't made to ring strangers. */
    @Test
    void threeLandlinesADayAndOneThatCouldBeAMobileIsMarked() {
        ok(put("/salon/public-number", map("number", "098480 77777", "landline", true), owner));
        ok(put("/salon/public-number", map("number", "098480 77777", "landline", true), owner));   // the same: no new one
        Object one = ((List<?>) ok(get("/admin/salon-checks/numbers", support))).get(0);
        assertThat(field(one, "couldBeMobile")).isEqualTo(true);
        ok(put("/salon/public-number", map("number", "040 2345 6788", "landline", true), owner));
        assertThat(field(((List<?>) ok(get("/admin/salon-checks/numbers", support))).get(0), "couldBeMobile")).isEqualTo(false);
        ok(put("/salon/public-number", map("number", "040 2345 6787", "landline", true), owner));
        Reply fourth = put("/salon/public-number", map("number", "040 2345 6786", "landline", true), owner);
        assertThat(fourth.status()).isEqualTo(429);
        assertThat(field(field(mine(), "waiting"), "number")).isEqualTo("04023456787");
    }

    @Test
    void aLandlineIsCalledOnceByOurTeam() {
        agree(owner, "2026-12-28");
        CapturingSenders.LAST_SMS.clear();
        Object waiting = ok(put("/salon/public-number", map("number", "040 2345-6789", "landline", true), owner));
        assertThat(field(waiting, "waiting")).isEqualTo(Map.of("number", "04023456789", "landline", true));
        assertThat(CapturingSenders.LAST_SMS).isEmpty();
        assertThat(seen()).isNull();
        assertThat(post("/salon/public-number/confirm", map("code", "123456"), owner).code()).isEqualTo("NOTHING_TO_CONFIRM");

        Object one = ((List<?>) ok(get("/admin/salon-checks/numbers", support))).get(0);
        assertThat(field(one, "number")).isEqualTo("04023456789");
        assertThat(field(ok(get("/admin/salon-checks/counts", support)), "numbers")).isEqualTo(1);
        String path = "/admin/salon-checks/numbers/" + salon;
        assertThat(post(path + "/confirm", map("number", "04011111111"), support).code()).isEqualTo("NUMBER_CHANGED");
        assertThat(post(path + "/confirm", map("number", "04023456789"), owner).status()).isEqualTo(403);
        ok(post(path + "/not-theirs", map("number", "04023456789"), support));
        assertThat(field(mine(), "refused")).isEqualTo(true);
        assertThat(field(mine(), "needsAnswer")).isEqualTo(true);

        ok(put("/salon/public-number", map("number", "+91 40 2345 6789", "landline", true), owner));
        assertThat((List<?>) ok(post(path + "/confirm", map("number", "04023456789"), support))).isEmpty();
        assertThat(seen()).isEqualTo("04023456789");
        assertThat(told(owner)).extracting(t -> t.substring(0, t.indexOf('|'))).containsExactly("SALON_NUMBER_NO", "SALON_NUMBER_ON");
        assertThat(jdbc.queryForObject("SELECT confirmed_by FROM salon_public_numbers", UUID.class)).isEqualTo(support);

        // Our team never confirms a mobile number
        ok(put("/salon/public-number", map("number", OTHER), owner));
        assertThat(post(path + "/confirm", map("number", OTHER), support).code()).isEqualTo("NUMBER_CHANGED");
        assertThat(seen()).isEqualTo("04023456789");
    }

    @Test
    void whatIsRefusedAndWhoMay() {
        assertThat(put("/salon/public-number", map(), owner).status()).isEqualTo(400);
        assertThat(put("/salon/public-number", map("sameAsSignIn", true, "number", OTHER), owner).status()).isEqualTo(400);
        assertThat(put("/salon/public-number", map("number", "12345"), owner).code()).isEqualTo("INVALID_PHONE");
        assertThat(put("/salon/public-number", map("number", "2345", "landline", true), owner).code()).isEqualTo("INVALID_PHONE");
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(get("/salon/public-number", helper).code()).isEqualTo("OWNER_ONLY");
        assertThat(put("/salon/public-number", map("sameAsSignIn", true), helper).code()).isEqualTo("OWNER_ONLY");
        assertThat(get("/admin/salon-checks/numbers", asha).status()).isEqualTo(403);
    }

    @Test
    void aNewOwnerIsAskedAnew() {
        agree(owner, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        UUID next = person();
        agree(next, "2026-12-28");
        jdbc.update("UPDATE shop_members SET user_id = ? WHERE shop_id = ?", next, salon);   // a hand-over that forgot the number
        assertThat(field(ok(get("/salon/public-number", next)), "needsAnswer")).isEqualTo(true);
        assertThat(seen()).as("never somebody's who left").isNull();
        ok(put("/salon/public-number", map("sameAsSignIn", true), next));
        assertThat(seen()).isEqualTo(phone(next));
        assertThat(count("salon_public_numbers")).isEqualTo(1);
    }

    @Test
    void ofTwoPhonesAtOnceTheLastAnswerStaysWhole() throws Exception {
        List<Reply> both = together(() -> put("/salon/public-number", map("sameAsSignIn", true), owner),
                () -> put("/salon/public-number", map("number", "040 2345 6789", "landline", true), owner));
        assertThat(both).extracting(Reply::status).containsExactly(200, 200);
        assertThat(count("salon_public_numbers")).isEqualTo(1);
        assertThat(count("salon_public_numbers WHERE same")).as("his own stays, with or without a landline that waits").isEqualTo(1);
    }

    // ---------- helpers ----------

    private Object mine() {
        return ok(get("/salon/public-number", owner));
    }

    private Object page() {
        return ok(get("/salons/" + salon, asha));
    }

    private Object seen() {
        return field(page(), "publicPhone");
    }

    private String code() {
        Object waiting = field(mine(), "waiting");
        return CapturingSenders.codeSentTo(CapturingSenders.LAST_SMS, (String) field(waiting, "number"));
    }

    private Reply book() {
        return http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(asha));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(map("salonId", salon, "serviceIds", List.of(haircut),
                "startAt", "2026-12-31T06:30:00Z")).exchange((rq, res) -> read(res));
    }
}
