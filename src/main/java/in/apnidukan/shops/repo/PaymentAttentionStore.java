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
 * Deepak's 1 (support review, 18 Dec 2026): the payment items only a person can finish, in one list for the admin's
 * By hand page, read from where each is kept:
 * <ul>
 *   <li>CAPTURE_FAILED, PLAY_ORDER_REFUND_FAILED: payment_follow_ups FAILED (a plan change's capture, a Google order
 *       of a dropped purchase to refund);</li>
 *   <li>PLAY_REFUND_REPORT: play_external_refunds FAILED or REFUSED;</li>
 *   <li>PLAY_REPORT: play_external_transactions REFUSED, NO_STATE (the salon's PIN code has no known state) or
 *       PENDING for more than 20 hours (status LATE); only those not DONE, by ix_play_external_open (V248,
 *       Siddharth's J3: its status &lt;&gt; 'DONE' written out so the planner can always match the partial index);</li>
 *   <li>CHARGE_NO_SALON, CHARGE_GONE_SHOP_UNKNOWN, CHARGE_CLOSED_NO_PAYMENT, PLAY_DROP_NO_REASON, PAID_FOR_FREE_DAYS:
 *       payment_attention rows written where the code meets them (V246, V331).</li>
 * </ul>
 * An item marked done (payment_attention.done_at) leaves the list; sending a report again takes the mark away.
 */
@Repository
public class PaymentAttentionStore {

    /** One item: what it is, its id there, the salon (if known), its state there, since when, and a detail. */
    public record Item(String kind, String refId, UUID shopId, String shopName, String status, Instant since,
                       String detail) {
    }

    /** The kinds only written to payment_attention (nothing else keeps them). */
    public static final List<String> NOTED = List.of("CHARGE_NO_SALON", "CHARGE_GONE_SHOP_UNKNOWN",
            "CHARGE_CLOSED_NO_PAYMENT", "PLAY_DROP_NO_REASON", "PAID_FOR_FREE_DAYS");

    private static final String ITEMS = """
            SELECT x.kind, x.ref_id, x.shop_id, s.name AS shop_name, x.status, x.since, x.detail FROM (
                SELECT CASE f.kind WHEN 'RAZORPAY_CAPTURE' THEN 'CAPTURE_FAILED' ELSE 'PLAY_ORDER_REFUND_FAILED' END
                           AS kind,
                       f.ref_id, coalesce(f.shop_id, c.shop_id) AS shop_id, f.status, f.run_at AS since,
                       f.razorpay_order_id AS detail
                FROM payment_follow_ups f LEFT JOIN salon_plan_changes c ON c.order_id = f.razorpay_order_id
                WHERE f.status = 'FAILED'
                UNION ALL
                SELECT 'PLAY_REFUND_REPORT', r.id, r.shop_id, r.status, r.created_at, r.transaction_id
                FROM play_external_refunds r WHERE r.status IN ('FAILED', 'REFUSED')
                UNION ALL
                SELECT 'PLAY_REPORT', t.id, t.shop_id, CASE WHEN t.status = 'PENDING' THEN 'LATE' ELSE t.status END,
                       t.created_at, t.payment_id
                FROM play_external_transactions t
                WHERE t.status <> 'DONE' AND (t.status IN ('REFUSED', 'NO_STATE')
                                              OR t.status = 'PENDING' AND t.created_at < ?)
                UNION ALL
                SELECT a.kind, a.ref_id, a.shop_id, 'OPEN', a.created_at, a.detail
                FROM payment_attention a WHERE a.done_at IS NULL
                  AND a.kind IN ('CHARGE_NO_SALON', 'CHARGE_GONE_SHOP_UNKNOWN', 'CHARGE_CLOSED_NO_PAYMENT',
                                 'PLAY_DROP_NO_REASON', 'PAID_FOR_FREE_DAYS')
            ) x LEFT JOIN shops s ON s.id = x.shop_id
            WHERE NOT EXISTS (SELECT 1 FROM payment_attention d WHERE d.kind = x.kind AND d.ref_id = x.ref_id
                              AND d.done_at IS NOT NULL)
            """;

    private static final RowMapper<Item> ITEM = (rs, i) -> new Item(rs.getString(1), rs.getString(2),
            rs.getObject(3, UUID.class), rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant(),
            rs.getString(7));

    private final JdbcTemplate jdbc;

    public PaymentAttentionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The items waiting, oldest first, at most {@code limit}; a Play report counts as late from {@code lateBefore}. */
    public List<Item> items(Instant lateBefore, int limit) {
        return jdbc.query(ITEMS + " ORDER BY x.since, x.kind, x.ref_id LIMIT ?", ITEM, ts(lateBefore), limit);
    }

    /** How many items wait (the menu's alert and the digest). */
    public long count(Instant lateBefore) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM (" + ITEMS + ") z", Long.class, ts(lateBefore));
        return n == null ? 0 : n;
    }

    /** One waiting item, if it is on the list. */
    public Optional<Item> item(String kind, String refId, Instant lateBefore) {
        return jdbc.query(ITEMS + " AND x.kind = ? AND x.ref_id = ?", ITEM, ts(lateBefore), kind, refId).stream()
                .findFirst();
    }

    /** A person finished it ({@code note}: how): off the list. Once; returns whether it was marked now. */
    public boolean done(Item item, UUID by, String note, Instant now) {
        return jdbc.update("INSERT INTO payment_attention (kind, ref_id, shop_id, created_at, done_at, done_by, done_note) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (kind, ref_id) DO UPDATE SET done_at = EXCLUDED.done_at, "
                + "done_by = EXCLUDED.done_by, done_note = EXCLUDED.done_note WHERE payment_attention.done_at IS NULL",
                item.kind(), item.refId(), item.shopId(), ts(now), ts(now), by, note) == 1;
    }

    /** A report sent again: a done mark of it goes, so if it fails again it is on the list again. */
    public void forgetDone(String kind, String refId) {
        jdbc.update("DELETE FROM payment_attention WHERE kind = ? AND ref_id = ? AND done_at IS NOT NULL", kind, refId);
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
