package in.apnidukan.shops.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * play_external_transactions: Razorpay payments made from the Play Store app (Razorpay picked on Google's choice
 * screen), to report to Google within 24 hours. Written in the transaction that records the payment, so none is
 * missed; sent by PlayReports.
 */
@Repository
public class PlayReportStore {

    /** One report waiting to go (or tried and waiting for its next try). */
    public record Pending(String id, UUID shopId, String subscriptionId, String initialId, String token,
                          int amountPaise, Instant transactionTime, String taxState, int attempts) {
    }

    private final JdbcTemplate jdbc;

    public PlayReportStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Queues the report of Razorpay payment {@code paymentId}; the same payment (or id) again, from a replayed
     * webhook, adds nothing. Returns whether it was added. {@code taxState} null (the salon's PIN code has no known
     * state): kept as NO_STATE, never sent, until the PIN code is fixed and it is sent again ({@link #resend}).
     */
    public boolean queue(String id, String paymentId, UUID shopId, String subscriptionId, String initialId,
                         String token, int amountPaise, Instant transactionTime, String taxState, Instant now) {
        return jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, razorpay_subscription_id, "
                        + "initial_id, token, amount_paise, transaction_time, tax_state, status, next_try_at, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                id, paymentId, shopId, subscriptionId, initialId, token, amountPaise, ts(transactionTime), taxState,
                taxState == null ? "NO_STATE" : "PENDING", ts(now), ts(now)) == 1;
    }

    /**
     * Deepak's 2: a report sent again by a developer once its cause is fixed (the salon's PIN code, a refusal):
     * PENDING again, due now, its tries from 0, with the state of the salon's PIN code now. Only a report not DONE.
     * Returns whether it was waiting.
     */
    public boolean resend(String id, String taxState, Instant now) {
        return jdbc.update("UPDATE play_external_transactions SET status = 'PENDING', tax_state = ?, attempts = 0, "
                + "next_try_at = ?, reported_at = NULL WHERE id = ? AND status <> 'DONE'", taxState, ts(now), id) == 1;
    }

    /** A report's salon, if the report is there and not DONE. */
    public Optional<UUID> waitingShop(String id) {
        return jdbc.queryForList("SELECT shop_id FROM play_external_transactions WHERE id = ? AND status <> 'DONE'",
                UUID.class, id).stream().findFirst();
    }

    /**
     * Deepak's 2: a refund report sent again (FAILED or REFUSED, its cause fixed): PENDING, due now, its tries and
     * its day of waiting (R3) from now. Returns whether it was one of those.
     */
    public boolean resendRefund(String id, Instant now) {
        return jdbc.update("UPDATE play_external_refunds SET status = 'PENDING', attempts = 0, next_try_at = ?, "
                + "created_at = ?, reported_at = NULL WHERE id = ? AND status IN ('FAILED', 'REFUSED')", ts(now),
                ts(now), id) == 1;
    }

    /**
     * The subscription's own first report ("s-&lt;subscription&gt;"), if it has one. Never a plan change's "d-" one,
     * though that is kept under the same subscription: a change dropped unfinished leaves the old AutoPay's charges
     * naming its own first.
     */
    public Optional<String> ownFirst(String subscriptionId) {
        return jdbc.queryForList("SELECT id FROM play_external_transactions WHERE id = ? AND initial_id IS NULL",
                String.class, "s-" + subscriptionId).stream().findFirst();
    }

    /**
     * The salon's first report made with Google's token {@code token}: a plan change's subscription carries on with
     * the change's token (a promoted subscription, or a card's changed in place), so its payments name that first
     * one (each with its own new id). Only this salon's: a token another salon reported never names its payments.
     */
    public Optional<String> initialOfToken(UUID shopId, String token) {
        return jdbc.queryForList("SELECT id FROM play_external_transactions WHERE token = ? AND shop_id = ? "
                + "AND initial_id IS NULL ORDER BY created_at LIMIT 1", String.class, token, shopId).stream()
                .findFirst();
    }

    /** Whether any report (any salon's) was made with this token: Google takes each token for one purchase only. */
    public boolean tokenReported(String token) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM play_external_transactions WHERE token = ?)",
                Boolean.class, token);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * Claims the reports due now for this round: their next try moves to {@code claimedUntil} in the same statement
     * (SKIP LOCKED), so another server's round never takes the same ones, and one this round doesn't finish (the
     * server stopped) comes back by itself. Firsts before later ones (Google needs the first before it accepts a
     * charge naming it), oldest first.
     */
    public List<Pending> claimDue(Instant now, Instant claimedUntil, int limit) {
        // Siddharth's J1: = ANY(ARRAY(...)) takes the ids once (an IN (subquery ... LIMIT) may be run again by the
        // plan and claim more than the limit); RETURNING keeps no order, so the CTE's rows are ordered
        return jdbc.query("WITH c AS (UPDATE play_external_transactions SET next_try_at = ? WHERE id = ANY(ARRAY("
                        + "SELECT id FROM play_external_transactions WHERE status = 'PENDING' AND next_try_at <= ? "
                        + "ORDER BY (initial_id IS NOT NULL), next_try_at LIMIT ? FOR UPDATE SKIP LOCKED)) "
                        + "RETURNING id, shop_id, razorpay_subscription_id, initial_id, token, amount_paise, "
                        + "transaction_time, tax_state, attempts) "
                        + "SELECT * FROM c ORDER BY (initial_id IS NOT NULL), transaction_time, id",
                (rs, i) -> new Pending(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getInt(6), rs.getTimestamp(7).toInstant(), rs.getString(8), rs.getInt(9)),
                ts(claimedUntil), ts(now), limit);
    }

    /** The status (PENDING, DONE or REFUSED) of the first report another one names. */
    public Optional<String> initialStatus(String initialId) {
        return jdbc.queryForList("SELECT status FROM play_external_transactions WHERE id = ?", String.class, initialId)
                .stream().findFirst();
    }

    public void done(String id, Instant now) {
        jdbc.update("UPDATE play_external_transactions SET status = 'DONE', reported_at = ?, "
                + "attempts = attempts + 1 WHERE id = ?", ts(now), id);
    }

    /** Try again at {@code next}. */
    public void retry(String id, Instant next) {
        jdbc.update("UPDATE play_external_transactions SET attempts = attempts + 1, next_try_at = ? WHERE id = ?",
                ts(next), id);
    }

    /** Google refused it for good (logged): kept for a person to look at. */
    public void refused(String id, Instant now) {
        jdbc.update("UPDATE play_external_transactions SET status = 'REFUSED', attempts = attempts + 1, "
                + "reported_at = ? WHERE id = ?", ts(now), id);
    }

    /** How many have been waiting since before {@code before} (logged: Google wants each within 24 hours). */
    public int waitingOlderThan(Instant before) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM play_external_transactions WHERE status = 'PENDING' "
                + "AND created_at < ?", Integer.class, ts(before));
        return n == null ? 0 : n;
    }

    // ---------- Tanvi's P2: refunds of reported payments (play_external_refunds, V243) ----------

    /** The report of a Razorpay payment, if one was made for it (any status). */
    public record Report(String id, UUID shopId, int amountPaise, String status) {
    }

    /** One refund report waiting to go. */
    public record RefundPending(String id, String transactionId, int amountPaise, boolean full, Instant refundTime,
                                int attempts, Instant createdAt) {
    }

    public Optional<Report> forPayment(String paymentId) {
        return jdbc.query("SELECT id, shop_id, amount_paise, status FROM play_external_transactions WHERE payment_id = ?",
                (rs, i) -> new Report(rs.getString(1), rs.getObject(2, UUID.class), rs.getInt(3), rs.getString(4)),
                paymentId).stream().findFirst();
    }

    /** Queues a refund report; the same id again (another event about the same refund) adds nothing. */
    public boolean queueRefund(String id, String transactionId, String paymentId, UUID shopId, int amountPaise,
                               boolean full, Instant refundTime, Instant now) {
        return jdbc.update("INSERT INTO play_external_refunds (id, transaction_id, payment_id, shop_id, amount_paise, "
                        + "full_refund, refund_time, next_try_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT DO NOTHING", id, transactionId, paymentId, shopId, amountPaise, full,
                ts(refundTime), ts(now), ts(now)) == 1;
    }

    /** Claims the refund reports due now for this round (as claimDue). */
    public List<RefundPending> claimRefunds(Instant now, Instant claimedUntil, int limit) {
        return jdbc.query("WITH c AS (UPDATE play_external_refunds SET next_try_at = ? WHERE id = ANY(ARRAY(SELECT id "
                        + "FROM play_external_refunds WHERE status = 'PENDING' AND next_try_at <= ? ORDER BY next_try_at "
                        + "LIMIT ? FOR UPDATE SKIP LOCKED)) RETURNING id, transaction_id, amount_paise, full_refund, "
                        + "refund_time, attempts, created_at) SELECT * FROM c ORDER BY created_at, id",
                (rs, i) -> new RefundPending(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getBoolean(4),
                        rs.getTimestamp(5).toInstant(), rs.getInt(6), rs.getTimestamp(7).toInstant()),
                ts(claimedUntil), ts(now), limit);
    }

    public void refundFinished(String id, String status, Instant now) {
        jdbc.update("UPDATE play_external_refunds SET status = ?, reported_at = ?, attempts = attempts + 1 WHERE id = ?",
                status, ts(now), id);
    }

    /**
     * Google didn't answer this try: tried again at {@code next}, or FAILED once it has had {@code maxAttempts} tries
     * (Siddharth's G3: the caller logs an ERROR, it is reported by hand). Returns true when it is now FAILED.
     */
    public boolean refundRetry(String id, Instant next, int maxAttempts) {
        Boolean failed = jdbc.query("UPDATE play_external_refunds SET attempts = attempts + 1, next_try_at = ?, "
                        + "status = CASE WHEN attempts + 1 >= ? THEN 'FAILED' ELSE status END "
                        + "WHERE id = ? AND status = 'PENDING' RETURNING status = 'FAILED'",
                (rs, i) -> rs.getBoolean(1), ts(next), maxAttempts, id).stream().findFirst().orElse(false);
        return Boolean.TRUE.equals(failed);
    }

    /** R3: a refund report that waited too long for its payment's own report: FAILED (reported by hand). */
    public boolean refundGivenUp(String id) {
        return jdbc.update("UPDATE play_external_refunds SET status = 'FAILED' WHERE id = ? AND status = 'PENDING'",
                id) == 1;
    }

    /** G3: waiting for the payment's own report to be DONE at Google, not a try: asked again at {@code next}. */
    public void refundWait(String id, Instant next) {
        jdbc.update("UPDATE play_external_refunds SET next_try_at = ? WHERE id = ? AND status = 'PENDING'", ts(next),
                id);
    }

    /** G4, the nightly delete: at most {@code limit} refund reports DONE or REFUSED before {@code before}. */
    public int forgetReportedRefunds(Instant before, int limit) {
        return jdbc.update("DELETE FROM play_external_refunds WHERE ctid IN (SELECT ctid FROM play_external_refunds "
                + "WHERE status IN ('DONE', 'REFUSED') AND reported_at < ? LIMIT ?)", ts(before), limit);
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
