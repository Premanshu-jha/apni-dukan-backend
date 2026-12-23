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
    /** @param createdAt when it was queued (a thank-you or come-back is dropped this long after it) */
    public record Message(UUID id, UUID shopId, String phone, String kind, UUID refId, String language,
                          List<String> params, Instant sendAt, int tries, Instant createdAt) {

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
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'READY', ?, ?)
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
     * Neha's L3: a plain reply to a number's own STOP or START (kind STOPPED or STARTED), at most one a number an India
     * {@code day}: the unique index on (phone, kind, answer_day) (V192) holds it even when two replies arrive at once
     * on two servers (a cancelled or skipped one doesn't count). False when that day's is already there.
     */
    public boolean queueOncePerDay(UUID id, String phone, String kind, String language, java.time.LocalDate day,
                                   Instant now) {
        return jdbc.update("""
                        INSERT INTO whatsapp_messages (id, shop_id, phone, kind, ref_id, language, params, send_at,
                                                       status, answer_day, created_at, updated_at)
                        VALUES (?, NULL, ?, ?, NULL, ?, '{}', ?, 'READY', ?, ?, ?)
                        ON CONFLICT DO NOTHING""",
                id, phone, kind, language, at(now), day, at(now), at(now)) == 1;
    }

    /**
     * Up to {@code limit} WAITING messages due by {@code now}, oldest first, each claimed (SENDING, claimed at
     * {@code now}: the moment of this claim, not the round's start) in the caller's transaction. Rows another server
     * holds are skipped. A claim that ran out is handled by {@link #claimsRunOut}, never taken here.
     */
    public List<Message> claimDue(Instant now, int limit) {
        return claimDue(now, limit, List.of(), false);
    }

    /**
     * As {@link #claimDue(Instant, int)}, for salons taking turns: none of {@code servedThisRound}'s messages (each salon
     * sends one a round; a message of no salon, a STOP or START reply, is never held back), and while WhatsApp is
     * {@code paused} only the in-app ones (COME_BACK, APP_WISH): the WhatsApp ones wait with their dates unchanged.
     */
    public List<Message> claimDue(Instant now, int limit, Collection<UUID> servedThisRound, boolean paused) {
        return jdbc.query("""
                        WITH due AS MATERIALIZED (
                            SELECT id FROM whatsapp_messages WHERE send_at <= ? AND status IN ('WAITING', 'READY')
                              AND (shop_id IS NULL OR NOT (shop_id = ANY (?)))
                              AND (NOT ? OR kind IN ('COME_BACK', 'APP_WISH'))
                            ORDER BY send_at LIMIT ? FOR UPDATE SKIP LOCKED)
                        UPDATE whatsapp_messages m SET status = 'SENDING', claimed_at = ?, asked_at = NULL,
                            updated_at = ?
                        FROM due WHERE m.id = due.id
                        RETURNING m.id, m.shop_id, m.phone, m.kind, m.ref_id, m.language, m.params, m.send_at,
                                  m.tries, m.created_at""",
                ps -> {
                    ps.setObject(1, at(now));
                    ps.setArray(2, ps.getConnection().createArrayOf("uuid", servedThisRound.toArray()));
                    ps.setBoolean(3, paused);
                    ps.setInt(4, limit);
                    ps.setObject(5, at(now));
                    ps.setObject(6, at(now));
                },
                (rs, i) -> message(rs));
    }

    /**
     * N4, S1: claims made before {@code stale} that were never finished (their server stopped). One whose provider
     * was never asked goes back to WAITING (it goes once, later); one whose provider was asked becomes UNKNOWN: it may
     * have gone, so it is never sent again, and its month count stays taken. Returns how many became UNKNOWN.
     */
    public int claimsRunOut(Instant stale, Instant now) {
        jdbc.update("UPDATE whatsapp_messages SET status = 'READY', claimed_at = NULL, updated_at = ? "
                + "WHERE status = 'SENDING' AND claimed_at < ? AND asked_at IS NULL", at(now), at(stale));
        return jdbc.update("UPDATE whatsapp_messages SET status = 'UNKNOWN', reason = 'NO_ANSWER', claimed_at = NULL, "
                + "updated_at = ? WHERE status = 'SENDING' AND claimed_at < ? AND asked_at IS NOT NULL", at(now),
                at(stale));
    }

    /**
     * The provider is about to be asked for this message (in the transaction that decided to send it): from now on
     * a claim that runs out makes it UNKNOWN, never sent again. Only while this server's claim holds it.
     */
    public boolean asking(UUID id, Instant claimedAt, Instant now) {
        return jdbc.update("UPDATE whatsapp_messages SET asked_at = ? WHERE id = ? AND status = 'SENDING' "
                + "AND claimed_at = ?", at(now), id, at(claimedAt)) == 1;
    }

    /** Whether this message is still SENDING under this claim (a STOP or another server hasn't moved it). */
    public boolean stillClaimed(UUID id, Instant claimedAt) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM whatsapp_messages WHERE id = ? "
                + "AND status = 'SENDING' AND claimed_at = ?)", Boolean.class, id, at(claimedAt)));
    }

    /**
     * F3: how many of T1 to T3 went (or may have: UNKNOWN) from this salon to this number since {@code since}
     * (ix_whatsapp_messages_shop_phone).
     */
    public int sentToNumberSince(UUID shopId, String phone, Instant since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_messages WHERE shop_id = ? AND phone = ? "
                + "AND status IN ('SENT', 'UNKNOWN', 'IN_APP') AND updated_at >= ? "
                + "AND kind IN ('REMINDER', 'COME_BACK', 'BIRTHDAY')", Integer.class, shopId, phone, at(since));
        return n == null ? 0 : n;
    }

    /**
     * N5, A3: whether a message of this kind (STARTED, STOPPED) to this number was queued since {@code since} and is
     * still to go or went (one cancelled by a STOP, or skipped, doesn't count). ix_whatsapp_messages_phone.
     */
    public boolean queuedSince(String phone, String kind, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM whatsapp_messages "
                + "WHERE phone = ? AND kind = ? AND created_at >= ? AND status NOT IN ('CANCELLED', 'SKIPPED'))",
                Boolean.class, phone, kind, at(since)));
    }

    /**
     * A salon as a message needs it: its code (shops.shop_code, as in clozest.in/?from=: A1) and whether it is live
     * (APPROVED: not suspended, sent back for a check or closed; Nikhil's N2).
     */
    public record Salon(long code, boolean live) {
    }

    /**
     * The salon's messages to each of these numbers since {@code daySince} and since {@code monthSince} (as
     * sentToNumberSince counts them), in one read: numbers without any are left out.
     */
    public java.util.Map<String, int[]> sentToNumbers(UUID shopId, java.util.Collection<String> phones,
                                                     Instant daySince, Instant monthSince) {
        java.util.Map<String, int[]> out = new java.util.HashMap<>();
        if (phones.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT phone, count(*) FILTER (WHERE updated_at >= ?), count(*) FILTER (WHERE updated_at >= ?) "
                        + "FROM whatsapp_messages WHERE shop_id = ? AND phone = ANY(?) AND status IN ('SENT', 'UNKNOWN') "
                        + "AND updated_at >= ? AND kind IN ('REMINDER', 'COME_BACK', 'BIRTHDAY') GROUP BY phone",
                ps -> {
                    ps.setObject(1, at(daySince));
                    ps.setObject(2, at(monthSince));
                    ps.setObject(3, shopId);
                    ps.setArray(4, ps.getConnection().createArrayOf("varchar", phones.toArray()));
                    ps.setObject(5, at(daySince.isBefore(monthSince) ? daySince : monthSince));
                },
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getString(1),
                        new int[] {rs.getInt(2), rs.getInt(3)}));
        return out;
    }

    /** A barber's name as the salon has it now (a kept walk-in's reminder names its barber when it goes: A1). */
    public java.util.Optional<String> barberName(UUID staffId) {
        return jdbc.queryForList("SELECT name FROM salon_staff WHERE id = ?", String.class, staffId).stream()
                .findFirst();
    }

    /**
     * Whether the salon is hidden for not paying at {@code now}: its subscription's bookable_until has passed (as the
     * come-back reminders' check, VisitFollowUpStore).
     */
    public boolean hiddenUnpaid(UUID shopId, Instant now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_subscriptions WHERE shop_id = ? "
                + "AND bookable_until <= ?)", Boolean.class, shopId, at(now)));
    }

    /** The salon, if its row is there (one read by the primary key). */
    public java.util.Optional<Salon> salon(UUID shopId) {
        return jdbc.query("SELECT shop_code, status = 'APPROVED' FROM shops WHERE id = ?",
                (rs, i) -> new Salon(rs.getLong(1), rs.getBoolean(2)), shopId).stream().findFirst();
    }

    /**
     * The message is done: SENT, SKIPPED, FAILED, UNKNOWN or CANCELLED, with why (never a text or a number). Only
     * while it is SENDING (a STOP meanwhile, or support's delete or the salon's closing, has the last word). Returns
     * whether it was still SENDING: false when something else ended it first.
     */
    public boolean finish(UUID id, String status, String reason, String providerId, Instant now) {
        return jdbc.update("UPDATE whatsapp_messages SET status = ?, reason = ?, provider_id = ?, claimed_at = NULL, "
                + "updated_at = ? WHERE id = ? AND status = 'SENDING'", status, reason, providerId, at(now), id) == 1;
    }

    /** Tried again later (the provider gave a clear answer: busy, or down). */
    public void retryAt(UUID id, Instant at, String reason, Instant now) {
        jdbc.update("UPDATE whatsapp_messages SET status = 'READY', send_at = ?, tries = tries + 1, reason = ?, "
                + "claimed_at = NULL, asked_at = NULL, updated_at = ? WHERE id = ? AND status = 'SENDING'", at(at),
                reason, at(now), id);
    }

    /**
     * Waits until {@code at}, for a reason of its own (its hours, its salon's opening, another salon's turn): not a try,
     * so the provider's own retries are still counted from 0.
     */
    public void postpone(UUID id, Instant at, String reason, Instant now) {
        jdbc.update("UPDATE whatsapp_messages SET status = 'READY', send_at = ?, reason = ?, claimed_at = NULL, "
                + "asked_at = NULL, updated_at = ? WHERE id = ? AND status = 'SENDING'", at(at), reason, at(now), id);
    }

    /** Cancels the waiting message of this kind about this subject (a kept time cancelled, say). */
    public int cancel(String kind, UUID refId, Instant now) {
        return jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED', reason = 'CANCELLED', updated_at = ? "
                + "WHERE kind = ? AND ref_id = ? AND status IN ('WAITING', 'READY')", at(now), kind, refId);
    }

    /**
     * Cancels every waiting WhatsApp message to this number (it replied STOP), but the reply to a STOP itself (A3). The
     * in-app ones (come-backs and wishes to an account) aren't WhatsApp: a STOP leaves them.
     */
    public int cancelForPhone(String phone, Instant now) {
        return jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED', reason = 'STOPPED', updated_at = ? "
                + "WHERE phone = ? AND status IN ('WAITING', 'READY') AND kind NOT IN ('STOPPED', 'APP_WISH', 'COME_BACK')", at(now), phone);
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
                          AND m.status IN ('WAITING', 'READY', 'SENDING')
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
                        + "AND ref_id = ANY (?) AND status IN ('WAITING', 'READY', 'SENDING')",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", walkInIds.toArray())),
                (rs, i) -> new Waiting(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getObject(4, OffsetDateTime.class).toInstant()));
    }

    /** Forgets sent and skipped messages older than {@code before}; returns how many. */
    public int forgetOld(Instant before, int limit) {
        return jdbc.update("DELETE FROM whatsapp_messages WHERE id IN (SELECT id FROM whatsapp_messages "
                + "WHERE created_at < ? AND status NOT IN ('WAITING', 'READY', 'SENDING') LIMIT ?)", at(before), limit);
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
        // First, the number's messages still to go or going here, held to the end of the transaction: a send that is
        // finishing waits for this delete (and then finds its row CANCELLED: no first-notice record), or this waits
        // for it (and then deletes what it wrote); a waiting one can't be claimed meanwhile (SKIP LOCKED)
        jdbc.query("SELECT id FROM whatsapp_messages WHERE shop_id = ? AND phone = ? AND status IN ('WAITING', 'READY', "
                + "'SENDING') ORDER BY id FOR UPDATE", (rs, i) -> rs.getObject(1, UUID.class), shopId, phone);
        jdbc.update("DELETE FROM walk_in_follow_ups WHERE shop_id = ? AND phone = ?", shopId, phone);
        jdbc.update("DELETE FROM whatsapp_thanked WHERE shop_id = ? AND phone = ?", shopId, phone);
        jdbc.update("DELETE FROM whatsapp_messages WHERE shop_id = ? AND phone = ? AND status <> 'SENDING'", shopId,
                phone);
        jdbc.update("UPDATE whatsapp_messages SET status = 'CANCELLED', reason = 'DELETED', params = '{}', "
                + "updated_at = ? WHERE shop_id = ? AND phone = ? AND status = 'SENDING'", at(now), shopId, phone);
    }

    /**
     * First-notice records whose number no salon holds (no walk-in row anywhere: ix_walk_in_contacts_phone), up to
     * {@code limit}; returns how many went. The hourly safety net behind M5, M10 and M11's own deletes.
     */
    public int deleteOrphanNoticed(int limit) {
        return jdbc.update("""
                DELETE FROM whatsapp_noticed n WHERE n.phone IN (
                    SELECT x.phone FROM whatsapp_noticed x
                    WHERE NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = x.phone)
                    LIMIT ?)""", limit);
    }

    /** The number's first-notice record, once no salon holds it any more (M11, M10). */
    public void forgetNoticed(String phone) {
        jdbc.update("DELETE FROM whatsapp_noticed WHERE phone = ?", phone);
    }

    /**
     * M10: a salon closed or handed over (its walk-in numbers go to the locked copy and are deleted): the come-back rows
     * holding those numbers go too, and so do its messages and the first-notice records only it needed.
     * @param phones the numbers the salon held (its walk-in rows and birthdays, just deleted by the caller in this
     *               transaction): their first-notice records go where no other salon holds the number. Not found
     *               through its messages: those are gone after 90 days, the record isn't (Nikhil's N4)
     */
    public void retire(UUID shopId, Collection<String> phones, Instant now) {
        // As deleteNumber: its messages still to go or going are held first, so a send finishing now can't write a
        // first-notice record after this
        jdbc.query("SELECT id FROM whatsapp_messages WHERE shop_id = ? AND status IN ('WAITING', 'READY', 'SENDING') "
                + "ORDER BY id FOR UPDATE", (rs, i) -> rs.getObject(1, UUID.class), shopId);
        jdbc.update("DELETE FROM walk_in_follow_ups WHERE shop_id = ?", shopId);
        jdbc.update("DELETE FROM whatsapp_thanked WHERE shop_id = ?", shopId);
        if (!phones.isEmpty()) {
            jdbc.update("DELETE FROM whatsapp_noticed n WHERE n.phone = ANY (?) "
                            + "AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = n.phone)",
                    ps -> ps.setArray(1, ps.getConnection().createArrayOf("varchar", phones.toArray())));
            // ...and their day counts (whatsapp_day_people), likewise
            jdbc.query("WITH gone AS (DELETE FROM whatsapp_day_people d WHERE d.phone = ANY (?) "
                            + "AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = d.phone) "
                            + "RETURNING counted_at)" + SLOT_KEPT,
                    ps -> {
                        ps.setArray(1, ps.getConnection().createArrayOf("varchar", phones.toArray()));
                        ps.setObject(2, at(now.minus(java.time.Duration.ofHours(24))));
                    }, rs -> { });
        }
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

    /**
     * The number got its first message: recorded only while a salon still holds it (a walk-in row), so a send that
     * finishes after the 12-month delete took its last row leaves no record behind (Nikhil's N4).
     */
    public void markNoticed(String phone, Instant at) {
        jdbc.update("INSERT INTO whatsapp_noticed (phone, noticed_at) SELECT ?, ? WHERE EXISTS (SELECT 1 FROM "
                + "walk_in_contacts WHERE phone = ?) ON CONFLICT DO NOTHING", phone, at(at), phone);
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

    // ---------- one person's messages from several salons ----------

    /** Lock number for one person's messages (with the number's hash): their order and spacing are decided one at a time. */
    public static final int PERSON_LOCK = 7306;

    /**
     * Holds this number's turn until the caller's transaction ends: two servers deciding two salons' messages to the same
     * person decide one after the other, so the order and the gap between them hold.
     */
    public void lockPerson(String phone) {
        jdbc.query("SELECT pg_advisory_xact_lock(?, hashtext(?))", rs -> { }, PERSON_LOCK, phone);
    }

    /** How it went, for the order of the day: one salon's message to this person today, and when it went (null: still to go). */
    /** @param due it waits, and is due by the moment asked about ({@code sendAt} before it) */
    public record Turn(UUID id, UUID shopId, String kind, Instant createdAt, Instant doneAt, Instant sendAt,
                       boolean waiting) {

        public boolean dueBy(Instant now) {
            return waiting && !sendAt.isAfter(now);
        }
    }

    /**
     * This person's messages of these kinds queued since {@code since} that went (or may have: UNKNOWN, or SENDING once the
     * provider was asked), or still wait (WAITING, SENDING), oldest first (ix_whatsapp_messages_phone; a person has a
     * few). Left out: those skipped, cancelled or failed, which take nobody's turn.
     */
    public List<Turn> turns(String phone, Collection<String> kinds, Instant since) {
        return jdbc.query("""
                        SELECT id, shop_id, kind, created_at, CASE WHEN status IN ('SENT', 'UNKNOWN', 'IN_APP')
                            OR (status = 'SENDING' AND asked_at IS NOT NULL) THEN updated_at END AS done_at,
                            send_at, status IN ('WAITING', 'READY') AS waiting
                        FROM whatsapp_messages WHERE phone = ? AND kind = ANY (?) AND created_at >= ?
                          AND status IN ('WAITING', 'READY', 'SENDING', 'SENT', 'UNKNOWN', 'IN_APP')
                        ORDER BY created_at, id""",
                ps -> {
                    ps.setString(1, phone);
                    ps.setArray(2, ps.getConnection().createArrayOf("text", kinds.toArray()));
                    ps.setObject(3, at(since));
                },
                (rs, i) -> new Turn(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                        rs.getString("kind"), rs.getObject("created_at", OffsetDateTime.class).toInstant(), instant(rs, "done_at"),
                        rs.getObject("send_at", OffsetDateTime.class).toInstant(), rs.getBoolean("waiting")));
    }

    /**
     * When this person last completed a visit at each of these salons: walk-ins with this number, and, with an account,
     * its own bookings (ix_walk_in_contacts_shop_phone_created, ix_appointments_customer_done). Salons never visited are
     * left out.
     */
    public java.util.Map<UUID, Instant> latestVisits(String phone, UUID account, Collection<UUID> shopIds) {
        java.util.Map<UUID, Instant> out = new java.util.HashMap<>();
        if (shopIds.isEmpty()) {
            return out;
        }
        jdbc.query("""
                        SELECT s.id, GREATEST(
                            (SELECT max(a.ends_at) FROM walk_in_contacts w JOIN appointments a ON a.id = w.appointment_id
                             WHERE w.shop_id = s.id AND w.phone = ? AND a.status = 'COMPLETED'),
                            (SELECT max(b.ends_at) FROM appointments b WHERE b.shop_id = s.id AND b.customer_id = ?
                             AND b.status = 'COMPLETED')) AS latest
                        FROM unnest(?::uuid[]) AS s(id)""",
                ps -> {
                    ps.setString(1, phone);
                    ps.setObject(2, account);
                    ps.setArray(3, ps.getConnection().createArrayOf("uuid", shopIds.toArray()));
                },
                rs -> {
                    Instant latest = instant(rs, "latest");
                    if (latest != null) {
                        out.put(rs.getObject("id", UUID.class), latest);
                    }
                });
        return out;
    }

    /** Which of these numbers have a live Clozest account (users' unique phone index). */
    public java.util.Set<String> withAccounts(Collection<String> phones) {
        if (phones.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.HashSet<>(jdbc.query("SELECT phone FROM users WHERE phone = ANY (?) AND deleted_at IS NULL",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("text", phones.toArray())),
                (rs, i) -> rs.getString(1)));
    }

    /** The language an account reads (null: English). */
    public String accountLanguage(UUID account) {
        return jdbc.queryForList("SELECT language FROM users WHERE id = ?", String.class, account).stream()
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * The guards an account {@code u} must pass to get salon {@code s.id}'s walk-in come-backs in the app (Sneha's H1, as
     * a rating's): live, made before the number's latest walk-in there (ix_walk_in_contacts_shop_phone), not working in
     * that salon, with come-back reminders on, that hasn't stopped that salon's messages (V284).
     */
    private static final String COME_BACK_GUARDS = "u.deleted_at IS NULL "
            + "AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.shop_id = s.id AND w.phone = u.phone "
            + "AND w.created_at <= u.created_at AND NOT EXISTS (SELECT 1 FROM walk_in_contacts v WHERE v.shop_id = s.id "
            + "AND v.phone = u.phone AND v.created_at > w.created_at)) "
            + "AND NOT EXISTS (SELECT 1 FROM shop_members m WHERE m.user_id = u.id AND m.shop_id = s.id) "
            + "AND COALESCE((SELECT p.come_back_reminders FROM salon_customer_prefs p WHERE p.user_id = u.id), true) "
            + "AND NOT EXISTS (SELECT 1 FROM salon_offer_mutes x WHERE x.user_id = u.id AND x.shop_id = s.id "
            + "AND x.stopped_at IS NOT NULL)";

    /** The account this salon's walk-in come-back to this number goes to in the app (see COME_BACK_GUARDS). */
    public java.util.Optional<UUID> comeBackAccount(UUID shopId, String phone) {
        return jdbc.queryForList("SELECT u.id FROM users u CROSS JOIN (SELECT ?::uuid AS id) s WHERE u.phone = ? AND "
                + COME_BACK_GUARDS, UUID.class, shopId, phone).stream().findFirst();
    }

    /** Which of these numbers would get this salon's come-backs in the app (as comeBackAccount). */
    public java.util.Set<String> withComeBackAccounts(UUID shopId, Collection<String> phones) {
        if (phones.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.HashSet<>(jdbc.query("SELECT u.phone FROM users u CROSS JOIN (SELECT ?::uuid AS id) s "
                        + "WHERE u.phone = ANY (?) AND " + COME_BACK_GUARDS,
                ps -> {
                    ps.setObject(1, shopId);
                    ps.setArray(2, ps.getConnection().createArrayOf("text", phones.toArray()));
                },
                (rs, i) -> rs.getString(1)));
    }

    /** A live account's phone (an online customer's come-back is queued under it), if it has one. */
    public java.util.Optional<String> accountPhone(UUID account) {
        return jdbc.queryForList("SELECT phone FROM users WHERE id = ? AND deleted_at IS NULL AND phone ~ '^[6-9][0-9]{9}$'",
                String.class, account).stream().findFirst();
    }

    /**
     * An online customer's come-back: the booking's account, if it is still live, doesn't work in that salon and has
     * come-back reminders on, and hasn't stopped this salon's messages (checked again when it goes).
     */
    public java.util.Optional<UUID> onlineComeBackAccount(UUID account, UUID shopId) {
        return jdbc.queryForList("SELECT u.id FROM users u WHERE u.id = ? AND u.deleted_at IS NULL AND NOT EXISTS (SELECT 1 "
                + "FROM shop_members m WHERE m.user_id = u.id AND m.shop_id = ?) AND COALESCE((SELECT p.come_back_reminders "
                + "FROM salon_customer_prefs p WHERE p.user_id = u.id), true) AND NOT EXISTS (SELECT 1 FROM "
                + "salon_offer_mutes x WHERE x.user_id = u.id AND x.shop_id = ? AND x.stopped_at IS NOT NULL)",
                UUID.class, account, shopId, shopId).stream().findFirst();
    }

    /** Whom this salon's birthday wish to this number goes to: its live account, unless it stopped the salon's messages. */
    public java.util.Optional<UUID> wishAccount(UUID shopId, String phone) {
        return jdbc.queryForList("SELECT u.id FROM users u WHERE u.phone = ? AND u.deleted_at IS NULL AND NOT EXISTS "
                + "(SELECT 1 FROM salon_offer_mutes x WHERE x.user_id = u.id AND x.shop_id = ? "
                + "AND x.stopped_at IS NOT NULL)", UUID.class, phone, shopId).stream().findFirst();
    }

    /** The live Clozest account with this number (its owner signed in with it), if any. */
    public java.util.Optional<UUID> accountOf(String phone) {
        return jdbc.queryForList("SELECT id FROM users WHERE phone = ? AND deleted_at IS NULL", UUID.class, phone)
                .stream().findFirst();
    }

    /**
     * When the salon opens on this India day, in minutes (salon_hours); null when it is closed that day: no hours for that
     * weekday, or a closed day (holiday) set for it.
     */
    public Integer opensAt(UUID shopId, LocalDate day) {
        List<Integer> open = jdbc.queryForList("""
                        SELECT h.open_min FROM salon_hours h WHERE h.shop_id = ? AND h.weekday = ?
                          AND NOT EXISTS (SELECT 1 FROM salon_closed_days c WHERE c.shop_id = h.shop_id AND c.day = ?)""",
                Integer.class, shopId, day.getDayOfWeek().getValue(), day);
        return open.isEmpty() ? null : open.get(0);
    }

    /**
     * A waiting thank-you goes at {@code at} from now: the visit's new planned end (started later or earlier), or now (done
     * before it). One waiting for the sending hours is moved too, and waits for them again when it is due.
     */
    public void thankAt(UUID walkInId, Instant at, Instant now) {
        jdbc.update("UPDATE whatsapp_messages SET send_at = ?, updated_at = ? WHERE kind = 'THANK_YOU' AND ref_id = ? "
                + "AND status IN ('WAITING', 'READY')", at(at), at(now), walkInId);
    }

    /**
     * Whether this salon already thanked this number (or may have: UNKNOWN, or being sent), ever: its lasting mark
     * (whatsapp_thanked, which outlives the 90-day clean-up of the messages) or a message of it.
     */
    public boolean thanked(UUID shopId, String phone, UUID other) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM whatsapp_thanked WHERE shop_id = ? "
                + "AND phone = ?) OR EXISTS (SELECT 1 FROM whatsapp_messages WHERE phone = ? "
                + "AND shop_id = ? AND kind = 'THANK_YOU' AND id <> ? AND (status IN ('SENT', 'UNKNOWN', 'IN_APP') "
                + "OR (status = 'SENDING' AND asked_at IS NOT NULL)))", Boolean.class, shopId, phone, phone, shopId,
                other));
    }

    /** The lasting mark that this salon thanked this number (in the transaction that marks the send as being asked). */
    public void markThanked(UUID shopId, String phone, Instant at) {
        jdbc.update("INSERT INTO whatsapp_thanked (shop_id, phone, thanked_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                shopId, phone, at(at));
    }

    /** A clear refusal: the thank-you didn't go, so the mark is taken back. */
    public void unmarkThanked(UUID shopId, String phone) {
        jdbc.update("DELETE FROM whatsapp_thanked WHERE shop_id = ? AND phone = ?", shopId, phone);
    }

    /** Marks of numbers this salon no longer holds (its walk-in rows went at 12 months), up to {@code limit}. */
    public int deleteOrphanThanked(int limit) {
        return jdbc.update("DELETE FROM whatsapp_thanked t WHERE (t.shop_id, t.phone) IN (SELECT x.shop_id, x.phone "
                + "FROM whatsapp_thanked x WHERE NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.shop_id = "
                + "x.shop_id AND w.phone = x.phone) LIMIT ?)", limit);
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

    // ---------- 250 different people in any 24 hours, all salons together (WHATSAPP_DAILY_PEOPLE) ----------

    /** The one lock every server counts the day's people under (pg_advisory_xact_lock with one key). */
    public static final long DAY_LOCK = 7307;

    /**
     * Holds the day's count until the caller's transaction ends: two servers deciding two messages count one after the
     * other. Taken after the person's lock ({@link #lockPerson}), never before; the transaction ends before the provider
     * is asked.
     */
    public void lockDay() {
        jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(?)) l", Long.class, DAY_LOCK);
    }

    /** When this phone was last counted for the day, if it has a row (whatsapp_day_people's key). */
    public java.util.Optional<Instant> countedAt(String phone) {
        return jdbc.query("SELECT counted_at FROM whatsapp_day_people WHERE phone = ?",
                (rs, i) -> rs.getObject(1, OffsetDateTime.class).toInstant(), phone).stream().findFirst();
    }

    /** The different people counted after {@code since} (ix_whatsapp_day_people_counted). */
    public int peopleSince(Instant since) {
        Integer n = jdbc.queryForObject("SELECT (SELECT count(*) FROM whatsapp_day_people WHERE counted_at > ?) + "
                + "(SELECT count(*) FROM whatsapp_day_slots WHERE counted_at > ?)", Integer.class, at(since), at(since));
        return n == null ? 0 : n;
    }

    /** The oldest count after {@code since}: room opens again 24 hours after it. */
    public java.util.Optional<Instant> oldestSince(Instant since) {
        return java.util.Optional.ofNullable(jdbc.queryForObject("SELECT least((SELECT min(counted_at) FROM "
                + "whatsapp_day_people WHERE counted_at > ?), (SELECT min(counted_at) FROM whatsapp_day_slots "
                + "WHERE counted_at > ?))", OffsetDateTime.class, at(since), at(since))).map(OffsetDateTime::toInstant);
    }

    /**
     * Counts this phone for the day by this message, now (the row moves forward on every message), and keeps on the
     * message the time it replaced ({@code previous}; null: there was no row), for a clear refusal to give back.
     */
    public void countPerson(UUID messageId, String phone, Instant now, Instant previous) {
        jdbc.update("INSERT INTO whatsapp_day_people (phone, counted_at, message_id) VALUES (?, ?, ?) "
                + "ON CONFLICT (phone) DO UPDATE SET counted_at = EXCLUDED.counted_at, message_id = EXCLUDED.message_id",
                phone, at(now), messageId);
        jdbc.update("UPDATE whatsapp_messages SET day_counted = true, day_prev_at = ? WHERE id = ?", at(previous),
                messageId);
    }

    /**
     * A clear refusal: the message didn't go, so its count is given back. The phone's row gets back the time this message
     * replaced (none: the row goes), but only while it is still this message's: a later message that moved it since
     * keeps it.
     */
    public void giveBackPerson(UUID messageId, String phone) {
        List<Instant> prev = new java.util.ArrayList<>();
        boolean counted = !jdbc.query("SELECT day_prev_at FROM whatsapp_messages WHERE id = ? AND day_counted",
                (rs, i) -> {
                    prev.add(instant(rs, "day_prev_at"));
                    return Boolean.TRUE;
                }, messageId).isEmpty();
        if (!counted) {
            return;
        }
        if (prev.get(0) == null) {
            jdbc.update("DELETE FROM whatsapp_day_people WHERE phone = ? AND message_id = ?", phone, messageId);
        } else {
            jdbc.update("UPDATE whatsapp_day_people SET counted_at = ?, message_id = NULL WHERE phone = ? "
                    + "AND message_id = ?", at(prev.get(0)), phone, messageId);
        }
        jdbc.update("UPDATE whatsapp_messages SET day_counted = false WHERE id = ?", messageId);
    }

    /**
     * No room for another person: every thank-you still waiting that is due before {@code roomAt} moves to it, in one
     * statement, so none is claimed again and again meanwhile. Those to phones counted already (they cost nothing) stay.
     * Returns how many moved.
     */
    public int waitForRoom(Instant roomAt, Instant since, Instant now) {
        return jdbc.update("""
                UPDATE whatsapp_messages SET send_at = ?, reason = 'DAY_FULL', updated_at = ?
                WHERE status IN ('WAITING', 'READY') AND kind = 'THANK_YOU' AND send_at < ?
                  AND phone NOT IN (SELECT phone FROM whatsapp_day_people WHERE counted_at > ?)""",
                at(roomAt), at(now), at(roomAt), at(since));
    }

    /** The number's day count: it is gone (support's delete with no salon holding it, or its account deleted). */
    public void forgetDayPerson(String phone, Instant now) {
        jdbc.queryForObject("WITH gone AS (DELETE FROM whatsapp_day_people WHERE phone = ? RETURNING counted_at)"
                + SLOT_KEPT, Integer.class, phone, at(now.minus(java.time.Duration.ofHours(24))));
    }

    /**
     * Keeps, without the number, the slots of day counts just deleted (a CTE named gone) that are still inside Meta's
     * 24 hours: that person still counts (Siddharth's L5).
     */
    private static final String SLOT_KEPT = ", kept AS (INSERT INTO whatsapp_day_slots (counted_at) SELECT counted_at "
            + "FROM gone WHERE counted_at > ? RETURNING 1) SELECT count(*) FROM gone";

    /** Slots past any 24 hours, up to {@code limit}. */
    public int forgetOldSlots(Instant before, int limit) {
        return jdbc.update("DELETE FROM whatsapp_day_slots WHERE id IN (SELECT id FROM whatsapp_day_slots "
                + "WHERE counted_at < ? LIMIT ?)", at(before), limit);
    }

    /**
     * An account was deleted: its in-app come-backs and wishes in the queue (they hold the number, a salon's name and
     * services) go at once, whatever their status, but one being sent this moment (Siddharth's L9).
     */
    public int forgetInApp(String phone) {
        return jdbc.update("DELETE FROM whatsapp_messages WHERE phone = ? AND kind IN ('APP_WISH', 'COME_BACK') "
                + "AND status <> 'SENDING'", phone);
    }

    /** Up to {@code limit} day counts of numbers no salon holds (the retention job's safety net); returns how many. */
    public int deleteOrphanDayPeople(Instant now, int limit) {
        Integer n = jdbc.queryForObject("WITH gone AS (DELETE FROM whatsapp_day_people WHERE phone IN (SELECT d.phone "
                + "FROM whatsapp_day_people d WHERE NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = d.phone) "
                + "LIMIT ?) RETURNING counted_at)" + SLOT_KEPT, Integer.class, limit,
                at(now.minus(java.time.Duration.ofHours(24))));
        return n == null ? 0 : n;
    }

    /** Day rows no longer in any 24 hours (personal data: kept no longer), up to {@code limit}; returns how many. */
    public int forgetDayPeople(Instant before, int limit) {
        return jdbc.update("DELETE FROM whatsapp_day_people WHERE phone IN (SELECT phone FROM whatsapp_day_people "
                + "WHERE counted_at < ? LIMIT ?)", at(before), limit);
    }

    // ---------- delivery reports (MSG91's webhook) ----------

    /** What a message is now, for a delivery report: its status, phone, and whether its provider was asked. */
    public record Sent(String status, String phone, boolean asked) {
    }

    /** A WhatsApp message (a thank-you, or a STOP or START reply), if there is one with this id. */
    public java.util.Optional<Sent> whatsAppMessage(UUID id) {
        return jdbc.query("SELECT status, phone, asked_at IS NOT NULL AS asked FROM whatsapp_messages WHERE id = ? "
                        + "AND kind IN ('THANK_YOU', 'STARTED', 'STOPPED')",
                (rs, i) -> new Sent(rs.getString(1), rs.getString(2), rs.getBoolean(3)), id).stream().findFirst();
    }

    /**
     * Records a report on a message that went (or may have: UNKNOWN), forward only: {@code from} lists what may stand
     * there before it (null: nothing yet, always allowed). False when it didn't apply (an older report, or not ours).
     */
    public boolean recordDelivery(UUID id, String phone, String delivery, String code, Instant at,
                                  Collection<String> from) {
        return jdbc.update("""
                        UPDATE whatsapp_messages SET delivery = ?, delivery_code = ?, delivery_at = ?
                        WHERE id = ? AND phone = ? AND status IN ('SENT', 'UNKNOWN')
                          AND kind IN ('THANK_YOU', 'STARTED', 'STOPPED')
                          AND (delivery IS NULL OR delivery = ANY (?))""",
                ps -> {
                    ps.setString(1, delivery);
                    ps.setString(2, code);
                    ps.setObject(3, at(at));
                    ps.setObject(4, id);
                    ps.setString(5, phone);
                    ps.setArray(6, ps.getConnection().createArrayOf("varchar", from.toArray()));
                }) == 1;
    }

    /** Thank-yous that went between {@code from} and {@code until} with no delivery report (ix_whatsapp_messages_no_report). */
    public int sentWithoutReport(Instant from, Instant until) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_messages WHERE status = 'SENT' AND delivery IS NULL "
                + "AND updated_at >= ? AND updated_at < ? AND kind = 'THANK_YOU'", Integer.class, at(from), at(until));
        return n == null ? 0 : n;
    }

    // ---------- the safety brake: a salon's new yeses of a day (V276) ----------

    /**
     * Different numbers given a WhatsApp yes at this salon in [{@code from}, {@code to}) that had no yes there before
     * (regulars ticked again don't count; ix_walk_in_contacts_yes_at for both).
     */
    public int newYesesOn(UUID shopId, Instant from, Instant to) {
        Integer n = jdbc.queryForObject("SELECT count(DISTINCT w.phone) FROM walk_in_contacts w WHERE w.shop_id = ? "
                + "AND w.whatsapp_ok AND w.whatsapp_ok_at >= ? AND w.whatsapp_ok_at < ? AND NOT EXISTS (SELECT 1 FROM "
                + "walk_in_contacts e WHERE e.shop_id = w.shop_id AND e.phone = w.phone AND e.whatsapp_ok "
                + "AND e.whatsapp_ok_at < ?)", Integer.class, shopId, at(from), at(to), at(from));
        return n == null ? 0 : n;
    }

    /** Whether the salon has a hold no super admin released yet, of any day. */
    public boolean openHold(UUID shopId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM whatsapp_salon_holds WHERE shop_id = ? "
                + "AND released_at IS NULL)", Boolean.class, shopId));
    }

    /** A salon's hold for an India day: whether there is one, and whether a super admin released it. */
    public record Hold(UUID shopId, LocalDate day, int yeses, Instant heldAt, boolean released) {
    }

    public java.util.Optional<Hold> hold(UUID shopId, LocalDate day) {
        return jdbc.query("SELECT shop_id, day, yeses, held_at, released_at IS NOT NULL FROM whatsapp_salon_holds "
                        + "WHERE shop_id = ? AND day = ?",
                (rs, i) -> new Hold(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getInt(3),
                        rs.getObject(4, OffsetDateTime.class).toInstant(), rs.getBoolean(5)), shopId, day)
                .stream().findFirst();
    }

    /** Holds the salon's thank-yous for the day; false when it was held already (one alert, by the key). */
    public boolean addHold(UUID shopId, LocalDate day, int yeses, Instant now) {
        return jdbc.update("INSERT INTO whatsapp_salon_holds (shop_id, day, yeses, held_at) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT DO NOTHING", shopId, day, yeses, at(now)) == 1;
    }

    /** Holds not released yet, newest first, at most 100. */
    public List<Hold> openHolds() {
        return jdbc.query("SELECT shop_id, day, yeses, held_at, false FROM whatsapp_salon_holds WHERE released_at IS NULL "
                        + "ORDER BY held_at DESC LIMIT 100",
                (rs, i) -> new Hold(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class), rs.getInt(3),
                        rs.getObject(4, OffsetDateTime.class).toInstant(), false));
    }

    /** Releases every open hold of this salon; returns how many. */
    public int releaseHolds(UUID shopId, UUID by, Instant now) {
        return jdbc.update("UPDATE whatsapp_salon_holds SET released_by = ?, released_at = ? WHERE shop_id = ? "
                + "AND released_at IS NULL", by, at(now), shopId);
    }

    /**
     * The salon's thank-yous waiting for the brake (READY, reason HELD), made due now: they go at the next round instead
     * of the next 30-minute look. Returns how many: what a release lets go.
     */
    public int sendHeldNow(UUID shopId, Instant now) {
        return jdbc.update("UPDATE whatsapp_messages SET send_at = LEAST(send_at, ?), updated_at = ? WHERE shop_id = ? "
                + "AND kind = 'THANK_YOU' AND status = 'READY' AND reason = 'HELD'", at(now), at(now), shopId);
    }

    // ---------- our team's one stop (POST /admin/whatsapp/pause, /resume) ----------

    /** The newest pause or resume. */
    public record Pause(boolean paused, String reason, UUID by, Instant at) {
    }

    /** The newest pause or resume, if there was ever one. */
    public java.util.Optional<Pause> lastPause() {
        return jdbc.query("SELECT paused, reason, by_user, at FROM whatsapp_pauses ORDER BY seq DESC LIMIT 1",
                (rs, i) -> new Pause(rs.getBoolean(1), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getObject(4, OffsetDateTime.class).toInstant())).stream().findFirst();
    }

    /** Whether WhatsApp is paused now (the newest row says so). */
    public boolean paused() {
        return lastPause().map(Pause::paused).orElse(false);
    }

    /** Logs a pause or a resume (the log is the state: the newest row wins). */
    public void pauseLog(boolean paused, String reason, UUID by, Instant at) {
        jdbc.update("INSERT INTO whatsapp_pauses (paused, reason, by_user, at) VALUES (?, ?, ?, ?)", paused, reason, by,
                at(at));
    }

    // ---------- rows ----------

    private static Message message(ResultSet rs) throws SQLException {
        return new Message(rs.getObject("id", UUID.class), rs.getObject("shop_id", UUID.class),
                rs.getString("phone"), rs.getString("kind"), rs.getObject("ref_id", UUID.class),
                rs.getString("language"), strings(rs.getArray("params")),
                rs.getObject("send_at", OffsetDateTime.class).toInstant(), rs.getInt("tries"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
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
