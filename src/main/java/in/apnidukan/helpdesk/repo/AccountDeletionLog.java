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

    /** Whether this account was deleted by support from this ticket (a second tap answers the same). */
    public boolean deletedFrom(String ticketLabel, UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM admin_events WHERE event = ? "
                + "AND detail LIKE ?)", Boolean.class, DELETED, "ticket " + ticketLabel + ", user " + userId + "%"));
    }

    /**
     * Holds this account's deletion by support until the transaction ends, so two taps (or two support people) at
     * once delete it once: the second then finds it deleted.
     */
    public void lock(UUID userId) {
        jdbc.query("SELECT pg_advisory_xact_lock(7113, hashtext(?))", rs -> null, userId.toString());
    }
}
