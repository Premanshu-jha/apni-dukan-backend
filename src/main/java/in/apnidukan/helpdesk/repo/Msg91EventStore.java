package in.apnidukan.helpdesk.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * MSG91's WhatsApp webhook (V272): its events, kept once each and handled afterwards (whatsapp_events), the newest STOP
 * or START of each phone by the event's own time (whatsapp_words), and Meta's user ids (BSUID) of phones we messaged
 * (whatsapp_user_ids). Phones are the 10-digit mobile. Nothing here logs a number.
 */
@Repository
public class Msg91EventStore {

    private final JdbcTemplate jdbc;

    public Msg91EventStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One event as the webhook keeps it.
     * @param key     MSG91's message id + the status or word + the event's type: the same event delivered twice is one
     * @param kind    STATUS (a delivery report of our message) or WORD (they wrote STOP or START)
     * @param ourId   our message id (MSG91's CRQID) on a STATUS
     * @param phone   the 10-digit mobile, when the event named one
     * @param bsuid   Meta's business-scoped user id, when the event named one
     * @param state   SENT, DELIVERED, READ, FAILED; or STOP, START
     * @param code    Meta's code on a failure, or null
     * @param at      the event's own time
     */
    public record Event(String key, String kind, UUID ourId, String phone, String bsuid, String state, String code,
                        Instant at) {
    }

    /** Keeps these events, each once by its key; returns how many are new. In the caller's transaction. */
    public int receive(List<Event> events, Instant now) {
        int added = 0;
        for (Event e : events) {
            added += jdbc.update("""
                            INSERT INTO whatsapp_events (key, kind, our_id, phone, bsuid, state, code, event_at,
                                                         received_at, status, attempts, next_try_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', 0, ?) ON CONFLICT (key) DO NOTHING""",
                    e.key(), e.kind(), e.ourId(), e.phone(), e.bsuid(), e.state(), e.code(), at(e.at()), at(now),
                    at(now));
        }
        return added;
    }

    /** An event being handled, with how many times it was taken (this one included). */
    public record Claimed(Event event, int attempts) {
    }

    /**
     * Up to {@code limit} events due by {@code now}, oldest first, each taken for {@code claimUntil} (another server
     * takes it again only after that: its handler stopped). Rows another server holds are skipped.
     */
    public List<Claimed> claim(Instant now, Instant claimUntil, int limit) {
        return jdbc.query("""
                        WITH due AS MATERIALIZED (
                            SELECT key FROM whatsapp_events WHERE status = 'PENDING' AND next_try_at <= ?
                            ORDER BY next_try_at LIMIT ? FOR UPDATE SKIP LOCKED)
                        UPDATE whatsapp_events e SET next_try_at = ?, attempts = attempts + 1
                        FROM due WHERE e.key = due.key
                        RETURNING e.key, e.kind, e.our_id, e.phone, e.bsuid, e.state, e.code, e.event_at, e.attempts""",
                (rs, i) -> new Claimed(event(rs), rs.getInt("attempts")), at(now), limit, at(claimUntil));
    }

    /** Handled (or given up): its phone and user id go at once; the row itself after 8 days ({@link #purge}). */
    public void done(String key) {
        jdbc.update("UPDATE whatsapp_events SET status = 'DONE', phone = NULL, bsuid = NULL WHERE key = ?", key);
    }

    /** Tried again at {@code at}. */
    public void later(String key, Instant at) {
        jdbc.update("UPDATE whatsapp_events SET next_try_at = ? WHERE key = ? AND status = 'PENDING'", at(at), key);
    }

    /** Events received before {@code before} (done ones; a pending one that old is given up), up to {@code limit}. */
    public int purge(Instant before, int limit) {
        return jdbc.update("DELETE FROM whatsapp_events WHERE key IN (SELECT key FROM whatsapp_events "
                + "WHERE received_at < ? LIMIT ?)", at(before), limit);
    }

    // ---------- STOP and START by the event's own time ----------

    /**
     * Records this word as the phone's newest, only if it is newer than the one recorded (the row's lock orders two
     * servers: the second waits and compares). True when it is the newest: then it is acted on.
     */
    public boolean newestWord(String phone, String word, Instant at) {
        return !jdbc.queryForList("""
                        INSERT INTO whatsapp_words (phone, word, said_at) VALUES (?, ?, ?)
                        ON CONFLICT (phone) DO UPDATE SET word = EXCLUDED.word, said_at = EXCLUDED.said_at
                        WHERE whatsapp_words.said_at < EXCLUDED.said_at
                        RETURNING phone""", String.class, phone, word, at(at)).isEmpty();
    }

    /** Words older than {@code before}, up to {@code limit} (later events that old are refused anyway). */
    public int forgetWords(Instant before, int limit) {
        return jdbc.update("DELETE FROM whatsapp_words WHERE phone IN (SELECT phone FROM whatsapp_words "
                + "WHERE said_at < ? LIMIT ?)", at(before), limit);
    }

    /**
     * The phone (WhatsApp's form, 91 and the 10 digits) asked for no WhatsApp at {@code at}: on the one list
     * (whatsapp_opt_outs, V106). False when it was on it already (its earlier time stays).
     */
    public boolean optOut(String waPhone, Instant at) {
        return jdbc.update("INSERT INTO whatsapp_opt_outs (phone, since, set_by) VALUES (?, ?, NULL) "
                + "ON CONFLICT (phone) DO NOTHING", waPhone, at(at)) == 1;
    }

    /**
     * START at {@code at} takes the phone off the list, but only a STOP (or support's mark) made before it: a newer one
     * stays. True when it was taken off.
     */
    public boolean optIn(String waPhone, Instant at) {
        return jdbc.update("DELETE FROM whatsapp_opt_outs WHERE phone = ? AND since <= ?", waPhone, at(at)) == 1;
    }

    // ---------- Meta's user ids (BSUID) ----------

    /** Learns (or refreshes) which phone a user id is: only from a report of our own message that named both. */
    public void learnUserId(String bsuid, String phone, Instant now) {
        jdbc.update("INSERT INTO whatsapp_user_ids (bsuid, phone, seen_at) VALUES (?, ?, ?) ON CONFLICT (bsuid) "
                + "DO UPDATE SET phone = EXCLUDED.phone, seen_at = EXCLUDED.seen_at", bsuid, phone, at(now));
    }

    /** The phone a user id was learned for, if it was. */
    public Optional<String> phoneOfUserId(String bsuid) {
        return jdbc.queryForList("SELECT phone FROM whatsapp_user_ids WHERE bsuid = ?", String.class, bsuid).stream()
                .findFirst();
    }

    /** User ids not seen since {@code before}, up to {@code limit}. */
    public int forgetUserIds(Instant before, int limit) {
        return jdbc.update("DELETE FROM whatsapp_user_ids WHERE bsuid IN (SELECT bsuid FROM whatsapp_user_ids "
                + "WHERE seen_at < ? LIMIT ?)", at(before), limit);
    }

    // ---------- a number gone (WhatsAppNumbers) ----------

    /** This number's words and user ids. */
    public void forgetPhone(String phone) {
        jdbc.update("DELETE FROM whatsapp_words WHERE phone = ?", phone);
        jdbc.update("DELETE FROM whatsapp_user_ids WHERE phone = ?", phone);
    }

    /**
     * The words and user ids of these numbers that no salon holds any more (walk_in_contacts, the salon module's, by
     * ix_walk_in_contacts_phone).
     */
    public void forgetIfHeldNowhere(java.util.Collection<String> phones) {
        if (phones.isEmpty()) {
            return;
        }
        jdbc.update("DELETE FROM whatsapp_words t WHERE t.phone = ANY (?) AND NOT EXISTS (SELECT 1 FROM "
                        + "walk_in_contacts w WHERE w.phone = t.phone)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("varchar", phones.toArray())));
        jdbc.update("DELETE FROM whatsapp_user_ids t WHERE t.phone = ANY (?) AND NOT EXISTS (SELECT 1 FROM "
                        + "walk_in_contacts w WHERE w.phone = t.phone)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("varchar", phones.toArray())));
    }

    /** Up to {@code limit} user ids, and words said before {@code wordsBefore}, of numbers no salon holds. */
    public int forgetOrphans(Instant wordsBefore, int limit) {
        int ids = jdbc.update("DELETE FROM whatsapp_user_ids WHERE bsuid IN (SELECT u.bsuid FROM whatsapp_user_ids u "
                + "WHERE NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = u.phone) LIMIT ?)", limit);
        int words = jdbc.update("DELETE FROM whatsapp_words WHERE phone IN (SELECT x.phone FROM whatsapp_words x "
                + "WHERE x.said_at < ? AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = x.phone) "
                + "LIMIT ?)", at(wordsBefore), limit);
        return ids + words;
    }

    // ---------- rows ----------

    private static Event event(ResultSet rs) throws SQLException {
        return new Event(rs.getString("key"), rs.getString("kind"), rs.getObject("our_id", UUID.class),
                rs.getString("phone"), rs.getString("bsuid"), rs.getString("state"), rs.getString("code"),
                rs.getObject("event_at", OffsetDateTime.class).toInstant());
    }

    private static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
