package in.apnidukan.helpdesk.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The WhatsApp tables (V106): what Meta's webhook delivered and waits to be handled (whatsapp_inbox), and the
 * WhatsApp messages tickets send (ticket_whatsapp). Never logs or returns more than the caller needs.
 */
@Repository
public class WhatsAppStore {

    /** The advisory lock taken while claiming inbox rows (one claim at a time, over every copy of the backend). */
    static final int CLAIM_LOCK = 7303;

    private final JdbcTemplate jdbc;

    public WhatsAppStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- the inbox ----------

    /** One event from the webhook. @param id the wamid (a status: "status:wamid:state") */
    public record InboxEvent(String id, String kind, String senderKey, Instant sentAt, String payload) {
    }

    /** Saves what isn't saved yet (a webhook Meta sends again is a no-op); returns how many were new. */
    public int receive(List<InboxEvent> events, Instant now) {
        int added = 0;
        for (InboxEvent e : events) {
            added += jdbc.update("INSERT INTO whatsapp_inbox (id, kind, sender_key, sent_at, payload, status, "
                    + "next_try_at, received_at) VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?) ON CONFLICT (id) DO NOTHING",
                    e.id(), e.kind(), e.senderKey(), ts(e.sentAt()), e.payload(), ts(now), ts(now));
        }
        return added;
    }

    /** An inbox row claimed for handling. @param attempts including this one */
    public record Claimed(String id, String kind, String senderKey, Instant sentAt, String payload, int attempts) {
    }

    /**
     * Claims up to {@code limit} due rows until {@code claimUntil}, at most one per sender and only for senders with
     * nothing else being handled right now (claimed and not run out), each sender's oldest first: one person's
     * messages are handled one after the other, in the order they wrote them, while different people's are handled
     * side by side. Claims are taken one at a time over every copy of the backend (an advisory lock for the
     * transaction), so two copies never claim the same sender together. Must run in a transaction. The caller handles
     * every row returned. As TicketStore.claimDue: the ids are a MATERIALIZED CTE (picked once, never more than
     * {@code limit}), and the claim's end is on the database's clock (clock_timestamp(): its length isn't shortened by
     * the wait for the advisory lock, and it runs out by real time). The CTE takes no row locks (DISTINCT ON), so the
     * UPDATE checks again that the row is still waiting and not claimed: if a worker was marking it DONE (its payload
     * wiped) while this statement waited for the row, Postgres re-checks that condition on the row as committed and
     * leaves it alone, so a handled event is never handled again. An event claimed {@code maxAttempts} times is no
     * longer claimed; call {@link #inboxGiveUp} first, in the same transaction, so a later event of the same sender
     * never goes before an earlier one that is about to be given up.
     */
    public List<Claimed> claim(Instant now, Duration claimFor, int limit, int maxAttempts) {
        jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(?)) l", Long.class, CLAIM_LOCK);
        return jdbc.query("""
                        WITH due AS MATERIALIZED (
                            SELECT DISTINCT ON (i.sender_key) i.id FROM whatsapp_inbox i
                            WHERE i.status = 'PENDING' AND i.next_try_at <= ? AND i.attempts < ?
                                AND (i.claimed_until IS NULL OR i.claimed_until < clock_timestamp())
                                AND NOT EXISTS (SELECT 1 FROM whatsapp_inbox o WHERE o.status = 'PENDING'
                                    AND o.sender_key = i.sender_key AND o.claimed_until >= clock_timestamp())
                                AND NOT EXISTS (SELECT 1 FROM whatsapp_inbox o WHERE o.status = 'PENDING'
                                    AND o.sender_key = i.sender_key AND o.next_try_at > ?
                                    AND (o.sent_at, o.arrival) < (i.sent_at, i.arrival))
                            ORDER BY i.sender_key, i.sent_at, i.arrival LIMIT ?)
                        UPDATE whatsapp_inbox w
                        SET claimed_until = clock_timestamp() + make_interval(secs => CAST(? AS double precision)),
                            attempts = w.attempts + 1
                        FROM due WHERE w.id = due.id AND w.status = 'PENDING'
                            AND (w.claimed_until IS NULL OR w.claimed_until < clock_timestamp())
                        RETURNING w.id, w.kind, w.sender_key, w.sent_at, w.payload, w.attempts""",
                (rs, i) -> new Claimed(rs.getString("id"), rs.getString("kind"), rs.getString("sender_key"),
                        rs.getTimestamp("sent_at").toInstant(), rs.getString("payload"), rs.getInt("attempts")),
                ts(now), maxAttempts, ts(now), limit, claimFor.toMillis() / 1000.0);
    }

    /** Gives back claims not used (a worker that stopped before handling them): due again at once. */
    public void releaseInbox(List<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        jdbc.update("UPDATE whatsapp_inbox SET claimed_until = NULL WHERE id = ANY (?) AND status = 'PENDING'",
                (java.sql.PreparedStatement ps) -> ps.setArray(1, ps.getConnection().createArrayOf("varchar",
                        ids.toArray())));
    }

    /** Handled: its payload (the words, the number) is wiped at once. */
    public void inboxDone(String id, Instant now) {
        jdbc.update("UPDATE whatsapp_inbox SET status = 'DONE', payload = NULL, claimed_until = NULL, done_at = ? "
                + "WHERE id = ?", ts(now), id);
    }

    /**
     * Given up (it kept failing): kept with its payload until the row goes (8 days), so a super admin can queue it
     * again; the admin website shows how many there are.
     */
    public void inboxFailed(String id, Instant now) {
        jdbc.update("UPDATE whatsapp_inbox SET status = 'FAILED', claimed_until = NULL, done_at = ? WHERE id = ?",
                ts(now), id);
    }

    /**
     * Tried again at {@code next} (a media download that failed, or too many at once).
     * @param counted false: the try doesn't count towards giving up (it waited for a free download slot)
     */
    public void inboxRetryAt(String id, Instant next, boolean counted) {
        jdbc.update("UPDATE whatsapp_inbox SET next_try_at = ?, claimed_until = NULL, attempts = attempts - ? "
                + "WHERE id = ? AND status = 'PENDING'", ts(next), counted ? 0 : 1, id);
    }

    /**
     * The event's row, locked until the transaction ends, if it is still waiting to be handled: an account deleted
     * meanwhile marked it done (its number's events are dropped), and then nothing is made of it.
     */
    public boolean lockPending(String id) {
        return !jdbc.queryForList("SELECT id FROM whatsapp_inbox WHERE id = ? AND status = 'PENDING' FOR UPDATE",
                String.class, id).isEmpty();
    }

    /**
     * Events claimed {@code maxAttempts} times whose last claim ran out without an outcome (the worker kept stopping
     * while handling them) are given up as FAILED, kept with their payload as {@link #inboxFailed} (counted for the
     * admin website, queued again by a super admin). Returns how many.
     */
    public int inboxGiveUp(int maxAttempts, Instant now) {
        return jdbc.update("UPDATE whatsapp_inbox SET status = 'FAILED', claimed_until = NULL, done_at = ? "
                + "WHERE status = 'PENDING' AND attempts >= ? "
                + "AND (claimed_until IS NULL OR claimed_until < clock_timestamp())", ts(now), maxAttempts);
    }

    /** Events given up on (still kept), for the admin website. */
    public long inboxFailedCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_inbox WHERE status = 'FAILED'", Long.class);
        return n == null ? 0 : n;
    }

    /** A super admin queues the events given up on again (after fixing what made them fail); returns how many. */
    public int requeueFailed(Instant now) {
        return jdbc.update("UPDATE whatsapp_inbox SET status = 'PENDING', attempts = 0, next_try_at = ?, done_at = NULL, "
                + "claimed_until = NULL WHERE status = 'FAILED' AND payload IS NOT NULL", ts(now));
    }

    /** Rows handled before then go (no personal data is left in them; kept so a late retry is still recognised). */
    public int purgeInbox(Instant before, int max) {
        return jdbc.update("DELETE FROM whatsapp_inbox WHERE id IN (SELECT id FROM whatsapp_inbox WHERE received_at < ? "
                + "AND status <> 'PENDING' LIMIT ?)", ts(before), max);
    }

    /** Waiting to be handled now (for the log and the burst test). */
    public long inboxPending() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM whatsapp_inbox WHERE status = 'PENDING'", Long.class);
        return n == null ? 0 : n;
    }

    /** An account is deleted (or a number forgotten): what its number sent and isn't handled is dropped. */
    public void dropPendingFrom(String senderKey, Instant now) {
        jdbc.update("UPDATE whatsapp_inbox SET status = 'DONE', payload = NULL, claimed_until = NULL, done_at = ? "
                + "WHERE sender_key = ? AND status IN ('PENDING', 'FAILED')", ts(now), senderKey);
    }

    // ---------- messages to send ----------

    /** Queues a WhatsApp message to send (in the caller's transaction); returns its id. */
    public UUID queue(UUID ticketId, UUID messageId, String toPhone, String kind, String body, UUID fileId,
                      String language, String ticketLabel, String status, Instant now) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO ticket_whatsapp (id, ticket_id, message_id, to_phone, kind, body, file_id, language, "
                + "ticket_label, status, next_try_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", id,
                ticketId, messageId, toPhone, kind, body, fileId, language, ticketLabel, status, ts(now), ts(now));
        return id;
    }

    /** A WhatsApp message to send. @param attempts including this one */
    public record Outgoing(UUID id, UUID ticketId, String toPhone, String kind, String body, UUID fileId,
                           String language, String ticketLabel, int attempts, Instant createdAt) {
    }

    /**
     * Claims up to {@code limit} due messages for {@code claimFor}: per number only its first in line (nothing
     * queued before it still waiting or held), so a reply's text and files arrive in order even when one is retried.
     * The caller sends every message returned. As TicketStore.claimDue: the ids are a MATERIALIZED CTE (picked once,
     * never more than {@code limit}), and the claim's end is on the database's clock (clock_timestamp(), as JobLeases:
     * runs out by real time). A message claimed {@code maxAttempts} times is no longer claimed: {@link #giveUpSends} marks it FAILED (one
     * that kept stopping the sender mid-send). Such a message still holds back the ones after it for its number until
     * then, so they keep their order.
     */
    public List<Outgoing> claimDue(Instant now, Duration claimFor, int limit, int maxAttempts) {
        return jdbc.query("""
                        WITH due AS MATERIALIZED (
                            SELECT w.id FROM ticket_whatsapp w
                            WHERE w.status = 'PENDING' AND w.next_try_at <= ? AND w.to_phone <> ''
                                AND w.attempts < ?
                                AND (w.claimed_until IS NULL OR w.claimed_until < clock_timestamp())
                                AND NOT EXISTS (SELECT 1 FROM ticket_whatsapp e WHERE e.to_phone = w.to_phone
                                    AND e.status IN ('PENDING', 'HELD') AND e.seq < w.seq)
                            ORDER BY w.next_try_at, w.seq LIMIT ? FOR UPDATE SKIP LOCKED)
                        UPDATE ticket_whatsapp t
                        SET claimed_until = clock_timestamp() + make_interval(secs => CAST(? AS double precision)),
                            attempts = t.attempts + 1
                        FROM due WHERE t.id = due.id AND t.status = 'PENDING'
                        RETURNING t.id, t.ticket_id, t.to_phone, t.kind, t.body, t.file_id, t.language,
                            t.ticket_label, t.attempts, t.created_at""",
                (rs, i) -> new Outgoing(rs.getObject("id", UUID.class), rs.getObject("ticket_id", UUID.class),
                        rs.getString("to_phone"), rs.getString("kind"), rs.getString("body"),
                        rs.getObject("file_id", UUID.class), rs.getString("language"), rs.getString("ticket_label"),
                        rs.getInt("attempts"), rs.getTimestamp("created_at").toInstant()),
                ts(now), maxAttempts, limit, claimFor.toMillis() / 1000.0);
    }

    /** Gives back claims not used (a round that stopped before sending them): due again at once. */
    public void releaseClaims(List<UUID> messageIds) {
        if (messageIds.isEmpty()) {
            return;
        }
        jdbc.update("UPDATE ticket_whatsapp SET claimed_until = NULL WHERE id = ANY (?) AND status = 'PENDING'",
                (java.sql.PreparedStatement ps) -> ps.setArray(1, ps.getConnection().createArrayOf("uuid",
                        messageIds.toArray())));
    }

    /** A message given up: which one, its ticket, and its kind (for the ticket's history). */
    public record GivenUp(UUID id, UUID ticketId, String kind) {
    }

    /**
     * Messages claimed {@code maxAttempts} times whose last claim ran out without an outcome (the sender kept stopping
     * mid-send) become FAILED with the error NO_OUTCOME, as one Meta kept refusing: the ticket shows it not delivered,
     * with Try again. Returns them.
     */
    public List<GivenUp> giveUpSends(int maxAttempts) {
        return jdbc.query("UPDATE ticket_whatsapp SET status = 'FAILED', claimed_until = NULL, error = 'NO_OUTCOME' "
                        + "WHERE status = 'PENDING' AND attempts >= ? "
                        + "AND (claimed_until IS NULL OR claimed_until < clock_timestamp()) RETURNING id, ticket_id, kind",
                (rs, i) -> new GivenUp(rs.getObject("id", UUID.class), rs.getObject("ticket_id", UUID.class),
                        rs.getString("kind")), maxAttempts);
    }

    /** Meta took it; its id comes back in the status callbacks. */
    public void markSent(UUID id, String providerMessageId, Instant now) {
        jdbc.update("UPDATE ticket_whatsapp SET status = 'SENT', provider_message_id = ?, sent_at = ?, "
                + "claimed_until = NULL, error = NULL WHERE id = ? AND status = 'PENDING'", providerMessageId, ts(now),
                id);
    }

    public void retryAt(UUID id, Instant next, String error) {
        jdbc.update("UPDATE ticket_whatsapp SET next_try_at = ?, claimed_until = NULL, error = ? WHERE id = ? "
                + "AND status = 'PENDING'", ts(next), cut(error), id);
    }

    /** Given up; returns whether it was still waiting (so the failure is noted on the ticket once). */
    public boolean markFailed(UUID id, String error) {
        return jdbc.update("UPDATE ticket_whatsapp SET status = 'FAILED', claimed_until = NULL, error = ? "
                + "WHERE id = ? AND status IN ('PENDING', 'SENT')", cut(error), id) == 1;
    }

    /** Nothing to send any more (the person's number is gone, an acknowledgement too late to make sense). */
    public void markCancelled(UUID id, String why) {
        jdbc.update("UPDATE ticket_whatsapp SET status = 'CANCELLED', claimed_until = NULL, error = ? WHERE id = ? "
                + "AND status = 'PENDING'", cut(why), id);
    }

    /**
     * Outside Meta's 24-hour window: this and everything after it for the number waits (HELD) until they write again.
     * Returns how many were held.
     */
    public int holdFrom(String toPhone, long fromSeq, Instant now) {
        return jdbc.update("UPDATE ticket_whatsapp SET status = 'HELD', claimed_until = NULL, held_at = ? "
                + "WHERE to_phone = ? AND status = 'PENDING' AND seq >= ?", ts(now), toPhone, fromSeq);
    }

    /**
     * The hold and its release for one number go one at a time (an advisory lock for the transaction): a message
     * arriving while the job is holding can't release before the hold is written and leave it held.
     */
    public void lockPhone(String toPhone) {
        jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(hashtextextended(?, 7304))) l",
                Long.class, "whatsapp-phone:" + toPhone);
    }

    /** What was HELD before then and never released: EXPIRED (they didn't write for days). Returns their tickets. */
    public List<UUID> expireHeld(Instant before) {
        return jdbc.queryForList("UPDATE ticket_whatsapp SET status = 'EXPIRED', error = 'HELD_TOO_LONG' "
                + "WHERE status = 'HELD' AND held_at < ? RETURNING ticket_id", UUID.class, ts(before));
    }

    /** The template's own id, kept on the message it went for (its statuses are then known, not unknown ids). */
    public void templateSent(UUID id, String providerMessageId) {
        jdbc.update("UPDATE ticket_whatsapp SET provider_message_id = ? WHERE id = ?", providerMessageId, id);
    }

    /** Whether this provider id is one of ours (a status for it can be applied once it is recorded). */
    public boolean knownProvider(String providerMessageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ticket_whatsapp WHERE "
                + "provider_message_id = ?)", Boolean.class, providerMessageId));
    }

    /**
     * The number is no longer where these messages may go (the account's phone changed, they opted out): what waits
     * for it (queued, held, or failed and waiting for Try again) is CANCELLED. Returns how many.
     */
    public int cancelFor(String toPhone, String why) {
        return jdbc.update("UPDATE ticket_whatsapp SET status = 'CANCELLED', claimed_until = NULL, error = ? "
                + "WHERE to_phone = ? AND status IN ('PENDING', 'HELD', 'FAILED')", cut(why), toPhone);
    }

    /** As cancelFor, for one message (the job found its number no longer where replies go). */
    public void cancel(UUID id, String why) {
        jdbc.update("UPDATE ticket_whatsapp SET status = 'CANCELLED', claimed_until = NULL, error = ? WHERE id = ? "
                + "AND status IN ('PENDING', 'HELD', 'FAILED')", cut(why), id);
    }

    /**
     * Meta said the 24-hour window had closed (131047) for a message it took: sent again once, as the template (the
     * job sees the window closed), its tries not reset. False when it was sent back once already.
     */
    public boolean requeueWindowClosed(UUID id, Instant now) {
        return jdbc.update("UPDATE ticket_whatsapp SET status = 'PENDING', window_requeues = window_requeues + 1, "
                + "next_try_at = ?, claimed_until = NULL, provider_message_id = NULL, error = 'META_131047' "
                + "WHERE id = ? AND window_requeues = 0 AND status = 'FAILED'", ts(now), id) == 1;
    }

    /** A queued message's number, when it is this ticket's (Try again checks it is still where replies go). */
    public Optional<String> phoneOf(UUID id, UUID ticketId) {
        return jdbc.queryForList("SELECT to_phone FROM ticket_whatsapp WHERE id = ? AND ticket_id = ?", String.class,
                id, ticketId).stream().findFirst();
    }

    // ---------- numbers that asked not to get WhatsApp messages ----------

    public boolean optedOut(String phone) {
        return phone != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM whatsapp_opt_outs WHERE phone = ?)", Boolean.class, phone));
    }

    /** Which of these numbers (WhatsApp's form) asked for no WhatsApp. */
    public java.util.List<String> optedOutAmong(java.util.Collection<String> phones) {
        if (phones.isEmpty()) {
            return java.util.List.of();
        }
        return jdbc.query("SELECT phone FROM whatsapp_opt_outs WHERE phone = ANY(?)", ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("varchar", phones.toArray()));
        }, (rs, i) -> rs.getString(1));
    }

    /** When this number (WhatsApp's form) asked for no WhatsApp, if it did. */
    public Optional<Instant> optedOutSince(String phone) {
        return jdbc.query("SELECT since FROM whatsapp_opt_outs WHERE phone = ?",
                (rs, i) -> rs.getTimestamp(1).toInstant(), phone).stream().findFirst();
    }

    /** @param by the support person who set it; null: they wrote STOP */
    public void optOut(String phone, UUID by, Instant now) {
        jdbc.update("INSERT INTO whatsapp_opt_outs (phone, since, set_by) VALUES (?, ?, ?) ON CONFLICT (phone) "
                + "DO NOTHING", phone, ts(now), by);
    }

    public void clearOptOut(String phone) {
        jdbc.update("DELETE FROM whatsapp_opt_outs WHERE phone = ?", phone);
    }

    // ---------- the number's link to the API ----------

    /** Meta reported the number disconnected (PARTNER_REMOVED, ACCOUNT_OFFBOARDED). */
    public void disconnected(String event, Instant at) {
        jdbc.update("UPDATE whatsapp_connection SET disconnected_at = ?, disconnect_event = ? WHERE id = 1", ts(at),
                cut(event));
    }

    /** Connected again (a message arrived, or PARTNER_ADDED). */
    public void connected() {
        jdbc.update("UPDATE whatsapp_connection SET disconnected_at = NULL, disconnect_event = NULL WHERE id = 1 "
                + "AND disconnected_at IS NOT NULL");
    }

    /** When Meta reported the number disconnected, and how; empty while connected. */
    public Optional<Disconnected> disconnection() {
        return jdbc.query("SELECT disconnected_at, disconnect_event FROM whatsapp_connection WHERE id = 1 "
                + "AND disconnected_at IS NOT NULL", (rs, i) -> new Disconnected(
                        rs.getTimestamp(1).toInstant(), rs.getString(2))).stream().findFirst();
    }

    public record Disconnected(Instant at, String event) {
    }

    /** The seq of a queued message. */
    public long seqOf(UUID id) {
        Long seq = jdbc.queryForObject("SELECT seq FROM ticket_whatsapp WHERE id = ?", Long.class, id);
        return seq == null ? 0 : seq;
    }

    /** They wrote again (the window is open): what was held for their number goes now, in order. */
    public int release(String toPhone, Instant now) {
        return jdbc.update("UPDATE ticket_whatsapp SET status = 'PENDING', next_try_at = ?, attempts = 0, "
                + "held_at = NULL, error = NULL WHERE to_phone = ? AND status = 'HELD'", ts(now), toPhone);
    }

    /** Whether anything is held for this number (a template asking them to write was sent). */
    public boolean hasHeld(String toPhone) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ticket_whatsapp WHERE to_phone = ? "
                + "AND status = 'HELD')", Boolean.class, toPhone));
    }

    /**
     * Meta's status callback for a message we sent: SENT, DELIVERED or READ only move forward; FAILED (with Meta's
     * error code) from any of them. Returns the message's ticket and kind when it was ours and changed.
     */
    public Optional<StatusChange> status(String providerMessageId, String status, String error) {
        String sql = switch (status) {
            case "FAILED" -> FAILED;
            case "READ" -> READ;
            case "DELIVERED" -> DELIVERED;
            default -> null;   // SENT: it is SENT already since Meta answered
        };
        if (sql == null) {
            return Optional.empty();
        }
        Object first = "FAILED".equals(status) ? cut(error) : status;
        return jdbc.query(sql, (rs, i) -> new StatusChange(rs.getObject("id", UUID.class),
                rs.getObject("ticket_id", UUID.class), rs.getString("kind"), rs.getInt("attempts")), first,
                providerMessageId).stream().findFirst();
    }

    private static final String RETURNING = " RETURNING id, ticket_id, kind, attempts";
    private static final String FAILED = "UPDATE ticket_whatsapp SET status = 'FAILED', error = ? WHERE "
            + "provider_message_id = ? AND status IN ('SENT', 'DELIVERED', 'READ')" + RETURNING;
    private static final String READ = "UPDATE ticket_whatsapp SET status = ?, error = NULL WHERE provider_message_id = ? "
            + "AND status IN ('SENT', 'DELIVERED')" + RETURNING;
    private static final String DELIVERED = "UPDATE ticket_whatsapp SET status = ?, error = NULL WHERE "
            + "provider_message_id = ? AND status = 'SENT'" + RETURNING;

    public record StatusChange(UUID id, UUID ticketId, String kind, int attempts) {
    }

    /** Whether we sent a message with this id through the API (an echo of it isn't the owner typing). */
    public boolean sentByUs(String providerMessageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ticket_whatsapp WHERE "
                + "provider_message_id = ?)", Boolean.class, providerMessageId));
    }

    /**
     * Support's "Try again" on a message not delivered (or expired): queued again now. False when it isn't this
     * ticket's, or not failed or expired.
     */
    public boolean retryFailed(UUID id, UUID ticketId, Instant now) {
        return jdbc.update("UPDATE ticket_whatsapp SET status = 'PENDING', attempts = 0, next_try_at = ?, error = NULL, "
                + "claimed_until = NULL, provider_message_id = NULL WHERE id = ? AND ticket_id = ? "
                + "AND status IN ('FAILED', 'EXPIRED') AND to_phone <> ''", ts(now), id, ticketId) == 1;
    }

    /** One WhatsApp message of a ticket, as the admin website shows it. */
    public record Delivery(UUID id, UUID messageId, String kind, UUID fileId, String status, String error,
                           Instant createdAt, Instant sentAt) {
    }

    /** A ticket's WhatsApp messages, oldest first (a few per ticket). */
    public List<Delivery> deliveries(UUID ticketId) {
        return jdbc.query("SELECT id, message_id, kind, file_id, status, error, created_at, sent_at FROM ticket_whatsapp "
                        + "WHERE ticket_id = ? ORDER BY seq",
                (rs, i) -> new Delivery(rs.getObject("id", UUID.class), rs.getObject("message_id", UUID.class),
                        rs.getString("kind"), rs.getObject("file_id", UUID.class), rs.getString("status"),
                        rs.getString("error"), rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("sent_at") == null ? null : rs.getTimestamp("sent_at").toInstant()),
                ticketId);
    }

    /** A ticket's WhatsApp messages by status. */
    public Map<String, Long> counts(UUID ticketId) {
        Map<String, Long> out = new HashMap<>();
        jdbc.query("SELECT status, count(*) FROM ticket_whatsapp WHERE ticket_id = ? GROUP BY status",
                rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                }, ticketId);
        return out;
    }

    /** Whether a "Got it" (or a reopen's) went to this ticket since then: never two inside one 24-hour window. */
    public boolean ackSentSince(UUID ticketId, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ticket_whatsapp WHERE ticket_id = ? "
                + "AND kind = 'ACK' AND created_at >= ?)", Boolean.class, ticketId, ts(since)));
    }

    /**
     * Acknowledgements queued since then, all tickets (a cap against floods). Takes the budget's advisory lock for the
     * transaction first, so two at once can't both read N-1 and queue the Nth and the N+1th: call it inside the
     * transaction that queues the acknowledgement, after the ticket's lock. On the inbound WhatsApp path the number's
     * hold lock (lockPhone) comes after it; that lock's other holder (the send job's hold) takes nothing else.
     */
    public long acksSince(Instant since) {
        jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(hashtextextended('wa-ack-budget', 0))) l",
                Long.class);
        Long n = jdbc.queryForObject("SELECT count(*) FROM ticket_whatsapp WHERE kind = 'ACK' AND created_at >= ?",
                Long.class, ts(since));
        return n == null ? 0 : n;
    }

    /**
     * The same count without the budget's lock: for a check that queues no acknowledgement (a plain add's copy), so
     * it never waits behind acknowledgements being counted and queued.
     */
    public long acksSinceUnlocked(Instant since) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ticket_whatsapp WHERE kind = 'ACK' AND created_at >= ?",
                Long.class, ts(since));
        return n == null ? 0 : n;
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static String cut(String s) {
        return s == null || s.length() <= 100 ? s : s.substring(0, 100);
    }
}
