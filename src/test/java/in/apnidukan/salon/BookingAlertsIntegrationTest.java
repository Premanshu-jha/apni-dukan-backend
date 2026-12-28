package in.apnidukan.salon;

import in.apnidukan.notifications.service.NotificationSendJob;
import in.apnidukan.notifications.service.TeamWorkJob;
import in.apnidukan.salon.service.BookingAlertJob;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.RecordingPushes;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static in.apnidukan.support.RecordingPushes.PUSHED;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A new booking that reached no phone of its salon: found out, told to our team once, and gone when the salon saw it or our team called
 * (scenarios 69). "Now" is Wednesday 30 Dec 2026, 12:00 in India; the booking is at 2:30 PM.
 */
@Import(RecordingPushes.class)
class BookingAlertsIntegrationTest extends SalonPageTestBase {

    static final Instant START = Instant.parse("2026-12-30T09:00:00Z");
    static final String BOSS_EMAIL = "boss@test.in";

    @Autowired NotificationSendJob sendJob;
    @Autowired BookingAlertJob job;
    @Autowired TeamWorkJob teamJob;

    private UUID boss;

    @BeforeEach
    void team() {
        boss = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', email = ?, email_verified_at = now() WHERE id = ?", BOSS_EMAIL, boss);
        jdbc.update("UPDATE users SET name = 'Ramesh' WHERE id = ?", owner);
        PUSHED.clear();
        CapturingSenders.EMAILS_SENT.clear();
        CapturingSenders.LAST_EMAIL.clear();
    }

    @AfterEach
    void pushesWork() {
        RecordingPushes.failing = false;
    }

    // ---------- when it is known ----------

    @Test
    void noDeviceAtAllIsKnownAtTheFirstTryAndOurTeamSeesWhomToCall() {
        jdbc.update("INSERT INTO salon_public_numbers (shop_id, owner_id, same, number, landline, confirmed_at, answered_at) "
                + "VALUES (?, ?, false, '04023456789', true, now(), now())", salon, owner);
        agree(owner, "2026-12-28");
        String id = book(START, asha);
        job.runOnce();
        assertThat(bookings()).as("not sent yet: nobody knows").isEmpty();
        sendJob.runOnce();
        job.runOnce();
        Object b = bookings().get(0);
        assertThat(field(b, "bookingId")).isEqualTo(id);
        assertThat(field(b, "salonName")).isEqualTo("New Look");
        assertThat(field(b, "publicNumber")).isEqualTo("04023456789");
        assertThat(field(b, "ownerName")).isEqualTo("Ramesh");
        assertThat(field(b, "ownerNumber")).isEqualTo(phone(owner));
        assertThat(field(b, "startsAt")).isEqualTo(START.toString());
        assertThat(field(b, "services")).isEqualTo(List.of("Haircut"));
        assertThat(field(b, "barber")).isEqualTo("Ravi");
        assertThat(field(b, "why")).isEqualTo("NO_PHONE");
        assertThat(field(b, "moved")).isEqualTo(false);
        assertThat(field(list(), "notSending")).isNull();
        // Not for a field agent, nor for anybody outside the team
        UUID agent = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        assertThat(get("/admin/unreached-bookings", agent).code()).isEqualTo("SUPPORT_ONLY");
        assertThat(post("/admin/unreached-bookings/called", map("bookingIds", List.of(id)), agent).code()).isEqualTo("SUPPORT_ONLY");
        assertThat(get("/admin/unreached-bookings", owner).status()).isIn(403, 404);
    }

    @Test
    void onePhoneIsEnoughWhoeverHasIt() {
        UUID sunil = person();
        TestData.member(jdbc, salon, sunil, "HELPER");
        RecordingPushes.devices(jdbc, sunil, "sunil");
        book(START, asha);
        round();
        assertThat(bookings()).isEmpty();
        assertThat(count("booking_alerts")).as("nothing is kept of one that arrived").isZero();
    }

    @Test
    void aServiceThatRefusesIsToldAfterTwoMinutesAndLeavesTheListWhenALaterTryArrives() {
        RecordingPushes.devices(jdbc, owner, "owner");
        RecordingPushes.failing = true;
        book(START, asha);
        round();
        CLOCK.set(NOW.plusSeconds(61));
        round();
        assertThat(bookings()).as("two tries refused, a minute apart").isEmpty();
        CLOCK.set(NOW.plusSeconds(120));
        round();
        assertThat(field(bookings().get(0), "why")).isEqualTo("NOT_SENT");
        RecordingPushes.failing = false;
        CLOCK.set(NOW.plus(Duration.ofMinutes(7)));
        round();
        assertThat(bookings()).isEmpty();
        assertThat(count("booking_alerts WHERE over = 'REACHED'")).isEqualTo(1);
    }

    @Test
    void refusedUntilWeGaveUpStaysOnTheListAndOneThatIsCancelledOrStartedLeavesIt() {
        RecordingPushes.devices(jdbc, owner, "owner");
        RecordingPushes.failing = true;
        String id = book(START, asha);
        for (int minute : new int[] {0, 2, 8, 24}) {
            CLOCK.set(NOW.plus(Duration.ofMinutes(minute)));
            round();
        }
        assertThat(count("notification_jobs WHERE type = 'SALON_NEW_BOOKING' AND status = 'FAILED'")).isEqualTo(1);
        assertThat(count("booking_alerts WHERE decided AND why = 'NOT_SENT'")).isEqualTo(1);
        assertThat(bookings()).hasSize(1);
        ok(post("/bookings/" + id + "/cancel", null, asha));
        assertThat(bookings()).isEmpty();
        String other = book(START, asha);
        round();
        jdbc.update("UPDATE booking_alerts SET missed_at = now(), why = 'NOT_SENT' WHERE missed_at IS NULL");
        assertThat(bookings()).hasSize(1);
        CLOCK.set(START.plus(Duration.ofMinutes(10)));
        assertThat(bookings()).as("the time isn't kept any more: " + other).isEmpty();
    }

    @Test
    void aMoveThatReachesNobodyIsToldToo() {
        RecordingPushes.devices(jdbc, owner, "owner");
        String id = book(START, asha);
        round();
        jdbc.update("DELETE FROM push_subscriptions");   // signed out since
        Instant later = START.plus(Duration.ofHours(1));
        ok(post("/bookings/" + id + "/reschedule", map("startAt", later.toString()), asha));
        round();
        Object b = bookings().get(0);
        assertThat(field(b, "moved")).isEqualTo(true);
        assertThat(field(b, "startsAt")).isEqualTo(later.toString());
        // Called, and she moves it once more: they don't know that
        ok(post("/admin/unreached-bookings/called", map("bookingIds", List.of(id)), support));
        ok(post("/bookings/" + id + "/reschedule", map("startAt", START.toString()), asha));
        round();
        assertThat(field(bookings().get(0), "moved")).isEqualTo(true);
        // One that is moved while nobody there knew of it at all is a new booking for them
        UUID venu = person();
        String his = book(START.plus(Duration.ofHours(3)), venu);
        round();
        ok(post("/bookings/" + his + "/reschedule", map("startAt", START.plus(Duration.ofHours(4)).toString()), venu));
        round();
        assertThat(field(bookings().get(1), "bookingId")).isEqualTo(his);
        assertThat(field(bookings().get(1), "moved")).isEqualTo(false);
    }

    // ---------- when it leaves the list ----------

    @Test
    void itIsGoneWhenTheSalonHasItOnAScreen() {
        book(START, asha);
        String tomorrow = book(START.plus(Duration.ofDays(1)), asha);
        round();
        assertThat(bookings()).hasSize(2);
        ok(get("/salon/day", owner));
        eventually(1);
        assertThat(field(bookings().get(0), "bookingId")).as("today's day doesn't show tomorrow's").isEqualTo(tomorrow);
        ok(get("/salon/upcoming", owner));
        eventually(0);
        assertThat(count("booking_alerts WHERE over = 'SEEN'")).isEqualTo(2);
    }

    @Test
    void whoHasTheDayOpenAnywaySawItBeforeWeEverAsk() {
        Object seq = field(ok(get("/salon/day", owner)), "seq");
        book(START, asha);
        ok(get("/salon/day?since=" + seq, owner));   // the app's next look, half a minute later
        long until = System.currentTimeMillis() + 5_000;
        while (count("booking_alerts") > 0 && System.currentTimeMillis() < until) {
            Thread.onSpinWait();
        }
        round();
        assertThat(count("booking_alerts")).isZero();
        assertThat(bookings()).isEmpty();
    }

    @Test
    void calledIsForEverybodyAndTwiceIsNoError() throws Exception {
        String one = book(START, asha);
        String two = book(START.plus(Duration.ofHours(1)), asha);
        round();
        for (Reply r : together(() -> post("/admin/unreached-bookings/called", map("bookingIds", List.of(one)), support),
                () -> post("/admin/unreached-bookings/called", map("bookingIds", List.of(one)), boss))) {
            assertThat(((List<?>) field(ok(r), "bookings"))).hasSize(1);
        }
        assertThat(field(bookings().get(0), "bookingId")).isEqualTo(two);
        assertThat(count("booking_alerts WHERE over = 'CALLED' AND called_by IS NOT NULL")).isEqualTo(1);
        assertThat(post("/admin/unreached-bookings/called", map("bookingIds", List.of()), support).code()).isEqualTo("VALIDATION_FAILED");
        ok(post("/admin/unreached-bookings/called", map("bookingIds", List.of(UUID.randomUUID())), support));
    }

    // ---------- our team is told ----------

    @Test
    void ourTeamIsToldOnceABookingWithoutAnyNumberAndByEmailToo() {
        browser(support, "support");
        book(START, asha);
        round();
        assertThat(teamPushes()).singleElement().satisfies(p -> assertThat(p).contains("Call New Look now")
                .contains("A booking for today, 2:30 PM (in 2 hours) reached no phone there.").contains("\"url\":\"/\"")
                .doesNotContain(phone(owner)));
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 1);
        assertThat(CapturingSenders.LAST_EMAIL.get(BOSS_EMAIL)).contains("- New Look: today, 2:30 PM (in 2 hours)")
                .doesNotContain(phone(owner));
        round();
        assertThat(teamPushes()).hasSize(1);
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 1);
        // Another one five minutes later: told at once, by email once ten minutes are over
        CLOCK.set(NOW.plus(Duration.ofMinutes(5)));
        book(START.plus(Duration.ofHours(1)), asha);
        round();
        assertThat(teamPushes()).hasSize(2);
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 1);
        CLOCK.set(NOW.plus(Duration.ofMinutes(10)));
        round();
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 2);
        assertThat(CapturingSenders.LAST_EMAIL.get(BOSS_EMAIL)).contains("3:30 PM").doesNotContain("2:30 PM");
    }

    @Test
    void itRingsAndIsMailedAgainAnHourBeforeWhileNobodyHasCalled() {
        browser(support, "support");
        String one = book(START, asha);
        String two = book(START.plus(Duration.ofHours(1)), person());
        round();
        assertThat(teamPushes()).hasSize(2);
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 1);
        ok(post("/admin/unreached-bookings/called", map("bookingIds", List.of(two)), support));
        CLOCK.set(START.minus(Duration.ofMinutes(61)));
        round();
        assertThat(teamPushes()).hasSize(2);
        CLOCK.set(START.minus(Duration.ofMinutes(60)));
        round();
        round();
        assertThat(teamPushes()).hasSize(3).last().satisfies(p -> assertThat(p).contains("2:30 PM (in 1 hour)"));
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 2);
        assertThat(CapturingSenders.LAST_EMAIL.get(BOSS_EMAIL)).contains("2:30 PM (in 1 hour)").doesNotContain("3:30 PM");
        CLOCK.set(START.minus(Duration.ofMinutes(30)));
        round();
        assertThat(teamPushes()).as("never a third time: " + one).hasSize(3);
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 2);
    }

    // ---------- nobody answers ----------

    @Test
    void whenNobodyAnswersTheCustomersNumberIsShownForANearVisitAndEveryLookIsLogged() {
        jdbc.update("UPDATE users SET name = 'Asha Reddy' WHERE id = ?", asha);
        String id = book(START.plus(Duration.ofHours(1)), asha);
        String path = "/admin/unreached-bookings/" + id + "/customer-number";
        assertThat(post(path, null, support).code()).as("nobody knows yet whether it arrived").isEqualTo("NOT_WAITING");
        round();
        assertThat(field(bookings().get(0), "customerName")).isEqualTo("Asha");
        assertThat(ok(get("/admin/unreached-bookings", support)).toString()).doesNotContain(phone(asha));
        Reply early = post(path, null, support);
        assertThat(early.code()).as("in 3 and a half hours").isEqualTo("TOO_EARLY");
        assertThat(early.text()).contains(NOW.plus(Duration.ofMinutes(30)).toString());
        CLOCK.set(NOW.plus(Duration.ofMinutes(30)));
        assertThat(ok(post(path, null, support))).isEqualTo(map("name", "Asha", "phone", phone(asha)));
        assertThat(count("admin_events WHERE event = 'CUSTOMER_NUMBER_SHOWN' AND by_user = '" + support + "' AND phone IS NULL")).isEqualTo(1);
        assertThat(count("appointment_events WHERE event = 'NUMBER_SHOWN' AND appointment_id = '" + id + "'")).isEqualTo(1);
        UUID agent = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'FIELD_AGENT' WHERE id = ?", agent);
        assertThat(post(path, null, agent).code()).isEqualTo("SUPPORT_ONLY");
        assertThat(post(path, null, owner).status()).isIn(403, 404);
        ok(post("/admin/unreached-bookings/called", map("bookingIds", List.of(id)), support));
        assertThat(post(path, null, support).code()).isEqualTo("NOT_WAITING");
        assertThat(count("admin_events WHERE event = 'CUSTOMER_NUMBER_SHOWN'")).isEqualTo(1);
    }

    @Test
    void whoLooksAtManyNumbersIsToldToTheSuperAdminsAndThereIsAnEndToItEachDay() {
        CapturingSenders.ALERTS.clear();
        jdbc.update("UPDATE users SET name = 'Kiran' WHERE id = ?", support);
        String id = book(START, asha);
        round();
        String path = "/admin/unreached-bookings/" + id + "/customer-number";
        for (int i = 0; i < 10; i++) {
            ok(post(path, null, support));
        }
        assertThat(alerts(1, 300)).as("ten in a day may be").isEmpty();
        ok(post(path, null, support));
        ok(post(path, null, support));
        assertThat(alerts(1, 5_000)).singleElement().satisfies(a -> {
            assertThat(a.subject()).isEqualTo("Clozest security: many customers' numbers looked at by Kiran");
            assertThat(a.body()).contains("11 customers' numbers").contains("the limit is 60").doesNotContain(phone(asha));
        });
        // 60 in 24 hours, whatever the hour allows; another one of the team still can
        redis.opsForValue().set("rl:unreached-number-day:" + support, "60");
        Reply enough = post(path, null, support);
        assertThat(enough.status()).isEqualTo(429);
        assertThat(enough.text()).contains("in a day");
        ok(post(path, null, boss));
        assertThat(count("admin_events WHERE event = 'CUSTOMER_NUMBER_SHOWN'")).as("each look, no refusal").isEqualTo(13);
    }

    /** Nikhil's N10: the 11th look isn't saved (she has just deleted her account), and the 12th told nobody. */
    @Test
    void theSuperAdminsAreToldByTheFirstLookThatIsSavedWhenTheEleventhIsnt() {
        CapturingSenders.ALERTS.clear();
        String id = book(START, asha);
        round();
        String path = "/admin/unreached-bookings/" + id + "/customer-number";
        for (int i = 0; i < 10; i++) {
            ok(post(path, null, support));
        }
        String number = phone(asha);
        jdbc.update("UPDATE users SET phone = NULL, deleted_at = now() WHERE id = ?", asha);
        assertThat(post(path, null, support).code()).isEqualTo("NOT_WAITING");
        assertThat(alerts(1, 300)).as("nothing was shown").isEmpty();
        jdbc.update("UPDATE users SET phone = ?, deleted_at = NULL WHERE id = ?", number, asha);
        ok(post(path, null, support));
        ok(post(path, null, support));
        assertThat(alerts(2, 1_000)).as("once").singleElement().satisfies(a -> assertThat(a.body()).contains("12 customers' numbers"));
    }

    private static List<CapturingSenders.Email> alerts(int wanted, long withinMs) {
        long until = System.currentTimeMillis() + withinMs;
        while (CapturingSenders.ALERTS.size() < wanted && System.currentTimeMillis() < until) {
            Thread.onSpinWait();
        }
        return List.copyOf(CapturingSenders.ALERTS);
    }

    @Test
    void aMoveWhileSomebodyLooksAtTheOldDayIsStillWatched() {
        String id = book(START, asha);
        List<in.apnidukan.salon.repo.BookingAlertStore.Watched> onScreen = store.unseen(salon);
        assertThat(onScreen).hasSize(1);
        CLOCK.set(NOW.plusSeconds(1));
        ok(post("/bookings/" + id + "/reschedule", map("startAt", START.plus(Duration.ofHours(1)).toString()), asha));
        store.seen(onScreen, CLOCK.instant());
        round();
        assertThat(bookings()).as("nobody there knows the new time").hasSize(1);
        store.seen(store.unseen(salon), CLOCK.instant());
        assertThat(bookings()).isEmpty();
    }

    @Test
    void aBookingNobodyThereKnewOfIsNeverHeldAgainstTheCustomer() {
        // Missed, marked by itself
        book(START, asha);
        round();
        CLOCK.set(START.plus(Duration.ofMinutes(11)));
        autoEnd.runOnce();
        assertThat(count("appointments WHERE status = 'NO_SHOW'")).isEqualTo(1);
        assertThat(count("customer_strikes")).isZero();
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'CANT_FIND_NOT_COUNTED'", String.class))
                .isEqualTo("Your booking at 2:30 PM hadn't reached New Look in time, so it doesn't count as missed.");
        // The salon opens the app only after it began, and taps No-show
        Instant next = START.plus(Duration.ofHours(1));
        String late = book(next, asha);
        round();
        CLOCK.set(next.plus(Duration.ofMinutes(9)));
        ok(get("/salon/day", owner));
        eventually(0);
        CLOCK.set(next.plus(Duration.ofMinutes(10)));
        ok(post("/salon/appointments/" + late + "/no-show", null, owner));
        assertThat(count("customer_strikes")).isZero();
        assertThat(count("appointment_events WHERE event = 'NO_SHOW' AND detail LIKE 'not counted: nobody at the salon knew%'")).isEqualTo(1);
    }

    @Test
    void cancelledLateItDoesntCountEitherAndOnceSomebodyThereKnowsItDoes() {
        String id = book(START, asha);
        round();
        CLOCK.set(START.minus(Duration.ofMinutes(20)));
        assertThat(field(ok(post("/bookings/" + id + "/cancel", null, asha)), "countedAsLate")).isEqualTo(false);
        assertThat(count("customer_strikes")).isZero();
        // Our team spoke to them before it began: as any other booking
        String called = book(START.plus(Duration.ofHours(2)), asha);
        round();
        ok(post("/admin/unreached-bookings/called", map("bookingIds", List.of(called)), support));
        CLOCK.set(START.plus(Duration.ofMinutes(131)));
        autoEnd.runOnce();
        assertThat(count("customer_strikes WHERE kind = 'NO_SHOW'")).isEqualTo(1);
    }

    @Autowired in.apnidukan.salon.service.AutoEndJob autoEnd;

    @Test
    void atNightNobodyIsWokenBeforeTheSalonCanBeCalled() {
        browser(support, "support");
        CLOCK.set(Instant.parse("2026-12-30T18:00:00Z"));   // 11:30 PM
        book(Instant.parse("2026-12-31T06:30:00Z"), asha);
        round();
        assertThat(bookings()).as("whoever looks sees it").hasSize(1);
        assertThat(teamPushes()).isEmpty();
        CLOCK.set(Instant.parse("2026-12-31T02:29:00Z"));
        round();
        assertThat(teamPushes()).isEmpty();
        assertThat(CapturingSenders.EMAILS_SENT).isEmpty();
        CLOCK.set(Instant.parse("2026-12-31T02:30:00Z"));   // 8 AM
        round();
        assertThat(teamPushes()).hasSize(1);
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 1);
    }

    @Test
    void aPushServiceThatIsDownIsOneMessageNotAHundred() {
        browser(support, "support");
        for (int i = 0; i < 4; i++) {
            UUID his = person();
            UUID shop = UUID.randomUUID();
            TestData.salon(jdbc, shop, his);
            jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true, name = ? WHERE id = ?", "Salon " + i, shop);
            UUID cut = service(shop, "Haircut", 20_000, 0);
            for (int day = 1; day <= 7; day++) {
                jdbc.update("INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at) VALUES (?, ?, ?, 540, 1260, now())",
                        UUID.randomUUID(), shop, day);
            }
            staff(shop, "Barber " + i, cut);
            RecordingPushes.devices(jdbc, his, "owner" + i);
            if (i == 0) {
                RecordingPushes.failing = true;
            }
            ok(booked(START, person(), shop, cut, null));
        }
        sendJob.runOnce();
        CLOCK.set(NOW.plusSeconds(120));
        sendJob.runOnce();
        job.runOnce();
        assertThat(field(list(), "notSending")).isEqualTo(java.util.Map.of("salons", 4, "bookings", 4));
        RecordingPushes.failing = false;   // our team's browser hears from another service
        teamJob.runOnce();
        assertThat(count("notification_jobs WHERE type LIKE 'TEAM_NOT_%'")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT body FROM notification_jobs WHERE type = 'TEAM_NOT_SENDING'", String.class))
                .isEqualTo("4 bookings of 4 salons in the last hour. Most likely our side.");
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 1);
        assertThat(CapturingSenders.LAST_EMAIL.get(BOSS_EMAIL)).contains("4 bookings of 4 salons");
        // A salon without any phone is still told by itself
        RecordingPushes.failing = true;
        CLOCK.set(NOW.plus(Duration.ofMinutes(30)));
        book(START, asha);
        sendJob.runOnce();
        job.runOnce();
        teamJob.runOnce();
        assertThat(count("notification_jobs WHERE type = 'TEAM_NOT_SENDING'")).isEqualTo(1);
        assertThat(count("booking_alerts WHERE why = 'NO_PHONE'")).isEqualTo(1);
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 1);
        assertThat(count("notification_jobs WHERE type = 'TEAM_NOT_REACHED'")).isEqualTo(1);
        // Less than 2 hours to go: each rings by itself, though it is our side (four at once are one notification), and is mailed at once
        CLOCK.set(NOW.plus(Duration.ofMinutes(31)));
        teamJob.runOnce();
        job.runOnce();
        assertThat(count("notification_jobs WHERE type = 'TEAM_NOT_REACHED'")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT body FROM notification_jobs WHERE type = 'TEAM_NOT_REACHED'", String.class))
                .contains("4 bookings reached no phone.");
        assertThat(CapturingSenders.EMAILS_SENT).containsEntry(BOSS_EMAIL, 2);
    }

    @Test
    void whatIsOldIsForgottenAndTwoServersAtOnceDoNoHarm() throws Exception {
        book(START, asha);
        sendJob.runOnce();
        together(() -> {
            job.runOnce();
            return get("/admin/unreached-bookings", support);
        }, () -> {
            job.runOnce();
            return get("/admin/unreached-bookings", support);
        });
        assertThat(count("booking_alerts WHERE missed_at IS NOT NULL")).isEqualTo(1);
        jdbc.update("UPDATE booking_alerts SET queued_at = queued_at - interval '46 days'");
        assertThat(store.forget(NOW.minus(Duration.ofDays(45)), 10)).isEqualTo(1);
    }

    @Autowired in.apnidukan.salon.repo.BookingAlertStore store;

    // ---------- helpers ----------

    private void round() {
        sendJob.runOnce();
        job.runOnce();
        teamJob.runOnce();
        sendJob.runOnce();
    }

    private Object list() {
        return ok(get("/admin/unreached-bookings", support));
    }

    private List<?> bookings() {
        return (List<?>) field(list(), "bookings");
    }

    /** What the salon saw is written in the background. */
    private void eventually(int left) {
        long until = System.currentTimeMillis() + 5_000;
        while (bookings().size() != left && System.currentTimeMillis() < until) {
            Thread.onSpinWait();
        }
        assertThat(bookings()).hasSize(left);
    }

    private static List<String> teamPushes() {
        return PUSHED.stream().filter(p -> p.contains("\"TEAM_")).toList();
    }

    /** This person's browser with notifications on, on the admin website. */
    private void browser(UUID who, String name) {
        UUID session = UUID.randomUUID();
        jdbc.update("INSERT INTO refresh_tokens (id, user_id, token_hash, created_at, expires_at, session_id) VALUES (?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), who, session.toString().replace("-", ""), Timestamp.from(NOW), Timestamp.from(NOW.plus(Duration.ofDays(30))),
                session);
        jdbc.update("INSERT INTO admin_push_devices (id, user_id, session_id, endpoint, p256dh, auth, created_at) VALUES (?, ?, ?, ?, 'p', 'a', ?)",
                UUID.randomUUID(), who, session, "team-" + name, Timestamp.from(NOW));
    }

    private String book(Instant at, UUID who) {
        return (String) field(ok(booked(at, who, salon, haircut, ravi)), "id");
    }

    private Reply booked(Instant at, UUID who, UUID shop, UUID service, UUID with) {
        return http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(who));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(MediaType.APPLICATION_JSON).body(with == null
                ? map("salonId", shop, "serviceIds", List.of(service), "startAt", at.toString())
                : map("salonId", shop, "serviceIds", List.of(service), "startAt", at.toString(), "staffId", with)).exchange((rq, res) -> read(res));
    }
}
