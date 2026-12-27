package in.apnidukan.salon;

import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static in.apnidukan.support.CapturingSenders.LAST_EMAIL;
import static in.apnidukan.support.CapturingSenders.LAST_SMS;
import static in.apnidukan.support.CapturingSenders.codeSentTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Customers see the number the owner signs in with, and it changes: he is told, whichever way it changed, once, and nobody else is.
 */
class SignInNumberSeenIntegrationTest extends SalonPageTestBase {

    private static final String NEW = "9700000051";
    private static final String TOLD = "SALON_NUMBER_CHANGED|Customers see your new number|The number on your salon's page is the one you "
            + "sign in with, so it changed too. To show another one: Salon → Number to call.";
    private static final String EMAILED = "Customers see your new number on your salon's page too. To show another one, open the Clozest "
            + "Partner app: Salon → Number to call.";

    @BeforeEach
    void nothingSentYet() {
        LAST_SMS.clear();
        LAST_EMAIL.clear();
    }

    @Test
    void heChangesItHimself() {
        showsHisOwn();
        assertThat(seesPhone(owner)).as("said before the codes go out").isEqualTo(true);
        Object moved = ok(change(owner, NEW));
        Object user = field(moved, "user");
        assertThat(field(user, "phone")).isEqualTo(NEW);
        assertThat(field(user, "customersSeePhone")).isEqualTo(true);
        assertThat(seen()).isEqualTo(NEW);
        assertThat(news(owner)).containsExactly(TOLD);
        assertThat(jdbc.queryForObject("SELECT url FROM notification_jobs WHERE type = 'SALON_NUMBER_CHANGED'", String.class))
                .isEqualTo("/setup/number");
        assertThat(movedEmail(owner)).contains(EMAILED).contains("If this wasn't you");
        Object renewed = field(ok(signedOut("/auth/refresh", map("refreshToken", field(moved, "refreshToken")))), "user");
        assertThat(((Map<?, ?>) renewed).containsKey("customersSeePhone")).as("there, not looked up").isTrue();
        assertThat(field(renewed, "customersSeePhone")).isNull();
        // The salon app lists it; "account moved" is in no list
        assertThat(String.valueOf(ok(get("/me/notifications?app=partner", owner)))).contains("SALON_NUMBER_CHANGED")
                .doesNotContain("ACCOUNT_MOVED");
    }

    @Test
    void hisPhoneIsLost() {
        showsHisOwn();
        Object user = field(ok(recover(owner, NEW)), "user");
        assertThat(field(user, "customersSeePhone")).isEqualTo(true);
        assertThat(seen()).isEqualTo(NEW);
        assertThat(news(owner)).containsExactly(TOLD);
        assertThat(movedEmail(owner)).contains(EMAILED);

        // The same way again with the number it has already: nothing changed, nothing is said
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        Object again = field(ok(recover(owner, NEW)), "user");
        assertThat(field(again, "customersSeePhone")).as("nothing for the app to say").isEqualTo(false);
        assertThat(seesPhone(owner)).isEqualTo(true);
        assertThat(news(owner)).containsExactly(TOLD);
        assertThat(movedEmail(owner)).doesNotContain("Customers see");
    }

    @Test
    void ourTeamPageChangesTheNumberOfOneOfUsWhoOwnsASalon() {
        showsHisOwn();
        UUID boss = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Boss' WHERE id = ?", boss);
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", owner);
        ok(edit(boss, owner, "Another name", phone(owner)));
        assertThat(news(owner)).as("only a name").isEmpty();
        ok(edit(boss, owner, "Another name", NEW));
        assertThat(seen()).isEqualTo(NEW);
        assertThat(news(owner)).containsExactly(TOLD);
        assertThat(movedEmail(owner)).contains(EMAILED).contains("The Clozest team moved");
    }

    @Test
    void askedTwiceHeIsToldOnce() throws Exception {
        showsHisOwn();
        String email = sendCodes(owner, NEW);
        Map<String, Object> body = map("newPhone", NEW, "phoneCode", codeSentTo(LAST_SMS, NEW), "secondCode", codeSentTo(LAST_EMAIL, email));
        Callable<Reply> tap = () -> post("/auth/me/phone", body, owner);
        assertThat(together(tap, tap)).filteredOn(r -> r.status() == 200).hasSize(1);
        assertThat(post("/auth/me/phone", body, owner).status()).as("the answer was lost, the app tries again").isBetween(400, 429);
        assertThat(news(owner)).containsExactly(TOLD);
        // A change of its own is told again
        movedEmail(owner);
        ok(change(owner, "9700000052"));
        assertThat(news(owner)).containsExactly(TOLD, TOLD);
    }

    @Test
    void aChangeThatIsRefusedTellsNothing() {
        showsHisOwn();
        String email = sendCodes(owner, NEW);
        String right = codeSentTo(LAST_SMS, NEW);
        assertThat(post("/auth/me/phone", map("newPhone", NEW, "phoneCode", "000000".equals(right) ? "111111" : "000000", "secondCode",
                codeSentTo(LAST_EMAIL, email)), owner).code()).isEqualTo("WRONG_CODE");
        assertThat(news(owner)).isEmpty();
    }

    @Test
    void inHisLanguage() {
        showsHisOwn();
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", owner);
        ok(change(owner, NEW));
        assertThat(news(owner)).singleElement().asString().contains("ग्राहकों को आपका नया नंबर दिखता है")
                .contains("सैलून → कॉल करने का नंबर").doesNotContain("0051");
    }

    @Test
    void whoShowsAnotherNumberOrNoneIsToldNothing() {
        // He never answered
        agree(owner, "2026-12-28");
        assertThat(seesPhone(owner)).isEqualTo(false);
        ok(change(owner, NEW));
        assertThat(movedEmail(owner)).doesNotContain("Customers see");

        // Another number, also once it is the one he signs in with: customers had it before
        ok(put("/salon/public-number", map("number", "9848099999"), owner));
        ok(post("/salon/public-number/confirm", map("code", codeSentTo(LAST_SMS, "9848099999")), owner));
        assertThat(seesPhone(owner)).isEqualTo(false);
        ok(change(owner, "9848099999"));
        assertThat(seen()).isEqualTo("9848099999");
        assertThat(movedEmail(owner)).doesNotContain("Customers see");
        assertThat(news(owner)).isEmpty();
    }

    @Test
    void withoutHisYesToThePolicyNobodySeesItSoNothingIsSaid() {
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        assertThat(seesPhone(owner)).isEqualTo(false);
        ok(change(owner, NEW));
        assertThat(seen()).isNull();
        assertThat(news(owner)).isEmpty();
    }

    @Test
    void showMyNumberOfBeforeCountsToo() {
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?)", salon);
        jdbc.update("INSERT INTO salon_plans (shop_id, plan, changed_at) VALUES (?, 'GROW', now())", salon);
        jdbc.update("UPDATE salon_services SET return_after_days = 21 WHERE shop_id = ?", salon);
        ok(put("/salon/cards/NEXT_VISIT", map("design", 2, "line", "SOON", "showPhone", true), owner));
        assertThat(seen()).isEqualTo(phone(owner));
        assertThat(seesPhone(owner)).isEqualTo(true);
        ok(change(owner, NEW));
        assertThat(seen()).isEqualTo(NEW);
        assertThat(news(owner)).containsExactly(TOLD);
    }

    @Test
    void staffAndCustomersAreToldNothing() {
        showsHisOwn();
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        UUID barber = person();
        TestData.member(jdbc, salon, barber, "BARBER");
        int i = 60;
        for (UUID who : List.of(helper, barber, asha)) {
            assertThat(seesPhone(who)).isEqualTo(false);
            Object user = field(ok(change(who, "97000000" + i++)), "user");
            assertThat(field(user, "customersSeePhone")).isEqualTo(false);
            assertThat(news(who)).isEmpty();
            assertThat(movedEmail(who)).doesNotContain("Customers see");
        }
        assertThat(news(owner)).as("nor is he").isEmpty();
        assertThat(seen()).isEqualTo(phone(owner));
    }

    // ---------- helpers ----------

    private void showsHisOwn() {
        agree(owner, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        assertThat(seen()).isEqualTo(phone(owner));
    }

    private Object seen() {
        return field(ok(get("/salons/" + salon, asha)), "publicPhone");
    }

    private Object seesPhone(UUID who) {
        return field(ok(get("/auth/me", who)), "customersSeePhone");
    }

    private List<String> news(UUID who) {
        return told(who).stream().filter(t -> t.startsWith("SALON_NUMBER_CHANGED")).toList();
    }

    /** An address verified long enough ago (24 hours) to move an account. */
    private String email(UUID who) {
        jdbc.update("UPDATE users SET email_verified_at = '2026-12-20T00:00:00Z' WHERE id = ?", who);
        return jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, who);
    }

    private String sendCodes(UUID who, String newPhone) {
        String email = email(who);
        LAST_SMS.clear();
        LAST_EMAIL.clear();
        assertThat(field(ok(post("/auth/me/phone/send-code", map("newPhone", newPhone), who)), "secondCodeTo")).isEqualTo("EMAIL");
        return email;
    }

    private Reply change(UUID who, String newPhone) {
        String email = sendCodes(who, newPhone);
        return post("/auth/me/phone", map("newPhone", newPhone, "phoneCode", codeSentTo(LAST_SMS, newPhone), "secondCode",
                codeSentTo(LAST_EMAIL, email)), who);
    }

    private Reply recover(UUID who, String newPhone) {
        String email = email(who);
        ok(signedOut("/auth/recover/start", map("email", email, "newPhone", newPhone)));
        return signedOut("/auth/recover/complete", map("email", email, "emailCode", codeSentTo(LAST_EMAIL, email), "newPhone", newPhone,
                "phoneCode", codeSentTo(LAST_SMS, newPhone)));
    }

    private Reply signedOut(String path, Object body) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body).exchange((rq, res) -> read(res));
    }

    private Reply edit(UUID boss, UUID who, String name, String phone) {
        Map<String, Object> now = jdbc.queryForMap("SELECT admin_version, email FROM users WHERE id = ?", who);
        return put("/admin/team/" + who, map("version", now.get("admin_version"), "phone", phone, "email", now.get("email"), "name", name,
                "role", "ADMIN", "designation", "SUPPORT", "pincodes", List.of()), boss);
    }

    /** The email that says the number changed; it goes out in the background, after the one with the code. */
    private String movedEmail(UUID who) {
        String email = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, who);
        long until = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < until) {
            String last = CapturingSenders.LAST_EMAIL.get(email);
            if (last != null && last.contains("the phone number ending") && last.contains("signed out")) {
                return last;
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("no email about the change: " + LAST_EMAIL.get(email));
    }
}
