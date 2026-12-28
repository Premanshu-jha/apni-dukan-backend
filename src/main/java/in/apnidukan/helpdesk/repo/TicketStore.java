package in.apnidukan.helpdesk.repo;

import in.apnidukan.helpdesk.domain.SupportTopic;
import in.apnidukan.helpdesk.domain.TellMeWords;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.domain.TicketEvent;
import in.apnidukan.helpdesk.domain.TicketMessage;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.domain.TicketStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The support tickets' tables (V46): tickets, their messages and events, and the emails waiting to be sent. */
@Repository
public class TicketStore {

    private static final String COLUMNS = "id, number, source, status, subject, requester_id, requester_email, "
            + "requester_name, assignee_id, created_at, last_message_at, resolved_at, version, sender_verified, "
            + "requester_phone, not_acknowledged, phone_confirmed, reopened_at, pro, callback_at, callback_done_at, "
            + "callback_due_at, topic, tell_me";
    private static final RowMapper<Ticket> TICKET = (rs, i) -> new Ticket(rs.getObject("id", UUID.class),
            rs.getLong("number"), source(rs.getString("source")),
            TicketStatus.valueOf(rs.getString("status")), rs.getString("subject"),
            rs.getObject("requester_id", UUID.class), rs.getString("requester_email"),
            rs.getString("requester_name"), rs.getObject("assignee_id", UUID.class),
            rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("last_message_at").toInstant(),
            rs.getTimestamp("resolved_at") == null ? null : rs.getTimestamp("resolved_at").toInstant(),
            rs.getLong("version"), rs.getBoolean("sender_verified"), rs.getString("requester_phone"),
            rs.getBoolean("not_acknowledged"), rs.getBoolean("phone_confirmed"),
            rs.getTimestamp("reopened_at") == null ? null : rs.getTimestamp("reopened_at").toInstant(),
            rs.getBoolean("pro"), rs.getTimestamp("callback_at") == null ? null : rs.getTimestamp("callback_at").toInstant(),
            rs.getTimestamp("callback_done_at") == null ? null : rs.getTimestamp("callback_done_at").toInstant(),
            rs.getTimestamp("callback_due_at") == null ? null : rs.getTimestamp("callback_due_at").toInstant(),
            topic(rs.getString("topic")), rs.getBoolean("tell_me"));
    /** As Ticket.noDay: "Tell me when one opens", answered: never due soon nor late. */
    private static final String HAS_A_DAY = "NOT (tell_me AND status = 'WAITING')";

    private static SupportTopic topic(String saved) {
        return saved == null ? null : SupportTopic.valueOf(saved);
    }

    private static final Logger log = LoggerFactory.getLogger(TicketStore.class);
    /** The unknown sources already warned about (once each, not on every row read). */
    private static final Set<String> UNKNOWN_SOURCES = ConcurrentHashMap.newKeySet();

    private final JdbcTemplate jdbc;

    /**
     * A ticket's source as saved. One this version doesn't know (a newer version saved it, e.g. EMAIL_MANUAL, and was
     * rolled back) reads as EMAIL, with a WARN, so the ticket still opens and lists instead of failing with a 500:
     * every such source so far is a kind of email, and EMAIL is handled everywhere.
     */
    static TicketSource source(String saved) {
        if (saved != null) {
            for (TicketSource s : TicketSource.values()) {
                if (s.name().equals(saved)) {
                    return s;
                }
            }
        }
        if (UNKNOWN_SOURCES.add(String.valueOf(saved))) {
            // The value itself isn't logged (it comes from the database: never written into a log line as it is)
            log.warn("A ticket has a source this version doesn't know (a newer version saved it, then a rollback?): "
                    + "read as EMAIL");
        }
        return TicketSource.EMAIL;
    }

    public TicketStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Tags the ticket as from a Pro salon (priority support), and returns it so. */
    public Ticket tagPro(Ticket t) {
        jdbc.update("UPDATE tickets SET pro = true WHERE id = ?", t.id());
        return t.withPro();
    }

    /** Saves a new OPEN ticket and returns it with its number. */
    public Ticket insert(TicketSource source, String subject, UUID requesterId, String requesterEmail,
                         String requesterName, UUID assigneeId, boolean senderVerified, Instant now) {
        return insert(source, subject, requesterId, requesterEmail, requesterName, null, assigneeId, senderVerified,
                now);
    }

    /** As above, with the WhatsApp number it came from (null for none). */
    public Ticket insert(TicketSource source, String subject, UUID requesterId, String requesterEmail,
                         String requesterName, String requesterPhone, UUID assigneeId, boolean senderVerified,
                         Instant now) {
        UUID id = UUID.randomUUID();
        return jdbc.queryForObject("INSERT INTO tickets (id, source, status, subject, requester_id, requester_email, "
                        + "requester_name, requester_phone, assignee_id, sender_verified, created_at, updated_at, "
                        + "last_message_at) VALUES (?, ?, 'OPEN', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING " + COLUMNS,
                TICKET, id, source.name(), subject, requesterId, requesterEmail, requesterName, requesterPhone,
                assigneeId, senderVerified, ts(now), ts(now), ts(now));
    }

    /**
     * Saves a ticket support made by hand ("New ticket by hand": EMAIL_MANUAL) under the admin website's
     * request id; empty when a ticket with that request id is saved already (the same form sent twice).
     * @param requesterPhone the phone number they gave, as a wa_id (91 and the 10 digits), or null
     * @param phoneConfirmed support confirmed that phone is the sender's own
     * @param requestHash    the fingerprint of what the form sent (the same id with other fields: refused)
     * @param arrivedAt      when the email arrived: the ticket's created_at (its 24 hours and its days to resolve count from it)
     */
    public Optional<Ticket> insertFromEmail(String subject, UUID requesterId, String requesterEmail,
                                            String requesterName, String requesterPhone, boolean phoneConfirmed,
                                            UUID assigneeId, UUID requestId, String requestHash, Instant arrivedAt,
                                            Instant now) {
        return jdbc.query("INSERT INTO tickets (id, source, status, subject, requester_id, requester_email, "
                        + "requester_name, requester_phone, phone_confirmed, assignee_id, sender_verified, request_id, "
                        + "request_hash, created_at, updated_at, last_message_at) VALUES (?, 'EMAIL_MANUAL', 'OPEN', ?, "
                        + "?, ?, ?, ?, ?, ?, true, ?, ?, ?, ?, ?) ON CONFLICT (request_id) WHERE request_id IS NOT NULL "
                        + "DO NOTHING RETURNING " + COLUMNS, TICKET, UUID.randomUUID(), subject, requesterId,
                requesterEmail, requesterName, requesterPhone, phoneConfirmed, assigneeId, requestId, requestHash,
                ts(arrivedAt), ts(now), ts(arrivedAt)).stream().findFirst();
    }

    /** The fingerprint of the form that made this ticket (null for one made before fingerprints, or by no form). */
    public Optional<String> requestHash(UUID ticketId) {
        return jdbc.query("SELECT request_hash FROM tickets WHERE id = ?", (rs, i) -> rs.getString(1), ticketId)
                .stream().filter(java.util.Objects::nonNull).findFirst();
    }

    /** The ticket made by this "New ticket by hand" form (its request id), if any. */
    public Optional<Ticket> findByRequest(UUID requestId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE request_id = ?", TICKET, requestId).stream()
                .findFirst();
    }

    public Optional<Ticket> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE id = ?", TICKET, id).stream().findFirst();
    }

    /** The ticket, its row locked until the transaction ends. */
    public Optional<Ticket> lock(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE id = ? FOR UPDATE", TICKET, id).stream()
                .findFirst();
    }

    /** By its number (CLZ-1042 → 1042), not locked. */
    public Optional<Ticket> findByNumber(long number) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE number = ?", TICKET, number).stream().findFirst();
    }

    /** By its number (CLZ-1042 → 1042), its row locked until the transaction ends. */
    public Optional<Ticket> lockByNumber(long number) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE number = ? FOR UPDATE", TICKET, number).stream()
                .findFirst();
    }

    /** Sets what changed and bumps the version. */
    public void update(UUID id, TicketStatus status, UUID assigneeId, Instant lastMessageAt, Instant resolvedAt,
                       Instant now) {
        jdbc.update("UPDATE tickets SET status = ?, assignee_id = ?, last_message_at = ?, resolved_at = ?, "
                        + "updated_at = ?, version = version + 1 WHERE id = ?", status.name(), assigneeId,
                ts(lastMessageAt), ts(resolvedAt), ts(now), id);
        if (status == TicketStatus.RESOLVED && Boolean.TRUE.equals(jdbc.queryForObject("SELECT tell_me FROM tickets WHERE id = ?",
                Boolean.class, id))) {
            erasePlaces(List.of(id));   // told: we need it no more
        }
    }

    /**
     * Adds a message; returns its seq, or empty when an email with this Message-ID was saved already (the same
     * email delivered twice).
     */
    public Optional<Long> addMessage(UUID ticketId, String direction, UUID authorId, String body, int attachments,
                                     String emailMessageId, boolean senderVerified, Instant now) {
        return addMessage(ticketId, direction, authorId, body, attachments, emailMessageId, senderVerified, null, now);
    }

    /** As above, with the app screen it was written from ({@code about}: a key, or null). */
    public Optional<Long> addMessage(UUID ticketId, String direction, UUID authorId, String body, int attachments,
                                     String emailMessageId, boolean senderVerified, String about, Instant now) {
        return jdbc.query("INSERT INTO ticket_messages (id, ticket_id, direction, author_id, body, attachments, "
                        + "email_message_id, sender_verified, about, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (email_message_id) DO NOTHING RETURNING seq", (rs, i) -> rs.getLong(1),
                UUID.randomUUID(), ticketId, direction, authorId, body, attachments, emailMessageId, senderVerified,
                about, ts(now)).stream().findFirst();
    }

    /** A ticket made from another (a message moved): replies reach them the same way (a phone support confirmed). */
    public void copyRouting(UUID toTicketId, UUID fromTicketId) {
        jdbc.update("UPDATE tickets n SET phone_confirmed = o.phone_confirmed FROM tickets o WHERE n.id = ? "
                + "AND o.id = ?", toTicketId, fromTicketId);
    }

    /** Opened again after a resolve (by the person writing, or by support): its "Due by" counts from now. */
    public void reopened(UUID id, Instant now) {
        jdbc.update("UPDATE tickets SET reopened_at = ? WHERE id = ?", ts(now), id);
    }

    /**
     * How many times the person opened this ticket again since then (ticket_events REOPENED with no actor: their own
     * message; support's "Open again" has the support person as actor and doesn't count), via ix_ticket_events_ticket.
     */
    public long reopensSince(UUID ticketId, Instant since) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ticket_events WHERE ticket_id = ? AND event = 'REOPENED' "
                + "AND actor_id IS NULL AND at >= ?", Long.class, ticketId, ts(since));
        return n == null ? 0 : n;
    }

    /** When this event last happened on the ticket before then (null: never); {@code personOnly}: with no actor. */
    public Instant lastEventBefore(UUID ticketId, String event, boolean personOnly, Instant before) {
        return jdbc.query("SELECT max(at) FROM ticket_events WHERE ticket_id = ? AND event = ? AND at < ? "
                        + "AND (NOT ? OR actor_id IS NULL)",
                (rs, i) -> rs.getTimestamp(1) == null ? null : rs.getTimestamp(1).toInstant(), ticketId, event,
                ts(before), personOnly).stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** Whether this event happened on the ticket since then. */
    public boolean eventSince(UUID ticketId, String event, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ticket_events WHERE ticket_id = ? "
                + "AND event = ? AND at >= ?)", Boolean.class, ticketId, event, ts(since)));
    }

    /** A ticket some of this one's messages were moved to (MOVED_OUT): its id, number and when. */
    public record MovedOut(UUID ticketId, String number, Instant at) {
    }

    /**
     * Where this ticket's messages were moved (MOVED_OUT events), oldest first: only tickets of the same person. By
     * the event's ref_ticket_id (V116); an older event by the number its words name.
     */
    public List<MovedOut> movedOut(UUID ticketId, UUID requesterId) {
        return jdbc.query("SELECT t.id, t.number, e.at FROM ticket_events e JOIN tickets t ON (CASE WHEN "
                        + "e.ref_ticket_id IS NOT NULL THEN t.id = e.ref_ticket_id ELSE t.number = "
                        + "CAST(substring(e.detail FROM 'CLZ-([0-9]+)') AS bigint) END) AND t.requester_id = ? "
                        + "WHERE e.ticket_id = ? AND e.event = 'MOVED_OUT' ORDER BY e.id",
                (rs, i) -> new MovedOut(rs.getObject(1, UUID.class), Ticket.label(rs.getLong(2)),
                        rs.getTimestamp(3).toInstant()), requesterId, ticketId);
    }

    /**
     * A ticket put back as it was before the message that opened it again was moved away: resolved again (with when
     * it was resolved), its "Due by" from the reopen before that (null: from when it came in); bumps the version.
     */
    public void backToResolved(UUID id, Instant resolvedAt, Instant reopenedAt, Instant lastMessageAt, Instant now) {
        jdbc.update("UPDATE tickets SET status = 'RESOLVED', resolved_at = ?, reopened_at = ?, last_message_at = ?, "
                        + "updated_at = ?, version = version + 1 WHERE id = ?", ts(resolvedAt), ts(reopenedAt),
                ts(lastMessageAt), ts(now), id);
    }

    /**
     * What the admin list shows under a ticket: its newest message's words and whether the person wrote after support
     * last opened it. One statement for the whole page, each row read backwards through ix_ticket_messages_ticket.
     * @param body   the newest message (from either side; a NOTE too), cut to {@code max} characters; null for none
     * @param unread the person's newest message is newer than what support last opened (never opened: any message)
     */
    public record Preview(String body, String direction, boolean unread, UUID authorId) {
    }

    public Map<UUID, Preview> previews(Collection<UUID> ticketIds, int max) {
        if (ticketIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Preview> out = new java.util.HashMap<>();
        jdbc.query("SELECT t.id, (SELECT left(m.body, ?) FROM ticket_messages m WHERE m.ticket_id = t.id "
                        + "ORDER BY m.seq DESC LIMIT 1) AS body, (SELECT m.direction FROM ticket_messages m "
                        + "WHERE m.ticket_id = t.id ORDER BY m.seq DESC LIMIT 1) AS direction, (SELECT m.author_id "
                        + "FROM ticket_messages m WHERE m.ticket_id = t.id ORDER BY m.seq DESC LIMIT 1) AS author_id, "
                        + "(SELECT max(m.seq) "
                        + "FROM ticket_messages m WHERE m.ticket_id = t.id AND m.direction = 'IN') AS last_in, "
                        + "t.support_seen_seq FROM tickets t WHERE t.id = ANY (CAST(? AS uuid[]))", rs -> {
                    long lastIn = rs.getLong("last_in");
                    boolean anyIn = !rs.wasNull();
                    long seen = rs.getLong("support_seen_seq");
                    boolean neverSeen = rs.wasNull();
                    out.put(rs.getObject("id", UUID.class), new Preview(rs.getString("body"),
                            rs.getString("direction"), anyIn && (neverSeen || lastIn > seen),
                            rs.getObject("author_id", UUID.class)));
                }, max, ticketIds.stream().map(UUID::toString)
                        .collect(java.util.stream.Collectors.joining(",", "{", "}")));   // a Postgres array literal
        return out;
    }

    /** This support person opened the ticket with everything up to {@code seq} on screen (never moves backwards). */
    public void seenBySupport(UUID ticketId, long seq, UUID by) {
        jdbc.update("UPDATE tickets SET support_seen_seq = ?, support_seen_by = ? WHERE id = ? AND (support_seen_seq IS NULL "
                + "OR support_seen_seq < ? OR (support_seen_seq = ? AND support_seen_by IS DISTINCT FROM ?))",
                seq, by, ticketId, seq, seq, by);
    }

    /** The person's open (not resolved) tickets, newest first: all of them up to {@code limit} (the apps' picker). */
    public List<Mine> openOfRequester(UUID requesterId, int limit) {
        return jdbc.query("SELECT " + COLUMNS + ", (SELECT m.created_at FROM ticket_messages m WHERE m.ticket_id = "
                + "tickets.id AND m.direction = 'OUT' ORDER BY m.seq DESC LIMIT 1) AS last_reply_at FROM tickets "
                + "WHERE requester_id = ? AND status <> 'RESOLVED' ORDER BY created_at DESC, id LIMIT ?",
                (rs, i) -> new Mine(TICKET.mapRow(rs, i), rs.getTimestamp("last_reply_at") == null ? null
                        : rs.getTimestamp("last_reply_at").toInstant()), requesterId, limit);
    }

    /**
     * Moves the person's own messages numbered {@code fromSeq} to {@code toSeq} (and their files) to another ticket, in one
     * statement however many. Each seq stays, so both conversations keep their order.
     * @param requesterId whose messages; null (a ticket with no account): those whose sender was proven
     * @return when each of them was written
     */
    public List<Instant> moveMessages(UUID fromTicketId, UUID toTicketId, UUID requesterId, long fromSeq, long toSeq) {
        List<Instant> moved = jdbc.query("UPDATE ticket_messages SET ticket_id = ? WHERE ticket_id = ? AND seq BETWEEN ? "
                        + "AND ? AND direction = 'IN' AND CASE WHEN CAST(? AS uuid) IS NULL THEN sender_verified "
                        + "ELSE author_id = CAST(? AS uuid) END RETURNING created_at",
                (rs, i) -> rs.getTimestamp(1).toInstant(), toTicketId, fromTicketId, fromSeq, toSeq, requesterId,
                requesterId);
        jdbc.update("UPDATE ticket_message_files f SET ticket_id = ? FROM ticket_messages m WHERE f.ticket_id = ? "
                + "AND m.id = f.message_id AND m.ticket_id = ?", toTicketId, fromTicketId, toTicketId);
        return moved;
    }

    /** A ticket's dates set from its messages: created at {@code createdAt}, last activity its newest message. */
    public void datesFromMessages(UUID ticketId, Instant createdAt, Instant now) {
        jdbc.update("UPDATE tickets SET created_at = coalesce(?, created_at), last_message_at = coalesce((SELECT "
                + "max(created_at) FROM ticket_messages WHERE ticket_id = ?), last_message_at), updated_at = ?, "
                + "version = version + 1 WHERE id = ?", ts(createdAt), ticketId, ts(now), ticketId);
    }

    /**
     * Adds a message that came by WhatsApp (IN) or was typed in the WhatsApp Business app (OUT, an echo); returns its
     * seq, or empty when a message with this WhatsApp id was saved already (Meta delivered it twice).
     */
    public Optional<Long> addWhatsAppMessage(UUID ticketId, String direction, UUID authorId, String body,
                                             String whatsappId, Instant now) {
        return jdbc.query("INSERT INTO ticket_messages (id, ticket_id, direction, author_id, body, attachments, "
                        + "whatsapp_id, sender_verified, created_at) VALUES (?, ?, ?, ?, ?, 0, ?, true, ?) "
                        + "ON CONFLICT (whatsapp_id) DO NOTHING RETURNING seq", (rs, i) -> rs.getLong(1),
                UUID.randomUUID(), ticketId, direction, authorId, body, whatsappId, ts(now)).stream().findFirst();
    }

    /** Whether a message with this WhatsApp id (IN or an echo) is on a ticket already. */
    public boolean hasWhatsApp(String whatsappId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ticket_messages WHERE whatsapp_id = ?)", Boolean.class, whatsappId));
    }

    /**
     * They wrote on this ticket from WhatsApp: replies go to that number from now on, and Meta's 24-hour window runs
     * from {@code at} (never moved back by an older message handled late).
     */
    public void whatsAppIn(UUID ticketId, String phone, Instant at) {
        jdbc.update("UPDATE tickets SET requester_phone = ?, whatsapp_last_in_at = GREATEST(whatsapp_last_in_at, ?) "
                + "WHERE id = ?", phone, ts(at), ticketId);
    }

    /** The newest WhatsApp message from this number on any ticket (Meta's window is per number); null when none. */
    public Instant lastWhatsAppIn(String phone) {
        Timestamp at = jdbc.queryForObject("SELECT max(whatsapp_last_in_at) FROM tickets WHERE requester_phone = ?",
                Timestamp.class, phone);
        return at == null ? null : at.toInstant();
    }

    /** Whether the person's newest message on this ticket came by WhatsApp (then our replies go there too). */
    public boolean lastIncomingByWhatsApp(UUID ticketId) {
        return jdbc.query("SELECT whatsapp_id IS NOT NULL FROM ticket_messages WHERE ticket_id = ? AND direction = 'IN' "
                + "ORDER BY seq DESC LIMIT 1", (rs, i) -> rs.getBoolean(1), ticketId).stream().findFirst()
                .orElse(false);
    }

    /**
     * The sender's WhatsApp ticket to add to, its row locked: one that came by WhatsApp from this number (an account's
     * matched by this number, or the number's guest ticket), still open or waiting, or resolved after
     * {@code resolvedAfter} (they write again soon after: it opens again); open ones first, newest activity first.
     * Also a ticket support made by hand with this number confirmed as the person's own (EMAIL_MANUAL with
     * phone_confirmed: its replies go to this number on WhatsApp, so the person's answer belongs on it). Never an app
     * or emailed ticket, nor one made by hand with a number nobody confirmed (that one is joined only by its CLZ number
     * in the message): a number only proves it is this phone, so it never takes over those.
     */
    public Optional<Ticket> lockActiveOf(UUID requesterId, String phone, Instant resolvedAfter) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE source IN ('WHATSAPP', 'EMAIL_MANUAL') "
                + "AND (source = 'WHATSAPP' OR phone_confirmed) AND requester_phone = ? "
                + "AND requester_id IS NOT DISTINCT FROM ? AND (status <> 'RESOLVED' OR resolved_at > ?) "
                + "ORDER BY (status = 'RESOLVED'), last_message_at DESC, id LIMIT 1 FOR UPDATE", TICKET, phone,
                requesterId, ts(resolvedAfter)).stream().findFirst();
    }

    /** As {@link #lockActiveOf}, resolved ones at any time too (the newest activity first, open ones first). */
    public Optional<Ticket> lockLatestOfPhone(UUID requesterId, String phone) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE source IN ('WHATSAPP', 'EMAIL_MANUAL') "
                + "AND (source = 'WHATSAPP' OR phone_confirmed) AND requester_phone = ? "
                + "AND requester_id IS NOT DISTINCT FROM ? ORDER BY (status = 'RESOLVED'), last_message_at DESC, id "
                + "LIMIT 1 FOR UPDATE", TICKET, phone, requesterId).stream().findFirst();
    }

    /**
     * Where a message the owner typed in the WhatsApp Business app belongs, its row locked: a ticket that came by
     * WhatsApp from this number (or was made by hand with it confirmed as theirs), still open or waiting, or resolved after
     * {@code resolvedAfter}; open ones first.
     */
    public Optional<Ticket> lockEchoTarget(String phone, Instant resolvedAfter) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE source IN ('WHATSAPP', 'EMAIL_MANUAL') "
                + "AND (source = 'WHATSAPP' OR phone_confirmed) AND requester_phone = ? "
                + "AND (status <> 'RESOLVED' OR resolved_at > ?) ORDER BY (status = 'RESOLVED'), last_message_at "
                + "DESC, id LIMIT 1 FOR UPDATE", TICKET, phone, ts(resolvedAfter)).stream().findFirst();
    }

    /** The "we've got it" didn't happen (skipped in a flood, cancelled, not delivered): shown to support. */
    public void notAcknowledged(UUID ticketId) {
        jdbc.update("UPDATE tickets SET not_acknowledged = true WHERE id = ? AND NOT not_acknowledged", ticketId);
    }

    /** Support answered them (a ticket made by hand, which got no automatic "we've got it"): no longer shown. */
    public void acknowledged(UUID ticketId) {
        jdbc.update("UPDATE tickets SET not_acknowledged = false WHERE id = ? AND not_acknowledged", ticketId);
    }

    /** WhatsApp messages from this number saved since then, all its tickets (a limit against a flood from one). */
    public long whatsAppFromSince(String phone, Instant since) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ticket_messages m JOIN tickets t ON t.id = m.ticket_id "
                + "WHERE t.requester_phone = ? AND m.direction = 'IN' AND m.whatsapp_id IS NOT NULL "
                + "AND m.created_at >= ?", Long.class, phone, ts(since));
        return n == null ? 0 : n;
    }

    /** A file a message carries (as the files module described it when it was sent). */
    public record MessageFile(UUID fileId, UUID messageId, int position, String contentType, long sizeBytes,
                              String name, Instant removedAt, Integer durationSeconds) {
    }

    /** Whether this file is on a message already (each file goes with one message only). */
    public boolean fileSent(UUID fileId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ticket_message_files WHERE file_id = ?)", Boolean.class, fileId));
    }

    /** The message a file was sent with (and its ticket), if it was sent. */
    public Optional<SentWith> sentWith(UUID fileId) {
        return jdbc.query("SELECT message_id, ticket_id FROM ticket_message_files WHERE file_id = ?",
                (rs, i) -> new SentWith(rs.getObject("message_id", UUID.class), rs.getObject("ticket_id", UUID.class)),
                fileId).stream().findFirst();
    }

    public record SentWith(UUID messageId, UUID ticketId) {
    }

    /**
     * False when the file is on a message already: sent with another message at the same moment (each file goes
     * with one message only).
     */
    public boolean addFile(UUID fileId, UUID messageId, UUID ticketId, int position, String contentType,
                           long sizeBytes, String name) {
        return addFile(fileId, messageId, ticketId, position, contentType, sizeBytes, name, null);
    }

    /** @param sha256 of an emailed file as it came (null for the app's): the same one again is kept once */
    public boolean addFile(UUID fileId, UUID messageId, UUID ticketId, int position, String contentType,
                           long sizeBytes, String name, String sha256) {
        return addFile(fileId, messageId, ticketId, position, contentType, sizeBytes, name, sha256, null);
    }

    /** @param durationSeconds how long a voice message plays; null for any other file */
    public boolean addFile(UUID fileId, UUID messageId, UUID ticketId, int position, String contentType,
                           long sizeBytes, String name, String sha256, Integer durationSeconds) {
        return jdbc.update("INSERT INTO ticket_message_files (file_id, message_id, ticket_id, position, content_type, "
                + "size_bytes, name, sha256, duration_seconds) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (file_id) DO NOTHING", fileId, messageId, ticketId, position, contentType, sizeBytes,
                name, sha256, durationSeconds) == 1;
    }

    /** The fingerprints of the emailed files a ticket has (removed ones too: sent again, it isn't kept again). */
    public List<String> fileFingerprints(UUID ticketId) {
        return jdbc.queryForList("SELECT sha256 FROM ticket_message_files WHERE ticket_id = ? AND sha256 IS NOT NULL",
                String.class, ticketId);
    }

    /** The files of a ticket's messages, by message, in order (removed ones too: "removed" shows in their place). */
    public Map<UUID, List<MessageFile>> files(UUID ticketId) {
        return byMessage(jdbc.query(FILES + "ticket_id = ? ORDER BY message_id, position", FILE, ticketId));
    }

    /** As files, of these messages only (a page of a conversation over several tickets). */
    public Map<UUID, List<MessageFile>> filesOf(Collection<UUID> messageIds) {
        return messageIds.isEmpty() ? Map.of() : byMessage(jdbc.query(FILES + "message_id = ANY (CAST(? AS uuid[])) "
                + "ORDER BY message_id, position", FILE,
                "{" + String.join(",", messageIds.stream().map(UUID::toString).toList()) + "}"));
    }

    private static final String FILES = "SELECT file_id, message_id, position, content_type, size_bytes, name, "
            + "removed_at, duration_seconds FROM ticket_message_files WHERE ";
    private static final RowMapper<MessageFile> FILE = (rs, i) -> {
        Timestamp removed = rs.getTimestamp("removed_at");
        return new MessageFile(rs.getObject("file_id", UUID.class), rs.getObject("message_id", UUID.class),
                rs.getInt("position"), rs.getString("content_type"), rs.getLong("size_bytes"), rs.getString("name"),
                removed == null ? null : removed.toInstant(), rs.getObject("duration_seconds", Integer.class));
    };

    private static Map<UUID, List<MessageFile>> byMessage(List<MessageFile> files) {
        Map<UUID, List<MessageFile>> out = new HashMap<>();
        files.forEach(f -> out.computeIfAbsent(f.messageId(), k -> new ArrayList<>()).add(f));
        return out;
    }

    /**
     * Files still kept on tickets resolved before {@code before}, or never resolved and last written on before it (6
     * months after either, they go: a ticket nobody closes never keeps files for ever). Their tickets stay locked until
     * the caller's transaction ends, so one written on at this moment either waits (its files go: it was 6 months
     * quiet) or is skipped (no longer due by the next look).
     */
    public List<UUID> filesExpired(Instant before, int max) {
        // Two reads, each led by its own index on tickets (an OR would read every kept file each hour)
        java.util.Set<UUID> out = new java.util.LinkedHashSet<>(jdbc.queryForList("SELECT f.file_id FROM tickets t "
                + "JOIN ticket_message_files f ON f.ticket_id = t.id AND f.removed_at IS NULL "
                + "WHERE t.status = 'RESOLVED' AND t.resolved_at < ? LIMIT ? FOR UPDATE OF t SKIP LOCKED",
                UUID.class, ts(before), max));
        if (out.size() < max) {
            out.addAll(jdbc.queryForList("SELECT f.file_id FROM tickets t "
                    + "JOIN ticket_message_files f ON f.ticket_id = t.id AND f.removed_at IS NULL "
                    + "WHERE t.status IN ('OPEN', 'WAITING') AND t.last_message_at < ? LIMIT ? "
                    + "FOR UPDATE OF t SKIP LOCKED", UUID.class, ts(before), max - out.size()));
        }
        if (out.size() < max) {
            // "Tell me when one opens", told or ended: what she sent with it goes at once, as her words did (ix_tickets_tell_me)
            out.addAll(jdbc.queryForList("SELECT f.file_id FROM tickets t JOIN ticket_message_files f ON f.ticket_id = t.id AND f.removed_at IS NULL "
                    + "JOIN ticket_messages m ON m.id = f.message_id AND m.direction = 'IN' WHERE t.tell_me AND t.status = 'RESOLVED' LIMIT ? "
                    + "FOR UPDATE OF t SKIP LOCKED", UUID.class, max - out.size()));
        }
        return new ArrayList<>(out);
    }

    /** Files still kept that this person sent (their account is being deleted). */
    public List<UUID> filesSentBy(UUID userId) {
        return jdbc.queryForList("SELECT f.file_id FROM ticket_message_files f JOIN ticket_messages m "
                + "ON m.id = f.message_id WHERE f.removed_at IS NULL AND m.author_id = ?", UUID.class, userId);
    }

    public void fileRemoved(UUID fileId, Instant now) {
        jdbc.update("UPDATE ticket_message_files SET removed_at = ? WHERE file_id = ? AND removed_at IS NULL",
                ts(now), fileId);
    }

    /** Whether an email with this Message-ID was saved already. */
    public boolean hasEmail(String emailMessageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ticket_messages WHERE email_message_id = ?)", Boolean.class,
                emailMessageId));
    }

    /** When support last replied on the ticket (its newest OUT message); null when never. */
    public Instant lastReplyAt(UUID ticketId) {
        Timestamp at = jdbc.queryForObject("SELECT max(created_at) FROM ticket_messages WHERE ticket_id = ? "
                + "AND direction = 'OUT'", Timestamp.class, ticketId);
        return at == null ? null : at.toInstant();
    }

    private static final String ONE_TICKETS = "SELECT id, seq, direction, author_id, body, attachments, sender_verified, "
            + "created_at, whatsapp_id IS NOT NULL AS whatsapp, about, about_app, topic, booking_id "
            + "FROM ticket_messages WHERE ticket_id = ? ";

    /** The newest {@code limit} messages before {@code seq}, oldest first (by ix_ticket_messages_ticket). */
    public List<TicketMessage> messagesBefore(UUID ticketId, long seq, int limit) {
        List<TicketMessage> newestFirst = new ArrayList<>(jdbc.query(ONE_TICKETS
                + "AND seq < ? ORDER BY seq DESC LIMIT ?", MESSAGE, ticketId, seq, limit));
        java.util.Collections.reverse(newestFirst);
        return newestFirst;
    }

    /** One message of the ticket. */
    public Optional<TicketMessage> message(UUID ticketId, long seq) {
        return jdbc.query(ONE_TICKETS + "AND seq = ?", MESSAGE, ticketId, seq).stream().findFirst();
    }

    /** The message the ticket began with (the person's first). */
    public Optional<TicketMessage> firstIncoming(UUID ticketId) {
        return jdbc.query(ONE_TICKETS + "AND direction = 'IN' ORDER BY seq LIMIT 1", MESSAGE, ticketId).stream()
                .findFirst();
    }

    /** The person's newest message. */
    public Optional<TicketMessage> lastIncoming(UUID ticketId) {
        return jdbc.query(ONE_TICKETS + "AND direction = 'IN' ORDER BY seq DESC LIMIT 1", MESSAGE, ticketId).stream()
                .findFirst();
    }

    /** Whether these words came in (or were noted) on this ticket after {@code since}. */
    public boolean saidSince(UUID ticketId, String body, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ticket_messages WHERE ticket_id = ? "
                + "AND direction IN ('IN', 'NOTE') AND created_at > ? AND body = ?)", Boolean.class, ticketId, ts(since),
                body));
    }

    private static final RowMapper<TicketMessage> MESSAGE = (rs, i) -> new TicketMessage(
            rs.getObject("id", UUID.class), rs.getLong("seq"), rs.getString("direction"),
            rs.getObject("author_id", UUID.class), rs.getString("body"), rs.getInt("attachments"),
            rs.getBoolean("sender_verified"), rs.getTimestamp("created_at").toInstant(), rs.getBoolean("whatsapp"),
            rs.getString("about"), rs.getString("about_app"), topic(rs.getString("topic")),
            rs.getObject("booking_id", UUID.class));

    /** The seq of the person's latest message (0 when none). */
    public long lastIncomingSeq(UUID ticketId) {
        Long seq = jdbc.queryForObject("SELECT max(seq) FROM ticket_messages WHERE ticket_id = ? AND direction = 'IN'",
                Long.class, ticketId);
        return seq == null ? 0 : seq;
    }

    public void addEvent(UUID ticketId, UUID actorId, String event, String detail, Instant now) {
        addEvent(ticketId, actorId, event, detail, null, now);
    }

    /** As above, about another ticket too ({@code refTicketId}: MOVED_OUT's new ticket). */
    public void addEvent(UUID ticketId, UUID actorId, String event, String detail, UUID refTicketId, Instant now) {
        jdbc.update("INSERT INTO ticket_events (ticket_id, actor_id, event, detail, ref_ticket_id, at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", ticketId, actorId, event, detail == null ? null : cut(detail, 300),
                refTicketId, ts(now));
    }

    /**
     * The app of the screen ({@code about}) on the person's newest message on the ticket, just written: CUSTOMER or
     * PARTNER. Only a message that has a screen.
     */
    public void aboutApp(UUID ticketId, UUID authorId, String app) {
        jdbc.update("UPDATE ticket_messages SET about_app = ? WHERE ticket_id = ? AND about IS NOT NULL AND seq = "
                + "(SELECT max(seq) FROM ticket_messages WHERE ticket_id = ? AND direction = 'IN' AND author_id = ?)",
                app, ticketId, ticketId, authorId);
    }

    public List<TicketEvent> events(UUID ticketId) {
        return jdbc.query("SELECT id, actor_id, event, detail, at FROM ticket_events WHERE ticket_id = ? ORDER BY id",
                (rs, i) -> new TicketEvent(rs.getLong("id"), rs.getObject("actor_id", UUID.class),
                        rs.getString("event"), rs.getString("detail"), rs.getTimestamp("at").toInstant()), ticketId);
    }

    /** Whether this person opened the ticket's profile since then (so a page reload isn't logged again). */
    public boolean viewedSince(UUID ticketId, UUID actorId, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ticket_events WHERE ticket_id = ? "
                + "AND actor_id = ? AND event = 'PROFILE_VIEWED' AND at >= ?)", Boolean.class, ticketId, actorId,
                ts(since)));
    }

    /** Open (not resolved) tickets per assignee among these people; missing = 0. */
    public Map<UUID, Long> openCounts(Collection<UUID> assignees) {
        Map<UUID, Long> out = new HashMap<>();
        if (assignees.isEmpty()) {
            return out;
        }
        // The ids as one Postgres array literal ({a,b,c}): UUIDs need no quoting
        String ids = "{" + String.join(",", assignees.stream().map(UUID::toString).toList()) + "}";
        jdbc.query("SELECT assignee_id, count(*) FROM tickets WHERE status <> 'RESOLVED' "
                + "AND assignee_id = ANY (CAST(? AS uuid[])) GROUP BY assignee_id", rs -> {
            out.put(rs.getObject(1, UUID.class), rs.getLong(2));
        }, ids);
        return out;
    }

    /** As openCounts, without the "Tell me when one opens" that wait only for a salon: no work, so no load when a ticket is given to somebody. */
    public Map<UUID, Long> workCounts(Collection<UUID> assignees) {
        Map<UUID, Long> out = new HashMap<>();
        if (assignees.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT assignee_id, count(*) FROM tickets WHERE status <> 'RESOLVED' AND " + HAS_A_DAY
                + " AND assignee_id = ANY (CAST(? AS uuid[])) GROUP BY assignee_id", rs -> {
            out.put(rs.getObject(1, UUID.class), rs.getLong(2));
        }, "{" + String.join(",", assignees.stream().map(UUID::toString).toList()) + "}");
        return out;
    }

    /** This person's open tickets, oldest activity first, rows locked (they are being moved). */
    public List<Ticket> lockOpenOf(UUID assigneeId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE assignee_id = ? AND status <> 'RESOLVED' "
                + "ORDER BY last_message_at, id FOR UPDATE", TICKET, assigneeId);
    }

    /** Who of these people is away, and since when. */
    public Map<UUID, Instant> awaySince(Collection<UUID> userIds) {
        Map<UUID, Instant> out = new HashMap<>();
        if (userIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT user_id, since FROM support_away WHERE user_id = ANY (CAST(? AS uuid[]))", rs -> {
            out.put(rs.getObject("user_id", UUID.class), rs.getTimestamp("since").toInstant());
        }, "{" + String.join(",", userIds.stream().map(UUID::toString).toList()) + "}");
        return out;
    }

    /** Everyone away, and since when. */
    public Map<UUID, Instant> awaySince() {
        Map<UUID, Instant> out = new HashMap<>();
        jdbc.query("SELECT user_id, since FROM support_away", rs -> {
            out.put(rs.getObject("user_id", UUID.class), rs.getTimestamp("since").toInstant());
        });
        return out;
    }

    public boolean isAway(UUID userId) {
        return userId != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM support_away WHERE user_id = ?)", Boolean.class, userId));
    }

    /** Marks them away (keeps the first time when already away). */
    public void setAway(UUID userId, Instant since, UUID by) {
        jdbc.update("INSERT INTO support_away (user_id, since, set_by) VALUES (?, ?, ?) "
                + "ON CONFLICT (user_id) DO NOTHING", userId, Timestamp.from(since), by);
    }

    public void clearAway(UUID userId) {
        jdbc.update("DELETE FROM support_away WHERE user_id = ?", userId);
    }

    /** Open tickets nobody has, oldest first, rows locked. */
    public List<Ticket> lockUnassignedOpen() {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE assignee_id IS NULL AND status <> 'RESOLVED' "
                + "ORDER BY created_at, id FOR UPDATE", TICKET);
    }

    /**
     * Tickets found by one thing, newest activity first, at most {@code limit}: their number, the asking account, or
     * the address they wrote from (any case).
     * @param assigneeId only this person's (a support person searches their own); null: anyone's
     */
    public List<Ticket> search(Long number, UUID requesterId, String email, UUID assigneeId, int limit) {
        return search(number, requesterId, email, assigneeId, null, null, limit);
    }

    /**
     * search() one page at a time: after the previous page's last (lastMessageAt, id), exactly as received (both, or
     * neither for the first page), in the same order as list().
     */
    public List<Ticket> search(Long number, UUID requesterId, String email, UUID assigneeId, Instant before,
                               UUID beforeId, int limit) {
        String sql = number != null ? BY_NUMBER : requesterId != null ? BY_REQUESTER : BY_EMAIL;
        Object key = number != null ? number : requesterId != null ? requesterId : email;
        return jdbc.query(sql, TICKET, key, assigneeId, assigneeId, ts(before), ts(before), ts(before), beforeId,
                limit);
    }

    /**
     * The searches: each a fixed query (key, then the optional assignee twice, the optional cursor (lastMessageAt
     * three times, then its id), then the limit).
     */
    private static final String ONLY_THEIRS = " AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)"
            + " AND (CAST(? AS timestamptz) IS NULL OR last_message_at < ? OR (last_message_at = ? AND id > ?))"
            + " ORDER BY last_message_at DESC, id LIMIT ?";
    private static final String BY_NUMBER = "SELECT " + COLUMNS + " FROM tickets WHERE number = ?" + ONLY_THEIRS;
    private static final String BY_REQUESTER = "SELECT " + COLUMNS + " FROM tickets WHERE requester_id = ?"
            + ONLY_THEIRS;
    private static final String BY_EMAIL = "SELECT " + COLUMNS + " FROM tickets WHERE lower(requester_email) = "
            + "lower(?)" + ONLY_THEIRS;
    private static final String BY_EMAIL_OR_ACCOUNT = "SELECT " + COLUMNS + " FROM tickets WHERE "
            + "(lower(requester_email) = lower(?) OR requester_id = ?)" + ONLY_THEIRS;

    /**
     * Tickets of a mobile number, newest activity first: the account that has that phone now (any way it asked) and
     * the tickets written from that number on WhatsApp with no account. The cursor as for search().
     */
    public List<Ticket> searchByPhone(String phone, UUID accountId, UUID assigneeId, Instant before, UUID beforeId,
                                      int limit) {
        // A number's earlier owner (a recycled number) isn't its owner now: only guest tickets go by the number
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE (requester_id = ? OR (requester_id IS NULL "
                + "AND requester_phone = ?))" + ONLY_THEIRS, TICKET, accountId, phone, assigneeId, assigneeId,
                ts(before), ts(before), ts(before), beforeId, limit);
    }

    /** The ticket just made is a "Tell me when one opens"; {@code answered}: the app has said all there is to say (Ticket.noDay). */
    public void tellMe(UUID ticketId, boolean answered) {
        jdbc.update("UPDATE tickets SET tell_me = true, status = CASE WHEN ? THEN 'WAITING' ELSE status END WHERE id = ?", answered, ticketId);
    }

    /** Coordinates, as the app writes them ("28.627, 77.372"). */
    private static final String POINT = "-?\\d{1,3}\\.\\d{3,7}\\s*[,; ]\\s*-?\\d{1,3}\\.\\d{3,7}";
    /** ...with the lines above it, where the app lets her write her area: all but the first line of the text. */
    private static final String PLACE = "(\\n[^\\n]+)*\\n[^\\n]*" + POINT + "[^\\n]*";

    private record Text(UUID id, String subject, String body) {
    }

    /**
     * She was told, or it ended: of what she wrote on these requests only the app's own sentence stays (TellMeWords, Nikhil's N2: her area may
     * stand anywhere in it), in her messages, in their titles and where our emails quote her. From what we wrote the coordinates go, with the
     * lines above them. The files she sent go within the hour ({@link #filesExpired}).
     */
    private void erasePlaces(List<UUID> ticketIds) {
        String in = "{" + String.join(",", ticketIds.stream().map(UUID::toString).toList()) + "}";
        for (Text m : jdbc.query("SELECT id, body FROM ticket_messages WHERE ticket_id = ANY (CAST(? AS uuid[])) AND direction = 'IN' ORDER BY id",
                (rs, i) -> new Text(rs.getObject("id", UUID.class), null, rs.getString("body")), in)) {
            jdbc.update("UPDATE ticket_messages SET body = ? WHERE id = ?", TellMeWords.kept(m.body()), m.id());
        }
        for (Text e : jdbc.query("SELECT id, subject, body FROM ticket_emails WHERE ticket_id = ANY (CAST(? AS uuid[])) ORDER BY id",
                (rs, i) -> new Text(rs.getObject("id", UUID.class), rs.getString("subject"), rs.getString("body")), in)) {
            // Its subject repeats the title: "Re: [CLZ-1042] ..." with her first line
            int title = e.subject().indexOf("] ");
            jdbc.update("UPDATE ticket_emails SET subject = CASE WHEN CAST(? AS boolean) THEN ? ELSE subject END, body = ? WHERE id = ?",
                    e.subject().startsWith("Re: ") && title > 0, e.subject().substring(0, title + 1) + " " + TellMeWords.kept(e.subject()),
                    TellMeWords.keptInQuotes(e.body()), e.id());
        }
        for (Text t : jdbc.query("SELECT id, subject FROM tickets WHERE id = ANY (CAST(? AS uuid[])) ORDER BY id",
                (rs, i) -> new Text(rs.getObject("id", UUID.class), rs.getString("subject"), null), in)) {
            jdbc.update("UPDATE tickets SET subject = ? WHERE id = ?", TellMeWords.kept(t.subject()), t.id());
        }
        jdbc.update("""
                UPDATE ticket_messages SET body = coalesce(nullif(btrim(regexp_replace(regexp_replace(body, ?, '', 'g'), ?, '', 'g')), ''), '-')
                WHERE ticket_id = ANY (CAST(? AS uuid[])) AND body ~ ?""", PLACE, POINT, in, POINT);
        jdbc.update("""
                UPDATE ticket_emails SET body = coalesce(nullif(btrim(regexp_replace(regexp_replace(body, ?, '', 'g'), ?, '', 'g')), ''), '-')
                WHERE ticket_id = ANY (CAST(? AS uuid[])) AND body ~ ?""", PLACE, POINT, in, POINT);
    }

    /**
     * These requests, still open, end without a word to her: the place is erased, and nothing waits any more.
     * @return how many
     */
    private int closeTellMe(List<UUID> ticketIds, String why, Instant now) {
        for (UUID id : ticketIds) {
            jdbc.update("UPDATE tickets SET status = 'RESOLVED', resolved_at = ?, not_acknowledged = false, updated_at = ?, version = version + 1 "
                    + "WHERE id = ?", ts(now), ts(now), id);
            addEvent(id, null, "RESOLVED", why, now);
        }
        if (!ticketIds.isEmpty()) {
            erasePlaces(ticketIds);
        }
        return ticketIds.size();
    }

    /** Up to {@code limit} of them asked before {@code askedBefore} end (TellMeRetentionJob); one being written on is left for the next time. */
    public int endOldTellMe(Instant askedBefore, Instant now, int limit) {
        return closeTellMe(jdbc.queryForList("SELECT id FROM tickets WHERE tell_me AND status <> 'RESOLVED' AND created_at < ? "
                + "ORDER BY created_at, id LIMIT ? FOR UPDATE SKIP LOCKED", UUID.class, ts(askedBefore), limit), "12 months old: ended by itself",
                now);
    }

    /**
     * A request to be told when a salon opens.
     * @param words      what she wrote, the place in it (each such message on it, an empty line between; null once forgotten)
     * @param answeredAt when we last wrote on it; null: never
     */
    public record TellMe(UUID id, long number, TicketStatus status, UUID requesterId, UUID assigneeId, Instant askedAt, String words,
                         Instant answeredAt, Instant resolvedAt) {
    }

    /** "Tell me when one opens", the oldest first, after (askedAt, id) of the last page (both, or neither); by ix_tickets_tell_me. */
    public List<TellMe> tellMe(UUID assigneeId, boolean resolvedToo, Instant after, UUID afterId, int limit) {
        return jdbc.query("""
                SELECT t.id, t.number, t.status, t.requester_id, t.assignee_id, t.created_at, t.resolved_at,
                       (SELECT string_agg(nullif(w.body, '(removed at their request)'), E'\\n\\n' ORDER BY w.seq) FROM (SELECT m.body, m.seq FROM ticket_messages m
                         WHERE m.ticket_id = t.id AND m.direction = 'IN' AND m.about = 'salons/tell-me' ORDER BY m.seq LIMIT 5) w) AS words,
                       (SELECT m.created_at FROM ticket_messages m WHERE m.ticket_id = t.id AND m.direction = 'OUT'
                         ORDER BY m.seq DESC LIMIT 1) AS answered_at
                FROM tickets t
                WHERE t.tell_me AND (CAST(? AS uuid) IS NULL OR t.assignee_id = ?) AND (CAST(? AS boolean) OR t.status <> 'RESOLVED')
                      AND (CAST(? AS timestamptz) IS NULL OR (t.created_at, t.id) > (CAST(? AS timestamptz), CAST(? AS uuid)))
                ORDER BY t.created_at, t.id LIMIT ?""", (rs, i) -> new TellMe(rs.getObject("id", UUID.class), rs.getLong("number"),
                        TicketStatus.valueOf(rs.getString("status")), rs.getObject("requester_id", UUID.class),
                        rs.getObject("assignee_id", UUID.class), rs.getTimestamp("created_at").toInstant(), rs.getString("words"),
                        rs.getTimestamp("answered_at") == null ? null : rs.getTimestamp("answered_at").toInstant(),
                        rs.getTimestamp("resolved_at") == null ? null : rs.getTimestamp("resolved_at").toInstant()),
                assigneeId, assigneeId, resolvedToo, ts(after), ts(after), afterId, limit);
    }

    /** How many of them are still open. */
    public long tellMeOpen(UUID assigneeId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE tell_me AND status <> 'RESOLVED' "
                + "AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)", Long.class, assigneeId, assigneeId);
        return n == null ? 0 : n;
    }

    /** One of the person's own tickets with when support last wrote on it (null: never). */
    public record Mine(Ticket ticket, Instant lastReplyAt) {
    }

    /**
     * This account's own tickets, newest activity first, at most {@code limit} (the apps' "My requests"), each with
     * when support last wrote on it. One statement for the whole list: each ticket's newest reply is read backwards
     * through ix_ticket_messages_ticket (ticket_id, seq) and stops at the first one from us (a ticket has a few
     * messages; the apps add at most 20 an hour), so no index of its own is needed.
     */
    public List<Mine> ofRequester(UUID requesterId, int limit) {
        return jdbc.query("SELECT " + COLUMNS + ", (SELECT m.created_at FROM ticket_messages m WHERE m.ticket_id = "
                + "tickets.id AND m.direction = 'OUT' ORDER BY m.seq DESC LIMIT 1) AS last_reply_at FROM tickets "
                + "WHERE requester_id = ? ORDER BY last_message_at DESC, id LIMIT ?", (rs, i) -> new Mine(
                        TICKET.mapRow(rs, i), rs.getTimestamp("last_reply_at") == null ? null
                                : rs.getTimestamp("last_reply_at").toInstant()), requesterId, limit);
    }

    /**
     * One person's own lock, until the transaction ends: their writes from the app are counted (the hourly limit) one
     * at a time, even when sent at once to several of their tickets. Taken after the team and helpdesk locks, before
     * any ticket row.
     */
    public void lockPerson(UUID userId) {
        jdbc.queryForObject("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(hashtextextended(?, 7302))) l",
                Long.class, "helpdesk-person:" + userId);
    }

    /**
     * An open ticket as the team's notifications see it.
     * @param open        it waits on us (not on the person)
     * @param lastIn      the seq of the person's newest message (0: none); {@code seen}: how far support had read
     * @param toRead      read by someone before its holder, who was given it since and hasn't opened it (by a super admin, by joining support,
     *                    or by the helpdesk when the one before went away); not one read before that was kept
     * @param dueFrom     when it came in, or was opened again by them
     * @param noDay       "Tell me when one opens", answered: no day to be done by
     * @param callbackBy  a "Call me back" not made yet: by when; null for any other ticket; {@code wroteSince}: the
     *                    person wrote more on it after asking
     */
    public record Waiting(UUID id, long number, UUID assigneeId, UUID requesterId, String requesterName, boolean open,
                          long lastIn, long seen, boolean toRead, Instant dueFrom, boolean noDay, boolean notAcknowledged,
                          Instant callbackAskedAt, Instant callbackBy, boolean wroteSince) {
    }

    /**
     * Every ticket not resolved that one of these people holds (ix_tickets_assignee_open) or, with
     * {@code unassigned}, nobody does; each one's newest message and hand-over read through their own indexes. Not those that wait only for
     * a salon near her ("Tell me when one opens", answered): they stay open for months, and nobody has anything to do on them.
     */
    public List<Waiting> waitingFor(Collection<UUID> people, boolean unassigned) {
        return jdbc.query("""
                SELECT t.id, t.number, t.assignee_id, t.requester_id, t.requester_name, t.status = 'OPEN' AS open,
                       COALESCE((SELECT m.seq FROM ticket_messages m WHERE m.ticket_id = t.id AND m.direction = 'IN'
                                 ORDER BY m.seq DESC LIMIT 1), 0) AS last_in,
                       COALESCE(t.support_seen_seq, 0) AS seen,
                       t.support_seen_by <> t.assignee_id
                         AND (SELECT e.event = 'REASSIGNED' OR (e.event = 'ASSIGNED' AND e.actor_id <> t.assignee_id)
                              FROM ticket_events e WHERE e.ticket_id = t.id
                              AND e.event IN ('ASSIGNED', 'REASSIGNED', 'UNASSIGNED') ORDER BY e.id DESC LIMIT 1) AS to_read,
                       COALESCE(t.reopened_at, t.created_at) AS due_from, t.tell_me AND t.status = 'WAITING' AS no_day, t.not_acknowledged,
                       CASE WHEN t.callback_done_at IS NULL THEN t.callback_at END AS asked_at,
                       CASE WHEN t.callback_done_at IS NULL THEN COALESCE(t.callback_due_at, t.callback_at) END AS call_by,
                       t.callback_at IS NOT NULL AND t.callback_done_at IS NULL AND EXISTS (SELECT 1 FROM ticket_messages m
                         WHERE m.ticket_id = t.id AND m.direction = 'IN' ORDER BY m.seq OFFSET 1 LIMIT 1) AS wrote_since
                FROM tickets t
                WHERE t.status <> 'RESOLVED' AND NOT (t.tell_me AND t.status = 'WAITING' AND NOT t.not_acknowledged AND t.callback_at IS NULL)
                      AND (t.assignee_id = ANY (CAST(? AS uuid[]))
                      OR (CAST(? AS boolean) AND t.assignee_id IS NULL))
                ORDER BY t.last_message_at, t.id""", (rs, i) -> new Waiting(rs.getObject("id", UUID.class),
                        rs.getLong("number"), rs.getObject("assignee_id", UUID.class),
                        rs.getObject("requester_id", UUID.class), rs.getString("requester_name"),
                        rs.getBoolean("open"), rs.getLong("last_in"), rs.getLong("seen"), rs.getBoolean("to_read"),
                        rs.getTimestamp("due_from").toInstant(), rs.getBoolean("no_day"), rs.getBoolean("not_acknowledged"),
                        rs.getTimestamp("asked_at") == null ? null : rs.getTimestamp("asked_at").toInstant(),
                        rs.getTimestamp("call_by") == null ? null : rs.getTimestamp("call_by").toInstant(), rs.getBoolean("wrote_since")),
                "{" + String.join(",", people.stream().map(UUID::toString).toList()) + "}", unassigned);
    }

    /** Everyone holding an open (not resolved) ticket. */
    public List<UUID> openAssignees() {
        return jdbc.queryForList("SELECT DISTINCT assignee_id FROM tickets WHERE status <> 'RESOLVED' "
                + "AND assignee_id IS NOT NULL", UUID.class);
    }

    /** Emails from this address saved on its tickets since then (a limit against a flood from one sender). */
    public long emailsFromSince(String address, Instant since) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ticket_messages m JOIN tickets t ON t.id = m.ticket_id "
                + "WHERE lower(t.requester_email) = lower(?) AND m.direction = 'IN' AND m.email_message_id IS NOT NULL "
                + "AND m.created_at >= ?", Long.class, address, ts(since));
        return n == null ? 0 : n;
    }

    /** Messages this person wrote in the apps since then (a limit on replies from the app). */
    public long messagesBySince(UUID authorId, Instant since) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ticket_messages WHERE author_id = ? AND direction = 'IN' "
                + "AND created_at >= ?", Long.class, authorId, ts(since));
        return n == null ? 0 : n;
    }

    /** Sets the assignee only (moving tickets between people); bumps the version. */
    public void reassign(UUID id, UUID assigneeId, Instant now) {
        jdbc.update("UPDATE tickets SET assignee_id = ?, updated_at = ?, version = version + 1 WHERE id = ?",
                assigneeId, ts(now), id);
    }

    /**
     * A list for the admin website, newest activity first, at most {@code limit}.
     * @param assigneeId only this person's (null: anyone's)
     * @param statuses   only these
     * @param unassigned only tickets nobody has
     * @param before     the previous page's last ticket's lastMessageAt (the next page starts after it, then after
     *                   {@code beforeId} among tickets with that same time); null for the first page
     */
    public List<Ticket> list(UUID assigneeId, Collection<TicketStatus> statuses, boolean unassigned, Instant before,
                             UUID beforeId, int limit) {
        return list(assigneeId, statuses, unassigned, null, null, before, beforeId, limit);
    }

    /**
     * As above, only tickets that came in the range (the grievance promise: due soon and overdue).
     * @param createdBefore only tickets created before this (null: any)
     * @param createdAfter  only tickets created at or after this (null: any)
     */
    public List<Ticket> list(UUID assigneeId, Collection<TicketStatus> statuses, boolean unassigned,
                             Instant createdBefore, Instant createdAfter, Instant before, UUID beforeId, int limit) {
        return list(assigneeId, statuses, unassigned, false, createdBefore, createdAfter, before, beforeId, limit);
    }

    /** As above; {@code toTell}: only tickets support must still tell something by hand (not_acknowledged). */
    public List<Ticket> list(UUID assigneeId, Collection<TicketStatus> statuses, boolean unassigned, boolean toTell,
                             Instant createdBefore, Instant createdAfter, Instant before, UUID beforeId, int limit) {
        return list(assigneeId, statuses, unassigned, toTell, false, createdBefore, createdAfter, before, beforeId,
                limit);
    }

    /** As above; {@code proOnly}: only tickets from Pro salons (priority support, ix_tickets_pro). */
    public List<Ticket> list(UUID assigneeId, Collection<TicketStatus> statuses, boolean unassigned, boolean toTell,
                             boolean proOnly, Instant createdBefore, Instant createdAfter, Instant before,
                             UUID beforeId, int limit) {
        return list(assigneeId, statuses, unassigned, toTell, proOnly, createdBefore, createdAfter, null, false,
                before, beforeId, limit);
    }

    /**
     * As above; with {@code callbacksAt} (now), the range also takes the call-backs waiting: due by then
     * ({@code callbacksOverdue}: Overdue) or after it (Due soon), by their own due time (callback_due_at).
     */
    public List<Ticket> list(UUID assigneeId, Collection<TicketStatus> statuses, boolean unassigned, boolean toTell,
                             boolean proOnly, Instant createdBefore, Instant createdAfter, Instant callbacksAt,
                             boolean callbacksOverdue, Instant before, UUID beforeId, int limit) {
        return list(assigneeId, statuses, unassigned, toTell, proOnly, createdBefore, createdAfter, callbacksAt,
                callbacksOverdue, before, beforeId, null, limit);
    }

    /**
     * As above; Pro salons' tickets first on every page ("we reply to Pro salons first"), then newest activity: the
     * cursor is (pro, lastMessageAt, id). {@code beforePro}: the previous page's last ticket's pro; null: read from
     * that ticket ({@code beforeId}, its pro never changes), so a cursor of before still works.
     */
    public List<Ticket> list(UUID assigneeId, Collection<TicketStatus> statuses, boolean unassigned, boolean toTell,
                             boolean proOnly, Instant createdBefore, Instant createdAfter, Instant callbacksAt,
                             boolean callbacksOverdue, Instant before, UUID beforeId, Boolean beforePro, int limit) {
        Query q = listQuery(assigneeId, statuses, unassigned, toTell, proOnly, createdBefore, createdAfter, callbacksAt,
                callbacksOverdue, before, beforeId, beforePro, limit);
        return q == null ? List.of() : jdbc.query(q.sql(), TICKET, q.args().toArray());
    }

    /** A statement and its parameters. */
    record Query(String sql, List<Object> args) {
    }

    /** list()'s statement (null: nothing to read); its plan is checked by TicketListPlanIntegrationTest. */
    Query listQuery(UUID assigneeId, Collection<TicketStatus> statuses, boolean unassigned, boolean toTell,
                    boolean proOnly, Instant createdBefore, Instant createdAfter, Instant callbacksAt,
                    boolean callbacksOverdue, Instant before, UUID beforeId, Boolean beforePro, int limit) {
        // The filters every branch shares (the status and the Pro group are each branch's own)
        StringBuilder where = new StringBuilder();
        List<Object> whereArgs = new ArrayList<>();
        if (assigneeId != null) {
            where.append(" AND assignee_id = ?");
            whereArgs.add(assigneeId);
        }
        if (unassigned) {
            where.append(" AND assignee_id IS NULL");
        }
        if (toTell) {
            where.append(" AND not_acknowledged");
        }
        // The grievance promise counts from the last reopen (a new complaint then), else from when it came in; a
        // call-back waiting is due by its own time
        if (createdBefore != null || createdAfter != null || callbacksAt != null) {
            where.append(" AND ((").append(HAS_A_DAY);
            if (createdBefore != null) {
                where.append(" AND coalesce(reopened_at, created_at) < ?");
                whereArgs.add(ts(createdBefore));
            }
            if (createdAfter != null) {
                where.append(" AND coalesce(reopened_at, created_at) >= ?");
                whereArgs.add(ts(createdAfter));
            }
            where.append(')');
            if (callbacksAt != null) {
                // An older call-back without a stored due time is due at once (when asked), as CallbackService
                where.append(callbacksOverdue ? " OR (callback_at IS NOT NULL AND callback_done_at IS NULL "
                        + "AND coalesce(callback_due_at, callback_at) <= ?)" : " OR (callback_at IS NOT NULL "
                        + "AND callback_done_at IS NULL AND coalesce(callback_due_at, callback_at) > ?)");
                whereArgs.add(ts(callbacksAt));
            }
            where.append(')');
        }
        if (toTell) {
            // "Tell them yourself": one page, in the order their 24 hours run out (the earliest first)
            StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM tickets WHERE status IN (");
            List<Object> args = new ArrayList<>();
            String sep = "";
            for (TicketStatus st : statuses) {
                sql.append(sep).append('?');
                args.add(st.name());
                sep = ", ";
            }
            sql.append(')').append(where).append(proOnly ? " AND pro" : "")
                    .append(" ORDER BY coalesce(reopened_at, created_at), id LIMIT ?");
            args.addAll(whereArgs);
            args.add(limit);
            return new Query(sql.toString(), args);
        }
        // F3: Pro salons' tickets first, then newest activity, read as one branch per status and Pro group, each in
        // its index's order (ix_tickets_status_pro / ix_tickets_assignee_status_pro: V182, V183) and cut at the page:
        // the cursor's own group from the cursor on, then (after a Pro cursor) the non-Pro group from its start
        boolean cursorPro = before != null && (beforePro != null ? beforePro
                : beforeId != null && proOf(beforeId));
        List<Boolean> groups = new ArrayList<>();
        if (before == null || cursorPro) {
            groups.add(true);
        }
        if (!proOnly) {
            groups.add(false);
        }
        StringBuilder sql = new StringBuilder("SELECT * FROM (");
        List<Object> args = new ArrayList<>();
        String union = "";
        for (TicketStatus st : statuses) {
            for (boolean group : groups) {
                sql.append(union).append("(SELECT " + COLUMNS + " FROM tickets WHERE status = ? AND pro = ?")
                        .append(where);
                args.add(st.name());
                args.add(group);
                args.addAll(whereArgs);
                if (before != null && group == cursorPro) {
                    if (beforeId != null) {
                        // The time bounds the index scan; the id picks up after the cursor among equal times
                        sql.append(" AND last_message_at <= ? AND (last_message_at < ? OR id > ?)");
                        args.add(ts(before));
                        args.add(ts(before));
                        args.add(beforeId);
                    } else {
                        sql.append(" AND last_message_at < ?");
                        args.add(ts(before));
                    }
                }
                sql.append(" ORDER BY last_message_at DESC, id LIMIT ?)");
                args.add(limit);
                union = " UNION ALL ";
            }
        }
        if (union.isEmpty()) {
            return null;
        }
        sql.append(") page ORDER BY pro DESC, last_message_at DESC, id LIMIT ?");
        args.add(limit);
        return new Query(sql.toString(), args);
    }

    /** The ticket's pro (set when made, never changed); false for one that is gone. */
    private boolean proOf(UUID ticketId) {
        return jdbc.queryForList("SELECT pro FROM tickets WHERE id = ?", Boolean.class, ticketId).stream()
                .findFirst().map(Boolean.TRUE::equals).orElse(false);
    }

    /**
     * The call-backs waiting (asked, not called yet), oldest due first (before V143 a call-back had no due time: its
     * ask time), one person's or (null) everyone's, at most {@code limit}, after the previous page's last (due
     * time, id) when {@code afterDue} is set (L7).
     */
    public List<Ticket> callbacksWaitingList(UUID assigneeId, Instant afterDue, UUID afterId, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM tickets WHERE callback_at IS NOT NULL AND callback_done_at IS NULL "
                        + "AND (CAST(? AS uuid) IS NULL OR assignee_id = ?) "
                        + "AND (CAST(? AS timestamptz) IS NULL OR (coalesce(callback_due_at, callback_at), id) "
                        + "> (CAST(? AS timestamptz), CAST(? AS uuid))) "
                        + "ORDER BY coalesce(callback_due_at, callback_at), id LIMIT ?", TICKET, assigneeId, assigneeId,
                ts(afterDue), ts(afterDue), afterId, limit);
    }

    /** This person's tickets not resolved (waiting on us or on them): what "move all" moves. */
    public long notResolvedOf(UUID assigneeId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE assignee_id = ? AND status <> 'RESOLVED'",
                Long.class, assigneeId);
        return n == null ? 0 : n;
    }

    /** This person's tickets waiting on us (the menu's count). */
    public long openOf(UUID assigneeId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE assignee_id = ? AND status = 'OPEN'",
                Long.class, assigneeId);
        return n == null ? 0 : n;
    }

    /**
     * Not resolved tickets that came in the range (one person's, or everyone's when null): the grievance counts.
     * @param createdAfter null: any time before {@code createdBefore}
     */
    /**
     * Call-backs waiting, due by {@code now} ({@code overdue}) or after it, not already in
     * {@link #unresolvedCreated}'s count for the same range (so the menu's count is the list's).
     */
    public long callbacksWaiting(UUID assigneeId, Instant now, boolean overdue, Instant createdBefore,
                                 Instant createdAfter) {
        Long n = jdbc.queryForObject(overdue ? CALLBACKS_OVERDUE : CALLBACKS_DUE_SOON, Long.class, ts(now),
                ts(createdBefore), ts(createdAfter), ts(createdAfter), assigneeId, assigneeId);
        return n == null ? 0 : n;
    }

    private static final String CALLBACKS_OVERDUE = "SELECT count(*) FROM tickets WHERE status <> 'RESOLVED' "
            + "AND callback_at IS NOT NULL AND callback_done_at IS NULL AND coalesce(callback_due_at, callback_at) <= ? "
            + "AND NOT (coalesce(reopened_at, created_at) < ? "
            + "AND (CAST(? AS timestamptz) IS NULL OR coalesce(reopened_at, created_at) >= ?)) "
            + "AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)";
    private static final String CALLBACKS_DUE_SOON = "SELECT count(*) FROM tickets WHERE status <> 'RESOLVED' "
            + "AND callback_at IS NOT NULL AND callback_done_at IS NULL AND coalesce(callback_due_at, callback_at) > ? "
            + "AND NOT (coalesce(reopened_at, created_at) < ? "
            + "AND (CAST(? AS timestamptz) IS NULL OR coalesce(reopened_at, created_at) >= ?)) "
            + "AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)";

    /**
     * All call-backs waiting (not marked called, the ticket not resolved), of {@code assigneeId}'s tickets (null:
     * everyone's); {@code overdue}: only those due by {@code now} (an older one without a stored due time: due at
     * once).
     */
    public long callbacks(UUID assigneeId, Instant now, boolean overdue) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE status <> 'RESOLVED' "
                + "AND callback_at IS NOT NULL AND callback_done_at IS NULL "
                + "AND (NOT ? OR coalesce(callback_due_at, callback_at) <= ?) "
                + "AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)", Long.class, overdue, ts(now), assigneeId,
                assigneeId);
        return n == null ? 0 : n;
    }

    public long unresolvedCreated(UUID assigneeId, Instant createdBefore, Instant createdAfter) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE status <> 'RESOLVED' "
                + "AND " + HAS_A_DAY + " AND coalesce(reopened_at, created_at) < ? "
                + "AND (CAST(? AS timestamptz) IS NULL OR coalesce(reopened_at, created_at) >= ?) "
                + "AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)", Long.class, ts(createdBefore), ts(createdAfter),
                ts(createdAfter), assigneeId, assigneeId);
        return n == null ? 0 : n;
    }

    /**
     * Tickets support must still tell something by hand (the "we've got it" didn't go, or nothing reaches them to say
     * their message moved), resolved ones too until support says they did: the "Tell them yourself" count, a
     * person's own or (null) everyone's.
     */
    public long toTellOf(UUID assigneeId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE not_acknowledged "
                + "AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)", Long.class, assigneeId, assigneeId);
        return n == null ? 0 : n;
    }

    /** Of those, the ones whose 24 hours ran out before {@code before} (came in or opened again by them then). */
    public long toTellLateOf(UUID assigneeId, Instant before) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE not_acknowledged "
                + "AND coalesce(reopened_at, created_at) < ? AND (CAST(? AS uuid) IS NULL OR assignee_id = ?)",
                Long.class, ts(before), assigneeId, assigneeId);
        return n == null ? 0 : n;
    }

    /** Tickets nobody has, not resolved. */
    public long unassignedCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE assignee_id IS NULL AND status <> 'RESOLVED'",
                Long.class);
        return n == null ? 0 : n;
    }

    /** Per assignee (null key = Unassigned): how many tickets in each status. */
    public Map<UUID, Map<TicketStatus, Long>> countsByAssignee() {
        Map<UUID, Map<TicketStatus, Long>> out = new HashMap<>();
        jdbc.query("SELECT assignee_id, status, count(*) FROM tickets GROUP BY assignee_id, status", rs -> {
            out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new HashMap<>())
                    .put(TicketStatus.valueOf(rs.getString(2)), rs.getLong(3));
        });
        return out;
    }

    /**
     * Tickets this sender (by account, else by email address) opened since then (not those support made by hand: they
     * didn't open them).
     */
    public long openedSince(UUID requesterId, String requesterEmail, Instant since) {
        Long n = requesterId != null
                ? jdbc.queryForObject("SELECT count(*) FROM tickets WHERE requester_id = ? AND source <> 'EMAIL_MANUAL' "
                + "AND created_at >= ?", Long.class, requesterId, ts(since))
                : jdbc.queryForObject("SELECT count(*) FROM tickets WHERE lower(requester_email) = lower(?) "
                + "AND source <> 'EMAIL_MANUAL' AND created_at >= ?", Long.class, requesterEmail, ts(since));
        return n == null ? 0 : n;
    }

    /** How many tickets this account opened (shown on a ticket: "3 earlier tickets"). */
    public long countByRequester(UUID requesterId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE requester_id = ?", Long.class, requesterId);
        return n == null ? 0 : n;
    }

    /** How many of this account's tickets one support person holds (what their search by this account shows). */
    public long countByRequester(UUID requesterId, UUID assigneeId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE requester_id = ? AND assignee_id = ?",
                Long.class, requesterId, assigneeId);
        return n == null ? 0 : n;
    }

    /**
     * Tickets sent from this address, or (when known) by the account whose verified email it is now: someone who
     * changed their email is still found by the new one. Optionally only one support person's; newest first.
     */
    public List<Ticket> searchByEmail(String email, UUID accountId, UUID assigneeId, int limit) {
        return searchByEmail(email, accountId, assigneeId, null, null, limit);
    }

    /** searchByEmail() one page at a time (the cursor as for search()). */
    public List<Ticket> searchByEmail(String email, UUID accountId, UUID assigneeId, Instant before, UUID beforeId,
                                      int limit) {
        if (accountId == null) {
            return search(null, null, email, assigneeId, before, beforeId, limit);
        }
        return jdbc.query(BY_EMAIL_OR_ACCOUNT, TICKET, email, accountId, assigneeId, assigneeId, ts(before),
                ts(before), ts(before), beforeId, limit);
    }

    /** The newest message on this ticket, if any (a send repeated after a lost answer is the same as it). */
    public Optional<TicketMessage> lastMessage(UUID ticketId) {
        return jdbc.query("SELECT id, seq, direction, author_id, body, attachments, sender_verified, created_at, "
                + "whatsapp_id IS NOT NULL AS whatsapp, about, about_app, topic, booking_id "
                + "FROM ticket_messages WHERE ticket_id = ? "
                + "ORDER BY seq DESC LIMIT 1", MESSAGE, ticketId)
                .stream().findFirst();
    }

    /**
     * Someone deleted their account: their address and name are forgotten on their tickets (those of their account,
     * and those they emailed from {@code email} before it was matched to it); the emails to them are cancelled if
     * still waiting, and every email to them loses its address and text. The tickets first: that waits for a reply
     * being saved on one of them right now, so its email is cancelled too.
     */
    /** @return the tickets that were theirs (by account, or emailed from that address) */
    public List<UUID> forgetRequester(UUID requesterId, String email, Instant now) {
        return forgetRequester(requesterId, email, now, null);
    }

    /** What forgetting a requester wipes: the tickets' names and addresses, and the emails to them. */
    public interface Wiped {
        void accept(List<java.util.Map<String, Object>> tickets, List<java.util.Map<String, Object>> emails);
    }

    /** As {@link #forgetRequester(UUID, String, Instant)}, telling {@code kept} what is wiped first (if not null). */
    public List<UUID> forgetRequester(UUID requesterId, String email, Instant now, Wiped kept) {
        return forgetRequester(requesterId, email, null, now, kept);
    }

    /**
     * As above, also forgetting the tickets written from {@code phone} on WhatsApp before it was matched to the
     * account (a wa_id; null for none), the WhatsApp number on all of them, and the WhatsApp messages to them. A ticket
     * support made by hand with that number typed in but never confirmed as theirs isn't theirs: it is left alone.
     */
    public List<UUID> forgetRequester(UUID requesterId, String email, String phone, Instant now, Wiped kept) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM tickets WHERE requester_id = ? OR (requester_id IS NULL "
                        + "AND CAST(? AS VARCHAR) IS NOT NULL AND lower(requester_email) = lower(?)) OR (requester_id "
                        + "IS NULL AND CAST(? AS VARCHAR) IS NOT NULL AND requester_phone = ? AND (source <> 'EMAIL_MANUAL' "
                        + "OR phone_confirmed)) ORDER BY id FOR UPDATE",
                UUID.class, requesterId, email, email, phone, phone);
        if (ids.isEmpty()) {
            return ids;
        }
        String in = "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
        // "Tell me when one opens": nobody to tell any more. Ended, and every word of it goes, before anything is copied below: the place
        // isn't in the locked copy either
        List<UUID> tellMe = jdbc.queryForList("SELECT id FROM tickets WHERE id = ANY (CAST(? AS uuid[])) AND tell_me", UUID.class, in);
        if (!tellMe.isEmpty()) {
            String asked = "{" + String.join(",", tellMe.stream().map(UUID::toString).toList()) + "}";
            closeTellMe(jdbc.queryForList("SELECT id FROM tickets WHERE id = ANY (CAST(? AS uuid[])) AND status <> 'RESOLVED'", UUID.class, asked),
                    "The account was deleted", now);
            jdbc.update("UPDATE ticket_messages SET body = ? WHERE ticket_id = ANY (CAST(? AS uuid[])) AND direction = 'IN'", FORGOTTEN, asked);
            jdbc.update("UPDATE tickets SET subject = ? WHERE id = ANY (CAST(? AS uuid[]))", FORGOTTEN, asked);
        }
        if (kept != null) {
            // What is about to be wiped, for the locked copy (DPDP rule 8(3)): the name and address on each ticket and
            // every email to them, with its text
            List<java.util.Map<String, Object>> tickets = jdbc.query("SELECT id, requester_name, requester_email, "
                            + "requester_phone FROM tickets WHERE id = ANY (CAST(? AS uuid[])) AND (requester_name IS NOT "
                            + "NULL OR requester_email IS NOT NULL OR requester_phone IS NOT NULL) ORDER BY id",
                    (rs, i) -> row("ticketId", rs.getString(1), "name", rs.getString(2), "email", rs.getString(3),
                            "whatsapp", rs.getString(4)), in);
            // Every email and WhatsApp message to them, with its text
            List<java.util.Map<String, Object>> sent = new ArrayList<>(jdbc.query("SELECT ticket_id, to_address, "
                            + "subject, body, created_at FROM ticket_emails WHERE ticket_id = ANY (CAST(? AS uuid[])) "
                            + "AND to_address <> '' ORDER BY created_at, id",
                    (rs, i) -> row("ticketId", rs.getString(1), "to", rs.getString(2), "subject", rs.getString(3),
                            "body", rs.getString(4), "at", rs.getString(5)), in));
            sent.addAll(jdbc.query("SELECT ticket_id, to_phone, kind, body, created_at FROM ticket_whatsapp "
                            + "WHERE ticket_id = ANY (CAST(? AS uuid[])) AND to_phone <> '' ORDER BY created_at, seq",
                    (rs, i) -> row("ticketId", rs.getString(1), "whatsappTo", rs.getString(2), "kind", rs.getString(3),
                            "body", rs.getString(4), "at", rs.getString(5)), in));
            kept.accept(tickets, sent);
        }
        // Nobody left to tell: off "Tell them yourself" too (not_acknowledged)
        jdbc.update("UPDATE tickets SET requester_email = NULL, requester_name = NULL, requester_phone = NULL, "
                + "not_acknowledged = false, updated_at = ?, version = version + 1 WHERE id = ANY (CAST(? AS uuid[]))",
                ts(now), in);
        jdbc.update("UPDATE ticket_whatsapp SET status = CASE WHEN status IN ('PENDING', 'HELD') THEN 'CANCELLED' "
                + "ELSE status END, to_phone = '', body = '' WHERE ticket_id = ANY (CAST(? AS uuid[]))", in);
        jdbc.update("UPDATE ticket_emails SET status = CASE WHEN status = 'PENDING' THEN 'CANCELLED' ELSE status END, "
                + "to_address = '', body = '' WHERE ticket_id = ANY (CAST(? AS uuid[]))", in);
        // The visits they named: their support messages no longer lead to their bookings
        jdbc.update("UPDATE ticket_messages SET booking_id = NULL WHERE ticket_id = ANY (CAST(? AS uuid[])) "
                + "AND booking_id IS NOT NULL", in);
        return ids;
    }

    /**
     * A WhatsApp number with no account asked to be forgotten: on every ticket that came from it with no account (or
     * was made by hand with it confirmed as theirs: a number typed in and never confirmed may be someone else's, and
     * that ticket is left alone), the number, the name, the email address, the subject and every message's
     * words go (support's too: they may repeat theirs);
     * the ticket's number, dates, status and history stay. The WhatsApp messages to it lose number and text (waiting
     * ones cancelled). {@code kept} is told what is wiped first, for the locked copy. Returns the tickets.
     */
    public List<UUID> forgetNumber(String phone, Instant now, Wiped kept) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM tickets WHERE requester_id IS NULL AND requester_phone = ? "
                + "AND (source <> 'EMAIL_MANUAL' OR phone_confirmed) ORDER BY id FOR UPDATE", UUID.class, phone);
        if (ids.isEmpty()) {
            return ids;
        }
        String in = "{" + String.join(",", ids.stream().map(UUID::toString).toList()) + "}";
        kept.accept(jdbc.query("SELECT id, requester_name, requester_phone, subject, requester_email FROM tickets "
                        + "WHERE id = ANY (CAST(? AS uuid[])) ORDER BY id",
                (rs, i) -> row("ticketId", rs.getString(1), "name", rs.getString(2), "whatsapp", rs.getString(3),
                        "subject", rs.getString(4), "email", rs.getString(5)), in),
                jdbc.query("SELECT ticket_id, direction, body, created_at FROM ticket_messages WHERE ticket_id = ANY "
                                + "(CAST(? AS uuid[])) ORDER BY ticket_id, seq",
                        (rs, i) -> row("ticketId", rs.getString(1), "direction", rs.getString(2), "body",
                                rs.getString(3), "at", rs.getString(4)), in));
        // Nobody left to tell: off "Tell them yourself" too (not_acknowledged)
        jdbc.update("UPDATE tickets SET requester_phone = NULL, requester_name = NULL, requester_email = NULL, "
                + "not_acknowledged = false, subject = ?, updated_at = ?, version = version + 1 "
                + "WHERE id = ANY (CAST(? AS uuid[]))", FORGOTTEN,
                ts(now), in);
        jdbc.update("UPDATE ticket_messages SET body = ? WHERE ticket_id = ANY (CAST(? AS uuid[]))", FORGOTTEN, in);
        jdbc.update("UPDATE ticket_whatsapp SET status = CASE WHEN status IN ('PENDING', 'HELD', 'FAILED') THEN "
                + "'CANCELLED' ELSE status END, to_phone = '', body = '' WHERE ticket_id = ANY (CAST(? AS uuid[]))", in);
        return ids;
    }

    /** What a forgotten guest's words and subject read as. */
    public static final String FORGOTTEN = "(removed at their request)";

    /** Files still kept on these tickets, every message's (a forgotten number's tickets). */
    public List<UUID> keptFiles(List<UUID> ticketIds) {
        if (ticketIds.isEmpty()) {
            return List.of();
        }
        String in = "{" + String.join(",", ticketIds.stream().map(UUID::toString).toList()) + "}";
        return jdbc.queryForList("SELECT file_id FROM ticket_message_files WHERE removed_at IS NULL "
                + "AND ticket_id = ANY (CAST(? AS uuid[]))", UUID.class, in);
    }

    /**
     * Files still kept on the messages that came in on these tickets (theirs: from the app, or emailed, proven or
     * not), for an account being deleted.
     */
    public List<UUID> incomingFiles(List<UUID> ticketIds) {
        if (ticketIds.isEmpty()) {
            return List.of();
        }
        String in = "{" + String.join(",", ticketIds.stream().map(UUID::toString).toList()) + "}";
        return jdbc.queryForList("SELECT f.file_id FROM ticket_message_files f JOIN ticket_messages m "
                + "ON m.id = f.message_id WHERE f.removed_at IS NULL AND m.direction = 'IN' "
                + "AND f.ticket_id = ANY (CAST(? AS uuid[]))", UUID.class, in);
    }

    // ---------- emails to send ----------

    public void queueEmail(UUID ticketId, String to, String subject, String body, Instant now) {
        queueEmail(ticketId, to, subject, body, false, now);
    }

    /** @param automatic nobody typed it (V316) */
    public void queueEmail(UUID ticketId, String to, String subject, String body, boolean automatic, Instant now) {
        jdbc.update("INSERT INTO ticket_emails (id, ticket_id, to_address, subject, body, status, next_try_at, "
                + "created_at, automatic) VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?, ?)", UUID.randomUUID(), ticketId, to,
                cut(subject, 250), body, ts(now), ts(now), automatic);
    }

    /** Tickets that emails made since then: everybody's (ix_tickets_by_email). */
    public int byEmailSince(Instant since, boolean proven) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE source = 'EMAIL' AND created_at > ? AND sender_verified = ?", Integer.class,
                ts(since), proven);
        return n == null ? 0 : n;
    }

    /** The same from one address (ix_tickets_requester_email). */
    public int byEmailSince(String from, Instant since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM tickets WHERE lower(requester_email) = lower(?) AND source = 'EMAIL' "
                + "AND created_at > ?", Integer.class, from, ts(since));
        return n == null ? 0 : n;
    }

    /**
     * Claims up to {@code limit} due emails for this round (nobody else's claim still running), for {@code claimFor};
     * each claim counts as an attempt. An email whose address was forgotten meanwhile (an account deleted) is never
     * claimed. The caller sends every email returned.
     *
     * The chosen ids are a MATERIALIZED CTE, so they are picked exactly once: as a plain IN (sub-select), Postgres may
     * run the sub-select again and change more than {@code limit} rows (see NotificationStore.claimDue). The claim's
     * end is on the database's clock (clock_timestamp(), as JobLeases), written and compared there, so a claim whose
     * sender died runs out by real time on every copy of the backend, whatever clock each copy reads.
     *
     * First in, first out: by next try, then the order queued (seq, V109; rows from before it have none and sort after
     * a new one at the same moment). An email claimed {@code maxAttempts} times is no longer claimed (one that kept
     * crashing the sender mid-send): {@link #giveUpEmails} marks it FAILED.
     */
    public List<Outgoing> claimDue(Instant now, Duration claimFor, int limit, int maxAttempts) {
        return jdbc.query("""
                        WITH due AS MATERIALIZED (
                            SELECT id FROM ticket_emails
                            WHERE status = 'PENDING' AND next_try_at <= ? AND to_address <> '' AND attempts < ?
                                AND (claimed_until IS NULL OR claimed_until < clock_timestamp())
                            ORDER BY next_try_at, seq, id LIMIT ? FOR UPDATE SKIP LOCKED)
                        UPDATE ticket_emails e
                        SET claimed_until = clock_timestamp() + make_interval(secs => CAST(? AS double precision)),
                            attempts = e.attempts + 1
                        FROM due WHERE e.id = due.id AND e.status = 'PENDING'
                        RETURNING e.id, e.ticket_id, e.to_address, e.subject, e.body, e.attempts, e.automatic""",
                (rs, i) -> new Outgoing(rs.getObject("id", UUID.class), rs.getObject("ticket_id", UUID.class),
                        rs.getString("to_address"), rs.getString("subject"), rs.getString("body"),
                        rs.getInt("attempts"), rs.getBoolean("automatic")), ts(now), maxAttempts, limit, claimFor.toMillis() / 1000.0);
    }

    /** Gives back claims not used (a round that stopped before sending them): due again at once. */
    public void releaseEmails(List<UUID> emailIds) {
        if (emailIds.isEmpty()) {
            return;
        }
        jdbc.update("UPDATE ticket_emails SET claimed_until = NULL WHERE id = ANY (?) AND status = 'PENDING'",
                (java.sql.PreparedStatement ps) -> ps.setArray(1, ps.getConnection().createArrayOf("uuid",
                        emailIds.toArray())));
    }

    /** An email given up: which ticket, and its subject (for the ticket's history). */
    public record GivenUp(UUID ticketId, String subject) {
    }

    /**
     * Emails claimed {@code maxAttempts} times whose last claim ran out without an outcome (the sender kept stopping
     * mid-send) become FAILED, as one the provider kept refusing; returns them, so each ticket's history says so.
     */
    public List<GivenUp> giveUpEmails(int maxAttempts) {
        return jdbc.query("UPDATE ticket_emails SET status = 'FAILED', claimed_until = NULL WHERE status = 'PENDING' "
                        + "AND attempts >= ? AND (claimed_until IS NULL OR claimed_until < clock_timestamp()) "
                        + "RETURNING ticket_id, subject",
                (rs, i) -> new GivenUp(rs.getObject("ticket_id", UUID.class), rs.getString("subject")), maxAttempts);
    }

    public void markSent(UUID emailId, Instant now) {
        jdbc.update("UPDATE ticket_emails SET status = 'SENT', sent_at = ?, claimed_until = NULL "
                + "WHERE id = ? AND status = 'PENDING'", ts(now), emailId);
    }

    public void retryAt(UUID emailId, Instant next) {
        jdbc.update("UPDATE ticket_emails SET next_try_at = ?, claimed_until = NULL WHERE id = ? AND status = 'PENDING'",
                ts(next), emailId);
    }

    /** Given up; returns whether it was still waiting (so the failure is noted on the ticket once). */
    public boolean markFailed(UUID emailId) {
        return jdbc.update("UPDATE ticket_emails SET status = 'FAILED', claimed_until = NULL "
                + "WHERE id = ? AND status = 'PENDING'", emailId) == 1;
    }

    /** Emails of this ticket by status (the ticket screen shows waiting and failed ones). */
    public Map<String, Long> emailCounts(UUID ticketId) {
        Map<String, Long> out = new HashMap<>();
        jdbc.query("SELECT status, count(*) FROM ticket_emails WHERE ticket_id = ? GROUP BY status",
                rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                }, ticketId);
        return out;
    }

    /** An email to send. @param attempts including this one */
    public record Outgoing(UUID id, UUID ticketId, String to, String subject, String body, int attempts, boolean automatic) {
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static java.util.Map<String, Object> row(Object... pairs) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put((String) pairs[i], pairs[i + 1]);
        }
        return m;
    }
}
