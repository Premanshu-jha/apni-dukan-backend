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
 * salon_plan_changes (V121): a salon's plan change on Razorpay, waiting next to its live subscription until the new
 * one is authenticated (PlanChanges); subscription_refunds_due: payments to give back in full (two charges for the same
 * month, a difference paid too late). At most one change waits per salon (a unique index); every write here is made
 * with the salon's subscription row locked (SubscriptionStore.lock), so changes of one salon happen one at a time.
 */
@Repository
public class PlanChangeStore {

    /** Waiting: still to be paid, approved or confirmed. */
    public static final List<String> WAITING = List.of("OPEN", "PAID", "APPROVED");

    /** One change. */
    public record Change(UUID id, UUID shopId, String fromPlan, String toPlan, String status, long amountPaise,
                         int daysLeft, int cycleDays, Instant periodEnd, String mode, String orderId, String paymentId,
                         Instant paidAt, String subscriptionId, Instant subscriptionMadeAt, Instant approvedAt,
                         Instant creatingSince, Instant createdAt) {

        public boolean waiting() {
            return WAITING.contains(status);
        }

        /** A card's AutoPay, updated in place (no new subscription). */
        public boolean card() {
            return "CARD".equals(mode);
        }

        /**
         * In progress, so another phone's different pick is refused: the difference paid, or the new AutoPay approved,
         * and not yet confirmed. When it was: the payment's or the approval's time.
         */
        public Instant startedAt() {
            if ("APPROVED".equals(status)) {
                return approvedAt;
            }
            return "PAID".equals(status) ? paidAt : null;
        }
    }

    private static final String COLUMNS = "id, shop_id, from_plan, to_plan, status, amount_paise, days_left, "
            + "cycle_days, period_end, mode, order_id, payment_id, paid_at, subscription_id, subscription_made_at, "
            + "approved_at, creating_since, created_at";

    private static final RowMapper<Change> CHANGE = (rs, i) -> new Change(rs.getObject("id", UUID.class),
            rs.getObject("shop_id", UUID.class), rs.getString("from_plan"), rs.getString("to_plan"),
            rs.getString("status"), rs.getLong("amount_paise"), rs.getInt("days_left"), rs.getInt("cycle_days"),
            rs.getTimestamp("period_end").toInstant(), rs.getString("mode"), rs.getString("order_id"), rs.getString("payment_id"),
            instant(rs.getTimestamp("paid_at")), rs.getString("subscription_id"),
            instant(rs.getTimestamp("subscription_made_at")), instant(rs.getTimestamp("approved_at")),
            instant(rs.getTimestamp("creating_since")), rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    public PlanChangeStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The salon's waiting change, if any. */
    public Optional<Change> waiting(UUID shopId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE shop_id = ? "
                + "AND status IN ('OPEN', 'PAID', 'APPROVED')", CHANGE, shopId).stream().findFirst();
    }

    public Optional<Change> find(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE id = ?", CHANGE, id).stream()
                .findFirst();
    }

    /** The change whose new subscription this is. */
    public Optional<Change> bySubscription(String subscriptionId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE subscription_id = ?", CHANGE,
                subscriptionId).stream().findFirst();
    }

    /** Whether this subscription came from a plan change that made it the salon's (DONE). */
    public boolean promoted(String subscriptionId) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_plan_changes WHERE subscription_id = ? "
                + "AND status = 'DONE')", Boolean.class, subscriptionId);
        return Boolean.TRUE.equals(yes);
    }

    /** The change whose difference order this is. */
    public Optional<Change> byOrder(String orderId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE order_id = ?", CHANGE, orderId)
                .stream().findFirst();
    }

    /** A new change, OPEN, with its quote, marked as being made by this server ({@code now}). */
    public void open(UUID id, UUID shopId, String fromPlan, String toPlan, long amountPaise, int daysLeft,
                     int cycleDays, Instant periodEnd, String mode, Instant now) {
        jdbc.update("INSERT INTO salon_plan_changes (id, shop_id, from_plan, to_plan, status, amount_paise, days_left, "
                        + "cycle_days, period_end, mode, creating_since, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?, ?, ?)",
                id, shopId, fromPlan, toPlan, amountPaise, daysLeft, cycleDays, ts(periodEnd), mode, ts(now), ts(now),
                ts(now));
    }

    /** Razorpay won't change the card's AutoPay in place: the change goes on as a new AutoPay (approved anew). */
    public void mandate(UUID id, Instant now) {
        jdbc.update("UPDATE salon_plan_changes SET mode = 'MANDATE', creating_since = NULL, updated_at = ? WHERE id = ?",
                ts(now), id);
    }

    /** A card change whose AutoPay Razorpay still has to update (the update didn't go through yet). */
    public List<Change> cardsToUpdate(int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE mode = 'CARD' AND status = 'PAID' "
                + "ORDER BY paid_at LIMIT ?", CHANGE, limit);
    }

    /** Marks this server asking Razorpay for the change's order or subscription. */
    public void markCreating(UUID id, Instant now) {
        jdbc.update("UPDATE salon_plan_changes SET creating_since = ?, updated_at = ? WHERE id = ?", ts(now), ts(now),
                id);
    }

    /** That ask is over (made or failed): another may start. Only its own mark. */
    public void clearCreating(UUID id, Instant markedAt, Instant now) {
        jdbc.update("UPDATE salon_plan_changes SET creating_since = NULL, updated_at = ? WHERE id = ? "
                + "AND creating_since = ?", ts(now), id, ts(markedAt));
    }

    /** Razorpay made the difference's order; only while this server's mark is on and the change still waits. */
    public boolean saveOrder(UUID id, String orderId, Instant markedAt, Instant now) {
        return jdbc.update("UPDATE salon_plan_changes SET order_id = ?, creating_since = NULL, updated_at = ? "
                + "WHERE id = ? AND creating_since = ? AND status = 'OPEN' AND order_id IS NULL", orderId, ts(now), id,
                ts(markedAt)) == 1;
    }

    /** Razorpay made the new subscription; only while this server's mark is on and the change still waits. */
    public boolean saveSubscription(UUID id, String subscriptionId, Instant markedAt, Instant now) {
        return jdbc.update("UPDATE salon_plan_changes SET subscription_id = ?, subscription_made_at = ?, "
                + "creating_since = NULL, updated_at = ? WHERE id = ? AND creating_since = ? "
                + "AND status IN ('OPEN', 'PAID') AND subscription_id IS NULL", subscriptionId, ts(now), ts(now), id,
                ts(markedAt)) == 1;
    }

    /** The difference was paid by this payment. */
    public void paid(UUID id, String paymentId, Instant at, Instant now) {
        jdbc.update("UPDATE salon_plan_changes SET status = 'PAID', payment_id = ?, paid_at = ?, updated_at = ? "
                + "WHERE id = ? AND status = 'OPEN'", paymentId, ts(at), ts(now), id);
    }

    /** The checkout's signed answer: approved, waiting for Razorpay's webhook. */
    public void approved(UUID id, Instant now) {
        jdbc.update("UPDATE salon_plan_changes SET status = 'APPROVED', approved_at = ?, updated_at = ? "
                + "WHERE id = ? AND status IN ('OPEN', 'PAID')", ts(now), ts(now), id);
    }

    /** DONE, REPLACED or DROPPED (from a waiting status only). Returns whether it changed. */
    public boolean end(UUID id, String status, Instant now) {
        return jdbc.update("UPDATE salon_plan_changes SET status = ?, creating_since = NULL, updated_at = ? "
                + "WHERE id = ? AND status IN ('OPEN', 'PAID', 'APPROVED')", status, ts(now), id) == 1;
    }

    /** The Play Store app's token for this change (user choice billing), latest kept; see V122. */
    public void saveAppToken(UUID id, String token) {
        jdbc.update("UPDATE salon_plan_changes SET app_billing_token = ? WHERE id = ?", token, id);
    }

    /** Whether another change (any salon's) has this token: Google takes each token for one purchase only. */
    public boolean tokenTakenByOther(String token, UUID id) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_plan_changes WHERE app_billing_token = ? "
                + "AND id <> ?)", Boolean.class, token, id);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * Whether the salon's card AutoPay was changed in place in the Play Store app with this token (a card change DONE
     * with it): its later charges go on from that change's report.
     */
    public boolean cardChangedWithToken(UUID shopId, String token) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_plan_changes WHERE shop_id = ? "
                + "AND mode = 'CARD' AND status = 'DONE' AND app_billing_token = ?)", Boolean.class, shopId, token);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * Google refused the first report made with this token: the salon's changes no longer carry it, so a later
     * promotion doesn't make their subscription the app's (the token stays in the refused report, so it is never
     * taken again).
     */
    public void forgetAppToken(UUID shopId, String token) {
        jdbc.update("UPDATE salon_plan_changes SET app_billing_token = NULL WHERE shop_id = ? "
                + "AND app_billing_token = ?", shopId, token);
    }

    /** The change's Play Store app token, if it was made there after Razorpay was picked on Google's screen. */
    public Optional<String> appToken(UUID id) {
        return jdbc.queryForList("SELECT app_billing_token FROM salon_plan_changes WHERE id = ? "
                + "AND app_billing_token IS NOT NULL", String.class, id).stream().findFirst();
    }

    /**
     * The salon's latest dropped or replaced change with money on it (its difference paid, in time or too late: a
     * replaced change's only after it was replaced, so it goes back) whose month isn't over yet ({@code period_end}
     * after {@code now}), if any: what the Subscription screen says about that money.
     */
    public Optional<Change> droppedWithMoney(UUID shopId, Instant now) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE shop_id = ? "
                + "AND status IN ('DROPPED', 'REPLACED') "
                + "AND payment_id IS NOT NULL AND period_end > ? ORDER BY updated_at DESC LIMIT 1", CHANGE,
                shopId, ts(now)).stream().findFirst();
    }

    /** A difference paid after its change was over (refunded): the payment is noted on the change, if it has none. */
    public void notePayment(UUID id, String paymentId, Instant paidAt) {
        jdbc.update("UPDATE salon_plan_changes SET payment_id = ?, paid_at = ? WHERE id = ? AND payment_id IS NULL "
                + "AND status NOT IN ('OPEN', 'PAID', 'APPROVED')", paymentId, ts(paidAt), id);
    }

    /** A refund due for this payment: its amount and when it went (null: not yet). */
    public record Refund(long amountPaise, Instant refundedAt) {
    }

    public Optional<Refund> refund(String paymentId) {
        return jdbc.query("SELECT amount_paise, refunded_at FROM subscription_refunds_due WHERE payment_id = ?",
                (rs, i) -> new Refund(rs.getLong(1), instant(rs.getTimestamp(2))), paymentId).stream().findFirst();
    }

    /** Waiting changes whose next charge is due before {@code before} (too close to promote any more). */
    public List<Change> dueBefore(Instant before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE status IN ('OPEN', 'PAID', "
                + "'APPROVED') AND period_end <= ? ORDER BY period_end LIMIT ?", CHANGE, ts(before), limit);
    }

    /** Approved changes Razorpay hasn't confirmed since before {@code before} (a webhook lost on the way). */
    public List<Change> approvedBefore(Instant before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE status = 'APPROVED' "
                + "AND approved_at <= ? ORDER BY approved_at LIMIT ?", CHANGE, ts(before), limit);
    }

    // ---------- payments to give back ----------

    /** A payment to refund in full; once only per payment. Returns whether it was added. */
    public boolean refundDue(String paymentId, UUID shopId, long amountPaise, String reason, Instant now) {
        return jdbc.update("INSERT INTO subscription_refunds_due (payment_id, shop_id, amount_paise, reason, created_at) "
                + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (payment_id) DO NOTHING", paymentId, shopId, amountPaise, reason,
                ts(now)) == 1;
    }

    /** A refund still to make. */
    public record RefundDue(String paymentId, long amountPaise) {
    }

    /**
     * The receipt and X-Refund-Idempotency key for a refund's next try: "<payment id>-1", then "-2", "-3"... after
     * each refund.failed (a failed refund's key is never sent again).
     */
    public static String receipt(String paymentId, int failures) {
        return paymentId + "-" + (failures + 1);
    }

    /** Refunds still to make that no server took since {@code before}, oldest first. */
    public List<RefundDue> refundsDue(Instant before, int limit) {
        return jdbc.query("SELECT payment_id, amount_paise FROM subscription_refunds_due WHERE refunded_at IS NULL "
                        + "AND settled_by IS NULL AND (tried_at IS NULL OR tried_at < ?) ORDER BY created_at LIMIT ?",
                (rs, i) -> new RefundDue(rs.getString(1), rs.getLong(2)), ts(before), limit);
    }

    /**
     * This server takes the refund to send now: only if it is still due and no server took it since {@code before}
     * (the after-commit try and the job never send it at the same moment). Returns its refund.failed count if taken
     * (for its receipt), empty if not.
     */
    public Optional<Integer> claimRefund(String paymentId, Instant now, Instant before) {
        return jdbc.queryForList("UPDATE subscription_refunds_due SET tried_at = ?, attempts = attempts + 1 "
                + "WHERE payment_id = ? AND refunded_at IS NULL AND settled_by IS NULL "
                + "AND (tried_at IS NULL OR tried_at < ?) RETURNING failures", Integer.class, ts(now), paymentId, ts(before)).stream().findFirst();
    }

    /** Razorpay took the refund (or the payment is refunded already). */
    public void refunded(String paymentId, Instant now) {
        jdbc.update("UPDATE subscription_refunds_due SET refunded_at = ? WHERE payment_id = ? AND refunded_at IS NULL",
                ts(now), paymentId);
    }

    /** Why this payment is kept to refund, if it is. */
    public Optional<String> refundReason(String paymentId) {
        return jdbc.queryForList("SELECT reason FROM subscription_refunds_due WHERE payment_id = ?", String.class,
                paymentId).stream().findFirst();
    }

    /** The salon's payments kept to refund (refunded or not). */
    public java.util.Set<String> refundsOf(UUID shopId) {
        return new java.util.HashSet<>(jdbc.queryForList("SELECT payment_id FROM subscription_refunds_due "
                + "WHERE shop_id = ?", String.class, shopId));
    }

    /** Whether this payment is one to refund (kept in subscription_refunds_due, refunded or not). */
    public boolean refundKept(String paymentId) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM subscription_refunds_due WHERE payment_id = ?)",
                Boolean.class, paymentId);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * A refund that isn't going through: not refunded, and Razorpay failed it at least once or it was tried
     * {@code tries} times or more (the admin website's list, newest first).
     */
    /** @param paidElsewherePaise what Razorpay already refunds of it, when less than the amount (V247); else null */
    public record Failing(String paymentId, UUID shopId, String shopName, long amountPaise, String reason, int attempts,
                          int failures, Instant createdAt, Instant triedAt, Long paidElsewherePaise) {
    }

    private static final String FAILING = "FROM subscription_refunds_due d LEFT JOIN shops s ON s.id = d.shop_id "
            + "WHERE d.refunded_at IS NULL AND d.settled_by IS NULL "
            + "AND (d.failures > 0 OR d.attempts >= ? OR d.paid_elsewhere_paise IS NOT NULL)";

    public List<Failing> failing(int tries, int limit) {
        return jdbc.query("SELECT d.payment_id, d.shop_id, s.name, d.amount_paise, d.reason, d.attempts, d.failures, "
                        + "d.created_at, d.tried_at, d.paid_elsewhere_paise " + FAILING
                        + " ORDER BY d.created_at DESC LIMIT ?",
                (rs, i) -> new Failing(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3), rs.getLong(4),
                        rs.getString(5), rs.getInt(6), rs.getInt(7), instant(rs.getTimestamp(8)),
                        instant(rs.getTimestamp(9)), (Long) rs.getObject(10)), tries, limit);
    }

    /**
     * A part of this payment's refund is already at Razorpay (made in its dashboard): {@code paise} of it. The row
     * stays to make, on the failing list as part-paid; it is done once Razorpay's refunds cover it.
     */
    public boolean paidElsewhere(String paymentId, long paise) {
        // Returns whether the figure changed (Siddharth's J2: its ERROR is logged only then)
        return jdbc.update("UPDATE subscription_refunds_due SET paid_elsewhere_paise = ? WHERE payment_id = ? "
                + "AND refunded_at IS NULL AND paid_elsewhere_paise IS DISTINCT FROM ?", paise, paymentId, paise) == 1;
    }

    public long failingCount(int tries) {
        Long n = jdbc.queryForObject("SELECT count(*) " + FAILING, Long.class, tries);
        return n == null ? 0 : n;
    }

    /** How many times this refund was tried so far. */
    public int attempts(String paymentId) {
        Integer n = jdbc.queryForList("SELECT attempts FROM subscription_refunds_due WHERE payment_id = ?",
                Integer.class, paymentId).stream().findFirst().orElse(0);
        return n == null ? 0 : n;
    }

    /** What settling a refund by hand did. */
    public enum Settled { DONE, NOT_FAILING, TRYING }

    /** A refund still to make, as settling it by hand needs it. */
    public record Due(String paymentId, long amountPaise) {
    }

    /** The refund, if it is still to make (not refunded, not settled by hand). */
    public Optional<Due> due(String paymentId) {
        return jdbc.query("SELECT payment_id, amount_paise FROM subscription_refunds_due WHERE payment_id = ? "
                        + "AND refunded_at IS NULL AND settled_by IS NULL",
                (rs, i) -> new Due(rs.getString(1), rs.getLong(2)), paymentId).stream().findFirst();
    }

    /**
     * A super admin paid a failing refund back by hand ({@code note}: how): done, no more tries. Never while a try
     * may be on its way to Razorpay (taken since {@code triedBefore}: TRYING), and claimRefund never takes it after
     * (the same row, the same condition: one of the two wins). NOT_FAILING when it isn't one still to refund.
     */
    public Settled settledByHand(String paymentId, UUID by, String note, Instant now, Instant triedBefore) {
        if (jdbc.update("UPDATE subscription_refunds_due SET refunded_at = ?, settled_by = ?, settled_note = ? "
                + "WHERE payment_id = ? AND refunded_at IS NULL AND settled_by IS NULL "
                + "AND (tried_at IS NULL OR tried_at < ?)", ts(now), by, note, paymentId, ts(triedBefore)) == 1) {
            return Settled.DONE;
        }
        return due(paymentId).isPresent() ? Settled.TRYING : Settled.NOT_FAILING;
    }

    /**
     * Razorpay says our refund failed (refund.failed): due again, at once. Returns whether it is one of ours still to
     * make: one settled by hand stays settled (paid back already: trying again would pay twice).
     */
    public boolean refundFailed(String paymentId) {
        return jdbc.update("UPDATE subscription_refunds_due SET refunded_at = NULL, tried_at = NULL, "
                + "failures = failures + 1 WHERE payment_id = ? AND settled_by IS NULL", paymentId) == 1;
    }

    /**
     * Siddharth's J4: the refunds taken as done since {@code since} (not settled by hand), after {@code afterPaymentId}
     * in payment id order, at most {@code limit}: the nightly backstop's page.
     */
    public List<Refunded> refundedSince(Instant since, String afterPaymentId, int limit) {
        return jdbc.query("SELECT payment_id, amount_paise, failures FROM subscription_refunds_due WHERE refunded_at >= ? "
                + "AND settled_by IS NULL AND payment_id > ? ORDER BY payment_id LIMIT ?",
                (rs, i) -> new Refunded(rs.getString(1), rs.getLong(2), rs.getInt(3)), ts(since), afterPaymentId, limit);
    }

    /** A refund taken as done: its payment, amount, and refund.failed count (its last receipt: {@link #receipt}). */
    public record Refunded(String paymentId, long amountPaise, int failures) {
    }

    /**
     * J4: a refund taken as done whose refund Razorpay no longer has (processed or on its way): due again at once, as
     * refund.failed makes it. Only while it is still taken as done and not settled by hand; returns whether it was.
     */
    public boolean reopenRefunded(String paymentId) {
        return jdbc.update("UPDATE subscription_refunds_due SET refunded_at = NULL, tried_at = NULL, "
                + "failures = failures + 1 WHERE payment_id = ? AND refunded_at IS NOT NULL AND settled_by IS NULL",
                paymentId) == 1;
    }

    /** Whether this refund was settled by hand (a refund.failed for it then changes nothing). */
    public boolean settledByHand(String paymentId) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM subscription_refunds_due WHERE payment_id = ? "
                + "AND settled_by IS NOT NULL)", Boolean.class, paymentId);
        return Boolean.TRUE.equals(yes);
    }

    // ---------- reminders ----------

    /** Unfinished changes (OPEN or PAID, not approved) closing before {@code before}, not reminded yet. */
    public List<Change> remindersDue(Instant before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_plan_changes WHERE status IN ('OPEN', 'PAID') "
                + "AND reminded_at IS NULL AND period_end <= ? ORDER BY period_end LIMIT ?", CHANGE, ts(before), limit);
    }

    /** Marks the reminder sent, once (another server, or the change moved on: false). */
    public boolean reminded(UUID id, Instant now) {
        return jdbc.update("UPDATE salon_plan_changes SET reminded_at = ? WHERE id = ? AND reminded_at IS NULL "
                + "AND status IN ('OPEN', 'PAID')", ts(now), id) == 1;
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
