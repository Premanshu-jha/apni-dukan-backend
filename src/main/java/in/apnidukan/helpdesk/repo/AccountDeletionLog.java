package in.apnidukan.helpdesk.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * M13: support's account deletions on a verified request, in the team's change log (admin_events, V154): who, when,
 * which ticket, which account and which shop. Never a phone number or an email.
 */
@Repository
public class AccountDeletionLog {

    /** The check (step 1): which account the ticket names. */
    public static final String CHECKED = "ACCOUNT_DELETION_CHECKED";
    /** The deletion (step 2). */
    public static final String DELETED = "ACCOUNT_DELETED_BY_SUPPORT";

    private final JdbcTemplate jdbc;

    public AccountDeletionLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** "ticket CLZ-1043, user <id>[, shop <id>]": ids only. */
    public static String detail(String ticketLabel, UUID userId, UUID shopId) {
        return "ticket " + ticketLabel + ", user " + userId + (shopId == null ? "" : ", shop " + shopId);
    }

    /** In the caller's transaction when there is one. */
    public void record(UUID by, String event, String detail, Instant at) {
        jdbc.update("INSERT INTO admin_events (id, at, by_user, event, phone, detail) VALUES (?, ?, ?, ?, NULL, ?)",
                UUID.randomUUID(), Timestamp.from(at), by, event, detail);
    }

    /**
     * Whether support deleted this account, from any ticket (a second tap, or the same person's other ticket, answers
     * alreadyDeleted: Sneha's L6).
     */
    public boolean deletedBySupport(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM admin_events WHERE event = ? "
                + "AND detail LIKE ?)", Boolean.class, DELETED, "ticket %, user " + userId + "%"));
    }

    /** N1: the person read back the code sent to this account's phone, on this ticket (support_deletion_codes, V190). */
    public void codeVerified(UUID ticketId, UUID userId, UUID by, Instant at) {
        jdbc.update("INSERT INTO support_deletion_codes (ticket_id, user_id, verified_by, verified_at) "
                + "VALUES (?, ?, ?, ?) ON CONFLICT (ticket_id, user_id) DO UPDATE SET verified_by = EXCLUDED.verified_by, "
                + "verified_at = EXCLUDED.verified_at", ticketId, userId, by, Timestamp.from(at));
    }

    /** N1: whether that happened on this ticket, for this account, since then. */
    public boolean codeVerifiedSince(UUID ticketId, UUID userId, Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM support_deletion_codes "
                + "WHERE ticket_id = ? AND user_id = ? AND verified_at >= ?)", Boolean.class, ticketId, userId,
                Timestamp.from(since)));
    }

    /**
     * Holds this account's deletion by support until the transaction ends, so two taps (or two support people) at
     * once delete it once: the second then finds it deleted.
     */
    public void lock(UUID userId) {
        jdbc.query("SELECT pg_advisory_xact_lock(7113, hashtext(?))", rs -> null, userId.toString());
    }
}
