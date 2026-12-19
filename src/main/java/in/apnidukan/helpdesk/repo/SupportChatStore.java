package in.apnidukan.helpdesk.repo;

import in.apnidukan.helpdesk.domain.SupportTopic;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * One person's support chat: the messages of all their tickets as one conversation (support's answers and their own,
 * never the team's notes, nor an email nobody proved was theirs), and which ticket a new message goes to. Every read
 * starts from the person's tickets (ix_tickets_requester) and takes at most a page of each one's newest messages
 * (ix_ticket_messages_ticket), however long the conversation is.
 */
@Repository
public class SupportChatStore {

    /** A message of the conversation, with its ticket's number. {@code seen}: support has opened the ticket since. */
    public record ChatRow(UUID id, long seq, UUID ticketId, long number, boolean fromSupport, UUID authorId,
                          String body, Instant at, SupportTopic topic, UUID bookingId, boolean seen) {
    }

    private static final String ROW_COLUMNS = "m.id, m.seq, m.ticket_id, t.number, m.direction, m.author_id, m.body, "
            + "m.created_at, m.topic, m.booking_id, m.seq <= COALESCE(t.support_seen_seq, 0) AS seen";
    private static final String THEIRS = "(direction = 'OUT' OR (direction = 'IN' AND author_id = ?))";
    private static final String OLDER = "SELECT " + ROW_COLUMNS + " FROM tickets t CROSS JOIN LATERAL (SELECT * FROM "
            + "ticket_messages WHERE ticket_id = t.id AND seq < ? AND " + THEIRS + " ORDER BY seq DESC LIMIT ?) m "
            + "WHERE t.requester_id = ? ORDER BY m.seq DESC LIMIT ?";
    private static final String NEWER = "SELECT " + ROW_COLUMNS + " FROM tickets t CROSS JOIN LATERAL (SELECT * FROM "
            + "ticket_messages WHERE ticket_id = t.id AND seq > ? AND " + THEIRS + " ORDER BY seq LIMIT ?) m "
            + "WHERE t.requester_id = ? ORDER BY m.seq LIMIT ?";
    private static final String BY_CLIENT_ID = "SELECT " + ROW_COLUMNS + " FROM ticket_messages m JOIN tickets t "
            + "ON t.id = m.ticket_id WHERE m.author_id = ? AND m.client_message_id = ?";
    /**
     * The ticket a message goes to: one written in an app (never a "Call me back", which is a phone call to make), not
     * resolved, else resolved after a moment; the one last written on.
     */
    private static final String CURRENT = "SELECT id FROM tickets WHERE requester_id = ? "
            + "AND source IN ('CUSTOMER', 'PARTNER') AND callback_at IS NULL AND (status <> 'RESOLVED' "
            + "OR resolved_at >= ?) ORDER BY (status = 'RESOLVED'), last_message_at DESC, id LIMIT 1";

    private static final RowMapper<ChatRow> ROW = (rs, i) -> new ChatRow(rs.getObject("id", UUID.class),
            rs.getLong("seq"), rs.getObject("ticket_id", UUID.class), rs.getLong("number"),
            "OUT".equals(rs.getString("direction")), rs.getObject("author_id", UUID.class), rs.getString("body"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getString("topic") == null ? null : SupportTopic.valueOf(rs.getString("topic")),
            rs.getObject("booking_id", UUID.class), rs.getBoolean("seen"));

    private final JdbcTemplate jdbc;

    public SupportChatStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The newest {@code limit} messages before {@code seq}, oldest first. */
    public List<ChatRow> before(UUID personId, long seq, int limit) {
        List<ChatRow> newestFirst = new ArrayList<>(jdbc.query(OLDER, ROW, seq, personId, limit, personId, limit));
        Collections.reverse(newestFirst);
        return newestFirst;
    }

    /** The first {@code limit} messages after {@code seq}, oldest first. */
    public List<ChatRow> after(UUID personId, long seq, int limit) {
        return jdbc.query(NEWER, ROW, seq, personId, limit, personId, limit);
    }

    /** Their message with the app's own id, if it was saved already (ux_ticket_messages_client). */
    public Optional<ChatRow> byClientId(UUID personId, UUID clientMessageId) {
        return jdbc.query(BY_CLIENT_ID, ROW, personId, clientMessageId).stream().findFirst();
    }

    /** The id of the ticket a message of theirs goes to now, if there is one (see CURRENT). */
    public Optional<UUID> current(UUID personId, Instant resolvedSince) {
        return jdbc.query(CURRENT, (rs, i) -> rs.getObject(1, UUID.class), personId, Timestamp.from(resolvedSince))
                .stream().findFirst();
    }

    /**
     * What the chat knows of the message just written (the ticket's newest; its row is locked): the app's own id, the
     * app, the quick choice and the visit. The ticket keeps the last choice, for the team's list.
     */
    public void describe(UUID ticketId, UUID messageId, UUID clientMessageId, String app, SupportTopic topic,
                         UUID bookingId) {
        String chosen = topic == null ? null : topic.name();
        jdbc.update("UPDATE ticket_messages SET client_message_id = ?, about_app = ?, topic = ?, booking_id = ? "
                + "WHERE id = ?", clientMessageId, app, chosen, bookingId, messageId);
        if (chosen != null) {
            jdbc.update("UPDATE tickets SET topic = ? WHERE id = ?", chosen, ticketId);
        }
    }

    /** The app their newest chat message on this ticket was written in (CUSTOMER or PARTNER); empty without one. */
    public Optional<String> lastApp(UUID ticketId) {
        return jdbc.query("SELECT about_app FROM ticket_messages WHERE ticket_id = ? AND direction = 'IN' "
                        + "AND client_message_id IS NOT NULL ORDER BY seq DESC LIMIT 1",
                (rs, i) -> Optional.ofNullable(rs.getString(1)), ticketId).stream().findFirst()
                .flatMap(app -> app);
    }

    /**
     * When the person may write again: null while they wrote fewer than {@code most} messages since {@code since}, else
     * the moment of the one that has to get older first (by ix_ticket_messages_author_in).
     */
    public Instant fullSince(UUID personId, Instant since, int most) {
        return jdbc.query("SELECT created_at FROM ticket_messages WHERE author_id = ? AND direction = 'IN' "
                        + "AND created_at >= ? ORDER BY created_at DESC OFFSET ? LIMIT 1",
                (rs, i) -> rs.getTimestamp(1).toInstant(), personId, Timestamp.from(since), most - 1)
                .stream().findFirst().orElse(null);
    }
}
