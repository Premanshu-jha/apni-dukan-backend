package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardPart;
import in.apnidukan.salon.domain.CardRefusal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The checks of owners' own card pictures and words (V291). A server takes a check for a while ({@link #claim}) and asks the
 * AI with no transaction open; what comes back is written only while the check is still WAITING and in the same try, so an
 * answer that comes too late, or about a picture he replaced, changes nothing.
 */
@Repository
public class CardCheckStore {

    private static final String COLUMNS = "k.id, k.card_id, k.shop_id, k.owner_id, k.kind, k.picture, k.words_print, k.state, "
            + "k.why_person, k.part, k.reason, k.made_with_ai, k.created_at, k.asked_at, k.person_since, k.locked";

    private final JdbcTemplate jdbc;

    public CardCheckStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void add(CardCheck c, String wordsPrint) {
        jdbc.update("INSERT INTO salon_card_checks (id, card_id, shop_id, owner_id, kind, picture, words_print, state, due_at, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'WAITING', ?, ?)", c.id(), c.cardId(), c.shopId(),
                c.ownerId(), c.kind().name(), c.picture(), wordsPrint, AppointmentStore.at(c.createdAt()),
                AppointmentStore.at(c.createdAt()));
    }

    public Optional<CardCheck> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_card_checks k WHERE k.id = ?", (rs, i) -> read(rs), id).stream()
                .findFirst();
    }

    public Optional<CardCheck> ofCard(UUID cardId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_card_checks k WHERE k.card_id = ?", (rs, i) -> read(rs), cardId)
                .stream().findFirst();
    }

    /** He chose something else: nobody looks at these any more. */
    public void drop(UUID cardId) {
        jdbc.update("UPDATE salon_card_checks SET state = 'DROPPED' WHERE card_id = ? AND state IN ('WAITING', 'PERSON')",
                cardId);
    }

    // ---------- the limits ----------

    /** Checks this salon started since then, whatever became of them. The caller holds the salon's row. */
    public int startedSince(UUID shopId, Instant since) {
        return count("SELECT count(*) FROM salon_card_checks WHERE shop_id = ? AND created_at >= ?", shopId,
                AppointmentStore.at(since));
    }

    /** Refusals that count, since then and since our team last allowed the salon again. */
    public int refusalsSince(UUID shopId, Instant since) {
        return count("SELECT count(*) FROM salon_card_checks k WHERE k.shop_id = ? AND " + COUNTING, shopId,
                AppointmentStore.at(since));
    }

    public boolean lockedSinceAllowed(UUID shopId) {
        return count("SELECT count(*) FROM salon_card_checks k WHERE k.shop_id = ? AND k.locked AND " + SINCE_ALLOWED,
                shopId) > 0;
    }

    private static final String SINCE_ALLOWED = "k.created_at > COALESCE((SELECT a.allowed_at FROM salon_card_allowed a "
            + "WHERE a.shop_id = k.shop_id), '-infinity')";
    private static final String COUNTING = "k.state = 'REFUSED' AND k.created_at >= ? AND k.counts AND " + SINCE_ALLOWED;

    /** A salon that can't use its own pictures and words until our team allows it. */
    public record Stopped(UUID shopId, String salonName, long shopCode, int refusals, boolean locked) {
    }

    public List<Stopped> stopped(Instant since, int from, int most) {
        return jdbc.query("SELECT s.id, s.name, s.shop_code, x.refusals, x.locked FROM (SELECT k.shop_id, count(*) FILTER "
                        + "(WHERE " + COUNTING + ")::int AS refusals, bool_or(k.locked AND " + SINCE_ALLOWED + ") AS locked "
                        + "FROM salon_card_checks k GROUP BY k.shop_id) x JOIN shops s ON s.id = x.shop_id "
                        + "AND s.status <> 'CLOSED' WHERE x.refusals >= ? OR x.locked ORDER BY x.locked DESC, x.refusals DESC, "
                        + "s.id LIMIT ?",
                (rs, i) -> new Stopped(rs.getObject("id", UUID.class), rs.getString("name"), rs.getLong("shop_code"),
                        rs.getInt("refusals"), rs.getBoolean("locked")), AppointmentStore.at(since), from, most);
    }

    public void allow(UUID shopId, UUID by, Instant now) {
        jdbc.update("INSERT INTO salon_card_allowed (shop_id, allowed_at, allowed_by) VALUES (?, ?, ?) ON CONFLICT (shop_id) "
                + "DO UPDATE SET allowed_at = EXCLUDED.allowed_at, allowed_by = EXCLUDED.allowed_by", shopId,
                AppointmentStore.at(now), by);
    }

    /** The last refusal of this very picture, or of these very words, of this owner's. */
    public Optional<CardCheck> refusedBefore(UUID shopId, UUID ownerId, UUID picture, String wordsPrint) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_card_checks k WHERE k.shop_id = ? AND k.owner_id = ? "
                        + "AND k.state = 'REFUSED' AND ((k.part = 'PICTURE' AND k.picture = ?) "
                        + "OR (k.part = 'WORDS' AND k.words_print = ?)) ORDER BY k.created_at DESC LIMIT 1",
                (rs, i) -> read(rs), shopId, ownerId, picture, wordsPrint).stream().findFirst();
    }

    // ---------- the job ----------

    /**
     * A check taken by a server.
     * @param words what the card says, when the words are checked; else null
     * @param tries which try this is: an answer counts for it only
     */
    public record Taken(CardCheck check, String salonName, String words, boolean second, int tries, int failures,
                        int unusable) {
    }

    /** Up to {@code most} due checks, the longest waiting first; no other server takes them before {@code until}. */
    public List<Taken> claim(Instant now, Instant until, int most) {
        return jdbc.query("UPDATE salon_card_checks k SET tries = k.tries + 1, due_at = ? FROM (SELECT id FROM "
                        + "salon_card_checks WHERE state = 'WAITING' AND due_at <= ? ORDER BY due_at, id LIMIT ? FOR UPDATE "
                        + "SKIP LOCKED) d, salon_cards c, shops s WHERE k.id = d.id AND c.id = k.card_id AND s.id = k.shop_id "
                        + "RETURNING " + COLUMNS + ", k.second, k.tries, k.failures, k.unusable, s.name AS salon_name, "
                        + "c.words AS card_words",
                (rs, i) -> new Taken(read(rs), rs.getString("salon_name"),
                        rs.getString("words_print") == null ? null : rs.getString("card_words"), rs.getBoolean("second"),
                        rs.getInt("tries"), rs.getInt("failures"), rs.getInt("unusable")),
                AppointmentStore.at(until), AppointmentStore.at(now), most);
    }

    private static final String THIS_TRY = " WHERE id = ? AND state = 'WAITING' AND tries = ?";

    /** Those still without an answer from before then: our team decides. */
    public int lateToPerson(Instant before, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PERSON', why_person = 'NO_ANSWER', person_since = ? "
                + "WHERE state = 'WAITING' AND created_at <= ?", AppointmentStore.at(now), AppointmentStore.at(before));
    }

    /** From now on the bigger model is asked. False: this try is over. */
    public boolean toSecond(Taken t) {
        return jdbc.update("UPDATE salon_card_checks SET second = true, failures = 0" + THIS_TRY, t.check().id(),
                t.tries()) == 1;
    }

    /** The AI didn't answer. */
    public void failed(Taken t, Instant again) {
        jdbc.update("UPDATE salon_card_checks SET failures = failures + 1, due_at = ?" + THIS_TRY, AppointmentStore.at(again),
                t.check().id(), t.tries());
    }

    /** It answered something we can't use. */
    public void unusable(Taken t, Instant again) {
        jdbc.update("UPDATE salon_card_checks SET unusable = unusable + 1, failures = 0, due_at = ?" + THIS_TRY,
                AppointmentStore.at(again), t.check().id(), t.tries());
    }

    /** Nothing was asked (the day's limit): later. */
    public void wait(Taken t, Instant until) {
        jdbc.update("UPDATE salon_card_checks SET due_at = ?" + THIS_TRY, AppointmentStore.at(until), t.check().id(),
                t.tries());
    }

    public boolean toPerson(Taken t, CardCheck.WhyPerson why, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PERSON', why_person = ?, person_since = ?" + THIS_TRY,
                why.name(), AppointmentStore.at(now), t.check().id(), t.tries()) == 1;
    }

    /** False: this try is over, or he chose something else. */
    public boolean passed(Taken t, CardCheck.By by, boolean madeWithAi, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PASSED', decided_by = ?, made_with_ai = ?, decided_at = ?"
                + THIS_TRY, by.name(), madeWithAi, AppointmentStore.at(now), t.check().id(), t.tries()) == 1;
    }

    public boolean refused(Taken t, CardCheck.By by, CardPart part, CardRefusal reason, boolean locked, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'REFUSED', decided_by = ?, part = ?, reason = ?, counts = ?, "
                        + "locked = ?, decided_at = ?" + THIS_TRY, by.name(), part.name(), reason.name(), reason.counts(), locked, AppointmentStore.at(now),
                t.check().id(), t.tries()) == 1;
    }

    // ---------- the owner and our team ----------

    /** "Is this a mistake?": our team looks. False: there is nothing to ask about. */
    public boolean ask(UUID id, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PERSON', why_person = 'ASKED', person_since = ?, "
                        + "asked_at = ? WHERE id = ? AND state = 'REFUSED' AND asked_at IS NULL AND NOT locked",
                AppointmentStore.at(now), AppointmentStore.at(now), id) == 1;
    }

    public boolean teamPassed(UUID id, UUID by, boolean madeWithAi, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PASSED', decided_by = 'TEAM', decided_user = ?, "
                        + "made_with_ai = ?, decided_at = ?, part = NULL, reason = NULL WHERE id = ? AND state = 'PERSON'",
                by, madeWithAi, AppointmentStore.at(now), id) == 1;
    }

    public boolean teamRefused(UUID id, UUID by, CardPart part, CardRefusal reason, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'REFUSED', decided_by = 'TEAM', decided_user = ?, part = ?, "
                        + "reason = ?, counts = ?, decided_at = ?, asked_at = COALESCE(asked_at, ?) WHERE id = ? AND state = 'PERSON'",
                by, part.name(), reason.name(), reason.counts(), AppointmentStore.at(now), AppointmentStore.at(now), id) == 1;
    }

    /** What our team has to decide, the longest waiting first. */
    public List<UUID> forTeam(int most) {
        return jdbc.queryForList("SELECT id FROM salon_card_checks WHERE state = 'PERSON' ORDER BY person_since, id LIMIT ?",
                UUID.class, most);
    }

    /** Up to {@code most} from before then; one still open, or locked, stays. */
    public int purge(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_card_checks WHERE id IN (SELECT id FROM salon_card_checks WHERE created_at < ? "
                + "AND state NOT IN ('WAITING', 'PERSON') AND NOT locked LIMIT ? FOR UPDATE SKIP LOCKED)",
                AppointmentStore.at(before), most);
    }

    // ---------- what it costs ----------

    /** @param spentMicros with what is held for questions being asked now */
    public record Day(int questions, long spentMicros, boolean limitReached, String problem) {
        public static final Day NONE = new Day(0, 0, false, null);
    }

    public Day day(LocalDate day) {
        return jdbc.query("SELECT questions, spent_micros + held_micros AS spent, limit_reached, problem FROM "
                        + "salon_card_check_days WHERE day = ?", (rs, i) -> new Day(rs.getInt("questions"),
                        rs.getLong("spent"), rs.getBoolean("limit_reached"), rs.getString("problem")), day).stream()
                .findFirst().orElse(Day.NONE);
    }

    /** Holds the highest cost of one question, unless that would go over the day's limit: then false. */
    public boolean hold(LocalDate day, long micros, long limitMicros) {
        jdbc.update("INSERT INTO salon_card_check_days (day) VALUES (?) ON CONFLICT (day) DO NOTHING", day);
        if (jdbc.update("UPDATE salon_card_check_days SET held_micros = held_micros + ?, questions = questions + 1 "
                + "WHERE day = ? AND spent_micros + held_micros + ? <= ?", micros, day, micros, limitMicros) == 1) {
            return true;
        }
        jdbc.update("UPDATE salon_card_check_days SET limit_reached = true WHERE day = ? AND NOT limit_reached", day);
        return false;
    }

    /** What it really cost, in place of what was held. */
    public void settle(LocalDate day, long heldMicros, long spentMicros) {
        jdbc.update("UPDATE salon_card_check_days SET held_micros = held_micros - ?, spent_micros = spent_micros + ? "
                + "WHERE day = ?", heldMicros, spentMicros, day);
    }

    /** The AI refuses our account (null: it answers again). */
    public void problem(LocalDate day, String problem) {
        jdbc.update("UPDATE salon_card_check_days SET problem = ? WHERE day = ? AND problem IS DISTINCT FROM ?", problem, day,
                problem);
    }

    /** True for the one server that tells the super admins, once a day. */
    public boolean tellLimit(LocalDate day) {
        return jdbc.update("UPDATE salon_card_check_days SET limit_told = true WHERE day = ? AND NOT limit_told", day) == 1;
    }

    public boolean tellProblem(LocalDate day) {
        return jdbc.update("UPDATE salon_card_check_days SET problem_told = true WHERE day = ? AND NOT problem_told", day) == 1;
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    static CardCheck read(ResultSet rs) throws SQLException {
        String why = rs.getString("why_person");
        String part = rs.getString("part");
        String reason = rs.getString("reason");
        return new CardCheck(rs.getObject("id", UUID.class), rs.getObject("card_id", UUID.class),
                rs.getObject("shop_id", UUID.class), rs.getObject("owner_id", UUID.class),
                CardKind.valueOf(rs.getString("kind")), rs.getObject("picture", UUID.class),
                rs.getString("words_print") != null, CardCheck.State.valueOf(rs.getString("state")),
                why == null ? null : CardCheck.WhyPerson.valueOf(why), part == null ? null : CardPart.valueOf(part),
                reason == null ? null : CardRefusal.valueOf(reason), rs.getBoolean("made_with_ai"),
                SalonOwnCardStore.instant(rs, "created_at"), SalonOwnCardStore.instant(rs, "asked_at"),
                SalonOwnCardStore.instant(rs, "person_since"), rs.getBoolean("locked"));
    }
}
