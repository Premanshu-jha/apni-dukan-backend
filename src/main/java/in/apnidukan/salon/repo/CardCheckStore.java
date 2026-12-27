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
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The checks of owners' own card pictures and words (V291). A server takes a check for a while ({@link #claim}) and asks the
 * AI with no transaction open; what comes back is written only while the check is still WAITING and in the same try, so an
 * answer that comes too late, or about a picture he replaced, changes nothing.
 */
@Repository
public class CardCheckStore {

    private static final String LOCKED = "EXISTS (SELECT 1 FROM salon_card_locks l WHERE l.picture = k.picture "
            + "AND l.unlocked_at IS NULL)";
    private static final String COLUMNS = "k.id, k.card_id, k.shop_id, k.owner_id, k.kind, k.picture, k.words_print, k.state, "
            + "k.why_person, k.part, k.reason, k.made_with_ai, k.created_at, k.ready_at, k.asked_at, k.person_since, "
            + "k.decided_at, " + LOCKED + " AS locked";

    private final JdbcTemplate jdbc;

    public CardCheckStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void add(CardCheck c, String wordsPrint) {
        jdbc.update("INSERT INTO salon_card_checks (id, card_id, shop_id, owner_id, kind, picture, words_print, state, ready_at, "
                        + "due_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'WAITING', ?, ?, ?)", c.id(), c.cardId(), c.shopId(),
                c.ownerId(), c.kind().name(), c.picture(), wordsPrint,
                c.readyAt() == null ? null : AppointmentStore.at(c.readyAt()), AppointmentStore.at(c.createdAt()),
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

    /** A check nobody waits for any more; a refusal he asked about stays one. */
    static final String CLOSED = "state = CASE WHEN k.state = 'PERSON' AND k.reason IS NOT NULL THEN 'REFUSED' ELSE 'DROPPED' END";
    /** Refused, also while our team looks at it again. */
    private static final String STANDS = "(k.state = 'REFUSED' OR (k.state = 'PERSON' AND k.reason IS NOT NULL))";

    /** He chose something else: nobody looks at these any more. */
    public void drop(UUID cardId) {
        jdbc.update("UPDATE salon_card_checks k SET " + CLOSED + " WHERE k.card_id = ? AND k.state IN ('WAITING', 'PERSON')",
                cardId);
    }

    /** Those of salons never approved that nobody came back to since then, with their cards. Returns how many cards. */
    public int giveUp(Instant before, Instant now) {
        return jdbc.update("WITH old AS (UPDATE salon_card_checks SET state = 'DROPPED' WHERE state = 'WAITING' AND ready_at IS NULL "
                + "AND created_at < ? RETURNING card_id) UPDATE salon_cards c SET is_next = false, next_on = false, replaced_at = ? "
                + "FROM old WHERE c.id = old.card_id AND c.is_next", AppointmentStore.at(before), AppointmentStore.at(now));
    }

    /** Several, in no order; one that is gone is left out. */
    public List<CardCheck> find(Collection<UUID> ids) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_card_checks k WHERE k.id = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids.toArray())), (rs, i) -> read(rs));
    }

    // ---------- the limits: of the salon, and of the person, who may have had another salon before ----------

    /** Checks started since then, whatever became of them. The caller holds the salon's and the owner's rows. */
    public int startedSince(UUID shopId, UUID ownerId, Instant since) {
        return count("SELECT count(*) FROM (SELECT id FROM salon_card_checks WHERE shop_id = ? AND created_at >= ? UNION "
                + "SELECT id FROM salon_card_checks WHERE owner_id = ? AND created_at >= ?) x", shopId,
                AppointmentStore.at(since), ownerId, AppointmentStore.at(since));
    }

    private static final String SINCE_ALLOWED = "COALESCE((SELECT a.allowed_at FROM salon_card_allowed a WHERE a.shop_id = ?), "
            + "'-infinity')";
    /** An own picture or own words our team took off (not what a verdict here took off with it). */
    private static final String TAKEN = "c.taken_off_by IS NOT NULL AND (c.taken_off_reason = 'WORDS' OR c.design = 0 "
            + "AND c.taken_off_reason = 'PICTURE')";

    /**
     * What counts towards stopping, since then and since our team last allowed the salon again: refusals decided, of cards and of
     * the salon's page (PageCheckStore), and each time our team took an own picture or words off.
     */
    public int strikesSince(UUID shopId, UUID ownerId, Instant since) {
        return count("SELECT count(*) FROM salon_card_checks k WHERE (k.shop_id = ? OR k.owner_id = ?) AND k.counts "
                        + "AND k.state IN ('REFUSED', 'PERSON') AND k.decided_at >= ? AND k.decided_at > " + SINCE_ALLOWED, shopId, ownerId,
                AppointmentStore.at(since), shopId) + takenOffSince(shopId, ownerId, since)
                + count("SELECT count(*) FROM salon_page_checks k WHERE (k.shop_id = ? OR k.owner_id = ?) AND k.counts AND k.state IN "
                        + "('REFUSED', 'PERSON') AND k.decided_at >= ? AND k.decided_at > " + SINCE_ALLOWED, shopId, ownerId,
                AppointmentStore.at(since), shopId);
    }

    public int takenOffSince(UUID shopId, UUID ownerId, Instant since) {
        return count("SELECT count(DISTINCT (c.shop_id, c.taken_off_at)) FROM salon_cards c WHERE (c.shop_id = ? "
                        + "OR c.owner_id = ?) AND " + TAKEN + " AND c.taken_off_at >= ? AND c.taken_off_at > " + SINCE_ALLOWED,
                shopId, ownerId, AppointmentStore.at(since), shopId);
    }

    /** A salon that can't use its own pictures and words until our team allows it, or a super admin ends the lock. */
    public record Stopped(UUID shopId, String salonName, long shopCode, int refusals, boolean locked) {
    }

    /** The salons the strikes belong to, and those their owners have now. */
    public List<Stopped> stopped(Instant since, int from, int most) {
        return jdbc.query("WITH strikes AS (SELECT k.shop_id, k.owner_id, k.decided_at AS at, k.id::text AS one FROM "
                        + "salon_card_checks k WHERE k.counts AND k.state IN ('REFUSED', 'PERSON') AND k.decided_at >= ? UNION ALL "
                        + "SELECT DISTINCT c.shop_id, c.owner_id, c.taken_off_at, c.shop_id::text || c.taken_off_at::text "
                        + "FROM salon_cards c WHERE " + TAKEN + " AND c.taken_off_at >= ? UNION ALL SELECT k.shop_id, k.owner_id, "
                        + "k.decided_at, k.id::text FROM salon_page_checks k WHERE k.counts AND k.state IN ('REFUSED', 'PERSON') "
                        + "AND k.decided_at >= ?), "
                        + "at_salons AS (SELECT shop_id, at, one FROM strikes UNION SELECT m.shop_id, x.at, x.one FROM strikes x "
                        + "JOIN shop_members m ON m.user_id = x.owner_id AND m.role = 'OWNER'), "
                        + "many AS (SELECT x.shop_id, count(DISTINCT x.one)::int AS strikes FROM at_salons x LEFT JOIN "
                        + "salon_card_allowed a ON a.shop_id = x.shop_id WHERE x.at > COALESCE(a.allowed_at, '-infinity') "
                        + "GROUP BY x.shop_id), "
                        + "locked AS (SELECT l.shop_id FROM salon_card_locks l WHERE l.unlocked_at IS NULL UNION SELECT m.shop_id "
                        + "FROM salon_card_locks l JOIN shop_members m ON m.user_id = l.owner_id AND m.role = 'OWNER' "
                        + "WHERE l.unlocked_at IS NULL) "
                        + "SELECT s.id, s.name, s.shop_code, COALESCE(m.strikes, 0) AS refusals, o.shop_id IS NOT NULL AS locked "
                        + "FROM many m FULL JOIN locked o ON o.shop_id = m.shop_id JOIN shops s ON s.id = COALESCE(m.shop_id, "
                        + "o.shop_id) WHERE (m.strikes >= ? AND s.status <> 'CLOSED') OR o.shop_id IS NOT NULL "
                        + "ORDER BY locked DESC, refusals DESC, s.id LIMIT ?",
                (rs, i) -> new Stopped(rs.getObject("id", UUID.class), rs.getString("name"), rs.getLong("shop_code"),
                        rs.getInt("refusals"), rs.getBoolean("locked")), AppointmentStore.at(since), AppointmentStore.at(since),
                AppointmentStore.at(since), from, most);
    }

    public void allow(UUID shopId, UUID by, Instant now) {
        jdbc.update("INSERT INTO salon_card_allowed (shop_id, allowed_at, allowed_by) VALUES (?, ?, ?) ON CONFLICT (shop_id) "
                + "DO UPDATE SET allowed_at = EXCLUDED.allowed_at, allowed_by = EXCLUDED.allowed_by", shopId,
                AppointmentStore.at(now), by);
    }

    /** The verdict of this very picture, or of these very words, in this salon: the last refusal since then nobody overturned. */
    public Optional<CardCheck> refusedBefore(UUID shopId, UUID picture, String wordsPrint, Instant since) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_card_checks k WHERE k.shop_id = ? "
                        + "AND " + STANDS + " AND k.decided_at >= ? AND ((k.part = 'PICTURE' AND k.picture = ?) "
                        + "OR (k.part = 'WORDS' AND k.words_print = ?)) ORDER BY k.decided_at DESC LIMIT 1",
                (rs, i) -> read(rs), shopId, AppointmentStore.at(since), picture, wordsPrint).stream().findFirst();
    }

    /** Our team says yes to this picture and these words: what was refused of them before isn't any more. */
    public void overturn(CardCheck passed, String wordsPrint) {
        jdbc.update("UPDATE salon_card_checks k SET state = 'DROPPED' WHERE k.shop_id = ? AND k.id <> ? "
                + "AND " + STANDS + " AND ((k.part = 'PICTURE' AND k.picture = ?) OR (k.part = 'WORDS' "
                + "AND k.words_print = ?))", passed.shopId(), passed.id(), passed.picture(), wordsPrint);
    }

    /** The other card, refused only for what our team said yes to. */
    public boolean teamPassedToo(UUID cardId, UUID by, boolean madeWithAi, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PASSED', decided_by = 'TEAM', decided_user = ?, "
                + "made_with_ai = ?, decided_at = ?, part = NULL, reason = NULL, counts = false WHERE card_id = ?", by, madeWithAi,
                AppointmentStore.at(now), cardId) == 1;
    }

    /** The other card, with something else on it that nobody has looked at yet: from the start. */
    public void again(UUID cardId, Instant now) {
        jdbc.update("UPDATE salon_card_checks SET state = 'WAITING', why_person = NULL, person_since = NULL, asked_at = NULL, part = "
                + "NULL, reason = NULL, counts = false, decided_at = NULL, decided_by = NULL, decided_user = NULL, second = false, "
                + "doubt = false, begun = 0, failures = 0, unusable = 0, tries = tries + 1, ready_at = ?, due_at = ? WHERE card_id = ?",
                AppointmentStore.at(now), AppointmentStore.at(now), cardId);
    }

    /** The other card with the same picture or words, still open: the same answer. */
    public boolean refusedToo(UUID cardId, CardPart part, CardRefusal reason, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'REFUSED', decided_by = 'CODE', part = ?, reason = ?, "
                        + "counts = false, decided_at = ? WHERE card_id = ? AND state IN ('WAITING', 'PERSON')", part.name(),
                reason.name(), AppointmentStore.at(now), cardId) == 1;
    }

    // ---------- the job ----------

    /**
     * A check taken by a server.
     * @param words what the card says, when the words are checked; else null
     * @param storageKey where the picture's bytes lie, should its file go while the AI looks; null without a picture
     * @param tries which try this is: an answer counts for it only
     * @param begun how many tries were started since one ended, this one with them
     */
    public record Taken(CardCheck check, String salonName, String words, String storageKey, boolean second, boolean doubt, int tries,
                        int begun, int failures, int unusable) {
    }

    /** Those that waited for their salon's first approval, and it came: from now on the AI may look. */
    public void approvedNow(Instant now) {
        jdbc.update("UPDATE salon_card_checks k SET ready_at = ?, due_at = ? FROM shops s WHERE k.state = 'WAITING' "
                + "AND k.ready_at IS NULL AND s.id = k.shop_id AND (s.ever_approved OR s.status = 'APPROVED')",
                AppointmentStore.at(now), AppointmentStore.at(now));
    }

    /** Up to {@code most} due checks, the longest waiting first; no other server takes them before {@code until}. */
    public List<Taken> claim(Instant now, Instant until, int most) {
        return jdbc.query("UPDATE salon_card_checks k SET tries = k.tries + 1, begun = k.begun + 1, due_at = ? FROM (SELECT id FROM "
                        + "salon_card_checks WHERE state = 'WAITING' AND ready_at IS NOT NULL AND due_at <= ? ORDER BY due_at, id LIMIT ? FOR UPDATE "
                        + "SKIP LOCKED) d, salon_cards c, shops s WHERE k.id = d.id AND c.id = k.card_id AND s.id = k.shop_id "
                        + "RETURNING " + COLUMNS + ", k.second, k.doubt, k.tries, k.begun, k.failures, k.unusable, s.name AS salon_name, "
                        + "c.words AS card_words, (SELECT f.storage_key FROM files f WHERE f.id = k.picture) AS storage_key",
                (rs, i) -> new Taken(read(rs), rs.getString("salon_name"),
                        rs.getString("words_print") == null ? null : rs.getString("card_words"),
                        rs.getString("storage_key"), rs.getBoolean("second"),
                        rs.getBoolean("doubt"), rs.getInt("tries"), rs.getInt("begun"), rs.getInt("failures"), rs.getInt("unusable")),
                AppointmentStore.at(until), AppointmentStore.at(now), most);
    }

    private static final String THIS_TRY = " WHERE id = ? AND state = 'WAITING' AND tries = ?";

    /** Those still without an answer from before then: our team decides. */
    public int lateToPerson(Instant before, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PERSON', why_person = 'NO_ANSWER', person_since = ? "
                + "WHERE state = 'WAITING' AND ready_at <= ?", AppointmentStore.at(now), AppointmentStore.at(before));
    }

    /** From now on the bigger model is asked. False: this try is over. @param doubt see CardCheckRules.childSexual */
    public boolean toSecond(Taken t, boolean doubt) {
        return jdbc.update("UPDATE salon_card_checks SET second = true, failures = 0, doubt = ?" + THIS_TRY, doubt,
                t.check().id(), t.tries()) == 1;
    }

    /** The AI didn't answer. */
    public void failed(Taken t, Instant again) {
        jdbc.update("UPDATE salon_card_checks SET failures = failures + 1, begun = 0, due_at = ?" + THIS_TRY, AppointmentStore.at(again),
                t.check().id(), t.tries());
    }

    /** It answered something we can't use. */
    public void unusable(Taken t, Instant again) {
        jdbc.update("UPDATE salon_card_checks SET unusable = unusable + 1, failures = 0, begun = 0, due_at = ?" + THIS_TRY,
                AppointmentStore.at(again), t.check().id(), t.tries());
    }

    /** Nothing was asked (the day's limit): later. */
    public void wait(Taken t, Instant until) {
        jdbc.update("UPDATE salon_card_checks SET begun = 0, due_at = ?" + THIS_TRY, AppointmentStore.at(until), t.check().id(),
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

    public boolean refused(Taken t, CardCheck.By by, CardPart part, CardRefusal reason, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'REFUSED', decided_by = ?, part = ?, reason = ?, counts = ?, "
                        + "decided_at = ?" + THIS_TRY, by.name(), part.name(), reason.name(), reason.counts(), AppointmentStore.at(now),
                t.check().id(), t.tries()) == 1;
    }

    // ---------- the owner and our team ----------

    /** "Is this a mistake?": our team looks. False: there is nothing to ask about. */
    public boolean ask(UUID id, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PERSON', why_person = 'ASKED', person_since = ?, "
                        + "asked_at = ? WHERE id = ? AND state = 'REFUSED' AND part <> 'CARD' AND asked_at IS NULL AND NOT EXISTS (SELECT 1 "
                        + "FROM salon_card_locks l WHERE l.picture = salon_card_checks.picture AND l.unlocked_at IS NULL)",
                AppointmentStore.at(now), AppointmentStore.at(now), id) == 1;
    }

    public boolean teamPassed(UUID id, UUID by, boolean madeWithAi, Instant now) {
        return jdbc.update("UPDATE salon_card_checks SET state = 'PASSED', decided_by = 'TEAM', decided_user = ?, "
                        + "made_with_ai = ?, decided_at = ?, part = NULL, reason = NULL, counts = false WHERE id = ? AND state = 'PERSON'",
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

    public record Waiting(UUID checkId, String salonName, Instant since) {
    }

    /** The same, as the team's notifications name them. */
    public List<Waiting> waitingForTeam(int most) {
        return jdbc.query("SELECT k.id, s.name, k.person_since FROM salon_card_checks k JOIN shops s ON s.id = k.shop_id "
                        + "WHERE k.state = 'PERSON' ORDER BY k.person_since, k.id LIMIT ?",
                (rs, i) -> new Waiting(rs.getObject("id", UUID.class), rs.getString("name"),
                        SalonOwnCardStore.instant(rs, "person_since")), most);
    }

    /** Up to {@code most} from before then; one still open, or locked, stays. */
    public int purge(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_card_checks WHERE id IN (SELECT k.id FROM salon_card_checks k WHERE k.created_at "
                        + "< ? AND COALESCE(k.decided_at, k.created_at) < ? AND k.state NOT IN ('WAITING', 'PERSON') AND NOT "
                        + LOCKED + " LIMIT ? FOR UPDATE SKIP LOCKED)", AppointmentStore.at(before), AppointmentStore.at(before),
                most);
    }

    // ---------- locked pictures ----------

    /**
     * @param storageKey   where its bytes lay then
     * @param shopId       null, as the owner, for a file in a ticket
     * @param ticketNumber of that ticket; else null
     * @param why          and by whom ({@code by}; null: the check)
     * @param keptUntil    it must be kept so long at least, also when the lock ends before; null: nobody ever saw it
     */
    public record NewLock(CardCheck.LockedKind kind, UUID picture, String storageKey, UUID shopId, UUID ownerId, Long ticketNumber,
                          CardCheck.WhyLocked why, UUID by, Instant keptUntil) {
    }

    /** False: it was locked before, and still is. */
    public boolean lock(NewLock l, Instant now) {
        return jdbc.update("INSERT INTO salon_card_locks AS l (picture, storage_key, shop_id, owner_id, why, locked_at, locked_by, kind, "
                        + "ticket_number, kept_until) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (picture) DO UPDATE SET why = EXCLUDED.why, "
                        + "locked_at = EXCLUDED.locked_at, locked_by = EXCLUDED.locked_by, kept_until = GREATEST(l.kept_until, "
                        + "EXCLUDED.kept_until), unlocked_at = NULL, unlocked_by = NULL, unlocked_why = NULL WHERE l.unlocked_at IS NOT NULL",
                l.picture(), l.storageKey(), l.shopId(), l.ownerId(), l.why().name(), AppointmentStore.at(now), l.by(), l.kind().name(),
                l.ticketNumber(), l.keptUntil() == null ? null : AppointmentStore.at(l.keptUntil())) == 1;
    }

    /** Those of these files that are locked away now. */
    public Set<UUID> lockedOf(Collection<UUID> files) {
        return new HashSet<>(jdbc.query("SELECT picture FROM salon_card_locks WHERE unlocked_at IS NULL AND picture = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", files.toArray())), (rs, i) -> rs.getObject(1, UUID.class)));
    }

    /** The salon of a locked picture; empty: it isn't locked, or it is a file of a ticket. */
    public Optional<UUID> lockedShop(UUID picture) {
        return jdbc.queryForList("SELECT shop_id FROM salon_card_locks WHERE picture = ? AND unlocked_at IS NULL AND shop_id IS NOT NULL", UUID.class,
                picture).stream().findFirst();
    }

    /** How long a picture that was ever locked must be kept at least. */
    public Optional<Instant> keptUntil(UUID picture) {
        return jdbc.query("SELECT kept_until FROM salon_card_locks WHERE picture = ? AND kept_until IS NOT NULL", (rs, i) ->
                SalonOwnCardStore.instant(rs, "kept_until"), picture).stream().findFirst();
    }

    /** False: it isn't locked. */
    public boolean unlock(UUID picture, UUID by, String why, Instant now) {
        return jdbc.update("UPDATE salon_card_locks SET unlocked_at = ?, unlocked_by = ?, unlocked_why = ? WHERE picture = ? "
                + "AND unlocked_at IS NULL", AppointmentStore.at(now), by, why, picture) == 1;
    }

    /** Where the bytes of a picture that was ever locked lie. */
    public Optional<String> lockedKey(UUID picture) {
        return jdbc.queryForList("SELECT storage_key FROM salon_card_locks WHERE picture = ? AND storage_key IS NOT NULL",
                String.class, picture).stream().findFirst();
    }

    /** Whether a picture of this salon, or of this person in any salon, is locked. */
    public boolean anyLocked(UUID shopId, UUID ownerId) {
        return count("SELECT count(*) FROM salon_card_locks WHERE (shop_id = ? OR owner_id = ?) AND unlocked_at IS NULL",
                shopId, ownerId) > 0;
    }

    /** @param shopId null, as the name, for a file of a ticket; {@code storageKey}: where its bytes lie now */
    public record Locked(CardCheck.LockedKind kind, UUID picture, String storageKey, UUID shopId, String salonName, long shopCode, Long ticketNumber,
                         CardCheck.WhyLocked why, Instant at, Instant keptUntil) {
    }

    /** The longest locked first, those of closed salons too. */
    public List<Locked> locked(int most) {
        return jdbc.query("SELECT l.kind, l.picture, COALESCE(f.storage_key, l.storage_key) AS storage_key, l.shop_id, s.name, s.shop_code, "
                        + "l.ticket_number, l.why, l.locked_at, l.kept_until FROM salon_card_locks l LEFT JOIN shops s ON s.id = l.shop_id LEFT JOIN files "
                        + "f ON f.id = l.picture WHERE l.unlocked_at IS NULL ORDER BY l.locked_at, l.picture LIMIT ?",
                (rs, i) -> new Locked(CardCheck.LockedKind.valueOf(rs.getString("kind")), rs.getObject("picture", UUID.class),
                        rs.getString("storage_key"), rs.getObject("shop_id", UUID.class), rs.getString("name"), rs.getLong("shop_code"),
                        rs.getObject("ticket_number", Long.class), CardCheck.WhyLocked.valueOf(rs.getString("why")),
                        SalonOwnCardStore.instant(rs, "locked_at"), SalonOwnCardStore.instant(rs, "kept_until")), most);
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
                SalonOwnCardStore.instant(rs, "created_at"), SalonOwnCardStore.instant(rs, "ready_at"),
                SalonOwnCardStore.instant(rs, "asked_at"), SalonOwnCardStore.instant(rs, "person_since"),
                SalonOwnCardStore.instant(rs, "decided_at"), rs.getBoolean("locked"));
    }
}
