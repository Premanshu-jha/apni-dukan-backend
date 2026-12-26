package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PageCheck;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The checks of owners' own words and work photos (salon_page_checks, V303), as CardCheckStore does the cards': a server takes one
 * for a while and asks the AI with no transaction open; what comes back is written only while the check is still WAITING and in
 * the same try.
 */
@Repository
public class PageCheckStore {

    private static final String COLUMNS = "k.id, k.shop_id, k.owner_id, k.photo, k.state, k.why_person, k.reason, k.created_at, "
            + "k.person_since, k.asked_at, k.reply, k.decided_at";

    private final JdbcTemplate jdbc;

    public PageCheckStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @param readyAt when the AI may look; null: once the salon was approved */
    public void add(PageCheck c, String wordsPrint, Instant readyAt) {
        jdbc.update("INSERT INTO salon_page_checks (id, shop_id, owner_id, photo, words_print, state, reason, decided_at, decided_by, ready_at, "
                        + "due_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", c.id(), c.shopId(), c.ownerId(), c.photo(), wordsPrint,
                c.state().name(), c.reason() == null ? null : c.reason().name(), at(c.decidedAt()), c.decidedAt() == null ? null
                        : CardCheck.By.CODE.name(), at(readyAt),
                at(c.createdAt()), at(c.createdAt()));
    }

    public Optional<PageCheck> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_page_checks k WHERE k.id = ?", (rs, i) -> read(rs), id).stream()
                .findFirst();
    }

    public List<PageCheck> findAll(List<UUID> ids) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_page_checks k WHERE k.id = ANY (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids.toArray())), (rs, i) -> read(rs));
    }

    /** Nobody waits for it any more; a refusal stays one. */
    public void drop(UUID id) {
        jdbc.update("UPDATE salon_page_checks SET state = CASE WHEN state = 'PERSON' AND reason IS NOT NULL THEN 'REFUSED' ELSE "
                + "'DROPPED' END WHERE id = ? AND state IN ('WAITING', 'PERSON')", id);
    }

    /** Checks started since then, of the salon and of the person, who may have had another one. The caller holds the salon. */
    public int startedSince(UUID shopId, UUID ownerId, Instant since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_page_checks WHERE (shop_id = ? OR owner_id = ?) AND created_at >= ?",
                Integer.class, shopId, ownerId, at(since));
        return n == null ? 0 : n;
    }

    /** These very words were refused here since then: the last time. */
    public Optional<PageCheck> wordsRefused(UUID shopId, String print, Instant since) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_page_checks k WHERE k.shop_id = ? AND k.words_print = ? AND k.state = "
                        + "'REFUSED' AND k.decided_at >= ? ORDER BY k.decided_at DESC LIMIT 1", (rs, i) -> read(rs), shopId, print,
                at(since)).stream().findFirst();
    }

    // ---------- the job ----------

    /**
     * A check taken by a server.
     *
     * @param words      his words; null for a photo
     * @param file       the photo's file, and where its bytes lie; null for words
     * @param begun      tries started since one ended, this one with them
     */
    public record Taken(PageCheck check, String salonName, String words, UUID file, String storageKey, boolean second, boolean doubt,
                        int tries, int begun, int failures, int unusable) {
    }

    /** Those that waited for their salon's first approval, and it came. */
    public void approvedNow(Instant now) {
        jdbc.update("UPDATE salon_page_checks k SET ready_at = ?, due_at = ? FROM shops s WHERE k.state = 'WAITING' AND k.ready_at IS "
                + "NULL AND s.id = k.shop_id AND (s.ever_approved OR s.status = 'APPROVED')", at(now), at(now));
    }

    /** Up to {@code most} due checks, the longest waiting first; no other server takes them before {@code until}. */
    public List<Taken> claim(Instant now, Instant until, int most) {
        return jdbc.query("UPDATE salon_page_checks k SET tries = k.tries + 1, begun = k.begun + 1, due_at = ? FROM (SELECT id FROM "
                        + "salon_page_checks WHERE state = 'WAITING' AND ready_at IS NOT NULL AND due_at <= ? ORDER BY due_at, id LIMIT ? "
                        + "FOR UPDATE SKIP LOCKED) d, shops s WHERE k.id = d.id AND s.id = k.shop_id RETURNING " + COLUMNS
                        + ", k.second, k.doubt, k.tries, k.begun, k.failures, k.unusable, s.name AS salon_name, (SELECT p.next_words "
                        + "FROM salon_pages p WHERE p.shop_id = k.shop_id AND p.next_check = k.id) AS words, (SELECT p.file_id FROM "
                        + "salon_work_photos p WHERE p.id = k.photo) AS file, (SELECT f.storage_key FROM salon_work_photos p JOIN files f "
                        + "ON f.id = p.file_id WHERE p.id = k.photo) AS storage_key",
                (rs, i) -> new Taken(read(rs), rs.getString("salon_name"), rs.getString("words"),
                        rs.getObject("file", UUID.class), rs.getString("storage_key"), rs.getBoolean("second"),
                        rs.getBoolean("doubt"), rs.getInt("tries"), rs.getInt("begun"), rs.getInt("failures"), rs.getInt("unusable")),
                at(until), at(now), most);
    }

    private static final String THIS_TRY = " WHERE id = ? AND state = 'WAITING' AND tries = ?";

    /** Those still without an answer from before then: our team decides. */
    public int lateToPerson(Instant before, Instant now) {
        return jdbc.update("UPDATE salon_page_checks SET state = 'PERSON', why_person = 'NO_ANSWER', person_since = ? "
                + "WHERE state = 'WAITING' AND ready_at <= ?", at(now), at(before));
    }

    /** From now on the bigger model is asked. False: this try is over. */
    public boolean toSecond(Taken t, boolean doubt) {
        return jdbc.update("UPDATE salon_page_checks SET second = true, failures = 0, doubt = ?" + THIS_TRY, doubt, t.check().id(),
                t.tries()) == 1;
    }

    public void failed(Taken t, Instant again) {
        jdbc.update("UPDATE salon_page_checks SET failures = failures + 1, begun = 0, due_at = ?" + THIS_TRY, at(again), t.check().id(),
                t.tries());
    }

    public void unusable(Taken t, Instant again) {
        jdbc.update("UPDATE salon_page_checks SET unusable = unusable + 1, failures = 0, begun = 0, due_at = ?" + THIS_TRY, at(again),
                t.check().id(), t.tries());
    }

    /** Nothing was asked (the day's limit): later. */
    public void wait(Taken t, Instant until) {
        jdbc.update("UPDATE salon_page_checks SET begun = 0, due_at = ?" + THIS_TRY, at(until), t.check().id(), t.tries());
    }

    public boolean toPerson(Taken t, CardCheck.WhyPerson why, Instant now) {
        return jdbc.update("UPDATE salon_page_checks SET state = 'PERSON', why_person = ?, person_since = ?" + THIS_TRY, why.name(),
                at(now), t.check().id(), t.tries()) == 1;
    }

    public boolean passed(Taken t, CardCheck.By by, Instant now) {
        return jdbc.update("UPDATE salon_page_checks SET state = 'PASSED', decided_by = ?, decided_at = ?" + THIS_TRY, by.name(), at(now),
                t.check().id(), t.tries()) == 1;
    }

    public boolean refused(Taken t, CardCheck.By by, CardRefusal why, Instant now) {
        return jdbc.update("UPDATE salon_page_checks SET state = 'REFUSED', decided_by = ?, reason = ?, counts = ?, decided_at = ?"
                + THIS_TRY, by.name(), why.name(), why.counts(), at(now), t.check().id(), t.tries()) == 1;
    }

    // ---------- the owner and our team ----------

    /** "Is this a mistake?", with what he writes, once a refusal. */
    public boolean ask(UUID id, String reply, Instant now) {
        return jdbc.update("UPDATE salon_page_checks SET state = 'PERSON', why_person = 'ASKED', person_since = ?, asked_at = ?, reply = ? "
                + "WHERE id = ? AND state = 'REFUSED' AND asked_at IS NULL", at(now), at(now), reply, id) == 1;
    }

    /** Our team's yes; what was refused isn't any more. False: decided already. */
    public boolean teamPassed(UUID id, UUID by, Instant now) {
        return jdbc.update("UPDATE salon_page_checks SET state = 'PASSED', decided_by = 'TEAM', decided_user = ?, decided_at = ?, reason = "
                + "NULL, counts = false WHERE id = ? AND state = 'PERSON'", by, at(now), id) == 1;
    }

    public boolean teamRefused(UUID id, UUID by, CardRefusal why, Instant now) {
        return jdbc.update("UPDATE salon_page_checks SET state = 'REFUSED', decided_by = 'TEAM', decided_user = ?, decided_at = ?, reason = "
                + "?, counts = ?, asked_at = COALESCE(asked_at, ?) WHERE id = ? AND state = 'PERSON'", by, at(now), why.name(), why.counts(),
                at(now), id) == 1;
    }

    /** Of these refusals, those he can still ask about. */
    public java.util.Set<UUID> canAsk(List<UUID> ids) {
        return ids.isEmpty() ? java.util.Set.of() : new java.util.HashSet<>(jdbc.query("SELECT id FROM salon_page_checks WHERE id = ANY (?) "
                + "AND state = 'REFUSED' AND asked_at IS NULL", ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids.toArray())),
                (rs, i) -> rs.getObject(1, UUID.class)));
    }

    /** Our team took a photo off, or keeps it off. {@code counts} false: with no mark against the salon. */
    public void takenOff(UUID id, UUID by, CardRefusal why, boolean counts, Instant now) {
        jdbc.update("UPDATE salon_page_checks SET state = 'REFUSED', decided_by = 'TEAM', decided_user = ?, decided_at = ?, reason = ?, counts "
                + "= ?, asked_at = COALESCE(asked_at, ?) WHERE id = ?", by, at(now), why.name(), counts, at(now), id);
    }

    /** Our team put it back. */
    public void putBack(UUID id, UUID by, Instant now) {
        jdbc.update("UPDATE salon_page_checks SET state = 'PASSED', decided_by = 'TEAM', decided_user = ?, decided_at = ?, reason = NULL, "
                + "counts = false WHERE id = ?", by, at(now), id);
    }

    /** Whether our team took a photo of this salon or person off since then: the next ones are for a person too. */
    public boolean takenOffSince(UUID shopId, UUID ownerId, Instant since) {
        return !jdbc.queryForList("SELECT 1 FROM salon_page_checks WHERE (shop_id = ? OR owner_id = ?) AND photo IS NOT NULL AND decided_by = "
                + "'TEAM' AND state = 'REFUSED' AND counts AND decided_at >= ? LIMIT 1", Integer.class, shopId, ownerId, at(since)).isEmpty();
    }

    /** @param words what waits, for his own words */
    public record ForTeam(PageCheck check, String salonName, long shopCode, String words) {
    }

    public int openWords() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_page_checks WHERE state = 'PERSON' AND photo IS NULL", Integer.class);
        return n == null ? 0 : n;
    }

    /** Own words a person must decide on, the longest waiting first. */
    public List<ForTeam> wordsForTeam(int skip, int most) {
        return jdbc.query("SELECT " + COLUMNS + ", s.name AS salon_name, s.shop_code, p.next_words FROM salon_page_checks k JOIN shops s "
                        + "ON s.id = k.shop_id LEFT JOIN salon_pages p ON p.shop_id = k.shop_id AND p.next_check = k.id WHERE k.photo IS NULL AND k.state = "
                        + "'PERSON' ORDER BY k.person_since, k.id OFFSET ? LIMIT ?",
                (rs, i) -> new ForTeam(read(rs), rs.getString("salon_name"), rs.getLong("shop_code"), rs.getString("next_words")), skip, most);
    }

    public record Waiting(UUID checkId, String salonName, Instant since) {
    }

    /** Words and photos, as the team's notifications name them. */
    public List<Waiting> waitingForTeam(int most) {
        return jdbc.query("SELECT k.id, s.name, k.person_since FROM salon_page_checks k JOIN shops s ON s.id = k.shop_id WHERE k.state = "
                + "'PERSON' ORDER BY k.person_since, k.id LIMIT ?", (rs, i) -> new Waiting(rs.getObject("id", UUID.class),
                rs.getString("name"), SalonOwnCardStore.instant(rs, "person_since")), most);
    }

    // ---------- the end ----------

    /** Up to {@code most} from before then; one still open stays, and one of a photo that is still on its owner's page. */
    public int purge(Instant before, int most) {
        return jdbc.update("DELETE FROM salon_page_checks WHERE id IN (SELECT id FROM salon_page_checks WHERE created_at < ? AND "
                + "COALESCE(decided_at, created_at) < ? AND state NOT IN ('WAITING', 'PERSON') AND NOT EXISTS (SELECT 1 FROM salon_work_photos p "
                + "WHERE p.id = salon_page_checks.photo AND p.removed_at IS NULL) LIMIT ? FOR UPDATE SKIP LOCKED)", at(before),
                at(before), most);
    }

    /** A closed salon's: what the owner wrote to us, and nothing is asked any more. */
    public void retire(UUID shopId) {
        jdbc.update("UPDATE salon_page_checks SET reply = NULL, state = CASE WHEN state IN ('WAITING', 'PERSON') THEN 'DROPPED' ELSE state "
                + "END WHERE shop_id = ?", shopId);
    }

    private static PageCheck read(ResultSet rs) throws SQLException {
        String why = rs.getString("why_person");
        String reason = rs.getString("reason");
        return new PageCheck(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class), rs.getObject("owner_id", UUID.class),
                rs.getObject("photo", UUID.class), CardCheck.State.valueOf(rs.getString("state")),
                why == null ? null : CardCheck.WhyPerson.valueOf(why), reason == null ? null : CardRefusal.valueOf(reason),
                SalonOwnCardStore.instant(rs, "created_at"), SalonOwnCardStore.instant(rs, "person_since"),
                SalonOwnCardStore.instant(rs, "asked_at"), rs.getString("reply"), SalonOwnCardStore.instant(rs, "decided_at"));
    }

    private static java.time.OffsetDateTime at(Instant t) {
        return t == null ? null : AppointmentStore.at(t);
    }
}
