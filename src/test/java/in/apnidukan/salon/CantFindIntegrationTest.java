package in.apnidukan.salon;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.common.context.SupportVisits;
import in.apnidukan.salon.service.AutoEndJob;
import in.apnidukan.salon.service.SalonPageCleanupJob;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "I can't find the salon". Asha has a haircut with Ravi at 1:00 PM in India (7:30 UTC) on 30 Dec 2026, kept until 1:10. The salon has
 * its owner, Sunil who helps, and Ravi and Lakshmi with sign-ins of their own.
 */
class CantFindIntegrationTest extends SalonPageTestBase {

    private static final Instant START = Instant.parse("2026-12-30T07:30:00Z");
    private static final Instant KEPT_UNTIL = START.plus(Duration.ofMinutes(10));

    @Autowired AutoEndJob ends;
    @Autowired SalonPageCleanupJob cleanup;
    @Autowired List<AccountDeletionListener> deletions;
    @Autowired PlatformTransactionManager transactions;
    @Autowired SupportVisits visits;

    private UUID sunil;
    private UUID raviLogin;
    private UUID lakshmiLogin;
    private String booking;

    @BeforeEach
    void people() {
        sunil = person();
        raviLogin = person();
        lakshmiLogin = person();
        TestData.member(jdbc, salon, sunil, "HELPER");
        TestData.member(jdbc, salon, raviLogin, "BARBER");
        TestData.member(jdbc, salon, lakshmiLogin, "BARBER");
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", raviLogin, ravi);
        jdbc.update("UPDATE salon_staff SET user_id = ? WHERE id = ?", lakshmiLogin, lakshmi);
        jdbc.update("UPDATE users SET name = 'Sunil' WHERE id = ?", sunil);
        jdbc.update("UPDATE users SET name = 'Asha' WHERE id = ?", asha);
        booking = book(START, asha);
        CLOCK.set(NOW.plus(Duration.ofMinutes(20)));   // cancelling isn't free any more for being new
    }

    private String book(Instant at, UUID who) {
        Reply r = http.post().uri("/bookings").headers(h -> {
            h.setBearerAuth(token(who));
            h.set("Idempotency-Key", UUID.randomUUID().toString());
        }).contentType(MediaType.APPLICATION_JSON).body(map("salonId", salon, "serviceIds", List.of(haircut), "startAt", at.toString(),
                "staffId", ravi)).exchange((rq, res) -> read(res));
        return (String) field(ok(r), "id");
    }

    private Reply send() {
        return post("/bookings/" + booking + "/cant-find", null, asha);
    }

    private Reply answer(String what, UUID who) {
        return post("/salon/appointments/" + booking + "/cant-find/answer", map("answer", what), who);
    }

    private Object lost() {
        return lost(booking);
    }

    private Object lost(String id) {
        return field(ok(get("/bookings/" + id, asha)), "cantFind");
    }

    private List<?> cards(UUID who) {
        return (List<?>) field(ok(get("/salon/day", who)), "cantFind");
    }

    private void at(Duration afterStart) {
        CLOCK.set(START.plus(afterStart));
    }

    private int waiting(String type) {
        return count("notification_jobs WHERE type = '" + type + "' AND status = 'PENDING' AND channel = 'PUSH'");
    }

    private int strikes() {
        return count("customer_strikes WHERE customer_id = '" + asha + "'");
    }

    @Test
    void fromThirtyMinutesBeforeTheOwnerTheHelperAndHisBarberAreToldOnce() throws Exception {
        at(Duration.ofMinutes(-30).minusMillis(1));
        assertThat(field(lost(), "state")).isEqualTo("NONE");
        assertThat(field(lost(), "canSend")).isEqualTo(false);
        Reply early = send();
        assertThat(early.status()).isEqualTo(409);
        assertThat(early.code()).isEqualTo("WRONG_STATUS");
        assertThat(early.details()).isEqualTo(Map.of("reason", "TOO_EARLY", "sendFrom", "2026-12-30T07:00:00Z"));

        at(Duration.ofMinutes(-30));
        assertThat(field(lost(), "canSend")).isEqualTo(true);
        Callable<Reply> tap = this::send;
        for (Reply r : together(tap, tap)) {
            assertThat(field(field(ok(r), "cantFind"), "state")).isEqualTo("SENT");
        }
        assertThat(count("salon_cant_find")).isEqualTo(1);
        for (UUID told : List.of(owner, sunil, raviLogin)) {
            assertThat(told(told).stream().filter(t -> t.startsWith("SALON_CANT_FIND")).toList())
                    .containsExactly("SALON_CANT_FIND|Asha can't find your salon|1:00 PM, Haircut. Tap to answer.");
        }
        assertThat(told(lakshmiLogin)).noneMatch(t -> t.startsWith("SALON_CANT_FIND"));
        assertThat(count("notification_jobs WHERE type LIKE '%CANT_FIND%' AND channel <> 'PUSH'")).as("no other channel").isZero();
        assertThat(jdbc.queryForObject("SELECT send_at FROM notification_jobs WHERE type = 'CANT_FIND_NO_ANSWER'", java.time.OffsetDateTime.class)
                .toInstant()).isEqualTo("2026-12-30T07:03:00Z");
        Object l = lost();
        assertThat(field(l, "noAnswerAt")).isEqualTo("2026-12-30T07:03:00Z");
        assertThat(field(l, "sendUntil")).isEqualTo("2026-12-30T07:40:00Z");
        assertThat(field(l, "canSend")).isEqualTo(false);
        Object home = ((List<?>) get("/me/bookings", asha).body()).get(0);
        assertThat(field(field(home, "cantFind"), "state")).isEqualTo("SENT");
    }

    @Test
    void seenThenTheFirstAnswerCounts() {
        at(Duration.ofMinutes(-5));
        ok(send());
        Object card = cards(owner).get(0);
        assertThat(field(card, "state")).isEqualTo("WAITING");
        assertThat(field(card, "customerName")).isEqualTo("Asha");
        assertThat(field(card, "customerPhone")).isEqualTo(phone(asha));
        assertThat(field(card, "services")).isEqualTo(List.of("Haircut"));
        assertThat(field(card, "keptUntil")).isEqualTo("2026-12-30T07:40:00Z");
        assertThat(field(lost(), "state")).as("only a card on the screen counts as seen").isEqualTo("SENT");
        assertThat(post("/salon/appointments/" + booking + "/cant-find/seen", null, sunil).status()).isEqualTo(204);
        assertThat(field(lost(), "state")).isEqualTo("SEEN");

        assertThat(answer("WILL_CALL", raviLogin).code()).as("a barber has no number").isEqualTo("NOT_ALLOWED");
        Object his = cards(raviLogin).get(0);
        assertThat(field(his, "customerPhone")).isNull();
        assertThat(field(his, "canCall")).isEqualTo(false);

        Object answered = ok(answer("COMING_OUT", sunil));
        assertThat(field(answered, "state")).isEqualTo("COMING_OUT");
        assertThat(field(answered, "answeredByMe")).isEqualTo(true);
        ok(answer("COMING_OUT", sunil));   // a double tap
        Reply second = answer("WILL_CALL", owner);
        assertThat(second.status()).isEqualTo(409);
        assertThat(second.code()).isEqualTo("ALREADY_ANSWERED");
        assertThat(second.details()).isEqualTo(Map.of("answer", "COMING_OUT", "answeredBy", "Sunil"));
        assertThat(field(cards(owner).get(0), "answeredBy")).isEqualTo("Sunil");

        assertThat(field(lost(), "state")).isEqualTo("COMING_OUT");
        assertThat(told(asha)).contains("CANT_FIND_ANSWERED|The salon is coming out|New Look: stay where you are.");
        assertThat(count("notification_jobs WHERE type = 'CANT_FIND_ANSWERED'")).isEqualTo(1);
        assertThat(waiting("CANT_FIND_NO_ANSWER")).isZero();
        assertThat(waiting("SALON_CANT_FIND")).as("nobody else is asked any more").isZero();
        CLOCK.set(KEPT_UNTIL);
        assertThat(cards(owner)).as("answered, and over").isEmpty();
    }

    /** Deepak's D3: a customer writes that the miss isn't fair, and our team sees what happened. */
    @Test
    void ourTeamSeesWhatBecameOfItAndTheCustomerHearsWhenAStrikeGoes() {
        UUID id = UUID.fromString(booking);
        assertThat(visits.findForTeam(List.of(id)).get(id).cantFind()).as("too early for it").isNull();
        at(Duration.ofMinutes(-5));
        assertThat(visits.findForTeam(List.of(id)).get(id).cantFind()).isEqualTo(new SupportVisits.NotFound(null, null, null, null, null,
                false, false, null, null));
        ok(send());
        Instant sent = CLOCK.instant();
        CLOCK.advance(Duration.ofMinutes(3));
        assertThat(visits.findForTeam(List.of(id)).get(id).cantFind().nobodyAnswered()).isTrue();
        ok(answer("COMING_OUT", sunil));
        Instant answered = CLOCK.instant();
        CLOCK.set(KEPT_UNTIL);
        ends.runOnce();
        SupportVisits.NotFound now = visits.findForTeam(List.of(id)).get(id).cantFind();
        assertThat(now.sentAt()).isEqualTo(sent);
        assertThat(now.answer()).isEqualTo("COMING_OUT");
        assertThat(now.answeredAt()).isEqualTo(answered);
        assertThat(now.answeredBy()).isEqualTo("Sunil");
        assertThat(now.nobodyAnswered()).isFalse();
        assertThat(now.counted()).isTrue();
        assertThat(visits.find(List.of(id)).get(id).cantFind()).as("never for the customer").isNull();
        assertThat(visits.ofCustomer(asha, id).orElseThrow().cantFind()).isNull();

        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', admin_designation = NULL WHERE id = ?", support);
        ok(post("/admin/salon/strikes/" + booking + "/remove", map("reason", "They answered and nobody came out"), support));
        assertThat(visits.findForTeam(List.of(id)).get(id).cantFind().counted()).isFalse();
        assertThat(field(lost(), "wontCount")).as("so the booking doesn't say it counts, though it was answered").isEqualTo(true);
        assertThat(told(asha)).contains("STRIKE_REMOVED|It doesn't count any more|We looked at your booking at New Look on Wed 30 Dec, 1:00 PM. "
                + "It doesn't count as missed or cancelled late.");
        assertThat(post("/admin/salon/strikes/" + booking + "/remove", map("reason", "Again"), support).status()).isEqualTo(404);
        assertThat(told(asha)).filteredOn(t -> t.startsWith("STRIKE_REMOVED|")).as("told once").hasSize(1);
        // With notifications off she still finds each of them in the app, and only there
        Object list = ok(get("/me/notifications?app=customer", asha));
        assertThat((List<?>) field(list, "items")).extracting(i -> field(i, "type"))
                .contains("CANT_FIND_NO_ANSWER", "CANT_FIND_ANSWERED", "STRIKE_REMOVED");
        assertThat(field(list, "unread")).isEqualTo(((List<?>) field(list, "items")).size());
        assertThat((List<?>) field(ok(get("/me/notifications?app=partner", asha)), "items")).isEmpty();
        assertThat(String.valueOf(ok(get("/me/notifications?app=partner", owner)))).contains("SALON_CANT_FIND").doesNotContain("STRIKE_REMOVED");
        assertThat(post("/me/notifications/read?app=customer", map(), asha).status()).isEqualTo(204);
        assertThat(field(ok(get("/me/notifications/unread-count?app=customer", asha)), "unread")).isEqualTo(0);
    }

    @Test
    void ofTwoAnswersAtOnceOneIsKeptAndTheCustomerIsToldOnce() throws Exception {
        for (int i = 0; i < 5; i++) {
            jdbc.update("DELETE FROM salon_cant_find");
            jdbc.update("DELETE FROM notification_jobs");
            at(Duration.ofMinutes(-5));
            ok(send());
            List<Reply> both = together(() -> answer("COMING_OUT", owner), () -> answer("WILL_CALL", sunil));
            assertThat(both).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
            assertThat(count("notification_jobs WHERE type = 'CANT_FIND_ANSWERED'")).isEqualTo(1);
            String kept = jdbc.queryForObject("SELECT answer FROM salon_cant_find", String.class);
            assertThat(kept).isEqualTo(both.get(0).status() == 200 ? "COMING_OUT" : "WILL_CALL");
        }
    }

    @Test
    void nobodyAnsweredSoItDoesntCountOnceInNinetyDays() {
        at(Duration.ofMinutes(7));   // three minutes before the kept time ends
        ok(send());
        assertThat(count("notification_jobs WHERE type = 'CANT_FIND_NO_ANSWER'")).as("it would come after the end").isZero();
        assertThat(field(lost(), "wontCount")).isEqualTo(true);
        assertThat(field(cards(owner).get(0), "countsAsMissed")).isEqualTo(false);
        CLOCK.set(KEPT_UNTIL);
        assertThat(field(lost(), "state")).isEqualTo("ENDED");
        assertThat(ends.runOnce()).isEqualTo(1);
        assertThat(strikes()).isZero();
        assertThat(told(asha)).contains("CANT_FIND_NOT_COUNTED|This doesn't count as missed|Nobody at New Look answered your message, so "
                + "your booking at 1:00 PM doesn't count as missed.").noneMatch(t -> t.startsWith("BOOKING_NO_SHOW|"));
        Object after = ok(get("/bookings/" + booking, asha));
        assertThat(field(after, "status")).isEqualTo("NO_SHOW");
        assertThat(field(field(after, "cantFind"), "wontCount")).isEqualTo(true);
        Object card = cards(owner).get(0);
        assertThat(field(card, "state")).isEqualTo("NOBODY_ANSWERED");
        assertThat(field(card, "countsAsMissed")).isEqualTo(false);
        assertThat(field(card, "customerPhone")).isEqualTo(phone(asha));

        // The next one in the 90 days counts, and says so before
        Instant next = START.plus(Duration.ofHours(3));
        String second = book(next, asha);
        CLOCK.set(next);
        ok(post("/bookings/" + second + "/cant-find", null, asha));
        assertThat(field(lost(second), "wontCount")).isEqualTo(false);
        CLOCK.set(next.plus(Duration.ofMinutes(10)));
        ok(post("/salon/appointments/" + second + "/no-show", null, owner));
        assertThat(strikes()).isEqualTo(1);
        assertThat(told(asha)).anyMatch(t -> t.startsWith("BOOKING_NO_SHOW|"));
    }

    @Test
    void twoBookingsMissedInOneRoundOfTheJobShareTheOne() {
        Instant next = START.plus(Duration.ofMinutes(30));
        String second = book(next, asha);
        at(Duration.ZERO);
        ok(send());
        CLOCK.set(next);
        ok(post("/bookings/" + second + "/cant-find", null, asha));
        CLOCK.set(next.plus(Duration.ofMinutes(20)));   // the job stood still for a while
        assertThat(ends.runOnce()).isEqualTo(2);
        assertThat(strikes()).isEqualTo(1);
        assertThat(count("salon_cant_find WHERE not_counted AND appointment_id = '" + booking + "'")).as("the first one").isEqualTo(1);
    }

    @Test
    void sentTooLateOrAnsweredItCountsAsEver() {
        at(Duration.ofMinutes(7).plusMillis(1));
        ok(send());
        assertThat(field(lost(), "wontCount")).isEqualTo(false);
        CLOCK.set(KEPT_UNTIL);
        assertThat(send().details()).isEqualTo(Map.of("reason", "HELD_OVER", "heldUntil", "2026-12-30T07:40:00Z"));
        assertThat(field(answer("COMING_OUT", owner).details(), "reason")).isEqualTo("HELD_OVER");
        ends.runOnce();
        assertThat(strikes()).isEqualTo(1);
        assertThat(field(answer("COMING_OUT", owner).details(), "reason")).isEqualTo("CHANGED");
        assertThat(field(send().details(), "reason")).isEqualTo("CHANGED");
        assertThat(field(lost(), "wontCount")).as("a strike stands").isEqualTo(false);
    }

    @Test
    void anAnswerAfterThreeMinutesStillCountsAndEndsTheProtection() {
        at(Duration.ofMinutes(-5));
        ok(send());
        at(Duration.ofMinutes(-2));
        assertThat(field(lost(), "state")).isEqualTo("NO_ANSWER");
        assertThat(field(lost(), "canSendAgain")).isEqualTo(true);
        assertThat(field(lost(), "canMoveLater")).isEqualTo(true);
        ok(send());
        assertThat(field(lost(), "state")).isEqualTo("SENT");
        assertThat(field(lost(), "canMoveLater")).as("they waited once already").isEqualTo(true);
        assertThat(count("notification_jobs WHERE type = 'SALON_CANT_FIND' AND status = 'PENDING' AND user_id = '" + owner + "'")).isEqualTo(1);
        at(Duration.ofMinutes(1));
        assertThat(field(lost(), "canSendAgain")).as("twice at most").isEqualTo(false);
        ok(send());
        assertThat(jdbc.queryForObject("SELECT times FROM salon_cant_find", Integer.class)).isEqualTo(2);
        ok(answer("WILL_CALL", owner));
        assertThat(field(lost(), "state")).isEqualTo("WILL_CALL");
        assertThat(field(lost(), "wontCount")).isEqualTo(false);
        CLOCK.set(KEPT_UNTIL);
        ends.runOnce();
        assertThat(strikes()).isEqualTo(1);
    }

    @Test
    void aLateCancelIsFreeOnlyAfterThreeMinutesWithoutAnAnswer() {
        at(Duration.ofMinutes(-20));
        ok(send());
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).as("an hour before; the ten minutes for being new are over")
                .isEqualTo("2026-12-30T06:30:00Z");
        at(Duration.ofMinutes(-17));
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).isEqualTo("2026-12-30T07:30:00Z");
        Object cancelled = ok(post("/bookings/" + booking + "/cancel", null, asha));
        assertThat(field(cancelled, "countedAsLate")).isEqualTo(false);
        assertThat(strikes()).isZero();
        assertThat(waiting("SALON_CANT_FIND")).isZero();
        assertThat(cards(owner)).isEmpty();
        assertThat(field(answer("COMING_OUT", owner).details(), "reason")).isEqualTo("CHANGED");

        // Sent and cancelled at once: late as ever. And it was the one in 90 days anyway
        booking = book(START.plus(Duration.ofHours(1)), asha);
        CLOCK.set(START.plus(Duration.ofMinutes(45)));
        ok(send());
        assertThat(field(ok(post("/bookings/" + booking + "/cancel", null, asha)), "countedAsLate")).isEqualTo(true);
        assertThat(strikes()).isEqualTo(1);
    }

    /** Nikhil's S3: book, call the salon outside, cancel, all within the free 10 minutes. */
    @Test
    void onceSentTheFreeTenMinutesAreOver() {
        ok(post("/bookings/" + booking + "/cancel", null, asha));
        jdbc.update("DELETE FROM customer_strikes");
        CLOCK.set(START.minus(Duration.ofMinutes(31)));
        booking = book(START, asha);
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).as("free for being new").isEqualTo("2026-12-30T07:09:00Z");
        CLOCK.set(START.minus(Duration.ofMinutes(29)));
        ok(send());
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).isEqualTo("2026-12-30T06:30:00Z");
        assertThat(field(ok(post("/bookings/" + booking + "/cancel", null, asha)), "countedAsLate")).isEqualTo(true);
        assertThat(strikes()).isEqualTo(1);

        // Nobody answered for three minutes: let off, also within those ten
        CLOCK.set(START.minus(Duration.ofMinutes(20)));
        booking = book(START.plus(Duration.ofMinutes(15)), asha);
        CLOCK.set(START.minus(Duration.ofMinutes(15)));
        ok(send());
        CLOCK.set(START.minus(Duration.ofMinutes(12)));
        assertThat(field(ok(post("/bookings/" + booking + "/cancel", null, asha)), "countedAsLate")).isEqualTo(false);
        assertThat(strikes()).isEqualTo(1);
    }

    /** Nikhil's S4: "Move to a later time", then cancel there, is the way round a late cancel. */
    @Test
    void movedLateAndThenCancelledCountsAsLateUnlessItIsTheOneInNinetyDays() {
        Instant tomorrow = START.plus(Duration.ofDays(1));
        at(Duration.ofMinutes(-25));
        ok(send());
        at(Duration.ofMinutes(-22));
        ok(move(tomorrow));
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).as("nobody answered: free").isEqualTo(tomorrow.toString());
        at(Duration.ofMinutes(-20));
        assertThat(field(ok(post("/bookings/" + booking + "/cancel", null, asha)), "countedAsLate")).isEqualTo(false);
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).as("and says so afterwards").isEqualTo(tomorrow.toString());
        assertThat(count("salon_cant_find_free")).as("that was the one").isEqualTo(1);

        booking = book(START.plus(Duration.ofHours(3)), asha);
        CLOCK.set(START.plus(Duration.ofMinutes(160)));
        ok(send());
        CLOCK.set(START.plus(Duration.ofMinutes(163)));
        ok(move(tomorrow));
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).isEqualTo(START.plus(Duration.ofMinutes(163)).toString());
        CLOCK.set(START.plus(Duration.ofMinutes(170)));
        // Our team, a day ahead of the new time: they did tap it, for the earlier one (Deepak's R2)
        UUID id = UUID.fromString(booking);
        SupportVisits.NotFound now = visits.findForTeam(List.of(id)).get(id).cantFind();
        assertThat(now.tappedFor()).isEqualTo(START.plus(Duration.ofHours(3)));
        assertThat(now.sentAt()).isEqualTo(START.plus(Duration.ofMinutes(160)));
        assertThat(now.movedAt()).isEqualTo(START.plus(Duration.ofMinutes(163)));
        assertThat(field(ok(post("/bookings/" + booking + "/cancel", null, asha)), "countedAsLate")).isEqualTo(true);
        assertThat(strikes()).isEqualTo(1);
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).as("it was late, and the booking still says so, a day ahead")
                .isEqualTo(START.plus(Duration.ofMinutes(163)).toString());
        assertThat(visits.findForTeam(List.of(id)).get(id).cantFind().counted()).isTrue();
        jdbc.update("DELETE FROM customer_strikes");
        assertThat(field(ok(get("/bookings/" + booking, asha)), "lateCancelFrom")).as("until our team takes it away").isEqualTo(tomorrow.toString());
    }

    @Test
    void anAnswerAndACancelAtOnceAgree() throws Exception {
        for (int i = 0; i < 5; i++) {
            Instant start = START.plus(Duration.ofMinutes(60L * i));
            if (i > 0) {
                booking = book(start, asha);
            }
            jdbc.update("DELETE FROM customer_strikes");
            jdbc.update("DELETE FROM salon_cant_find_free");
            CLOCK.set(start.minus(Duration.ofMinutes(20)));
            ok(send());
            CLOCK.set(start.minus(Duration.ofMinutes(10)));
            List<Reply> both = together(() -> answer("COMING_OUT", owner), () -> post("/bookings/" + booking + "/cancel", null, asha));
            boolean answered = both.get(0).status() == 200;
            assertThat(field(ok(both.get(1)), "countedAsLate")).as("late if the salon had answered").isEqualTo(answered);
            assertThat(strikes()).isEqualTo(answered ? 1 : 0);
            if (!answered) {
                assertThat(field(both.get(0).details(), "reason")).isEqualTo("CHANGED");
            }
        }
    }

    @Test
    void theEndOfTheKeptTimeIsTheSameForAnAnswerAndTheJob() throws Exception {
        at(Duration.ZERO);
        ok(send());
        CLOCK.set(KEPT_UNTIL);
        List<Reply> both = together(() -> answer("COMING_OUT", owner), () -> new Reply(ends.runOnce(), null, ""));
        assertThat(both.get(0).status()).isEqualTo(409);
        ends.runOnce();   // a row the answer held is skipped, and comes a minute later
        assertThat(strikes()).isZero();
        assertThat(jdbc.queryForObject("SELECT answer FROM salon_cant_find", String.class)).isNull();
    }

    @Test
    void afterNoAnswerItMovesToALaterTimeOnce() {
        String times = "/salons/" + salon + "/availability?services=" + haircut + "&date=2026-12-30&moving=";
        at(Duration.ofMinutes(-5));
        assertThat(move(START.plus(Duration.ofHours(1))).code()).isEqualTo("TOO_LATE_TO_MOVE");
        ok(send());
        assertThat(move(START.plus(Duration.ofHours(1))).code()).as("the salon has three minutes").isEqualTo("TOO_LATE_TO_MOVE");
        at(Duration.ofMinutes(5));   // after the start, within the kept time
        List<?> free = (List<?>) field(ok(get(times + booking, asha)), "starts");
        assertThat(free).isNotEmpty().allMatch(s -> Instant.parse((String) field(s, "startAt")).isAfter(START));
        assertThat(move(START.minus(Duration.ofMinutes(15))).code()).isEqualTo("OUTSIDE_WINDOW");
        Instant later = START.plus(Duration.ofHours(1));
        Object moved = ok(move(later));
        assertThat(field(moved, "startsAt")).isEqualTo("2026-12-30T08:30:00Z");
        assertThat(field(field(moved, "cantFind"), "state")).isEqualTo("NONE");
        assertThat(cards(owner)).isEmpty();
        assertThat(field(answer("COMING_OUT", owner).details(), "reason")).isEqualTo("NOT_ASKED");
        assertThat(waiting("SALON_CANT_FIND")).isZero();
        assertThat(strikes()).isZero();

        // At the new time the button works again, the move doesn't
        CLOCK.set(later);
        ok(send());
        CLOCK.set(later.plus(Duration.ofMinutes(4)));
        assertThat(field(lost(), "state")).isEqualTo("NO_ANSWER");
        assertThat(field(lost(), "canMoveLater")).isEqualTo(false);
        assertThat(move(later.plus(Duration.ofHours(1))).code()).isEqualTo("WRONG_STATUS");
        assertThat(get(times + booking, asha).code()).isEqualTo("WRONG_STATUS");
        assertThat(field(lost(), "wontCount")).as("the protection wasn't used").isEqualTo(true);
    }

    private Reply move(Instant to) {
        return post("/bookings/" + booking + "/reschedule", map("startAt", to.toString()), asha);
    }

    @Test
    void anotherCustomerAnotherSalonAndAnotherBarberSeeNothing() {
        at(Duration.ofMinutes(-5));
        ok(send());
        UUID other = person();
        assertThat(post("/bookings/" + booking + "/cant-find", null, other).status()).isEqualTo(404);
        UUID rival = person();
        UUID rivals = UUID.randomUUID();
        TestData.salon(jdbc, rivals, rival);
        jdbc.update("UPDATE shops SET status = 'APPROVED', ever_approved = true WHERE id = ?", rivals);
        assertThat(cards(rival)).isEmpty();
        assertThat(answer("COMING_OUT", rival).status()).isEqualTo(404);
        assertThat(post("/salon/appointments/" + booking + "/cant-find/seen", null, rival).status()).isEqualTo(404);
        assertThat(cards(lakshmiLogin)).isEmpty();
        assertThat(answer("COMING_OUT", lakshmiLogin).status()).isEqualTo(404);
        assertThat(field(lost(), "state")).isEqualTo("SENT");
    }

    @Test
    void theDaysAnswersChangeWithIt() {
        at(Duration.ofMinutes(-10));
        Object day = ok(get("/salon/day", owner));
        assertThat(field(day, "cantFind")).isEqualTo(List.of());
        String seq = (String) field(day, "seq");
        Object same = ok(get("/salon/day?since=" + seq, owner));
        assertThat(field(same, "cantFind")).as("as before").isNull();
        ok(send());
        Object delta = ok(get("/salon/day?since=" + field(same, "seq"), owner));
        assertThat(field(delta, "full")).isEqualTo(false);
        assertThat((List<?>) field(delta, "cantFind")).hasSize(1);
        seq = (String) field(delta, "seq");
        CLOCK.set(KEPT_UNTIL);   // by time alone, before the job came round
        Object over = ok(get("/salon/day?since=" + seq, owner));
        assertThat(field(((List<?>) field(over, "cantFind")).get(0), "state")).isEqualTo("NOBODY_ANSWERED");
        assertThat(field(ok(get("/salon/day?date=2026-12-31", owner)), "cantFind")).isEqualTo(List.of());
    }

    @Test
    void aMissTakenBackGivesTheOneBack() {
        at(Duration.ZERO);
        ok(send());
        CLOCK.set(KEPT_UNTIL);
        ok(post("/salon/appointments/" + booking + "/no-show", null, owner));
        assertThat(count("salon_cant_find_free")).isEqualTo(1);
        assertThat(count("appointment_events WHERE event = 'NO_SHOW' AND detail LIKE 'not counted%'")).isEqualTo(1);
        ok(post("/salon/appointments/" + booking + "/undo-no-show", null, owner));
        assertThat(count("salon_cant_find_free")).isZero();
        assertThat(cards(owner)).isEmpty();
    }

    @Test
    void itGoesAfterNinetyDaysAndWithTheAccount() {
        at(Duration.ZERO);
        ok(send());
        CLOCK.set(KEPT_UNTIL);
        ends.runOnce();
        CLOCK.set(START.plus(Duration.ofDays(90)));
        cleanup.runOnce();
        assertThat(count("salon_cant_find")).isEqualTo(1);
        assertThat(count("salon_cant_find_free")).isEqualTo(1);
        CLOCK.set(START.plus(Duration.ofDays(90)).plusSeconds(1));
        cleanup.runOnce();
        assertThat(count("salon_cant_find")).isZero();
        assertThat(count("salon_cant_find_free")).isZero();

        CLOCK.set(NOW.plus(Duration.ofMinutes(20)));
        booking = book(START.plus(Duration.ofHours(1)), asha);
        CLOCK.set(START.plus(Duration.ofHours(1)));
        ok(send());
        CLOCK.set(START.plus(Duration.ofMinutes(70)));
        ends.runOnce();
        new TransactionTemplate(transactions).executeWithoutResult(s -> deletions.forEach(d -> d.accountDeleted(asha, CLOCK.instant())));
        assertThat(count("salon_cant_find")).isZero();
        assertThat(count("salon_cant_find_free")).isZero();
    }
}
