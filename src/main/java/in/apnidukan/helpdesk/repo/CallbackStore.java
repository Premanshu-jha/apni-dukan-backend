package in.apnidukan.helpdesk.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * "Call me back" (priority support, V140/V141): a ticket of the owner of a Pro salon with callback_at set; one
 * waiting per person (ux_tickets_callback_waiting) until support marks it called.
 */
@Repository
public class CallbackStore {

    /** A waiting call-back: its ticket, and when they asked. */
    public record Waiting(UUID ticketId, Instant askedAt) {
    }

    private final JdbcTemplate jdbc;

    public CallbackStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** This person's asks run one after the other until the caller's transaction ends (two taps at once make one). */
    public void lock(UUID userId) {
        // 7140: this file's lock space (7101-7104 are the salon's and places')
        jdbc.query("SELECT pg_advisory_xact_lock(7140, hashtext(?))", rs -> null, userId.toString());
    }

    /** This person's waiting call-back, if any. */
    public Optional<Waiting> waiting(UUID userId) {
        return jdbc.query("SELECT id, callback_at FROM tickets WHERE requester_id = ? AND callback_at IS NOT NULL "
                        + "AND callback_done_at IS NULL",
                (rs, n) -> new Waiting(rs.getObject("id", UUID.class), rs.getTimestamp("callback_at").toInstant()),
                userId).stream().findFirst();
    }

    /**
     * The ticket is a call-back asked for at {@code at}, to be called by {@code dueAt} (asked again on a ticket of
     * before: waiting again).
     */
    public void asked(UUID ticketId, Instant at, Instant dueAt) {
        jdbc.update("UPDATE tickets SET callback_at = ?, callback_done_at = NULL, callback_due_at = ?, "
                        + "callback_attempts = 0, callback_last_attempt_at = NULL WHERE id = ?",
                Timestamp.from(at), Timestamp.from(dueAt), ticketId);
    }

    /** Support called them back; false when the ticket isn't a call-back waiting. */
    /** What a No answer did. */
    public enum NoAnswer { COUNTED, TOO_SOON, NOT_WAITING }

    /**
     * Deepak's 6: support rang and nobody answered: counted, unless the last try was after {@code onceSince} (a double
     * tap: TOO_SOON; two at once count once, the row's own condition); NOT_WAITING when it isn't a call-back waiting.
     */
    public NoAnswer noAnswer(UUID ticketId, Instant at, Instant onceSince) {
        if (jdbc.update("UPDATE tickets SET callback_attempts = callback_attempts + 1, callback_last_attempt_at = ?, "
                + "updated_at = ? WHERE id = ? AND callback_at IS NOT NULL AND callback_done_at IS NULL "
                + "AND (callback_last_attempt_at IS NULL OR callback_last_attempt_at <= ?)",
                Timestamp.from(at), Timestamp.from(at), ticketId, Timestamp.from(onceSince)) == 1) {
            return NoAnswer.COUNTED;
        }
        Boolean waiting = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM tickets WHERE id = ? "
                + "AND callback_at IS NOT NULL AND callback_done_at IS NULL)", Boolean.class, ticketId);
        return Boolean.TRUE.equals(waiting) ? NoAnswer.TOO_SOON : NoAnswer.NOT_WAITING;
    }

    /** The tries that went unanswered: count and the last, per ticket (those with none are left out). */
    public java.util.Map<UUID, Attempts> attempts(java.util.Collection<UUID> ticketIds) {
        java.util.Map<UUID, Attempts> out = new java.util.HashMap<>();
        if (ticketIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT id, callback_attempts, callback_last_attempt_at FROM tickets WHERE id = ANY(?) "
                + "AND callback_attempts > 0", ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid",
                ticketIds.toArray())), (org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(
                rs.getObject(1, UUID.class), new Attempts(rs.getInt(2), rs.getTimestamp(3).toInstant())));
        return out;
    }

    /** A call-back's unanswered tries. */
    public record Attempts(int count, Instant lastAt) {
    }

    public boolean called(UUID ticketId, Instant at) {
        return jdbc.update("UPDATE tickets SET callback_done_at = ?, updated_at = ? WHERE id = ? "
                + "AND callback_at IS NOT NULL AND callback_done_at IS NULL", Timestamp.from(at), Timestamp.from(at),
                ticketId) == 1;
    }
}
