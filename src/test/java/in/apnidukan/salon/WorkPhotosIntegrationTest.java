package in.apnidukan.salon;

import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.salon.domain.CardFacts;
import in.apnidukan.salon.domain.CardFacts.Level;
import in.apnidukan.salon.domain.CardFacts.Part;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.service.SalonPageCleanupJob;
import in.apnidukan.salon.service.SalonPageTeamWork;
import in.apnidukan.salon.service.TestPictures;
import in.apnidukan.salon.service.WorkPhotoAlerts;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Our work" end to end against real Postgres, Redis and file storage, with a fake AI: nothing unchecked reaches a customer; twelve
 * stay twelve; what hides a photo and what doesn't; what the owner is told and what only our team may know.
 */
class WorkPhotosIntegrationTest extends SalonPageTestBase {

    @Autowired SalonPageCleanupJob cleanup;
    @Autowired WorkPhotoAlerts alerts;
    @Autowired SalonPageTeamWork teamWork;

    // ---------- the owner adds ----------

    @Test
    void aPhotoIsDrawnAgainCheckedAndThenSeenWithItsServiceAndASmallCopy() throws IOException {
        UUID file = uploaded(TestPictures.saying(TestPictures.jpeg(1), "taken at home, 17.4650 78.3640"));
        String key = jdbc.queryForObject("SELECT storage_key FROM files WHERE id = ?", String.class, file);
        try (S3Client s3 = TestContainers.s3Client()) {
            byte[] kept = s3.getObjectAsBytes(b -> b.bucket(TestContainers.BUCKET).key(key)).asByteArray();
            assertThat(new String(kept, StandardCharsets.ISO_8859_1)).doesNotContain("17.4650");
        }
        Object mine = ok(add(file, facial));
        assertThat(field(mine, "max")).isEqualTo(12);
        assertThat(field(photo(mine, 0), "state")).isEqualTo("CHECKING");
        assertThat(field(photo(mine, 0), "smallUrl").toString()).startsWith("http");
        assertThat(shown()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT agreed_at FROM salon_work_photos", java.sql.Timestamp.class).toInstant()).isEqualTo(NOW);

        checks.runOnce();
        assertThat(ASKED).containsExactly(new Asked(false, true, null));
        Object seen = shown().get(0);
        assertThat(field(seen, "serviceName")).isEqualTo("Facial");
        assertThat(field(seen, "url").toString()).startsWith("http");
        assertThat(field(seen, "smallUrl").toString()).contains("-small.jpg");
        assertThat(field(photo(mine(), 0), "state")).isEqualTo("ON");
        assertThat(told(owner)).as("he sees it on his page").isEmpty();
        assertThat(call(HttpMethod.DELETE, "/files/" + file, null, owner).code()).isEqualTo("FILE_IN_USE");
    }

    @Test
    void severalAtOnceWithOneTickAllOrNoneAndTwiceIsOnce() throws IOException {
        List<Map<String, Object>> three = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            three.add(map("fileId", uploaded(TestPictures.jpeg(i)), "serviceId", haircut));
        }
        assertThat(post(PHOTOS, map("photos", three), owner).status()).as("without the tick").isEqualTo(400);
        List<Map<String, Object>> wrong = new ArrayList<>(three);
        wrong.add(map("fileId", UUID.randomUUID(), "serviceId", haircut));
        assertThat(post(PHOTOS, map("photos", wrong, "agreed", true), owner).code()).isEqualTo("CARD_PICTURE_GONE");
        assertThat(count("salon_work_photos")).as("none of them").isZero();
        ok(post(PHOTOS, map("photos", three, "agreed", true), owner));
        ok(post(PHOTOS, map("photos", three, "agreed", true), owner));   // the answer was lost
        assertThat(count("salon_work_photos")).isEqualTo(3);
        assertThat(count("salon_page_checks")).isEqualTo(3);
        checks.runOnce();
        assertThat(shown()).hasSize(3);
    }

    @Test
    void twelveStayTwelveWhenTheLastTwoComeTogether() throws Exception {
        for (int i = 1; i <= 11; i++) {
            ok(add(uploaded(TestPictures.jpeg(i)), haircut));
        }
        UUID a = uploaded(TestPictures.jpeg(12));
        UUID b = uploaded(TestPictures.jpeg(13));
        List<Reply> both = together(() -> add(a, haircut), () -> add(b, haircut));
        assertThat(both).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
        assertThat(both.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().code()).isEqualTo("TOO_MANY_PHOTOS");
        assertThat(count("salon_work_photos")).isEqualTo(12);
    }

    @Test
    void hisOrderServiceAndRemoving() throws IOException {
        UUID one = on(1);
        UUID two = on(2);
        assertThat(ids(shown())).containsExactly(one, two);
        ok(post(PHOTOS + "/" + two + "/first", null, owner));
        assertThat(ids(shown())).containsExactly(two, one);
        ok(put(PHOTOS + "/" + two + "/service", map("serviceId", facial), owner));
        assertThat(field(shown().get(0), "serviceName")).isEqualTo("Facial");
        assertThat(put(PHOTOS + "/" + two + "/service", map("serviceId", UUID.randomUUID()), owner).status()).isEqualTo(400);

        UUID file = jdbc.queryForObject("SELECT file_id FROM salon_work_photos WHERE id = ?", UUID.class, two);
        ok(call(HttpMethod.DELETE, PHOTOS + "/" + two, null, owner));
        ok(call(HttpMethod.DELETE, PHOTOS + "/" + two, null, owner));   // twice
        assertThat(ids(shown())).containsExactly(one);
        assertThat(count("files WHERE id = '" + file + "'")).isZero();
        assertThat(count("file_deletions")).as("its bytes go a year later, as every file's").isEqualTo(1);
        // A photo of a service that is off stays, without the name
        jdbc.update("UPDATE salon_services SET active = false WHERE id = ?", haircut);
        assertThat(field(shown().get(0), "serviceName")).isNull();
    }

    @Test
    void whoMayAndWhatElseIsRefused() throws IOException {
        UUID helper = person();
        TestData.member(jdbc, salon, helper, "HELPER");
        assertThat(upload("WORK_PHOTO", helper, TestPictures.jpeg(1)).code()).isEqualTo("OWNER_ONLY");
        assertThat(get(PHOTOS, helper).code()).isEqualTo("OWNER_ONLY");
        UUID other = person();
        TestData.salon(jdbc, UUID.randomUUID(), other);
        UUID theirs = UUID.fromString((String) field(ok(upload("WORK_PHOTO", other, TestPictures.jpeg(1))), "id"));
        assertThat(add(theirs, haircut).code()).isEqualTo("CARD_PICTURE_GONE");
        UUID card = UUID.fromString((String) field(ok(upload("CARD_PHOTO", owner, TestPictures.jpeg(1))), "id"));
        assertThat(add(card, haircut).code()).as("a card's picture isn't one").isEqualTo("CARD_PICTURE_GONE");
        UUID mine = on(2);
        assertThat(call(HttpMethod.DELETE, PHOTOS + "/" + mine, null, other).code()).isEqualTo("PHOTO_NOT_FOUND");
        assertThat(get("/admin/salon-checks/photos", owner).status()).isEqualTo(403);
        assertThat(post("/admin/salon-checks/photos/" + mine + "/decide", map("decision", "OFF", "reason", "OTHER"), asha).status())
                .isEqualTo(403);
    }

    // ---------- the check ----------

    @Test
    void aCopiedPhotoIsRefusedCantComeBackAndHeMayWriteToUsOnce() throws IOException {
        ai = asked -> found(CardPart.PICTURE, CardRefusal.COPIED, Level.YES);
        ok(add(uploaded(TestPictures.jpeg(1)), haircut));
        checks.runOnce();
        Object refused = photo(mine(), 0);
        assertThat(field(refused, "state")).isEqualTo("REFUSED");
        assertThat(field(refused, "reason")).isEqualTo("COPIED");
        assertThat(field(refused, "canReply")).isEqualTo(true);
        assertThat(told(owner)).containsExactly("SALON_WORK_PHOTO_REFUSED|We couldn't use a photo|See why, or choose another one.");
        assertThat(shown()).isEmpty();

        ok(post(PHOTOS + "/" + field(refused, "id") + "/reply", map("words", "I took it myself"), owner));
        assertThat(field(photo(mine(), 0), "state")).isEqualTo("CHECKING");
        Object forTeam = team().get(0);
        assertThat(field(forTeam, "check")).isEqualTo("ASKED");
        assertThat(field(forTeam, "refusal")).isEqualTo("COPIED");
        assertThat(field(forTeam, "reply")).isEqualTo("I took it myself");
        decide(field(refused, "id"), "OFF", "COPIED");
        assertThat(field(photo(mine(), 0), "canReply")).isEqualTo(false);
        assertThat(post(PHOTOS + "/" + field(refused, "id") + "/reply", map("words", "Really"), owner).code()).isEqualTo("NOTHING_TO_ANSWER");

        ok(call(HttpMethod.DELETE, PHOTOS + "/" + field(refused, "id"), null, owner));
        Reply again = add(uploaded(TestPictures.jpeg(1)), haircut);
        assertThat(again.code()).isEqualTo("CARD_REFUSED");
        assertThat(field(again.details(), "reason")).isEqualTo("COPIED");
    }

    @Test
    void onePhotoMadeWithAiIsNotTheSalonsWork() throws IOException {
        ai = asked -> new CardFacts(new Part(Part.clear(CardPart.PICTURE).found(), Level.NO, Level.YES, Level.NO, List.of(), ""), null);
        ok(add(uploaded(TestPictures.jpeg(1)), haircut));
        checks.runOnce();
        assertThat(field(photo(mine(), 0), "reason")).isEqualTo("MADE_WITH_AI");
    }

    @Test
    void afterWeTookOneOffAPersonLooksAtTheNext() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "NOT_THEIRS"));
        decide(one, "OFF", "COPIED");
        ok(add(uploaded(TestPictures.jpeg(2)), haircut));
        checks.runOnce();
        assertThat(field(team().get(0), "check")).isEqualTo("TAKEN_OFF");
        assertThat(shown()).isEmpty();
    }

    @Test
    void aPictureNobodyMaySeeIsLockedAway() throws IOException {
        ai = asked -> new CardFacts(new Part(Part.clear(CardPart.PICTURE).found(), Level.YES, Level.NO, Level.NO, List.of(), ""), null);
        UUID boss = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN' WHERE id = ?", boss);
        UUID file = uploaded(TestPictures.jpeg(1));
        ok(add(file, haircut));
        checks.runOnce();
        assertThat(field(photo(mine(), 0), "state")).isEqualTo("REFUSED");
        assertThat(field(photo(mine(), 0), "url")).isNull();
        assertThat(field(photo(mine(), 0), "canReply")).isEqualTo(false);
        assertThat(jdbc.queryForObject("SELECT locked FROM files WHERE id = ?", Boolean.class, file)).isTrue();
        // Taking it away doesn't delete it, and nothing else can be added
        ok(call(HttpMethod.DELETE, PHOTOS + "/" + field(photo(mine(), 0), "id"), null, owner));
        assertThat(count("files WHERE id = '" + file + "'")).isEqualTo(1);
        assertThat(add(uploaded(TestPictures.jpeg(2)), haircut).code()).isEqualTo("CARD_OWN_STOPPED");
    }

    // ---------- "something wrong with this photo" ----------

    @Test
    void thisIsMeHidesOnlyThatPhotoAtOnceAndTheOwnerNeverReadsWho() throws IOException {
        UUID one = on(1);
        UUID two = on(2);
        Object answer = ok(tell(asha, one, "ME"));
        assertThat(answer).isEqualTo(Map.of("hidden", true, "already", false));
        assertThat(ids(shown())).containsExactly(two);
        assertThat(ok(tell(asha, one, "ME"))).as("told twice").isEqualTo(Map.of("hidden", true, "already", true));
        assertThat(count("salon_work_photo_reports")).isEqualTo(1);

        Object his = photo(mine(), 0);
        assertThat(field(his, "state")).isEqualTo("HIDDEN");
        assertThat(field(his, "hiddenFor")).isEqualTo("PERSON");
        String all = told(owner) + mine().toString();
        assertThat(told(owner)).containsExactly("SALON_WORK_PHOTO_HIDDEN|A photo is hidden|We were told the person in this photo may not "
                + "want it shown. We'll look within one working day.");
        assertThat(all).doesNotContain(asha.toString()).doesNotContain(phone(asha));
        ok(post(PHOTOS + "/" + one + "/reply", map("words", "She said yes to me"), owner));

        // Our team does, and has a day
        Object forTeam = team().get(0);
        Object report = ((List<?>) field(forTeam, "reports")).get(0);
        assertThat(field(report, "userId")).isEqualTo(asha.toString());
        assertThat(field(forTeam, "reply")).isEqualTo("She said yes to me");
        assertThat(field(forTeam, "dueBy")).isEqualTo("2026-12-31T06:30:00Z");
        assertThat(field(ok(get("/admin/salon-checks/counts", support)), "photos")).isEqualTo(1);

        // Taken away while hidden and sent again: the same picture can't come back that way
        ok(call(HttpMethod.DELETE, PHOTOS + "/" + one, null, owner));
        assertThat(team()).isEmpty();
        assertThat(add(uploaded(TestPictures.jpeg(1)), haircut).code()).isEqualTo("CARD_REFUSED");
    }

    @Test
    void putBackThatKindCantHideItByItselfAgainButNudityAlwaysDoes() throws IOException {
        UUID one = on(1);
        for (String why : List.of("ME", "UNDER_18")) {
            UUID first = person();
            UUID second = person();
            ok(tell(first, one, why));
            decide(one, "BACK", null);
            assertThat(ids(shown())).as(why).containsExactly(one);
            assertThat(field(ok(tell(second, one, why)), "hidden")).as(why + " again").isEqualTo(false);
            assertThat(ids(shown())).containsExactly(one);
            assertThat(team()).hasSize(1);
            decide(one, "BACK", null);
            CLOCK.advance(Duration.ofMinutes(1));
        }
        assertThat(told(owner)).extracting(t -> t.substring(0, t.indexOf('|'))).as("of ME only: not of 'under 18', nor when nothing changed "
                + "for him").containsExactly("SALON_WORK_PHOTO_BACK", "SALON_WORK_PHOTO_HIDDEN");
        assertThat(field(ok(tell(asha, one, "NUDITY_OR_FAKE")), "hidden")).isEqualTo(true);
        assertThat(shown()).isEmpty();
        Object forTeam = team().get(0);
        assertThat(field(forTeam, "dueBy")).as("two hours").isEqualTo("2026-12-30T08:32:00Z");
        assertThat(field(forTeam, "covered")).isEqualTo(true);
        assertThat(field(forTeam, "url")).isNull();
        assertThat(field(ok(post("/admin/salon-checks/photos/" + one + "/show", null, support)), "url").toString()).startsWith("http");
    }

    @Test
    void afterOneFalseReportThatPersonsNextOnesAreLookedAtFirst() throws IOException {
        UUID one = on(1);
        UUID two = on(2);
        ok(tell(asha, one, "ME"));
        decide(one, "FALSE_REPORT", null);
        assertThat(ids(shown())).containsExactly(one, two);
        assertThat(field(ok(tell(asha, two, "ME")), "hidden")).isEqualTo(false);
        assertThat(field(ok(tell(asha, two, "UNDER_18")), "hidden")).as("worse, but still hers").isEqualTo(false);
        assertThat(ids(shown())).containsExactly(one, two);
        assertThat(field(((List<?>) field(team().get(0), "reports")).get(0), "falseBefore")).isEqualTo(true);
        assertThat(field(ok(tell(person(), two, "ME")), "hidden")).as("another person's word counts").isEqualTo(true);
        // Nudity hides whoever says it, also of the photo she was wrong about, and she stays somebody who was wrong once
        assertThat(field(ok(tell(asha, one, "NUDITY_OR_FAKE")), "hidden")).isEqualTo(true);
        assertThat(count("salon_work_photo_reports WHERE was_false")).isEqualTo(1);
    }

    @Test
    void theOtherTwoReasonsWaitForOurTeamAndCantTellLeavesNoMark() throws IOException {
        UUID one = on(1);
        assertThat(ok(tell(asha, one, "NOT_THEIRS"))).isEqualTo(Map.of("hidden", false, "already", false));
        assertThat(field(ok(tell(person(), one, "OTHER")), "hidden")).isEqualTo(false);
        assertThat(ids(shown())).containsExactly(one);
        assertThat(told(owner)).isEmpty();
        assertThat(post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "OFF"), support).status()).isEqualTo(400);
        decide(one, "CANT_TELL", null);
        assertThat(shown()).isEmpty();
        assertThat(field(photo(mine(), 0), "reason")).isEqualTo("UNSURE");
        assertThat(count("salon_page_checks WHERE counts")).isZero();
        assertThat(post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "OFF", "reason", "COPIED"), support).code())
                .isEqualTo("PHOTO_OVER");

        // A mistake of ours is undone from the list of what we took off
        Object off = ((List<?>) field(ok(get("/admin/salon-checks/photos/taken-off", support)), "photos")).get(0);
        assertThat(field(off, "id")).isEqualTo(one.toString());
        decide(one, "BACK", null);
        assertThat(ids(shown())).containsExactly(one);
        assertThat(((List<?>) ok(get("/admin/salon-checks/salons/" + salon + "/decisions", support))).stream()
                .map(d -> field(d, "decision") + " " + field(d, "byName")).toList()).isEqualTo(List.of("BACK Meena", "CANT_TELL Meena"));
    }

    @Test
    void twoPeopleAtTheSameMomentHideItOnceAndBothCount() throws Exception {
        UUID one = on(1);
        UUID ben = person();
        List<Reply> both = together(() -> tell(asha, one, "ME"), () -> tell(ben, one, "UNDER_18"));
        assertThat(both).extracting(Reply::status).containsExactly(200, 200);
        assertThat(both).allSatisfy(r -> assertThat(field(r.body(), "hidden")).isEqualTo(true));
        assertThat(count("salon_work_photo_reports")).isEqualTo(2);
        assertThat(told(owner)).as("of ME, when it came first").hasSizeLessThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT hidden_for FROM salon_work_photos", String.class)).as("the more urgent").isEqualTo("UNDER_18");
    }

    @Test
    void tenReportsADayAndOnlyOfWhatIsShown() throws IOException {
        UUID one = on(1);
        ok(add(uploaded(TestPictures.jpeg(2)), haircut));
        UUID waiting = UUID.fromString((String) field(photo(mine(), 1), "id"));
        assertThat(tell(asha, waiting, "ME").code()).isEqualTo("PHOTO_NOT_FOUND");
        assertThat(tell(asha, UUID.randomUUID(), "ME").code()).isEqualTo("PHOTO_NOT_FOUND");
        assertThat(post("/salons/" + UUID.randomUUID() + "/work-photos/" + one + "/reports", map("reason", "ME"), asha).code())
                .isEqualTo("SALON_NOT_FOUND");
        for (int i = 0; i < 8; i++) {
            ok(tell(asha, one, "NOT_THEIRS"));
        }
        Reply over = tell(asha, one, "NUDITY_OR_FAKE");
        assertThat(over.status()).isEqualTo(429);
        assertThat(tell(asha, one, "SOMETHING").status()).isEqualTo(400);
    }

    // ---------- the owner can't make a serious report disappear (Nikhil's M1) ----------

    @Test
    void aPhotoSaidToBeNudeStaysForOurTeamWhenItsOwnerRemovesItAndCountsWhenWeTakeItOff() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "NUDITY_OR_FAKE"));
        ok(remove(one));
        ok(remove(one));   // twice
        assertThat((List<?>) field(mine(), "photos")).as("gone from his page").isEmpty();
        assertThat(shown()).isEmpty();
        Object forTeam = team().get(0);
        assertThat(field(forTeam, "id")).isEqualTo(one.toString());
        assertThat(field(forTeam, "removedByOwner")).isEqualTo(true);
        assertThat(field(forTeam, "covered")).isEqualTo(true);
        assertThat(field(ok(post("/admin/salon-checks/photos/" + one + "/show", null, support)), "url").toString()).startsWith("http");
        assertThat(put(PHOTOS + "/" + one + "/service", map("serviceId", facial), owner).code()).isEqualTo("PHOTO_NOT_FOUND");
        assertThat(add(uploaded(TestPictures.jpeg(1)), haircut).code()).as("nor again").isEqualTo("CARD_REFUSED");

        decide(one, "OFF", "SEXUAL");
        assertThat(team()).isEmpty();
        assertThat(count("salon_page_checks WHERE counts")).as("it counts against him").isEqualTo(1);
        assertThat(told(owner)).contains("SALON_WORK_PHOTO_GONE_BAD|A photo you removed|Our team looked at it. It isn't allowed on "
                + "Clozest.");
        assertThat((List<?>) field(mine(), "photos")).isEmpty();
        ok(add(uploaded(TestPictures.jpeg(2)), haircut));
        checks.runOnce();
        assertThat(field(team().get(0), "check")).as("a person looks at his next one").isEqualTo("TAKEN_OFF");
        CLOCK.advance(Duration.ofDays(179));
        cleanup.runOnce();
        assertThat(count("salon_work_photos WHERE id = '" + one + "' AND removed_at IS NOT NULL")).isZero();
        CLOCK.advance(Duration.ofDays(1));
        cleanup.runOnce();
        assertThat(count("salon_work_photos WHERE id = '" + one + "' AND removed_at IS NOT NULL")).isEqualTo(1);
    }

    @Test
    void oneThatMayShowAChildCanStillBeLockedAfterHeRemovedIt() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "UNDER_18"));
        ok(remove(one));
        ok(post("/admin/salon-checks/photos/" + one + "/lock", null, support));
        assertThat(jdbc.queryForObject("SELECT f.locked FROM files f JOIN salon_work_photos p ON p.file_id = f.id WHERE p.id = ?",
                Boolean.class, one)).isTrue();
        assertThat(count("file_deletions")).isZero();
    }

    @Test
    void oneWeFindFineIsThenGoneForGoodAndMayComeAgain() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "UNDER_18"));
        ok(remove(one));
        decide(one, "BACK", null);
        assertThat(team()).isEmpty();
        assertThat(shown()).as("he took it away").isEmpty();
        assertThat(count("files WHERE purpose = 'WORK_PHOTO'")).isZero();
        assertThat(told(owner)).noneMatch(t -> t.startsWith("SALON_WORK_PHOTO_BACK"));
        ok(add(uploaded(TestPictures.jpeg(1)), haircut));
    }

    @Test
    void aReportAndHisRemovingAtTheSameMomentNeverLoseTheReport() throws Exception {
        for (int i = 1; i <= 5; i++) {
            UUID one = on(i);
            UUID who = person();
            List<Reply> both = together(() -> tell(who, one, "NUDITY_OR_FAKE"), () -> remove(one));
            assertThat(both.get(1).status()).isEqualTo(200);
            assertThat(ids(team()).contains(one)).as("told: " + both.get(0).text()).isEqualTo(both.get(0).status() == 200);
            assertThat(shown()).isEmpty();
        }
    }

    @Test
    void leavingOrClosingTheSalonDoesntMakeItDisappearEither() throws IOException {
        UUID bad = on(1);
        UUID good = on(2);
        ok(tell(asha, bad, "NUDITY_OR_FAKE"));
        TestData.unlockEditing(jdbc, redis);
        Integer version = jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Integer.class, salon);
        ok(post("/shops/me/close", map("version", version), owner));
        assertThat(count("salon_work_photos")).isEqualTo(1);
        assertThat(count("files WHERE purpose = 'WORK_PHOTO'")).isEqualTo(1);
        assertThat(ids(team())).containsExactly(bad).doesNotContain(good);
        decide(bad, "BACK", null);
        assertThat(count("files WHERE purpose = 'WORK_PHOTO'")).as("then it goes with the others").isZero();
    }

    @Test
    void whatIsHiddenStaysOnOurListWhenWhoToldUsDeletesTheirAccount() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "ME"));
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s -> deletions.forEach(l ->
                l.accountDeleted(asha, CLOCK.instant())));
        asha = person();
        assertThat(ids(team())).containsExactly(one);
        assertThat(field(team().get(0), "dueBy")).isEqualTo("2026-12-31T06:30:00Z");
        assertThat(field(ok(get("/admin/salon-checks/counts", support)), "photos")).isEqualTo(1);
        decide(one, "BACK", null);
        assertThat(ids(shown())).containsExactly(one);
    }

    @Test
    void onePersonsPictureDoesntStayAYearAfterHeTookItAway() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "ME"));
        ok(remove(one));
        assertThat(jdbc.queryForObject("SELECT max(next_try_at) FROM file_deletions", java.sql.Timestamp.class).toInstant())
                .isEqualTo(NOW.plus(Duration.ofDays(180)));
    }

    // ---------- "nude or faked" said again and again (Nikhil's S2) ----------

    @Test
    void onAPhotoWeFoundFineARivalsWordHidesNothingForTwoHoursAndThenItHidesItself() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "NUDITY_OR_FAKE"));
        assertThat(shown()).as("the first time always").isEmpty();
        decide(one, "BACK", null);
        UUID rival = person();
        assertThat(field(ok(tell(rival, one, "NUDITY_OR_FAKE")), "hidden")).isEqualTo(false);
        assertThat(ids(shown())).containsExactly(one);
        assertThat(field(team().get(0), "dueBy")).as("still two hours for us").isEqualTo("2026-12-30T08:30:00Z");
        CLOCK.advance(Duration.ofMinutes(119));
        assertThat(alerts.hideUndecided()).isZero();
        CLOCK.advance(Duration.ofMinutes(1));
        assertThat(alerts.hideUndecided()).isEqualTo(1);
        assertThat(alerts.hideUndecided()).isZero();
        assertThat(shown()).isEmpty();
        assertThat(told(owner)).as("he hears nothing of it before we decided").isEmpty();
        decide(one, "BACK", null);

        // Decided in time: nothing hides
        ok(tell(person(), one, "NUDITY_OR_FAKE"));
        decide(one, "BACK", null);
        CLOCK.advance(Duration.ofHours(3));
        assertThat(alerts.hideUndecided()).isZero();
        assertThat(ids(shown())).containsExactly(one);
    }

    @Test
    void somebodyWhoBookedThereHidesItAlsoAgainUnlessTheyWereWrongBefore() throws IOException {
        UUID one = on(1);
        ok(tell(person(), one, "NUDITY_OR_FAKE"));
        decide(one, "BACK", null);
        booked(asha);
        assertThat(field(ok(tell(asha, one, "NUDITY_OR_FAKE")), "hidden")).isEqualTo(true);
        decide(one, "FALSE_REPORT", null);
        UUID two = on(2);
        assertThat(field(ok(tell(asha, two, "NUDITY_OR_FAKE")), "hidden")).as("the first on this photo").isEqualTo(true);
        decide(two, "BACK", null);
        ok(tell(asha, two, "NUDITY_OR_FAKE"));   // the same again: she told us
        UUID wrong = person();
        booked(wrong);
        UUID three = on(3);
        ok(tell(wrong, three, "ME"));
        decide(three, "FALSE_REPORT", null);
        assertThat(field(ok(tell(wrong, two, "NUDITY_OR_FAKE")), "hidden")).isEqualTo(false);
    }

    /** Nikhil's N1: a woman who said the truth keeps her word. */
    @Test
    void aFalseReportIsOnlyTheirsWhoMadeIt() throws IOException {
        UUID one = on(1);
        UUID rival = person();
        ok(tell(asha, one, "ME"));
        ok(tell(rival, one, "NUDITY_OR_FAKE"));
        String path = "/admin/salon-checks/photos/" + one + "/decide";
        assertThat(post(path, map("decision", "FALSE_REPORT"), support).status()).as("whose?").isEqualTo(400);
        assertThat(post(path, map("decision", "FALSE_REPORT", "falseReportsOf", List.of(person())), support).status()).isEqualTo(400);
        assertThat(team()).hasSize(1);
        ok(post(path, map("decision", "FALSE_REPORT", "falseReportsOf", List.of(rival)), support));
        assertThat(jdbc.queryForList("SELECT user_id FROM salon_work_photo_reports WHERE was_false", UUID.class)).containsExactly(rival);
        UUID two = on(2);
        assertThat(field(ok(tell(rival, two, "ME")), "hidden")).isEqualTo(false);
        assertThat(field(ok(tell(asha, two, "ME")), "hidden")).as("hers still counts").isEqualTo(true);
    }

    // ---------- children (Nikhil's S6) ----------

    @Test
    void whereTheAiSeesAChildAPersonLooksAndNothingIsRefusedByItself() throws IOException {
        ai = asked -> new CardFacts(Part.clear(CardPart.PICTURE), null, true);
        ok(add(uploaded(TestPictures.jpeg(1)), haircut));
        checks.runOnce();
        assertThat(ASKED).as("the smaller model's word is enough for that").hasSize(1);
        assertThat(field(photo(mine(), 0), "state")).isEqualTo("CHECKING");
        assertThat(shown()).isEmpty();
        assertThat(told(owner)).isEmpty();
        Object forTeam = team().get(0);
        assertThat(field(forTeam, "check")).isEqualTo("CHILD_SEEN");
        decide(field(forTeam, "id"), "BACK", null);
        assertThat(shown()).hasSize(1);

        ok(add(uploaded(TestPictures.jpeg(2)), haircut));
        checks.runOnce();
        decide(field(team().get(0), "id"), "OFF", "UNDER_18");
        assertThat(shown()).hasSize(1);
        assertThat(field(photo(mine(), 1), "reason")).isEqualTo("UNDER_18");
    }

    @Test
    void noPhotoOfAHaircutForChildren() throws IOException {
        UUID kids = service(salon, "Kids haircut", 15_000, 5);
        Reply no = add(uploaded(TestPictures.jpeg(1)), kids);
        assertThat(no.status()).isEqualTo(409);
        assertThat(no.code()).isEqualTo("NO_PHOTOS_OF_CHILDREN");
        assertThat(field(no.details(), "index")).isEqualTo(0);
        assertThat(count("salon_work_photos")).isZero();
        UUID one = on(2);
        assertThat(put(PHOTOS + "/" + one + "/service", map("serviceId", kids), owner).code()).isEqualTo("NO_PHOTOS_OF_CHILDREN");
        assertThat(field(shown().get(0), "serviceName")).isEqualTo("Haircut");
    }

    @Test
    void ourTeamIsToldAtOnceWithoutWho() throws IOException {
        UUID boss = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', email = 'boss@clozest.in', email_verified_at = now() WHERE id = ?", boss);
        UUID one = on(1);
        CapturingSenders.LAST_EMAIL.clear();
        alerts.email();
        assertThat(CapturingSenders.LAST_EMAIL).isEmpty();
        ok(tell(asha, one, "NUDITY_OR_FAKE"));
        CapturingSenders.emailDown = true;
        alerts.email();
        CapturingSenders.emailDown = false;
        alerts.email();
        assertThat(CapturingSenders.LAST_EMAIL.get("boss@clozest.in")).contains("One new report").contains("2 hours")
                .doesNotContain(phone(asha)).doesNotContain("New Look");
        CapturingSenders.LAST_EMAIL.clear();
        alerts.email();
        assertThat(CapturingSenders.LAST_EMAIL).as("once").isEmpty();
        List<TeamWork.Item> items = teamWork.waiting(new TeamWork.Team(Set.of(boss, support, owner), Set.of(boss)), CLOCK.instant());
        assertThat(items).extracting(TeamWork.Item::userId).containsExactlyInAnyOrder(boss, support);
        assertThat(items.get(0).kind()).isEqualTo("TEAM_PHOTO_URGENT");
    }

    // ---------- told us in another way, and what rings (Deepak's D1 and D2) ----------

    /** A mail, a call or a chat about a photo: off at once, kept without a name, due from when they told us. */
    @Test
    void whatCameByEmailTakesThePhotoOffAtOnceAndTheTimeRunsFromThen() throws IOException {
        UUID one = on(1);
        String path = "/admin/salon-checks/photos/" + one + "/told";
        Map<String, Object> mail = map("reason", "NUDITY_OR_FAKE", "how", "EMAIL", "at", NOW.minusSeconds(3600).toString(), "note", "CLZ-1042");
        assertThat(post(path, mail, owner).status()).isEqualTo(403);
        assertThat(post(path, map("reason", "OTHER", "how", "APP"), support).status()).isEqualTo(400);
        assertThat(post(path, map("reason", "OTHER", "how", "CHAT", "at", NOW.plusSeconds(60).toString()), support).status()).isEqualTo(400);
        assertThat(post(path, map("reason", "OTHER", "how", "CHAT", "at", NOW.minus(Duration.ofDays(8)).toString()), support).status())
                .isEqualTo(400);
        Object listed = ((List<?>) field(ok(post(path, mail, support)), "photos")).get(0);
        assertThat(shown()).isEmpty();
        assertThat(field(listed, "state")).isEqualTo("HIDDEN");
        assertThat(field(listed, "dueBy")).as("two hours from the mail").isEqualTo(NOW.plusSeconds(3600).toString());
        Object report = ((List<?>) field(listed, "reports")).get(0);
        assertThat(field(report, "how")).isEqualTo("EMAIL");
        assertThat(field(report, "note")).isEqualTo("CLZ-1042");
        assertThat(field(report, "userId")).isNull();
        assertThat(field(report, "name")).isNull();
        assertThat(told(owner)).as("nor from us, until we decide").isEmpty();

        ok(post(path, mail, support));   // twice: once
        assertThat(count("salon_work_photo_reports")).isEqualTo(1);
        assertThat(count("salon_page_decisions WHERE decision = 'TOLD' AND note = 'EMAIL: NUDITY_OR_FAKE'")).isEqualTo(1);
        CapturingSenders.LAST_EMAIL.clear();
        alerts.email();
        assertThat(CapturingSenders.LAST_EMAIL).as("our team wrote it down itself").isEmpty();

        ok(tell(asha, one, "NUDITY_OR_FAKE"));   // beside one from the app: only she can be named as wrong
        ok(post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "FALSE_REPORT"), support));
        assertThat(count("salon_work_photo_reports WHERE was_false")).isEqualTo(1);
        assertThat(ids(shown())).containsExactly(one);
        ok(post(path, map("reason", "NUDITY_OR_FAKE", "how", "PHONE"), support));
        assertThat(shown()).as("also one we found fine: a person of our team says so").isEmpty();
        decide(one, "OFF", "SEXUAL");
        assertThat(post(path, mail, support).code()).isEqualTo("PHOTO_OVER");
    }

    @Test
    void whatIsNotUrgentWaitsForTheDecision() throws IOException {
        UUID one = on(1);
        ok(post("/admin/salon-checks/photos/" + one + "/told", map("reason", "NOT_THEIRS", "how", "CHAT"), support));
        assertThat(ids(shown())).containsExactly(one);
        assertThat(field(team().get(0), "dueBy")).isEqualTo(NOW.plus(Duration.ofDays(7)).toString());
    }

    @Test
    void ourTeamTakesDownAPhotoNobodyToldUsOf() throws IOException {
        UUID one = on(1);
        assertThat(post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "OFF"), support).status()).as("why?").isEqualTo(400);
        assertThat(post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "BACK"), support).code()).isEqualTo("PHOTO_OVER");
        decide(one, "OFF", "UNDER_18");
        assertThat(shown()).isEmpty();
        assertThat(told(owner)).last().asString().startsWith("SALON_WORK_PHOTO_REFUSED|");
        assertThat(post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "OFF", "reason", "OTHER"), support).code())
                .isEqualTo("PHOTO_OVER");
        decide(one, "BACK", null);
        assertThat(ids(shown())).containsExactly(one);
    }

    @Test
    void nudeOrUnderAgeRingsAgainUntilSomebodyDecided() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "NUDITY_OR_FAKE"));
        TeamWork.Item first = ring();
        assertThat(first.title()).isEqualTo("Nude or faked: decide by 2:00 PM");
        CLOCK.advance(Duration.ofMinutes(29));
        assertThat(ring().mark()).isEqualTo(first.mark());
        long last = first.mark();
        for (int minutes : new int[] {30, 60, 90, 120, 240, 360, 600, 840}) {   // to 2 in the night
            CLOCK.set(NOW.plus(Duration.ofMinutes(minutes)));
            TeamWork.Item next = ring();
            assertThat(next.mark()).as(minutes + " minutes").isGreaterThan(last);
            assertThat(last).as("told before, and told again").isLessThanOrEqualTo(next.readUpTo());
            last = next.mark();
        }
        assertThat(ring().title()).isEqualTo("Nude or faked: late since 2:00 PM");
        // Told of an earlier mail meanwhile: never quieter for it
        ok(post("/admin/salon-checks/photos/" + one + "/told", map("reason", "NUDITY_OR_FAKE", "how", "EMAIL", "at",
                NOW.minusSeconds(60).toString()), support));
        CLOCK.advance(Duration.ofMinutes(120));
        assertThat(ring().mark()).isGreaterThan(last);
        decide(one, "BACK", null);
        assertThat(rings()).isEmpty();

        ok(tell(person(), one, "UNDER_18"));
        assertThat(ring().title()).isEqualTo("Someone under 18 in a photo? Look now");
        decide(one, "BACK", null);
        ok(tell(person(), one, "NOT_THEIRS"));
        assertThat(ring().kind()).isEqualTo("TEAM_PHOTO_REPORTED");
    }

    private List<TeamWork.Item> rings() {
        return teamWork.waiting(new TeamWork.Team(Set.of(support), Set.of()), CLOCK.instant());
    }

    private TeamWork.Item ring() {
        assertThat(rings()).hasSize(1);
        return rings().get(0);
    }

    // ---------- the salon's own photos ----------

    @Test
    void anOutsideAndAnInsidePhotoGoAtOnceAndTheSalonStaysOpen() throws IOException {
        List<UUID> files = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            files.add(UUID.fromString((String) field(ok(upload("SHOP_PHOTO", owner, TestPictures.jpeg(i))), "id")));
        }
        UUID front = files.get(0);
        jdbc.update("UPDATE shops SET shop_photo_file_id = ?, shown_photo_file_id = ? WHERE id = ?", front, front, salon);
        for (int i = 1; i < 3; i++) {
            jdbc.update("INSERT INTO shop_photos (shop_id, kind, file_id, position, state, in_use, shown, added_at) VALUES (?, 'INSIDE', ?, ?, "
                    + "'OK', true, true, now())", salon, files.get(i), i);
        }
        String path = "/admin/salon-checks/salons/" + salon + "/shop-photos";
        Map<String, Object> why = map("reason", "NOT_ALLOWED", "note", "Mail, CLZ-1042");
        assertThat(get(path, owner).status()).isEqualTo(403);
        assertThat(post(path + "/" + front + "/take-off", why, owner).status()).isEqualTo(403);
        assertThat(shopPhotos(ok(get(path, support)))).containsExactly("FRONT " + front, "INSIDE " + files.get(1), "INSIDE " + files.get(2));

        assertThat(shopPhotos(ok(post(path + "/" + front + "/take-off", why, support)))).containsExactly("INSIDE " + files.get(1),
                "INSIDE " + files.get(2));
        assertThat(field(notShown(ok(get(path, support))).get(0), "keptUntil")).isEqualTo(NOW.plus(Duration.ofDays(180)).toString());
        assertThat(notShown(ok(get(path, support))).get(0)).asString().doesNotContain("http");
        assertThat(shopPhotos(ok(post(path + "/" + files.get(1) + "/take-off", why, support)))).containsExactly("INSIDE " + files.get(2));
        assertThat(post(path + "/" + front + "/take-off", why, support).code()).isEqualTo("PHOTO_OVER");
        Object page = ok(get("/salons/" + salon, asha));
        assertThat(field(page, "photoUrl")).isNull();
        assertThat((List<?>) field(page, "insidePhotoUrls")).hasSize(1);
        ok(get("/salons?lat=17.4650&lng=78.3640", asha));
        assertThat(jdbc.queryForObject("SELECT status FROM shops WHERE id = ?", String.class, salon)).isEqualTo("APPROVED");
        assertThat(count("shop_photos WHERE state = 'SENT_BACK' AND reasons = '{NOT_ALLOWED}' AND NOT shown")).isEqualTo(2);
        assertThat(told(owner)).filteredOn(t -> t.startsWith("SALON_PHOTO_TAKEN_OFF|We took a photo of your salon down|")).isNotEmpty();
        assertThat(count("salon_page_decisions WHERE about = 'SHOP_PHOTO'")).isEqualTo(2);

        // His next one waits for a person: customers don't see it before
        UUID next = UUID.fromString((String) field(ok(upload("SHOP_PHOTO", owner, TestPictures.jpeg(4))), "id"));
        TestData.unlockEditing(jdbc, redis);
        ok(put("/shops/me/photos", map("version", jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon),
                "shopPhotoFileId", next), owner));
        assertThat(field(ok(get("/salons/" + salon, asha)), "photoUrl")).isNull();
        assertThat(shopPhotos(ok(get(path, support)))).containsExactly("INSIDE " + files.get(2));
    }

    private static List<String> shopPhotos(Object list) {
        return ((List<?>) list).stream().filter(p -> Boolean.TRUE.equals(field(p, "shown"))).map(p -> field(p, "kind") + " " + field(p, "id"))
                .toList();
    }

    private static List<?> notShown(Object list) {
        return ((List<?>) list).stream().filter(p -> Boolean.FALSE.equals(field(p, "shown"))).toList();
    }

    // ---------- kept out of use, and locked (Pooja's P1, P2, P5) ----------

    @Autowired in.apnidukan.files.service.LockedFileMover mover;

    /** What this link opens now: the status storage answers. */
    private static int opened(Object url) throws Exception {
        try (java.net.http.HttpClient web = java.net.http.HttpClient.newHttpClient()) {
            return web.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url.toString())).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private Object ofSalon(UUID photo) {
        return ((List<?>) field(ok(get("/admin/salon-checks/salons/" + salon + "/photos", support)), "photos")).stream()
                .filter(p -> field(p, "id").equals(photo.toString())).findFirst().orElseThrow();
    }

    private UUID fileOf(UUID photo) {
        return jdbc.queryForObject("SELECT file_id FROM salon_work_photos WHERE id = ?", UUID.class, photo);
    }

    @Test
    void oneWeTookOffHasNoLinkForAnybodyAndTheOldOnesAreDead() throws Exception {
        UUID one = on(1);
        Object seen = shown().get(0);
        assertThat(opened(field(seen, "url"))).isEqualTo(200);
        assertThat(opened(field(seen, "smallUrl"))).isEqualTo(200);
        ok(tell(asha, one, "NOT_THEIRS"));
        decide(one, "OFF", "COPIED");
        assertThat(mover.runOnce()).isEqualTo(1);
        assertThat(mover.runOnce()).as("once").isZero();
        assertThat(opened(field(seen, "url"))).as("the link of before").isEqualTo(404);
        assertThat(opened(field(seen, "smallUrl"))).isEqualTo(404);
        assertThat(count("file_deletions")).isZero();

        Object his = photo(mine(), 0);
        assertThat(field(his, "state")).isEqualTo("REFUSED");
        assertThat(field(his, "url")).isNull();
        assertThat(field(his, "smallUrl")).isNull();
        assertThat(get("/files/" + fileOf(one) + "/link", owner).status()).isEqualTo(404);
        Object ours = ofSalon(one);
        assertThat(field(ours, "url")).isNull();
        assertThat(field(ours, "covered")).isEqualTo(false);
        assertThat(field(ours, "locked")).isEqualTo(false);
        assertThat(field(ours, "keptUntil")).isEqualTo(NOW.plus(Duration.ofDays(180)).toString());
        assertThat(post("/admin/salon-checks/photos/" + one + "/show", null, support).code()).isEqualTo("PHOTO_KEPT");
        assertThat(ok(get("/admin/salon-checks/photos/taken-off", support)).toString()).doesNotContain("http");

        // A mistake of ours: it is there again, whole
        decide(one, "BACK", null);
        assertThat(opened(field(shown().get(0), "url"))).isEqualTo(200);
        assertThat(count("files WHERE locked OR kept_until IS NOT NULL")).isZero();
    }

    /** Nikhil's S3: seen by us once, a picture must not stay on the phone it was seen on. */
    @Test
    void whatOurTeamOpensIsNotKeptByTheBrowserAndTheLinkSoonEnds() throws Exception {
        UUID one = on(1);
        String url = field(ofSalon(one), "url").toString();
        assertThat(url).contains("response-cache-control=no-store").contains("X-Amz-Expires=900");
        try (java.net.http.HttpClient web = java.net.http.HttpClient.newHttpClient()) {
            assertThat(web.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).headers().firstValue("Cache-Control")).contains("no-store");
        }
        ok(tell(asha, one, "NUDITY_OR_FAKE"));
        assertThat(field(ok(post("/admin/salon-checks/photos/" + one + "/show", null, support)), "url").toString())
                .contains("response-cache-control=no-store");
    }

    @Test
    void neitherClosingTheSalonNorLeavingItWipesWhatWeKeep() throws Exception {
        UUID taken = on(1);
        UUID locked = on(2);
        decide(taken, "OFF", "SEXUAL");
        ok(post("/admin/salon-checks/photos/" + locked + "/lock", null, support));
        UUID takenFile = fileOf(taken);
        UUID lockedFile = fileOf(locked);
        TestData.unlockEditing(jdbc, redis);
        ok(post("/shops/me/close", map("version", jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Integer.class, salon)), owner));
        assertThat(count("salon_work_photos")).isZero();
        CLOCK.set(NOW.plus(Duration.ofDays(179)));
        cleanup.runOnce();
        assertThat(count("files WHERE purpose = 'WORK_PHOTO'")).isEqualTo(2);
        CLOCK.set(NOW.plus(Duration.ofDays(181)));
        cleanup.runOnce();
        assertThat(count("files WHERE id = '" + takenFile + "'")).as("its time is over").isZero();
        assertThat(count("file_deletions")).isEqualTo(1);
        assertThat(count("files WHERE id = '" + lockedFile + "'")).as("a lock has no end but ours").isEqualTo(1);

        UUID boss = boss();
        ok(post("/admin/salon-cards/locked/" + lockedFile + "/unlock", map("why", "180 days over"), boss));
        cleanup.runOnce();
        assertThat(count("files WHERE id = '" + lockedFile + "'")).isZero();
    }

    private UUID boss() {
        UUID boss = person();
        jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', name = 'Boss' WHERE id = ?", boss);
        return boss;
    }

    @Test
    void theLockWorksWhateverTheStateAndEndsInKeeping() throws Exception {
        UUID off = on(1);
        UUID hidden = on(2);
        decide(off, "OFF", "SEXUAL");
        ok(tell(asha, hidden, "NUDITY_OR_FAKE"));
        ai = asked -> found(CardPart.PICTURE, CardRefusal.COPIED, Level.YES);
        ok(add(uploaded(TestPictures.jpeg(3)), haircut));
        checks.runOnce();
        UUID refused = jdbc.queryForObject("SELECT id FROM salon_work_photos WHERE reason = 'COPIED'", UUID.class);
        for (UUID photo : List.of(off, hidden, refused)) {
            ok(post("/admin/salon-checks/photos/" + photo + "/lock", null, support));
            ok(post("/admin/salon-checks/photos/" + photo + "/lock", null, support));   // twice
            Object ours = ofSalon(photo);
            assertThat(field(ours, "locked")).isEqualTo(true);
            assertThat(field(ours, "url")).isNull();
            assertThat(post("/admin/salon-checks/photos/" + photo + "/show", null, support).code()).isEqualTo("PHOTO_KEPT");
            assertThat(post("/admin/salon-checks/photos/" + photo + "/decide", map("decision", "BACK"), support).code()).isEqualTo("PHOTO_OVER");
        }
        assertThat(count("salon_card_locks WHERE kind = 'WORK' AND unlocked_at IS NULL")).isEqualTo(3);
        assertThat(count("salon_page_decisions WHERE decision = 'LOCKED'")).isEqualTo(3);
        assertThat(count("salon_card_locks WHERE kept_until IS NULL AND picture = '" + fileOf(refused) + "'")).as("nobody saw it").isEqualTo(1);
        assertThat(mover.runOnce()).isEqualTo(3);

        // Unlocked too early: out of use all the same until its 180 days are over
        UUID boss = boss();
        Object list = ok(get("/admin/salon-cards/checks", boss));
        assertThat((List<?>) field(list, "locked")).allSatisfy(l -> assertThat(field(l, "kind")).isEqualTo("WORK"));
        ok(post("/admin/salon-cards/locked/" + fileOf(hidden) + "/unlock", map("why", "A mistake"), boss));
        assertThat(field(ofSalon(hidden), "locked")).isEqualTo(false);
        assertThat(field(ofSalon(hidden), "url")).isNull();
        assertThat(field(ofSalon(hidden), "keptUntil")).isEqualTo(NOW.plus(Duration.ofDays(180)).toString());
        CLOCK.set(NOW.plus(Duration.ofDays(181)));
        cleanup.runOnce();
        assertThat(count("salon_work_photos WHERE removed_at IS NULL")).as("the other two are locked").isEqualTo(2);
    }

    @Test
    void ofNudityAndUnder18TheOwnerHearsOnlyWhenWeSaySo() throws IOException {
        UUID one = on(1);
        UUID two = on(2);   // before: after we took one off, a person looks at his next ones
        UUID three = on(3);
        ok(tell(asha, one, "UNDER_18"));
        Object his = photo(mine(), 0);
        assertThat(field(his, "state")).isEqualTo("CHECKING");
        assertThat(field(his, "hiddenFor")).isNull();
        assertThat(field(his, "canReply")).isEqualTo(false);
        assertThat(post(PHOTOS + "/" + one + "/reply", map("words", "Why?"), owner).code()).isEqualTo("NOTHING_TO_ANSWER");
        assertThat(field(team().get(0), "ownerTold")).isEqualTo(false);
        String path = "/admin/salon-checks/photos/" + one;
        assertThat(post(path + "/tell-owner", null, support).code()).as("nothing is decided").isEqualTo("NOTHING_TO_TELL");

        ok(post(path + "/decide", map("decision", "OFF", "reason", "UNDER_18", "tellOwner", false), support));
        assertThat(field(photo(mine(), 0), "state")).isEqualTo("CHECKING");
        assertThat(told(owner)).isEmpty();
        assertThat(field(ofSalon(one), "ownerTold")).isEqualTo(false);
        ok(post(path + "/tell-owner", null, support));
        assertThat(told(owner)).containsExactly("SALON_WORK_PHOTO_REFUSED|We couldn't use a photo|See why, or choose another one.");
        assertThat(field(photo(mine(), 0), "state")).isEqualTo("REFUSED");
        assertThat(field(photo(mine(), 0), "reason")).isEqualTo("UNDER_18");
        assertThat(field(ofSalon(one), "ownerTold")).isEqualTo(true);
        assertThat(post(path + "/tell-owner", null, support).code()).isEqualTo("NOTHING_TO_TELL");

        // Fine after all: he never knew, so there is nothing to tell
        ok(tell(asha, two, "NUDITY_OR_FAKE"));
        decide(two, "BACK", null);
        ok(tell(person(), two, "UNDER_18"));
        ok(post("/admin/salon-checks/photos/" + two + "/lock", null, support));
        assertThat(told(owner)).hasSize(1);
        assertThat(field(photo(mine(), 1), "state")).as("the police may have to come first").isEqualTo("CHECKING");
        assertThat(field(photo(mine(), 1), "url")).isNull();

        // "This is me", and then something worse: he keeps what he was told
        ok(tell(asha, three, "ME"));
        ok(tell(person(), three, "NUDITY_OR_FAKE"));
        assertThat(field(photo(mine(), 2), "hiddenFor")).isEqualTo("PERSON");
    }

    /** Kavya's K1: a colleague marked it fine while "Take it off" was open on another screen. */
    @Test
    void aScreenFromBeforeSomebodyDecidedDecidesNothing() throws Exception {
        UUID one = on(1);
        ok(tell(asha, one, "NOT_THEIRS"));
        Object version = field(team().get(0), "version");
        decide(one, "BACK", null);
        Map<String, Object> late = map("decision", "OFF", "reason", "COPIED", "version", version);
        assertThat(post("/admin/salon-checks/photos/" + one + "/decide", late, support).code()).isEqualTo("PHOTO_OVER");
        assertThat(ids(shown())).containsExactly(one);

        // Two at the same moment, from the same screen: one of them
        ok(tell(person(), one, "OTHER"));
        Object now = field(team().get(0), "version");
        List<Reply> both = together(() -> post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "BACK", "version", now), support),
                () -> post("/admin/salon-checks/photos/" + one + "/decide", map("decision", "OFF", "reason", "COPIED", "version", now), support));
        assertThat(both).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
        assertThat(shown()).hasSize(both.get(0).status() == 200 ? 1 : 0);
    }

    @Autowired in.apnidukan.files.repo.FileDeletionStore deletionQueue;
    @Autowired in.apnidukan.files.storage.FileStorage storage;
    @Autowired org.springframework.transaction.support.TransactionOperations inOneGo;
    @Autowired in.apnidukan.common.jobs.JobLeases leases;
    @Autowired in.apnidukan.files.service.FileDeletionJob storageDeletions;

    /** What storage has of this salon's work photos. */
    private List<String> stored() {
        try (S3Client s3 = TestContainers.s3Client()) {
            return s3.listObjectsV2(b -> b.bucket(TestContainers.BUCKET).prefix("shops/" + salon + "/")).contents().stream()
                    .map(o -> o.key()).sorted().toList();
        }
    }

    /** The mover on storage where something happens right before a call with this name is made for the key of the new copy. */
    private in.apnidukan.files.service.LockedFileMover moverWhere(String call, String keyPart, Runnable happens) {
        java.util.Set<Object> copies = new java.util.HashSet<>();
        Object on = java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {in.apnidukan.files.storage.FileStorage.class},
                (proxy, method, args) -> {
                    if (method.getName().equals(call) && args[args.length - 1].toString().contains(keyPart)
                            && (call.equals("copy") || copies.contains(args[0]))) {
                        happens.run();
                    }
                    if (method.getName().equals("copy")) {
                        copies.add(args[1]);
                    }
                    try {
                        return method.invoke(storage, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return new in.apnidukan.files.service.LockedFileMover(deletionQueue, (in.apnidukan.files.storage.FileStorage) on, inOneGo, leases, CLOCK,
                false);
    }

    /** L1 of Siddharth's last check: a copy no row names was there for ever. */
    @Test
    void aServerThatStopsRightAfterTheCopyLeavesNothingBehind() throws IOException {
        UUID one = on(1);
        decide(one, "OFF", "COPIED");
        List<String> before = stored();
        in.apnidukan.files.service.LockedFileMover stops = moverWhere("size", "", () -> {
            throw new IllegalStateException("The server stopped");
        });
        assertThat(stops.runOnce()).isZero();
        assertThat(stops.runOnce()).isZero();
        assertThat(stored()).as("two tries, two copies").hasSize(before.size() + 2).containsAll(before);
        storageDeletions.runOnce();
        assertThat(stored()).as("one that is being made isn't touched").hasSize(before.size() + 2);
        CLOCK.advance(Duration.ofMinutes(61));
        storageDeletions.runOnce();
        assertThat(stored()).as("the picture is where its row says").isEqualTo(before);

        assertThat(mover.runOnce()).isEqualTo(1);
        CLOCK.advance(Duration.ofDays(1));
        storageDeletions.runOnce();
        assertThat(stored()).hasSize(before.size()).doesNotContainAnyElementsOf(before);
        assertThat(stored()).contains(jdbc.queryForObject("SELECT storage_key FROM files WHERE id = ?", String.class, fileOf(one)));
        assertThat(count("file_deletions")).isZero();
    }

    /** The other server's deletion job comes while this one stands still in the middle of a move. */
    @Test
    void aMoveThatTookTooLongNeverPointsTheRowAtADeletedCopy() throws IOException {
        UUID one = on(1);
        decide(one, "OFF", "COPIED");
        List<String> before = stored();
        assertThat(moverWhere("copy", "-small", () -> {
            CLOCK.advance(Duration.ofMinutes(61));
            storageDeletions.runOnce();
        }).runOnce()).isZero();
        assertThat(stored()).containsAll(before);
        assertThat(before).contains(jdbc.queryForObject("SELECT storage_key FROM files WHERE id = ?", String.class, fileOf(one)));
        storageDeletions.runOnce();
        assertThat(stored()).isEqualTo(before);
        assertThat(mover.runOnce()).isEqualTo(1);
    }

    @Test
    void anOutsidePhotoIsLockedAlsoWhileItWaitsAndCantComeBack() throws Exception {
        UUID front = UUID.fromString((String) field(ok(upload("SHOP_PHOTO", owner, TestPictures.jpeg(1))), "id"));
        UUID waiting = UUID.fromString((String) field(ok(upload("SHOP_PHOTO", owner, TestPictures.jpeg(2))), "id"));
        jdbc.update("UPDATE shops SET shop_photo_file_id = ?, shown_photo_file_id = ? WHERE id = ?", waiting, front, salon);
        Object old = field(ok(get("/salons/" + salon, asha)), "photoUrl");
        assertThat(opened(old)).isEqualTo(200);
        String path = "/admin/salon-checks/salons/" + salon + "/shop-photos";
        assertThat(post(path + "/" + front + "/lock", map("note", " "), support).status()).isEqualTo(400);
        assertThat(notShown(ok(post(path + "/" + front + "/lock", map("note", "Mail, CLZ-1042"), support)))).extracting(p -> field(p, "id"))
                .containsExactly(waiting.toString());
        assertThat(field(ok(get("/salons/" + salon, asha)), "photoUrl")).isNull();
        assertThat(mover.runOnce()).isEqualTo(1);
        assertThat(opened(old)).as("also the link of up to two hours").isEqualTo(404);
        Object locked = notShown(ok(post(path + "/" + waiting + "/lock", map("note", "The same"), support))).get(0);
        assertThat(field(locked, "locked")).isEqualTo(true);
        assertThat(field(locked, "url")).isNull();
        assertThat(post(path + "/" + waiting + "/lock", map("note", "Again"), support).code()).isEqualTo("PHOTO_OVER");
        assertThat(told(owner)).noneMatch(t -> t.startsWith("SALON_PHOTO_TAKEN_OFF"));
        assertThat(count("salon_card_locks WHERE kind = 'SHOP'")).isEqualTo(2);
        assertThat(count("shop_photos WHERE file_id = '" + waiting + "' AND state = 'SENT_BACK'")).isEqualTo(1);
        // His own screens go on, without it, and he can't choose it again
        ok(get("/shops/me", owner));
        TestData.unlockEditing(jdbc, redis);
        Reply again = put("/shops/me/photos", map("version", jdbc.queryForObject("SELECT version FROM shops WHERE id = ?", Long.class, salon),
                "shopPhotoFileId", front), owner);
        assertThat(again.status()).isEqualTo(400);
        assertThat(((Map<?, ?>) again.details()).containsKey("shopPhotoFileId")).isTrue();
    }

    @Test
    void anOutsidePhotoWeTookOffGoesAfterItsTimeAndTheSalonIsAskedForAnother() throws IOException {
        UUID front = UUID.fromString((String) field(ok(upload("SHOP_PHOTO", owner, TestPictures.jpeg(1))), "id"));
        jdbc.update("UPDATE shops SET shop_photo_file_id = ?, shown_photo_file_id = ? WHERE id = ?", front, front, salon);
        ok(post("/admin/salon-checks/salons/" + salon + "/shop-photos/" + front + "/take-off", map("reason", "NOT_ALLOWED", "note", "x"), support));
        CLOCK.set(NOW.plus(Duration.ofDays(180)));
        cleanup.runOnce();
        assertThat(count("files WHERE id = '" + front + "'")).isZero();
        assertThat(count("shops WHERE id = '" + salon + "' AND shop_photo_file_id IS NULL")).isEqualTo(1);
        ok(get("/shops/me", owner));
        ok(get("/salons/" + salon, asha));
    }

    /** Nikhil's S4: also support people. */
    @Test
    void nobodyDecidesAboutTheSalonTheyWorkIn() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "NUDITY_OR_FAKE"));
        ok(post("/admin/salon-checks/photos/" + one + "/told", map("reason", "NOT_THEIRS", "how", "EMAIL", "note", "CLZ-1042"), support));
        UUID colleague = person();
        jdbc.update("UPDATE users SET admin_role = 'ADMIN', admin_designation = 'SUPPORT' WHERE id = ?", colleague);
        TestData.member(jdbc, salon, support, "HELPER");
        // L-S2: nor reads who told us, in the list or on the salon's page
        for (String list : List.of("/admin/salon-checks/photos", "/admin/salon-checks/salons/" + salon + "/photos")) {
            Object his = ((List<?>) field(ok(get(list, support)), "photos")).get(0);
            assertThat(field(his, "ownSalon")).isEqualTo(true);
            assertThat((List<?>) field(his, "reports")).hasSize(2).allSatisfy(r -> {
                assertThat(field(r, "userId")).isNull();
                assertThat(field(r, "name")).isNull();
                assertThat(field(r, "note")).isNull();
                assertThat(field(r, "reason")).isNotNull();
            });
            Object theirs = ((List<?>) field(ok(get(list, colleague)), "photos")).get(0);
            assertThat(field(theirs, "ownSalon")).isEqualTo(false);
            assertThat((List<?>) field(theirs, "reports")).anyMatch(r -> asha.toString().equals(field(r, "userId")))
                    .anyMatch(r -> "CLZ-1042".equals(field(r, "note")));
        }
        assertThat(field(ok(post("/admin/salon-checks/photos/" + one + "/show", null, support)), "reports").toString()).doesNotContain(asha.toString());
        String base = "/admin/salon-checks/";
        Map<String, Object> calls = map("photos/" + one + "/decide", map("decision", "BACK"), "photos/" + one + "/lock", null,
                "photos/" + one + "/tell-owner", null, "photos/" + one + "/told", map("reason", "ME", "how", "EMAIL"),
                "salons/" + salon + "/landmark/take-off", map("landmark", "x", "note", "x"),
                "salons/" + salon + "/shop-photos/" + one + "/take-off", map("reason", "NOT_ALLOWED", "note", "x"),
                "salons/" + salon + "/shop-photos/" + one + "/lock", map("note", "x"),
                "women-staff/" + salon + "/hide", map("words", "x"), "prices/" + salon, map("step", "ASKED"));
        calls.forEach((path, body) -> {
            Reply r = post(base + path, body, support);
            assertThat(r.status()).as(path + r.text()).isEqualTo(403);
            assertThat(r.code()).as(path).isEqualTo("OWN_SHOP");
        });
        assertThat(jdbc.queryForObject("SELECT state FROM salon_work_photos", String.class)).isEqualTo("HIDDEN");
    }

    /** A service renamed after its photo was shown. */
    @Test
    void aServiceThatIsForChildrenNowTakesItsPhotosAlong() throws Exception {
        UUID one = on(1);
        UUID two = on(2);
        ok(put(PHOTOS + "/" + two + "/service", map("serviceId", facial), owner));
        Object renamed = ok(call(HttpMethod.PATCH, "/salon/services/" + haircut, map("version", 0, "name", "Kids haircut"), owner));
        assertThat(field(renamed, "photosTakenOff")).isEqualTo(1);
        assertThat(ids(shown())).containsExactly(two);
        assertThat(told(owner)).containsExactly("SALON_WORK_PHOTO_KIDS|Photos left your page|Photos of anyone under 18 can't be shown, so we took "
                + "the photos of \"Kids haircut\" off your page.");
        assertThat(count("salon_work_photos WHERE id = '" + one + "' AND removed_at IS NOT NULL")).isEqualTo(1);
        // Another name for children, another price: nothing more to take
        Object again = ok(call(HttpMethod.PATCH, "/salon/services/" + haircut, map("version", field(renamed, "version"), "name", "Haircut for "
                + "children"), owner));
        assertThat(field(again, "photosTakenOff")).isEqualTo(0);
        ok(add(uploaded(TestPictures.jpeg(1)), facial));   // nothing was wrong with the photo

        // Sent at the very moment of the renaming: seen by one of the two
        for (int i = 3; i <= 6; i++) {
            UUID beard = service(salon, "Beard " + i, 10_000, i);
            UUID file = uploaded(TestPictures.jpeg(i));
            List<Reply> both = together(() -> call(HttpMethod.PATCH, "/salon/services/" + beard, map("version", 0, "name", "Child cut "
                    + beard.toString().substring(0, 4)), owner), () -> add(file, beard));
            ok(both.get(0));
            assertThat(count("salon_work_photos WHERE service_id = '" + beard + "' AND removed_at IS NULL")).isZero();
        }
    }

    /** Siddharth's N8: the photo is long gone, and that somebody told us something false of it still counts. */
    @Test
    void aFalseReportOutlivesThePhotoItWasAbout() throws IOException {
        UUID one = on(1);
        ok(tell(asha, one, "ME"));
        decide(one, "FALSE_REPORT", null);
        ok(remove(one));
        CLOCK.advance(Duration.ofDays(60));
        cleanup.runOnce();
        UUID two = on(2);
        assertThat(field(ok(tell(asha, two, "ME")), "hidden")).as("looked at first").isEqualTo(false);
        CLOCK.advance(Duration.ofDays(121));
        cleanup.runOnce();
        cleanup.runOnce();
        assertThat(count("salon_work_photos WHERE id = '" + one + "'")).isZero();
        assertThat(count("salon_work_photo_reports WHERE was_false")).isZero();
    }

    // ---------- the end ----------

    @Test
    void whatIsPastItsTimeGoesAndAnAccountTakesItsReportsWithIt() throws IOException {
        UUID never = uploaded(TestPictures.jpeg(9));
        UUID one = on(1);
        UUID two = on(2);
        ok(tell(asha, one, "ME"));
        ok(tell(person(), two, "NOT_THEIRS"));
        decide(two, "BACK", null);
        jdbc.update("UPDATE files SET created_at = ?", java.sql.Timestamp.from(NOW));
        CLOCK.advance(Duration.ofDays(2));
        cleanup.runOnce();
        assertThat(count("files WHERE id = '" + never + "'")).as("never sent").isZero();
        assertThat(count("files WHERE purpose = 'WORK_PHOTO'")).isEqualTo(2);

        ok(call(HttpMethod.DELETE, PHOTOS + "/" + one, null, owner));   // it was hidden: its fingerprint stays a year
        CLOCK.advance(Duration.ofDays(181));
        cleanup.runOnce();
        assertThat(count("salon_work_photos")).isEqualTo(2);
        assertThat(count("salon_work_photo_reports")).isZero();
        assertThat(count("salon_page_checks")).as("the one of the photo still there").isEqualTo(1);
        CLOCK.advance(Duration.ofDays(190));
        cleanup.runOnce();
        assertThat(count("salon_work_photos")).isEqualTo(1);
    }

    /** From storage too. What is still open stays, however long that takes. */
    @Test
    void refusedOnesGoAfterThirtyDaysAndTakenOffOnesAfterAHundredAndEighty() throws IOException {
        UUID off = on(1);
        ok(tell(asha, off, "NOT_THEIRS"));
        decide(off, "OFF", "COPIED");
        UUID his = on(5);   // looked at by a person, after a take-off
        ai = asked -> found(CardPart.PICTURE, CardRefusal.COPIED, Level.YES);
        ok(add(uploaded(TestPictures.jpeg(2)), haircut));
        checks.runOnce();
        UUID refused = refusedOne();
        ok(add(uploaded(TestPictures.jpeg(3)), haircut));
        checks.runOnce();
        UUID asked = jdbc.queryForObject("SELECT id FROM salon_work_photos WHERE state = 'REFUSED' AND id NOT IN (?, ?)", UUID.class, off,
                refused);
        ok(post(PHOTOS + "/" + asked + "/reply", map("words", "I took it myself"), owner));
        Map<UUID, String> keys = new java.util.HashMap<>();
        for (UUID photo : List.of(off, refused, asked, his)) {
            keys.put(photo, jdbc.queryForObject("SELECT f.storage_key FROM files f JOIN salon_work_photos p ON p.file_id = f.id WHERE p.id = ?",
                    String.class, photo));
        }

        CLOCK.set(NOW.plus(Duration.ofDays(29)));
        cleanup.runOnce();
        assertThat(count("salon_work_photos WHERE removed_at IS NOT NULL")).isZero();
        // He takes one away himself: its bytes don't stay a year either
        ok(call(HttpMethod.DELETE, PHOTOS + "/" + refused, null, owner));
        assertThat(erasedOn(keys.get(refused))).isEqualTo(NOW.plus(Duration.ofDays(30)));

        CLOCK.set(NOW.plus(Duration.ofDays(30)));
        cleanup.runOnce();
        assertThat(count("salon_work_photos WHERE id = '" + off + "' AND removed_at IS NOT NULL")).as("customers saw it").isZero();
        assertThat(count("files WHERE storage_key = '" + keys.get(asked) + "'")).as("still open").isEqualTo(1);
        assertThat(count("files WHERE storage_key = '" + keys.get(his) + "'")).isEqualTo(1);

        decide(asked, "OFF", "COPIED");
        CLOCK.set(NOW.plus(Duration.ofDays(59)));
        cleanup.runOnce();
        assertThat(count("files WHERE storage_key = '" + keys.get(asked) + "'")).isEqualTo(1);
        CLOCK.set(NOW.plus(Duration.ofDays(60)));
        cleanup.runOnce();
        assertThat(count("files WHERE storage_key = '" + keys.get(asked) + "'")).as("30 days from the second decision").isZero();

        CLOCK.set(NOW.plus(Duration.ofDays(180)).minusSeconds(1));
        cleanup.runOnce();
        assertThat(count("files WHERE storage_key = '" + keys.get(off) + "'")).isEqualTo(1);
        CLOCK.set(NOW.plus(Duration.ofDays(180)));
        cleanup.runOnce();
        assertThat(erasedOn(keys.get(off))).as("due now").isEqualTo(CLOCK.instant());
        assertThat(add(uploaded(TestPictures.jpeg(1)), haircut).code()).as("the same one can't come back").isEqualTo("CARD_REFUSED");
        assertThat(count("salon_work_photos WHERE id = '" + off + "' AND removed_at IS NOT NULL")).isEqualTo(1);
    }

    private UUID refusedOne() {
        return jdbc.queryForObject("SELECT id FROM salon_work_photos WHERE state = 'REFUSED' ORDER BY place DESC LIMIT 1", UUID.class);
    }

    private java.time.Instant erasedOn(String key) {
        return jdbc.queryForObject("SELECT next_try_at FROM file_deletions WHERE storage_key = ?", java.sql.Timestamp.class, key).toInstant();
    }

    @Test
    void aLeavingOwnerTakesHisPhotosAlong() throws IOException {
        on(1);
        UUID next = person();
        TestData.member(jdbc, salon, next, "HELPER");
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s -> listeners.forEach(l ->
                l.memberRemoved(salon, owner)));
        assertThat(shown()).isEmpty();
        assertThat(count("files WHERE purpose = 'WORK_PHOTO'")).isZero();
    }

    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired List<in.apnidukan.common.context.ShopChangeListener> listeners;
    @Autowired List<in.apnidukan.common.context.AccountDeletionListener> deletions;

    // ---------- helpers ----------

    private static final String PHOTOS = "/salon/page/photos";

    private UUID uploaded(byte[] bytes) {
        return UUID.fromString((String) field(ok(upload("WORK_PHOTO", owner, bytes)), "id"));
    }

    private Reply add(UUID file, UUID service) {
        return post(PHOTOS, map("photos", List.of(map("fileId", file, "serviceId", service)), "agreed", true), owner);
    }

    /** A photo customers see. */
    private UUID on(int number) throws IOException {
        List<?> all = (List<?>) field(ok(add(uploaded(TestPictures.jpeg(number)), haircut)), "photos");
        checks.runOnce();
        return UUID.fromString((String) field(all.get(all.size() - 1), "id"));
    }

    private Reply remove(UUID photo) {
        return call(HttpMethod.DELETE, PHOTOS + "/" + photo, null, owner);
    }

    /** Came to this salon once. */
    private void booked(UUID who) {
        java.sql.Timestamp start = java.sql.Timestamp.from(NOW.minus(Duration.ofDays(9 + visits)));
        jdbc.update("INSERT INTO appointments (id, booking_no, shop_id, staff_id, customer_id, kind, status, starts_at, ends_at, start_code, "
                + "created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'BOOKING', 'COMPLETED', ?, ?::timestamptz + interval '30 minutes', "
                + "'1234', ?, ?, ?)", UUID.randomUUID(), "W%06d".formatted(++visits), salon, lakshmi, who, start, start, who, start, start);
    }

    private int visits;

    private Object mine() {
        return ok(get(PHOTOS, owner));
    }

    private static Object photo(Object mine, int index) {
        return ((List<?>) field(mine, "photos")).get(index);
    }

    private List<?> shown() {
        return (List<?>) field(ok(get("/salons/" + salon, asha)), "workPhotos");
    }

    private static List<UUID> ids(List<?> photos) {
        return photos.stream().map(p -> UUID.fromString((String) field(p, "id"))).toList();
    }

    private Reply tell(UUID who, UUID photo, String why) {
        return post("/salons/" + salon + "/work-photos/" + photo + "/reports", map("reason", why), who);
    }

    private List<?> team() {
        return (List<?>) field(ok(get("/admin/salon-checks/photos", support)), "photos");
    }

    private void decide(Object photo, String what, String why) {
        ok(post("/admin/salon-checks/photos/" + photo + "/decide", map("decision", what, "reason", why), support));
    }
}
