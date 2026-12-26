package in.apnidukan.salon;

import in.apnidukan.common.context.OnlineBookings;
import in.apnidukan.salon.service.NumberNotices;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The policy is in force on 28 Dec 2026; a salon live before stops on 10 Jan 2027 without a number. */
class NumberNoticesIntegrationTest extends SalonPageTestBase {

    private static final String BY_DAY = "SALON_NUMBER_NEEDED|Which number can customers call?|From 10 Jan 2027, a salon without a number takes "
            + "no new online bookings. Choose yours now, it takes a minute. Bookings already made stay.";
    private static final String STOPPED = "SALON_NUMBER_NEEDED|Which number can customers call?|Your salon takes no new online bookings until "
            + "you choose it. Bookings already made stay.";
    private static final String REMINDER = "SALON_NUMBER_REMINDER|Choose your number for customers|From 10 Jan 2027, your salon takes no new "
            + "online bookings without it. Bookings already made stay.";

    @DynamicPropertySource
    static void inForce(DynamicPropertyRegistry registry) {
        registry.add("app.policy.partner-version", () -> "2026-12-28");
        registry.add("app.policy.number-needed-from", () -> "2027-01-10");
    }

    @Autowired NumberNotices notices;

    @BeforeEach
    void before() {
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?)", salon);
    }

    private static void at(String india) {
        CLOCK.set(Instant.parse(india + ":00+05:30"));
    }

    private UUID another(boolean liveBefore, String status) {
        UUID who = person();
        UUID shop = UUID.randomUUID();
        TestData.salon(jdbc, shop, who);
        jdbc.update("UPDATE shops SET status = ?, ever_approved = true WHERE id = ?", status, shop);
        if (liveBefore) {
            jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?)", shop);
        }
        return who;
    }

    /** Siddharth's S3: approved by the server from before this round, which keeps no such list. */
    @Test
    void aSalonAnOlderServerApprovedBeforeThePolicyKeepsItsDays() {
        UUID before = another(false, "APPROVED");
        UUID after = another(false, "APPROVED");
        approvedAt(before, "2026-12-27T18:00:00+05:30");
        approvedAt(after, "2026-12-28T00:00:00+05:30");
        at("2026-12-28T09:00");
        notices.runOnce();
        assertThat(told(before)).containsExactly(BY_DAY);
        assertThat(told(after)).containsExactly(STOPPED);
        assertThat(count("salon_number_grace")).isEqualTo(2);
        assertThat(notices.keepWhoWasLive()).isZero();
    }

    /** Siddharth's R1: the job that keeps the list of those live before puts back nobody who took his number back. */
    @Test
    void whoTookHisNumberBackStaysStoppedAlsoWithTheJobAtTheSameMoment() throws Exception {
        UUID who = another(true, "APPROVED");
        UUID shop = jdbc.queryForObject("SELECT shop_id FROM shop_members WHERE user_id = ?", UUID.class, who);
        approvedAt(who, "2026-12-20T10:00:00+05:30");
        at("2026-12-28T09:00");
        for (int i = 0; i < 10; i++) {
            jdbc.update("DELETE FROM salon_public_numbers");
            jdbc.update("DELETE FROM salon_number_grace WHERE shop_id = ?", shop);   // as an older server leaves it
            List<Reply> both = together(() -> {
                new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s ->
                        numbers.takeBack(shop, who, CLOCK.instant()));
                return new Reply(200, null, "");
            }, () -> new Reply(notices.keepWhoWasLive() >= 0 ? 200 : 500, null, ""));
            assertThat(both).extracting(Reply::status).containsExactly(200, 200);
            notices.keepWhoWasLive();
            assertThat(numbers.liveBefore(shop)).as("bookings stay stopped").isFalse();
        }
        numbers.same(shop, who, CLOCK.instant());
        notices.keepWhoWasLive();
        assertThat(numbers.liveBefore(shop)).as("he chose one again").isTrue();
    }

    /** Neha's S2: he pays, and customers still can't book: the receipt must not say they can. */
    @Test
    void whatTheReceiptSaysCustomersCanDo() {
        at("2026-12-28T12:00");
        UUID who = another(false, "APPROVED");
        UUID shop = jdbc.queryForObject("SELECT shop_id FROM shop_members WHERE user_id = ?", UUID.class, who);
        assertThat(online.of(shop)).isEqualTo(OnlineBookings.State.NO_NUMBER);
        numbers.next(shop, who, "04027840000", true, CLOCK.instant());
        assertThat(online.of(shop)).as("he did his part").isEqualTo(OnlineBookings.State.OUR_CALL);
        agree(who, "2026-12-28");
        numbers.same(shop, who, CLOCK.instant());
        assertThat(online.of(shop)).isEqualTo(OnlineBookings.State.ON);
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, now())", shop,
                java.sql.Timestamp.from(CLOCK.instant().plusSeconds(60)), who);
        assertThat(online.of(shop)).isEqualTo(OnlineBookings.State.PAUSED);
        CLOCK.advance(java.time.Duration.ofSeconds(60));
        assertThat(online.of(shop)).isEqualTo(OnlineBookings.State.ON);
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", shop);
        assertThat(online.of(shop)).isEqualTo(OnlineBookings.State.NOT_LIVE);
        jdbc.update("DELETE FROM salon_number_grace WHERE shop_id = ?", salon);
        assertThat(online.of(salon)).isEqualTo(OnlineBookings.State.NO_NUMBER);
    }

    /** Lakshmi's note: "stays open for bookings" only to a salon that takes bookings (one that hasn't paid: SubscriptionIntegrationTest). */
    @Test
    void whoTakesNoBookingsIsntToldTheSalonStaysOpen() throws java.io.IOException {
        agree(owner, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        takeAnInsidePhotoOff(1);
        jdbc.update("INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) VALUES (?, ?, ?, now())", salon,
                java.sql.Timestamp.from(NOW.plus(java.time.Duration.ofDays(1))), owner);
        takeAnInsidePhotoOff(2);
        jdbc.update("DELETE FROM salon_pauses");
        jdbc.update("UPDATE shops SET status = 'SUSPENDED' WHERE id = ?", salon);
        takeAnInsidePhotoOff(3);
        jdbc.update("UPDATE shops SET status = 'APPROVED' WHERE id = ?", salon);
        jdbc.update("DELETE FROM salon_public_numbers");
        jdbc.update("DELETE FROM salon_number_grace");
        takeAnInsidePhotoOff(4);

        String only = "SALON_PHOTO_TAKEN_OFF|We took a photo of your salon down|Take another one, and we look at it soon.";
        assertThat(told(owner)).filteredOn(t -> t.startsWith("SALON_PHOTO_TAKEN_OFF|")).as("open, paused, not live, no number")
                .containsExactly(only + " Your salon stays open for bookings.", only, only, only);
    }

    private void takeAnInsidePhotoOff(int n) throws java.io.IOException {
        UUID file = UUID.fromString((String) field(ok(upload("SHOP_PHOTO", owner, in.apnidukan.salon.service.TestPictures.jpeg(n))), "id"));
        jdbc.update("INSERT INTO shop_photos (shop_id, kind, file_id, position, state, in_use, shown, added_at) VALUES (?, 'INSIDE', ?, 1, 'OK', "
                + "true, true, now())", salon, file);
        CLOCK.advance(java.time.Duration.ofMinutes(1));
        ok(post("/admin/salon-checks/salons/" + salon + "/shop-photos/" + file + "/take-off", map("reason", "NOT_ALLOWED", "note", "Mail, CLZ-1042"),
                support));
    }

    @Autowired OnlineBookings online;
    @Autowired in.apnidukan.salon.repo.PublicNumberStore numbers;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    private void approvedAt(UUID who, String at) {
        jdbc.update("INSERT INTO shop_events (id, shop_id, at, by_admin, event) SELECT gen_random_uuid(), shop_id, ?::timestamptz, true, 'APPROVED' "
                + "FROM shop_members WHERE user_id = ?", at, who);
    }

    @Test
    void oneNoticeOnTheDayAndOneReminderTwoDaysBefore() {
        UUID isNew = another(false, "APPROVED");
        UUID waiting = another(false, "PENDING_VISIT");
        UUID settled = another(true, "APPROVED");
        agree(settled, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), settled));
        UUID landline = another(true, "APPROVED");
        ok(put("/salon/public-number", map("number", "040 2345 6789", "landline", true), landline));

        at("2026-12-28T08:59");
        assertThat(notices.runOnce()).as("not before 9").isZero();
        at("2026-12-28T09:00");
        assertThat(notices.runOnce()).isEqualTo(2);
        assertThat(notices.runOnce()).isZero();
        assertThat(told(owner)).containsExactly(BY_DAY);
        assertThat(told(isNew)).containsExactly(STOPPED);
        for (UUID quiet : List.of(waiting, settled, landline)) {
            assertThat(told(quiet)).isEmpty();
        }
        assertThat(count("notification_jobs WHERE channel <> 'PUSH'")).as("no SMS").isZero();

        at("2027-01-07T20:59");
        assertThat(notices.runOnce()).isZero();
        at("2027-01-08T21:00");
        assertThat(notices.runOnce()).as("not from 9 PM").isZero();
        at("2027-01-08T09:00");
        UUID late = another(true, "APPROVED");   // was never told
        assertThat(notices.runOnce()).isEqualTo(3);
        assertThat(told(landline)).containsExactly("SALON_NUMBER_REMINDER|Your landline is waiting for our call|We still have to call it once. "
                + "If we don't reach you before 10 Jan 2027, new online bookings stop. To be safe, use the mobile number you sign in with for now. "
                + "You can change it later.");
        at("2027-01-09T12:00");
        assertThat(notices.runOnce()).isZero();
        assertThat(told(owner)).containsExactly(BY_DAY, REMINDER);
        assertThat(told(late)).as("only one of the two").containsExactly(REMINDER);
        at("2027-01-10T09:00");
        assertThat(notices.runOnce()).isZero();
    }

    @Test
    void ourTeamSeesFirstWhoLosesBookingsSoonest() {
        UUID noHurry = another(true, "APPROVED");   // customers see his sign-in number meanwhile
        agree(noHurry, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), noHurry));
        UUID stopped = another(false, "APPROVED");
        for (UUID who : List.of(noHurry, owner, stopped)) {
            CLOCK.set(CLOCK.instant().plusSeconds(60));
            ok(put("/salon/public-number", map("number", "040 2345 6789", "landline", true), who));
        }
        assertThat(toCall()).containsExactly("STOPPED null", "STOP_ON_A_DAY 2027-01-10", "ON null");
        at("2027-01-10T00:00");
        assertThat(toCall()).as("on the day; the longest waiting first").containsExactly("STOPPED null", "STOPPED null", "ON null");
        assertThat(field(((List<?>) ok(get("/admin/salon-checks/numbers", support))).get(0), "shopId")).isEqualTo(salon.toString());
    }

    private List<String> toCall() {
        return ((List<?>) ok(get("/admin/salon-checks/numbers", support))).stream().map(n -> field(n, "bookings") + " " + field(n, "stopsOn"))
                .toList();
    }

    @Test
    void whoeverChoseMeanwhileIsNotRemindedAndTheNextOwnerIsTold() {
        at("2026-12-28T10:00");
        assertThat(notices.runOnce()).isEqualTo(1);
        agree(owner, "2026-12-28");
        ok(put("/salon/public-number", map("sameAsSignIn", true), owner));
        at("2027-01-08T10:00");
        assertThat(notices.runOnce()).isZero();
        UUID next = person();
        jdbc.update("UPDATE shop_members SET user_id = ? WHERE shop_id = ? AND role = 'OWNER'", next, salon);
        assertThat(notices.runOnce()).isEqualTo(1);
        assertThat(told(next)).containsExactly(REMINDER);
    }

    @Test
    void twoServersAtOnceTellManyOwnersOnceEach() throws Exception {
        for (int i = 0; i < 230; i++) {   // more than one batch
            another(true, "APPROVED");
        }
        at("2026-12-28T10:00");
        List<Reply> both = together(() -> new Reply(notices.runOnce(), null, ""), () -> new Reply(notices.runOnce(), null, ""));
        int first = both.get(0).status() + both.get(1).status();
        assertThat(first + notices.runOnce()).isEqualTo(231);
        assertThat(count("notification_jobs WHERE type = 'SALON_NUMBER_NEEDED'")).isEqualTo(231);
        assertThat(count("(SELECT user_id FROM notification_jobs GROUP BY user_id HAVING count(*) > 1) x")).isZero();
    }

    @Test
    void inTheOwnersLanguageAndGoneWithTheSalonsMessages() {
        jdbc.update("UPDATE users SET language = 'hi' WHERE id = ?", owner);
        at("2026-12-28T10:00");
        notices.runOnce();
        assertThat(told(owner)).hasSize(1).first().asString().startsWith("SALON_NUMBER_NEEDED|ग्राहक किस नंबर पर कॉल करें?|").contains("2027");
    }
}
