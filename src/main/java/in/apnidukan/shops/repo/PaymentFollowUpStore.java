package in.apnidukan.shops.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * payment_follow_ups (V243): the calls to Razorpay and Google made after a webhook is answered (Tanvi's P8 and P4),
 * in the queue pattern of whatsapp_messages (Siddharth): WAITING at run_at, claimed as SENDING with claimed_at (FOR
 * UPDATE SKIP LOCKED, so two servers never take one row), then DONE, WAITING again later, or FAILED. A claim older
 * than {@link #STALE_CLAIM} is taken again (the server that had it stopped). One row per (kind, ref_id).
 */
@Repository
public class PaymentFollowUpStore {

    public enum Kind { RAZORPAY_CAPTURE, PLAY_ORDER_REFUND }

    /** After this many tries a follow-up is FAILED (the caller logs an ERROR; it is then done by hand). */
    public static final int MAX_ATTEMPTS = 30;
    static final String STALE_CLAIM = "5 minutes";

    /** A claimed follow-up; attempts counts this try. */
    public record Due(long id, Kind kind, String refId, UUID shopId, String razorpayOrderId, String purchaseToken,
                      long amountPaise, int attempts) {
    }

    private static final String COLUMNS = "id, kind, ref_id, shop_id, razorpay_order_id, purchase_token, amount_paise, "
            + "attempts";
    private static final RowMapper<Due> DUE = (rs, i) -> new Due(rs.getLong(1), Kind.valueOf(rs.getString(2)),
            rs.getString(3), rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getLong(7),
            rs.getInt(8));

    private final JdbcTemplate jdbc;

    public PaymentFollowUpStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Keeps a follow-up, due now; false when it is kept already (a replayed event, another server). */
    public boolean add(Kind kind, String refId, UUID shopId, String razorpayOrderId, String purchaseToken,
                       long amountPaise, Instant now) {
        return jdbc.update("INSERT INTO payment_follow_ups (kind, ref_id, shop_id, razorpay_order_id, purchase_token, "
                        + "amount_paise, run_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (kind, ref_id) DO NOTHING", kind.name(), refId, shopId, razorpayOrderId,
                purchaseToken, amountPaise, ts(now), ts(now)) == 1;
    }

    /**
     * Claims the follow-ups of this kind due now (and any whose claim went stale), oldest first, in one statement:
     * a row another server is claiming at the same moment is skipped, never taken twice.
     */
    public List<Due> claim(Kind kind, Instant now, int limit) {
        return jdbc.query("UPDATE payment_follow_ups SET status = 'SENDING', claimed_at = ?, attempts = attempts + 1 "
                + "WHERE id IN (SELECT id FROM payment_follow_ups WHERE kind = ? AND (status = 'WAITING' AND run_at <= ? "
                + "OR status = 'SENDING' AND claimed_at < ?::timestamptz - INTERVAL '" + STALE_CLAIM + "') "
                + "ORDER BY run_at LIMIT ? FOR UPDATE SKIP LOCKED) RETURNING " + COLUMNS, DUE, ts(now), kind.name(),
                ts(now), ts(now), limit);
    }

    /** Claims one follow-up if it is waiting (the try made right after the webhook's commit); empty otherwise. */
    public Optional<Due> claimOne(Kind kind, String refId, Instant now) {
        return jdbc.query("UPDATE payment_follow_ups SET status = 'SENDING', claimed_at = ?, attempts = attempts + 1 "
                        + "WHERE id = (SELECT id FROM payment_follow_ups WHERE kind = ? AND ref_id = ? "
                        + "AND status = 'WAITING' FOR UPDATE SKIP LOCKED) RETURNING " + COLUMNS, DUE, ts(now),
                kind.name(), refId).stream().findFirst();
    }

    /** Done; true only for the claim that held it (so what follows, such as a ledger row, is written once). */
    public boolean done(long id, Instant now) {
        return jdbc.update("UPDATE payment_follow_ups SET status = 'DONE', done_at = ?, claimed_at = NULL "
                + "WHERE id = ? AND status = 'SENDING'", ts(now), id) == 1;
    }

    /**
     * Not done this time: WAITING again after 1, 2, 4 ... minutes (at most an hour apart), or FAILED once it has had
     * {@link #MAX_ATTEMPTS} tries. Returns true when it is now FAILED.
     */
    public boolean notDone(long id, Instant now) {
        Boolean failed = jdbc.query("UPDATE payment_follow_ups SET claimed_at = NULL, "
                        + "status = CASE WHEN attempts >= ? THEN 'FAILED' ELSE 'WAITING' END, "
                        + "run_at = ?::timestamptz + make_interval(mins => LEAST(60, power(2, LEAST(attempts - 1, 6))::int)) "
                        + "WHERE id = ? AND status = 'SENDING' RETURNING status = 'FAILED'",
                (rs, i) -> rs.getBoolean(1), MAX_ATTEMPTS, ts(now), id).stream().findFirst().orElse(false);
        return Boolean.TRUE.equals(failed);
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
