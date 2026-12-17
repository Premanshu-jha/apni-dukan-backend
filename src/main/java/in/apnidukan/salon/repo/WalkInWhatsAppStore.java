package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * WhatsApp to walk-ins (V123): the send queue (whatsapp_messages), the numbers that
 * got their first message (whatsapp_noticed), each salon's monthly count (whatsapp_month_counts) and the walk-in
 * follow-ups (walk_in_follow_ups). Numbers are always the 10 digits (M6). Nothing here logs a number.
 */
@Repository
public class WalkInWhatsAppStore {

    private final JdbcTemplate jdbc;

    public WalkInWhatsAppStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A message in the queue, as the job reads it. */
    public record Message(UUID id, UUID shopId, String phone, String kind, UUID refId, String language,
                          List<String> params, Instant sendAt, int tries) {

        public Message {
            params = List.copyOf(params);
        }
    }

    // ---------- the queue ----------

    /**
     * Queues a message. With a subject ({@code refId}), at most one of each kind: a second for the same subject is
     * ignored (false).
     */
    public boolean queue(UUID id, UUID shopId, String phone, String kind, UUID refId, String language,
                         List<String> params, Instant sendAt, Instant now) {
        return jdbc.update("""
                        INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at,
                                                       status, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'WAITING', ?, ?)
                        ON CONFLICT (kind, ref_id) WHERE ref_id IS NOT NULL DO NOTHING""",
                ps -> {
                    ps.setObject(1, id);
                    ps.setObject(2, shopId);
                    ps.setString(3, phone);
                    ps.setString(4, kind);
                    ps.setObject(5, refId);
                    ps.setString(6, language);
                    ps.setArray(7, ps.getConnection().createArrayOf("text", params.toArray()));
                    ps.setObject(8, at(sendAt));
                    ps.setObject(9, at(now));
                    ps.setObject(10, at(now));
                }) == 1;
    }

    /**
     * Up to {@code limit} messages due by {@code now}, oldest first, each claimed (SENDING) in the caller's
     * transaction; one claimed more than {@code stale} ago (its server stopped) is taken again. Rows another server
     * holds are skipped.
     */
    public List<Message> claimDue(Instant now, Instant stale, int limit) {
        return jdbc.query("""
                        WITH due AS MATERIALIZED (
                            SELECT id FROM whatsapp_messages
                            WHERE send_at <= ? AND (status = 'WAITING' OR (status = 'SENDING' AND claimed_at < ?))
                            ORDER BY send_at LIMIT ? FOR UPDATE SKIP LOCKED)
                        UPDATE whatsapp_messages m SET status = 'SENDING', claimed_at = ?, updated_at = ?
                        FROM due WHERE m.id = due.id
                        RETURNING m.id, m.shop_id, m.phone, m.kind, m.ref_id, m.language, m.params, m.send_at,
                                  m.tries""",
                (rs, i) -> message(rs), at(now), at(stale), limit, at(now), at(now));
    }

    /** The message is done: SENT, SKIPPED, FAILED or CANCELLED, with why (never a text or a number). */
    public void finish(UUID id, String status, String reason, String providerId, Instant now) {
        jdbc.update("UPDATE whatsapp_messages SET status = ?, reason = ?, provider_id = ?, claimed_at = NULL, "
                + "updated_at = ? WHERE id = ?", status, reason, providerId, at(now), id);
    }

    /** Tried again later (the provider was busy or down). */
    public void retryAt(UUID id, Instant at, String reason, Instant now) {
        jdbc.update("UPDATE whatsapp_messages SET status = 'WAITING', send_at = ?, tries = tries + 1, reason = ?, "
                + "claimed_at = NULL, updated_at = ? WHERE id = ?", at(at), reason, at(now), id);
    }

    /** Cancels the waiting message of this kind about this subject (a kept time cancelled, say). */
    public int cancel(String kind, UUID refId, Instant now) {
        return jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED', reason = 'CANCELLED', updated_at = ? "
                + "WHERE kind = ? AND ref_id = ? AND status = 'WAITING'", at(now), kind, refId);
    }

    /** Cancels every waiting message to this number (it replied STOP). */
    public int cancelForPhone(String phone, Instant now) {
        return jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED', reason = 'STOPPED', updated_at = ? "
                + "WHERE phone = ? AND status = 'WAITING'", at(now), phone);
    }

    /**
     * Walk-ins whose waiting reminder won't go any more (the number sent STOP, the salon's month used up): their rows
     * are written again (nothing in them changes), so the salons' counters move and the day screens and their deltas
     * show them without the reminder line (as SalonVersionStore.bumpForCustomer). Locked in id order. A number, or
     * a salon: null for the other. Only messages still waiting (ix_whatsapp_messages_due, or by the number's index).
     */
    public void touchWaitingReminders(UUID shopId, String phone) {
        jdbc.update("""
                WITH theirs AS MATERIALIZED (
                    SELECT a.id FROM appointments a WHERE a.id IN (
                        SELECT m.ref_id FROM whatsapp_messages m WHERE m.kind = 'REMINDER'
                          AND m.status IN ('WAITING', 'SENDING')
                          AND (?::uuid IS NULL OR m.shop_id = ?) AND (?::text IS NULL OR m.phone = ?))
                    AND a.status = 'CONFIRMED' ORDER BY a.id FOR UPDATE)
                UPDATE appointments SET change_seq = change_seq WHERE id IN (SELECT id FROM theirs)""",
                shopId, shopId, phone, phone);
    }

    /** A walk-in's waiting reminder: when it is due, and the salon and number it is for. */
    public record Waiting(UUID walkInId, UUID shopId, String phone, Instant sendAt) {
    }

    /** These walk-ins' WhatsApp reminders still waiting (or being sent). */
    public List<Waiting> remindersFor(Collection<UUID> walkInIds) {
        if (walkInIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT ref_id, shop_id, phone, send_at FROM whatsapp_messages WHERE kind = 'REMINDER' "
                        + "AND ref_id = ANY (?) AND status IN ('WAITING', 'SENDING')",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", walkInIds.toArray())),
                (rs, i) -> new Waiting(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class).toInstant()));
    }

    /** Forgets sent and skipped messages older than {@code before}; returns how many. */
    public int forgetOld(Instant before, int limit) {
        return jdbc.update("DELETE FROM whatsapp_messages WHERE id IN (SELECT id FROM whatsapp_messages "
                + "WHERE created_at < ? AND status NOT IN ('WAITING', 'SENDING') LIMIT ?)", at(before), limit);
    }

    /** M5: walk-in come-back rows of visits older than {@code before}; returns how many. */
    public int forgetFollowUps(Instant before, int limit) {
        return jdbc.update("DELETE FROM walk_in_follow_ups WHERE appointment_id IN (SELECT appointment_id FROM "
                + "walk_in_follow_ups WHERE completed_at < ? LIMIT ?)", at(before), limit);
    }

    /**
     * M11: one number's come-back rows and its messages at one salon, whatever their status (a message's values hold
     * the walk-in's name: Pooja's P2, Nikhil's F1). One being sent at this moment can't be taken back: it is marked
     * CANCELLED with its values emptied, so nothing of it is kept.
     */
    public void deleteNumber(UUID shopId, String phone, Instant now) {
        jdbc.update("DELETE FROM walk_in_follow_ups WHERE shop_id = ? AND phone = ?", shopId, phone);
        jdbc.update("DELETE FROM whatsapp_messages WHERE shop_id = ? AND phone = ? AND status <> 'SENDING'", shopId,
                phone);
        jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED', reason = 'DELETED', params = '{}', "
                + "updated_at = ? WHERE shop_id = ? AND phone = ? AND status = 'SENDING'", at(now), shopId, phone);
    }

    /** The number's first-notice record, once no salon holds it any more (M11, M10). */
    public void forgetNoticed(String phone) {
        jdbc.update("DELETE FROM whatsapp_noticed WHERE phone = ?", phone);
    }

    /**
     * M10: a salon closed or handed over (its walk-in numbers go to the locked copy and are deleted): the come-back rows
     * holding those numbers go too, and so do its messages and the first-notice records only it needed.
     */
    public void retire(UUID shopId, Instant now) {
        jdbc.update("DELETE FROM walk_in_follow_ups WHERE shop_id = ?", shopId);
        // The first-notice records of its numbers no other salon holds (called after its walk-in rows went)
        jdbc.update("DELETE FROM whatsapp_noticed n WHERE n.phone IN (SELECT m.phone FROM whatsapp_messages m "
                + "WHERE m.shop_id = ?) AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = n.phone)",
                shopId);
        // Its messages, whatever their status (their values hold names: P2, F1); one being sent is emptied
        jdbc.update("DELETE FROM whatsapp_messages WHERE shop_id = ? AND status <> 'SENDING'", shopId);
        jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED', reason = 'DELETED', params = '{}', "
                + "updated_at = ? WHERE shop_id = ? AND status = 'SENDING'", at(now), shopId);
    }

    // ---------- STOP, START and the first message ----------

    /** Whether this number got its first message (with the notice) already. */
    public boolean noticed(String phone) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM whatsapp_noticed WHERE phone = ?)", Boolean.class, phone));
    }

    public void markNoticed(String phone, Instant at) {
        jdbc.update("INSERT INTO whatsapp_noticed (phone, noticed_at) VALUES (?, ?) ON CONFLICT DO NOTHING",
                phone, at(at));
    }

    // ---------- the monthly cap ----------

    /**
     * Takes one of the salon's messages for {@code month} if fewer than {@code cap} went: the month's row is locked
     * (two servers count one after the other) and counted up. False at the cap.
     */
    public boolean takeOne(UUID shopId, LocalDate month, int cap) {
        jdbc.update("INSERT INTO whatsapp_month_counts (shop_id, month, sent) VALUES (?, ?, 0) ON CONFLICT DO NOTHING",
                shopId, month);
        return jdbc.update("UPDATE whatsapp_month_counts SET sent = sent + 1 WHERE shop_id = ? AND month = ? "
                + "AND sent < ?", shopId, month, cap) == 1;
    }

    /** Gives back a message taken (it didn't go after all). */
    public void giveBack(UUID shopId, LocalDate month) {
        jdbc.update("UPDATE whatsapp_month_counts SET sent = sent - 1 WHERE shop_id = ? AND month = ? AND sent > 0",
                shopId, month);
    }

    /** How many of the salon's messages went this month. */
    public int sentIn(UUID shopId, LocalDate month) {
        List<Integer> n = jdbc.queryForList("SELECT sent FROM whatsapp_month_counts WHERE shop_id = ? AND month = ?",
                Integer.class, shopId, month);
        return n.isEmpty() ? 0 : n.get(0);
    }

    // ---------- walk-ins' come-back reminders ----------

    /** A walk-in's come-back reminder taken off the queue, with what deciding needs. */
    public record FollowUp(UUID appointmentId, UUID shopId, String phone, Instant completedAt, Instant remindAt,
                           Instant ownGapAt, boolean visitedSince, boolean salonLive, List<String> serviceNames) {

        public FollowUp {
            serviceNames = List.copyOf(serviceNames);
        }
    }

    /**
     * Up to {@code limit} walk-in follow-ups whose services' time or own-gap time has come, each taken off the queue
     * (both times cleared) in the caller's transaction; the caller puts back the time it doesn't use yet.
     */
    public List<FollowUp> takeFollowUps(Instant now, int limit) {
        return jdbc.query("""
                        WITH due AS MATERIALIZED (
                            SELECT appointment_id FROM walk_in_follow_ups WHERE remind_at <= ?
                            UNION
                            SELECT appointment_id FROM walk_in_follow_ups WHERE own_gap_at <= ?
                            LIMIT ?),
                        locked AS MATERIALIZED (
                            SELECT f.appointment_id, f.remind_at, f.own_gap_at FROM walk_in_follow_ups f
                            WHERE f.appointment_id IN (SELECT appointment_id FROM due) FOR UPDATE SKIP LOCKED),
                        taken AS (
                            UPDATE walk_in_follow_ups f SET remind_at = NULL, own_gap_at = NULL FROM locked l
                            WHERE f.appointment_id = l.appointment_id
                            RETURNING f.appointment_id, f.shop_id, f.phone, f.completed_at,
                                l.remind_at AS was_remind, l.own_gap_at AS was_own)
                        SELECT t.*, s.status = 'APPROVED' AS salon_live,
                            EXISTS (SELECT 1 FROM walk_in_follow_ups n WHERE n.shop_id = t.shop_id
                                    AND n.phone = t.phone AND n.completed_at > t.completed_at) AS visited_since,
                            ARRAY(SELECT aps.name FROM appointment_services aps
                                  JOIN salon_services ss ON ss.id = aps.service_id AND ss.active
                                  WHERE aps.appointment_id = t.appointment_id AND ss.return_after_days > 0
                                  ORDER BY aps.position) AS services
                        FROM taken t JOIN shops s ON s.id = t.shop_id""",
                (rs, i) -> new FollowUp(rs.getObject("appointment_id", UUID.class),
                        rs.getObject("shop_id", UUID.class), rs.getString("phone"),
                        rs.getObject("completed_at", OffsetDateTime.class).toInstant(), instant(rs, "was_remind"),
                        instant(rs, "was_own"), rs.getBoolean("visited_since"), rs.getBoolean("salon_live"),
                        strings(rs.getArray("services"))),
                at(now), at(now), limit);
    }

    /** Puts back a follow-up's later time (the one the salon's plan uses, not come yet). */
    public void putBack(UUID appointmentId, Instant remindAt, Instant ownGapAt) {
        jdbc.update("UPDATE walk_in_follow_ups SET remind_at = ?, own_gap_at = ? WHERE appointment_id = ?",
                remindAt == null ? null : at(remindAt), ownGapAt == null ? null : at(ownGapAt), appointmentId);
    }

    // ---------- rows ----------

    private static Message message(ResultSet rs) throws SQLException {
        return new Message(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                rs.getString("phone"), rs.getString("kind"), rs.getObject("ref_id", UUID.class),
                rs.getString("language"), strings(rs.getArray("params")),
                rs.getObject("send_at", OffsetDateTime.class).toInstant(), rs.getInt("tries"));
    }

    static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object[] values = (Object[]) array.getArray();
        return Arrays.stream(values).map(String::valueOf).toList();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    static OffsetDateTime at(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
