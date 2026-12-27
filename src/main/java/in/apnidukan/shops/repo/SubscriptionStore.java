package in.apnidukan.shops.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * salon_subscriptions (V65): each salon's trial, what Razorpay was paid for, and until when customers can book it.
 * razorpay_events: the webhooks already handled.
 */
@Repository
public class SubscriptionStore {

    /** After access ends, this long before the salon is hidden from customers (the grace to pay). */
    public static final Duration GRACE = Duration.ofDays(3);
    /**
     * AutoPay counts as running until this long after access ended (or after it was set up, if that is later: paying
     * once the trial is over) without a charge arriving (Razorpay charges at once or at the period's end and tells us
     * within minutes): later, the salon is treated as unpaid again, so the owner sees it, gets the reminders and can
     * pay another way, instead of being hidden while the app says "AutoPay on".
     */
    public static final Duration AUTOPAY_LATE = Duration.ofDays(1);
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    /** trialsFrom: {@link #bookableAfter} in SQL, of the new trial end (?) or the paid end if later. */
    private static final String TRIALS_FROM = "UPDATE salon_subscriptions SET trial_ends_at = ?, bookable_until = "
            + "((date_trunc('day', (GREATEST(?::timestamptz, COALESCE(paid_until, ?::timestamptz)) + INTERVAL '3 days') "
            + "AT TIME ZONE 'Asia/Kolkata') + INTERVAL '1 day') AT TIME ZONE 'Asia/Kolkata'), "
            + "notice_level = 0, notice_for = NULL, updated_at = ? WHERE trial_ends_at < ?";
    /**
     * In SQL: AutoPay set up and not overdue as of the ? (now), or a Google Play subscription renewing by itself and
     * not more than a day past its end as of the second ? (now again), and not in Google's grace period or account
     * hold (the renewal failed and Google is retrying it: Neha's N1, as {@link Row#playRenewing}). Never NULL
     * (Siddharth's F5: a NULL play_expires_at is "not renewing", as playRenewing says, so NOT of it holds too).
     * AnalyticsStore's "renewing" is built from it ({@link #AUTOPAY_RUNNING_SQL}, F4), so the two never drift.
     */
    private static final String AUTOPAY_RUNNING = "((COALESCE(razorpay_status, '') IN ('AUTHENTICATED', 'ACTIVE') "
            + "AND GREATEST(trial_ends_at, COALESCE(paid_until, trial_ends_at), "
            + "COALESCE(subscription_made_at, trial_ends_at)) + INTERVAL '1 day' > ?) "
            + "OR COALESCE(play_auto_renewing AND play_expires_at + INTERVAL '1 day' > ? "
            + "AND COALESCE(play_state, '') NOT IN ('" + Row.PLAY_GRACE + "', '" + Row.PLAY_HOLD + "'), false))";

    /**
     * {@link #AUTOPAY_RUNNING} for other reads of salon_subscriptions' columns (unqualified): two parameters, both
     * now. As {@link Row#autoPayOn}: Razorpay's AutoPay not overdue, or Google renewing by itself outside its grace
     * period and account hold.
     */
    public static final String AUTOPAY_RUNNING_SQL = AUTOPAY_RUNNING;

    /**
     * When customers stop finding a salon whose access ends at {@code access}: the end of the third day after it,
     * India time (midnight starting the next day), so "pay by <day>" holds for that whole day.
     */
    public static Instant bookableAfter(Instant access) {
        return access.plus(GRACE).atZone(INDIA).toLocalDate().plusDays(1).atStartOfDay(INDIA).toInstant();
    }

    /**
     * One salon's row.
     * @param accessUntil   the later of the trial's end and the paid-up end
     * @param bookableUntil {@link #bookableAfter} accessUntil
     */
    public record Row(UUID shopId, Instant trialEndsAt, Instant paidUntil, Instant accessUntil, Instant bookableUntil,
                      String subscriptionId, Instant subscriptionMadeAt, String razorpayStatus,
                      Instant razorpayStatusAt, Instant creatingSince, int noticeLevel, Instant noticeFor,
                      boolean playAutoRenewing, Instant playExpiresAt, String playToken, Instant playPaidUntil,
                      String playState, String plan, String paidPlan, String playPlan, String playNextPlan,
                      String playProduct, Instant playAppSeenAt) {

        /** A row without a Google Play subscription (everything before the Play Store app). */
        public Row(UUID shopId, Instant trialEndsAt, Instant paidUntil, Instant accessUntil, Instant bookableUntil,
                   String subscriptionId, Instant subscriptionMadeAt, String razorpayStatus, Instant razorpayStatusAt,
                   Instant creatingSince, int noticeLevel, Instant noticeFor) {
            this(shopId, trialEndsAt, paidUntil, accessUntil, bookableUntil, subscriptionId, subscriptionMadeAt,
                    razorpayStatus, razorpayStatusAt, creatingSince, noticeLevel, noticeFor, false, null, null, null, null,
                    null, null, null, null, null, null);
        }

        /** The same row with these plans (salon_subscriptions.plan, paid_plan) and Play Store app mark (tests). */
        public Row withPlans(String plan, String paidPlan, Instant playAppSeenAt) {
            return new Row(shopId, trialEndsAt, paidUntil, accessUntil, bookableUntil, subscriptionId,
                    subscriptionMadeAt, razorpayStatus, razorpayStatusAt, creatingSince, noticeLevel, noticeFor,
                    playAutoRenewing, playExpiresAt, playToken, playPaidUntil, playState, plan, paidPlan, playPlan,
                    playNextPlan, playProduct, playAppSeenAt);
        }

        /** Google Play's states while a renewal failed and Google is retrying it. */
        public static final String PLAY_GRACE = "SUBSCRIPTION_STATE_IN_GRACE_PERIOD";
        public static final String PLAY_HOLD = "SUBSCRIPTION_STATE_ON_HOLD";

        /**
         * A Google Play subscription renews by itself and isn't more than {@link #AUTOPAY_LATE} past its end (Google
         * tells us of each renewal within minutes): counts as AutoPay running. Not while Google is retrying a failed
         * renewal ({@link #playRetrying}: Neha's N1): the paid time doesn't move then, so the salon gets the
         * failed-AutoPay notices, may pay another way, and is hidden on the normal day if nothing is paid.
         */
        public boolean playRenewing(Instant now) {
            return playAutoRenewing && !playRetrying() && playExpiresAt != null
                    && now.isBefore(playExpiresAt.plus(AUTOPAY_LATE));
        }

        /** Google Play couldn't take the renewal and is retrying it: its grace period or account hold. */
        public boolean playRetrying() {
            return PLAY_GRACE.equals(playState) || PLAY_HOLD.equals(playState);
        }

        /** AutoPay was approved and Razorpay hasn't said it stopped (AUTHENTICATED or ACTIVE). */
        public boolean autoPaySetUp() {
            return "AUTHENTICATED".equals(razorpayStatus) || "ACTIVE".equals(razorpayStatus);
        }

        /**
         * AutoPay is running (Razorpay will charge by itself): no reminders, nothing to pay. Not once a charge is
         * more than {@link #AUTOPAY_LATE} overdue (a lost webhook, a mandate stopped without word), counted from the
         * period's end or, when set up after it, from then.
         */
        public boolean autoPayOn(Instant now) {
            Instant from = subscriptionMadeAt != null && subscriptionMadeAt.isAfter(accessUntil)
                    ? subscriptionMadeAt : accessUntil;
            return autoPaySetUp() && now.isBefore(from.plus(AUTOPAY_LATE)) || playRenewing(now);
        }

        /**
         * The last AutoPay charge failed (Razorpay retrying, or it gave up), or one is overdue; or Google Play
         * couldn't take a renewal (its grace period or account hold: the owner fixes the payment method in the Play
         * Store).
         */
        public boolean autoPayFailed(Instant now) {
            return "PENDING".equals(razorpayStatus) || "HALTED".equals(razorpayStatus)
                    || autoPaySetUp() && !autoPayOn(now)
                    || playToken != null && playRetrying();
        }
    }

    private static final String COLUMNS = "shop_id, trial_ends_at, paid_until, bookable_until, "
            + "razorpay_subscription_id, subscription_made_at, razorpay_status, razorpay_status_at, creating_since, "
            + "notice_level, notice_for, play_auto_renewing, play_expires_at, play_purchase_token, play_paid_until, "
            + "play_state, plan, paid_plan, play_plan, play_next_plan, play_product, play_app_seen_at";

    private static final RowMapper<Row> ROW = (rs, i) -> {
        Instant trial = rs.getTimestamp("trial_ends_at").toInstant();
        Instant paid = instant(rs.getTimestamp("paid_until"));
        Instant access = paid != null && paid.isAfter(trial) ? paid : trial;
        return new Row(rs.getObject("shop_id", UUID.class), trial, paid, access,
                rs.getTimestamp("bookable_until").toInstant(), rs.getString("razorpay_subscription_id"),
                instant(rs.getTimestamp("subscription_made_at")), rs.getString("razorpay_status"),
                instant(rs.getTimestamp("razorpay_status_at")), instant(rs.getTimestamp("creating_since")),
                rs.getInt("notice_level"), instant(rs.getTimestamp("notice_for")), rs.getBoolean("play_auto_renewing"),
                instant(rs.getTimestamp("play_expires_at")), rs.getString("play_purchase_token"),
                instant(rs.getTimestamp("play_paid_until")), rs.getString("play_state"), rs.getString("plan"),
                rs.getString("paid_plan"), rs.getString("play_plan"), rs.getString("play_next_plan"),
                rs.getString("play_product"), instant(rs.getTimestamp("play_app_seen_at")));
    };

    private final JdbcTemplate jdbc;

    public SubscriptionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Row> find(UUID shopId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_subscriptions WHERE shop_id = ?", ROW, shopId)
                .stream().findFirst();
    }

    /** The rows of these salons (those that have one), in one read. */
    public List<Row> findAll(java.util.Collection<UUID> shopIds) {
        if (shopIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_subscriptions WHERE shop_id = ANY(?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", shopIds.toArray())), ROW);
    }

    /** The row, locked until the transaction ends (one change at a time per salon). */
    public Optional<Row> lock(UUID shopId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_subscriptions WHERE shop_id = ? FOR UPDATE", ROW, shopId)
                .stream().findFirst();
    }

    /** The row of a Razorpay subscription, locked. */
    public Optional<Row> lockBySubscription(String subscriptionId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_subscriptions WHERE razorpay_subscription_id = ? "
                + "FOR UPDATE", ROW, subscriptionId).stream().findFirst();
    }

    /**
     * The trial starts (the salon's first approval): a row with trialEnds, unless the salon has one already (approved
     * before, suspended and approved again: its trial isn't given again). Returns whether it was made.
     */
    public boolean startTrial(UUID shopId, Instant trialEnds, Instant now) {
        return jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, "
                        + "updated_at) VALUES (?, ?, ?, ?, ?) ON CONFLICT (shop_id) DO NOTHING",
                shopId, ts(trialEnds), ts(bookableAfter(trialEnds)), ts(now), ts(now)) == 1;
    }

    /** Marks that this server is asking Razorpay for a subscription now (see SubscriptionService.checkout). */
    public void markCreating(UUID shopId, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET creating_since = ?, updated_at = ? WHERE shop_id = ?",
                ts(now), ts(now), shopId);
    }

    /**
     * Razorpay made it: kept as the salon's subscription (CREATED until the owner approves AutoPay), with no status
     * time, so any event Razorpay sends about it counts. Only if nothing changed since this checkout marked the row
     * ({@code markedAt}): still its mark (no later tap, no closing or hand-over cleared it) and no payment arrived
     * ({@code paidUntilSeen}). False then, and nothing is saved: the caller cancels it at Razorpay.
     */
    public boolean saveCreated(UUID shopId, String subscriptionId, String status, Instant markedAt,
                               Instant paidUntilSeen, Instant now) {
        return saveCreated(shopId, subscriptionId, null, status, markedAt, paidUntilSeen, now);
    }

    /**
     * How this Razorpay subscription pays, as Razorpay's webhook says (card, upi, emandate...; lower case): kept, the
     * latest wins.
     */
    public void saveMethod(String subscriptionId, String method, Instant now) {
        jdbc.update("INSERT INTO razorpay_payment_methods (subscription_id, method, seen_at) VALUES (?, ?, ?) "
                + "ON CONFLICT (subscription_id) DO UPDATE SET method = excluded.method, seen_at = excluded.seen_at",
                subscriptionId, method, ts(now));
    }

    /** How this Razorpay subscription pays, if Razorpay said (empty: not yet, or none). */
    public java.util.Optional<String> method(String subscriptionId) {
        if (subscriptionId == null) {
            return java.util.Optional.empty();
        }
        return jdbc.queryForList("SELECT method FROM razorpay_payment_methods WHERE subscription_id = ?",
                String.class, subscriptionId).stream().findFirst();
    }

    /** As above, with the plan it charges ({@code plan}: null for the single price of before). */
    public boolean saveCreated(UUID shopId, String subscriptionId, String plan, String status, Instant markedAt,
                               Instant paidUntilSeen, Instant now) {
        return jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = ?, subscription_made_at = ?, "
                        + "razorpay_status = ?, razorpay_status_at = NULL, creating_since = NULL, plan = ?, "
                        + "updated_at = ? WHERE shop_id = ? AND creating_since = ? AND paid_until IS NOT DISTINCT FROM ?",
                subscriptionId, ts(now), status, plan, ts(now), shopId, ts(markedAt), ts(paidUntilSeen)) == 1;
    }

    /**
     * A plan change's new subscription is authenticated (PlanChanges, the row locked): it becomes the salon's, with
     * its plan and the status Razorpay gave at {@code statusAt}; a Play Store app's Razorpay (user choice billing)
     * carries on with it, so its payments are still reported to Google. The old one is cancelled by the caller.
     */
    public void promote(UUID shopId, String subscriptionId, String plan, Instant madeAt, String status,
                        Instant statusAt, boolean appBilling, Instant now) {
        promote(shopId, subscriptionId, plan, madeAt, status, statusAt, appBilling, null, now);
    }

    /**
     * As above; {@code appToken}: the change was made in the Play Store app with this new token from Google (user
     * choice billing), which the new subscription's payments are reported with from now on.
     */
    public void promote(UUID shopId, String subscriptionId, String plan, Instant madeAt, String status,
                        Instant statusAt, boolean appBilling, String appToken, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = ?, subscription_made_at = ?, "
                        + "razorpay_status = ?, razorpay_status_at = ?, creating_since = NULL, plan = ?, "
                        + "app_billing_subscription_id = CASE WHEN ? THEN ? ELSE app_billing_subscription_id END, "
                        + "app_billing_token = COALESCE(?, app_billing_token), "
                        + "notice_level = 0, notice_for = NULL, updated_at = ? WHERE shop_id = ?",
                subscriptionId, ts(madeAt), status, ts(statusAt), plan, appBilling || appToken != null, subscriptionId,
                appToken, ts(now), shopId);
    }

    /**
     * An upgrade's difference was paid: the rest of the paid month is on {@code plan}. Only while the month it was
     * quoted for is still the salon's ({@code paidUntil}); returns whether it was written.
     */
    public boolean upgradePaidMonth(UUID shopId, String plan, Instant paidUntil, Instant now) {
        return jdbc.update("UPDATE salon_subscriptions SET paid_plan = ?, updated_at = ? WHERE shop_id = ? "
                + "AND paid_until = ?", plan, ts(now), shopId, ts(paidUntil)) == 1;
    }

    /** A card's AutoPay now charges {@code plan} from its next charge (updated in place at Razorpay). */
    public void setAutoPayPlan(UUID shopId, String plan, String subscriptionId, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET plan = ?, updated_at = ? WHERE shop_id = ? "
                + "AND razorpay_subscription_id = ?", plan, ts(now), shopId, subscriptionId);
    }

    /** The owner opened Subscription in the Play Store app (once: the first time is kept). */
    public void playAppSeen(UUID shopId, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET play_app_seen_at = ? WHERE shop_id = ? AND play_app_seen_at IS NULL",
                ts(now), shopId);
    }

    /**
     * Google Play's plans for the salon's purchase (the row locked): the plan now, the one a deferred change moves
     * to at the renewal (null: none), and the product (for cancel and acknowledge).
     */
    public void savePlayPlans(UUID shopId, String plan, String nextPlan, String product, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET play_plan = ?, play_next_plan = ?, play_product = ?, updated_at = ? "
                + "WHERE shop_id = ?", plan, nextPlan, product, ts(now), shopId);
    }

    /** Google Play paid the month up to paid_until on {@code plan} (an upgrade charged at once keeps the same end). */
    public void playPaidPlan(UUID shopId, String plan, Instant paidUntil, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET paid_plan = ?, updated_at = ? WHERE shop_id = ? "
                + "AND paid_until = ?", plan, ts(now), shopId, ts(paidUntil));
    }

    /**
     * The checkout's signed answer: AutoPay approved. Only over CREATED (or nothing), and without a status time, so
     * Razorpay's own events, whatever their time, still count (a failed first charge after it, say).
     */
    public void confirmAuthenticated(UUID shopId, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET razorpay_status = 'AUTHENTICATED', updated_at = ? "
                + "WHERE shop_id = ? AND (razorpay_status IS NULL OR razorpay_status = 'CREATED')", ts(now), shopId);
    }

    /**
     * The salon no longer has a Razorpay subscription (cancelled for a closing or a new owner): what was paid stays,
     * the reminders start again.
     */
    public void forgetSubscription(UUID shopId, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET razorpay_subscription_id = NULL, subscription_made_at = NULL, "
                + "razorpay_status = NULL, razorpay_status_at = NULL, creating_since = NULL, notice_level = 0, "
                + "notice_for = NULL, updated_at = ? WHERE shop_id = ?", ts(now), shopId);
    }

    /** A Razorpay subscription to cancel (razorpay_cancellations): tried at once, then by the job until it is done. */
    public void wantCancelled(String subscriptionId, UUID shopId, Instant now) {
        jdbc.update("INSERT INTO razorpay_cancellations (subscription_id, shop_id, wanted_at) VALUES (?, ?, ?) "
                + "ON CONFLICT (subscription_id) DO UPDATE SET confirmed_at = NULL "
                + "WHERE razorpay_cancellations.confirmed_at IS NOT NULL", subscriptionId, shopId, ts(now));
    }

    /**
     * B2: when this Razorpay subscription's cancel was first asked (confirmed or not), if it ever was: a charge it
     * makes after that is given back.
     */
    public Optional<Instant> cancelAskedAt(String subscriptionId) {
        return jdbc.queryForList("SELECT wanted_at FROM razorpay_cancellations WHERE subscription_id = ?",
                Timestamp.class, subscriptionId).stream().findFirst().map(Timestamp::toInstant);
    }

    /** A subscription of the salon whose cancel was asked; {@code confirmed}: Razorpay cancelled it. */
    public record Stopped(String subscriptionId, boolean confirmed) {
    }

    /** The newest {@code limit} of them, any age. */
    public List<Stopped> stopped(UUID shopId, int limit) {
        return jdbc.query("SELECT subscription_id, confirmed_at IS NOT NULL FROM razorpay_cancellations WHERE shop_id = ? "
                + "ORDER BY wanted_at DESC, subscription_id LIMIT ?", (rs, i) -> new Stopped(rs.getString(1), rs.getBoolean(2)), shopId, limit);
    }

    /**
     * Takes the digest of this kind to send now: true when none went since {@code before} (one statement, so two
     * servers never both send it).
     */
    public boolean claimDigest(String kind, Instant now, Instant before) {
        return jdbc.update("INSERT INTO payment_digest_sent (kind, sent_at) VALUES (?, ?) ON CONFLICT (kind) "
                + "DO UPDATE SET sent_at = EXCLUDED.sent_at WHERE payment_digest_sent.sent_at < ?", kind, ts(now),
                ts(before)) == 1;
    }

    /**
     * Deepak's 5: the shop is closed, or has no owner whose account is still there (deleted): a charge for it is
     * never kept.
     */
    public boolean closedOrOwnerGone(UUID shopId) {
        Boolean yes = jdbc.queryForObject("SELECT s.status = 'CLOSED' OR NOT EXISTS (SELECT 1 FROM shop_members m "
                + "JOIN users u ON u.id = m.user_id WHERE m.shop_id = s.id AND m.role = 'OWNER' "
                + "AND u.deleted_at IS NULL) FROM shops s WHERE s.id = ?", Boolean.class, shopId);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * B1: since when the shop has been gone, as closedOrOwnerGone sees it: its closing (its latest CLOSED event, else
     * status_since) or its owner's account deletion, the earlier of the two known. Empty when it isn't gone; a gone
     * shop whose moment is unknown (no owner row left to tell) has {@code since} null.
     */
    public record Gone(Instant since) {
    }

    public Optional<Gone> goneSince(UUID shopId) {
        return jdbc.query("""
                SELECT s.status = 'CLOSED' AS closed,
                       CASE WHEN s.status = 'CLOSED' THEN coalesce(
                           (SELECT max(e.at) FROM shop_events e WHERE e.shop_id = s.id AND e.event = 'CLOSED'),
                           s.status_since) END AS closed_at,
                       NOT EXISTS (SELECT 1 FROM shop_members m JOIN users u ON u.id = m.user_id
                                   WHERE m.shop_id = s.id AND m.role = 'OWNER' AND u.deleted_at IS NULL) AS no_owner,
                       (SELECT min(u.deleted_at) FROM shop_members m JOIN users u ON u.id = m.user_id
                        WHERE m.shop_id = s.id AND m.role = 'OWNER' AND u.deleted_at IS NOT NULL) AS owner_deleted_at
                FROM shops s WHERE s.id = ?""", (rs, i) -> {
                    if (!rs.getBoolean("closed") && !rs.getBoolean("no_owner")) {
                        return Optional.<Gone>empty();
                    }
                    Instant closedAt = rs.getTimestamp("closed_at") == null ? null
                            : rs.getTimestamp("closed_at").toInstant();
                    Instant deletedAt = rs.getTimestamp("owner_deleted_at") == null ? null
                            : rs.getTimestamp("owner_deleted_at").toInstant();
                    Instant since = closedAt == null ? deletedAt : deletedAt == null ? closedAt
                            : closedAt.isBefore(deletedAt) ? closedAt : deletedAt;
                    return Optional.of(new Gone(since));
                }, shopId).stream().findFirst().flatMap(g -> g);
    }

    /**
     * A salon without a subscription yet: its own plan (salon_plans, V120: the salon module's SalonPlanStore reads it
     * the same way), for support's summary. Empty: Start.
     */
    public Optional<String> ownPlan(UUID shopId) {
        return jdbc.queryForList("SELECT plan FROM salon_plans WHERE shop_id = ?", String.class, shopId).stream()
                .findFirst();
    }

    /** The shop's type (SALON, KIRANA), if it exists. */
    public Optional<String> shopType(UUID shopId) {
        return jdbc.queryForList("SELECT type FROM shops WHERE id = ?", String.class, shopId).stream().findFirst();
    }

    /**
     * Neha's A2: whether a stop of the salon's Google Play subscription still waits for Google to confirm it (a dropped
     * purchase not cancelled yet; one Google replaced is never cancelled and so never waits).
     */
    public boolean googlePlayStopPending(UUID shopId) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM play_dropped_purchases WHERE shop_id = ? "
                + "AND NOT cancelled)", Boolean.class, shopId);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * Whether the salon's AutoPay stop still waits for Razorpay to confirm it (Neha's L1 and re-check): a cancel of
     * its current subscription, or, when it has none now (its AutoPay was just stopped), any cancel of the salon's. A
     * cancel of another of its subscriptions (a dropped plan change's new one) doesn't count: the AutoPay it pays with
     * is on. The salon's row by its key, then a cancel by its key (or, with none current, the salon's few).
     */
    public boolean autoPayStopPending(UUID shopId) {
        return jdbc.queryForList("""
                        SELECT CASE WHEN s.razorpay_subscription_id IS NOT NULL
                            THEN EXISTS (SELECT 1 FROM razorpay_cancellations c
                                         WHERE c.subscription_id = s.razorpay_subscription_id
                                           AND c.confirmed_at IS NULL)
                            ELSE EXISTS (SELECT 1 FROM razorpay_cancellations c WHERE c.shop_id = s.shop_id
                                         AND c.confirmed_at IS NULL) END
                        FROM salon_subscriptions s WHERE s.shop_id = ?""", Boolean.class, shopId)
                .stream().anyMatch(Boolean.TRUE::equals);
    }

    /** Razorpay cancelled it (or it was over already): kept, confirmed (B2: a later charge of it is known). */
    public void cancelled(String subscriptionId) {
        jdbc.update("UPDATE razorpay_cancellations SET confirmed_at = now() WHERE subscription_id = ? "
                + "AND confirmed_at IS NULL", subscriptionId);
    }

    /** A cancel not done yet: how many tries failed so far and when it was wanted. */
    public record CancelWaiting(int tries, Instant wantedAt) {
    }

    /** A try to cancel failed: counted (V180). Empty when it isn't waiting any more. */
    public Optional<CancelWaiting> cancelFailed(String subscriptionId, Instant now) {
        return jdbc.query("UPDATE razorpay_cancellations SET tries = tries + 1, last_tried_at = ? "
                        + "WHERE subscription_id = ? AND confirmed_at IS NULL RETURNING tries, wanted_at",
                (rs, i) -> new CancelWaiting(rs.getInt(1), rs.getTimestamp(2).toInstant()), ts(now), subscriptionId)
                .stream().findFirst();
    }

    /** Cancels not going through: failed {@code tries} times or more, or wanted before {@code wantedBefore}. */
    public long cancelsStuck(int tries, Instant wantedBefore) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM razorpay_cancellations WHERE confirmed_at IS NULL "
                        + "AND (tries >= ? OR wanted_at < ?)",
                Long.class, tries, ts(wantedBefore));
        return n == null ? 0 : n;
    }

    /**
     * Cancellations still to make: never tried first, then the longest since their last try, oldest first (a round
     * stops at Razorpay's first 503, and one it keeps refusing goes to the back instead of holding up the rest).
     */
    public List<String> cancellationsDue(int limit) {
        return jdbc.queryForList("SELECT subscription_id FROM razorpay_cancellations WHERE confirmed_at IS NULL "
                        + "ORDER BY last_tried_at NULLS FIRST, wanted_at LIMIT ?",
                String.class, limit);
    }

    /** This checkout ({@code markedAt}) is over without a subscription: another try may start at once. */
    public void clearCreating(UUID shopId, Instant markedAt, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET creating_since = NULL, updated_at = ? "
                + "WHERE shop_id = ? AND creating_since = ?", ts(now), shopId, ts(markedAt));
    }

    /**
     * Razorpay's status for the salon's subscription as of {@code at} (a webhook's event time); an older one than what
     * is kept changes nothing. Returns whether it was kept.
     */
    public boolean saveStatus(UUID shopId, String status, Instant at, Instant now) {
        return jdbc.update("UPDATE salon_subscriptions SET razorpay_status = ?, razorpay_status_at = ?, updated_at = ? "
                        + "WHERE shop_id = ? AND (razorpay_status_at IS NULL OR razorpay_status_at <= ?)",
                status, ts(at), ts(now), shopId, ts(at)) == 1;
    }

    /** The owner's name, email and phone, to fill in the checkout. */
    public record Contact(String name, String email, String phone) {
    }

    public Optional<Contact> contact(UUID userId) {
        return jdbc.query("SELECT name, email, phone FROM users WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> new Contact(rs.getString(1), rs.getString(2), rs.getString(3)), userId).stream().findFirst();
    }

    /**
     * A month was paid up to {@code paidUntil}, the row locked ({@code row}). Never moves back: an old or replayed
     * webhook changes nothing, and false is returned (nobody is told twice). The salon is bookable again at once.
     */
    public boolean paid(Row row, Instant paidUntil, Instant now) {
        return paid(row, paidUntil, null, now);
    }

    /**
     * Two charges paid the same month and the other one is refunded: the month is this charge's, its end and plan
     * exactly (earlier or later than the refunded one's), the row locked.
     */
    public void paidByInstead(Row row, Instant paidUntil, String plan, Instant now) {
        Instant access = paidUntil.isAfter(row.trialEndsAt()) ? paidUntil : row.trialEndsAt();
        jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, bookable_until = ?, paid_plan = ?, updated_at = ? "
                + "WHERE shop_id = ?", ts(paidUntil), ts(bookableAfter(access)), plan, ts(now), row.shopId());
    }

    /** As above, the month paid on {@code plan} (null: not known, e.g. a plan id that isn't ours). */
    public boolean paid(Row row, Instant paidUntil, String plan, Instant now) {
        if (row.paidUntil() != null && !paidUntil.isAfter(row.paidUntil())) {
            return false;
        }
        Instant access = paidUntil.isAfter(row.trialEndsAt()) ? paidUntil : row.trialEndsAt();
        return jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, bookable_until = ?, paid_plan = ?, "
                        + "updated_at = ? WHERE shop_id = ? AND (paid_until IS NULL OR paid_until < ?)",
                ts(paidUntil), ts(bookableAfter(access)), plan, ts(now), row.shopId(), ts(paidUntil)) == 1;
    }

    /**
     * The trial ends at {@code trialEnds}, the row locked (a test salon set up for Razorpay's reviewer). A checkout
     * opened before and not approved (CREATED) is dropped: its first charge was the old trial's end. So is one Razorpay is being asked for
     * right now ({@link #saveCreated} finds its mark gone).
     */
    public void setTrialEnd(Row row, Instant trialEnds, Instant now) {
        Instant access = row.paidUntil() != null && row.paidUntil().isAfter(trialEnds) ? row.paidUntil() : trialEnds;
        jdbc.update("UPDATE salon_subscriptions SET trial_ends_at = ?, bookable_until = ?, notice_level = 0, "
                        + "notice_for = NULL, creating_since = NULL, "
                        + "razorpay_subscription_id = CASE WHEN razorpay_status = 'CREATED' THEN NULL "
                        + "ELSE razorpay_subscription_id END, "
                        + "subscription_made_at = CASE WHEN razorpay_status = 'CREATED' THEN NULL "
                        + "ELSE subscription_made_at END, "
                        + "razorpay_status = CASE WHEN razorpay_status = 'CREATED' THEN NULL ELSE razorpay_status END, "
                        + "updated_at = ? WHERE shop_id = ?",
                ts(trialEnds), ts(bookableAfter(access)), ts(now), row.shopId());
    }

    /**
     * Unpaid salons are hidden from now on (the first server that hides them started): remembered once
     * (subscription_enforcement). Returns whether this call did it; on every server at once, one does.
     */
    public boolean enforcementStarts(Instant now) {
        return jdbc.update("INSERT INTO subscription_enforcement (id, started_at) VALUES (1, ?) "
                + "ON CONFLICT (id) DO NOTHING", ts(now)) == 1;
    }

    /**
     * When enforcement starts: every salon gets its free trial counted from now, if that is later than its own (it
     * keeps what it paid), and the reminders start from the beginning; live salons without a row (approved by an
     * older version) get one. Returns how many rows changed.
     */
    public int trialsFrom(Instant now, Duration trial) {
        Instant ends = now.plus(trial);
        int added = jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, "
                        + "updated_at) SELECT id, ?, ?, ?, ? FROM shops WHERE type = 'SALON' "
                        + "AND (status = 'APPROVED' OR ever_approved) ON CONFLICT (shop_id) DO NOTHING",
                ts(ends), ts(bookableAfter(ends)), ts(now), ts(now));
        int moved = jdbc.update(TRIALS_FROM, ts(ends), ts(ends), ts(ends), ts(now), ts(ends));
        return added + moved;
    }

    /** dueForNotice: the access end, and the level due now (3 once hidden, 2 once ended, else 1). */
    private static final String ACCESS = "GREATEST(trial_ends_at, COALESCE(paid_until, trial_ends_at))";
    private static final String DUE = "SELECT " + COLUMNS + " FROM salon_subscriptions "
            + "WHERE bookable_until <= ?::timestamptz + ?::interval "
            + "AND bookable_until > ?::timestamptz - INTERVAL '30 days' "
            + "AND " + ACCESS + " <= ?::timestamptz + ?::interval "
            + "AND NOT " + AUTOPAY_RUNNING + " "
            + "AND (notice_for IS DISTINCT FROM " + ACCESS + " OR notice_level < CASE WHEN bookable_until <= ? THEN 3 "
            + "WHEN " + ACCESS + " <= ? THEN 2 ELSE 1 END) "
            + "AND EXISTS (SELECT 1 FROM shops s WHERE s.id = shop_id AND s.status = 'APPROVED') "
            + "ORDER BY bookable_until, shop_id LIMIT ?";

    /**
     * Salons that may need a message now: live, AutoPay not running, and their access ending within {@code ahead} (or
     * already over, up to 30 days back), the level due not sent yet for this end (so a batch never fills up with
     * salons already told). Oldest end first.
     */
    public List<Row> dueForNotice(Instant now, Duration ahead, int limit) {
        // bookable_until (indexed) is at most GRACE + 1 day after the access end; the access end itself decides
        return jdbc.query(DUE, ROW, ts(now), (ahead.plus(GRACE).plusDays(1)).toSeconds() + " seconds", ts(now),
                ts(now), ahead.toSeconds() + " seconds", ts(now), ts(now), ts(now), ts(now), limit);
    }

    /**
     * Pooja's M3: salons whose Razorpay AutoPay is approved and not yet charged (AUTHENTICATED), with its first charge
     * (the access end, its start_at: set only when it was more than {@code minAhead} after the subscription was
     * made, else Razorpay charged at the approval) after now and at most {@code ahead} away, not yet told about this
     * subscription. Approved salons only.
     */
    public List<Row> dueForFirstChargeNotice(Instant now, Duration ahead, Duration minAhead, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_subscriptions WHERE razorpay_status = 'AUTHENTICATED' "
                        + "AND razorpay_subscription_id IS NOT NULL AND " + ACCESS + " > ? "
                        + "AND " + ACCESS + " <= ?::timestamptz + ?::interval "
                        + "AND " + ACCESS + " > subscription_made_at + ?::interval "
                        + "AND first_charge_told_for IS DISTINCT FROM razorpay_subscription_id "
                        + "AND EXISTS (SELECT 1 FROM shops s WHERE s.id = shop_id AND s.status = 'APPROVED') "
                        + "ORDER BY shop_id LIMIT ?", ROW, ts(now), ts(now), ahead.toSeconds() + " seconds",
                minAhead.toSeconds() + " seconds", limit);
    }

    /**
     * Records that the first-charge notice of {@code subscriptionId} was sent, only if it still is the salon's,
     * approved and not charged, and not told yet (another server, a second round): returns false then.
     */
    public boolean firstChargeTold(UUID shopId, String subscriptionId, Instant now) {
        return jdbc.update("UPDATE salon_subscriptions SET first_charge_told_for = ?, updated_at = ? WHERE shop_id = ? "
                        + "AND razorpay_subscription_id = ? AND razorpay_status = 'AUTHENTICATED' "
                        + "AND first_charge_told_for IS DISTINCT FROM ?", subscriptionId, ts(now), shopId,
                subscriptionId, subscriptionId) == 1;
    }

    /**
     * Records that the message of {@code level} about access ending at {@code accessUntil} was sent, only if nothing
     * changed meanwhile (another server sent it, a payment moved the end, AutoPay came on): returns false then.
     */
    public boolean noticeSent(UUID shopId, Instant accessUntil, int level, Instant now) {
        return jdbc.update("UPDATE salon_subscriptions SET notice_level = ?, notice_for = ?, updated_at = ? "
                        + "WHERE shop_id = ? AND " + ACCESS + " = ? "
                        + "AND (notice_for IS DISTINCT FROM ? OR notice_level < ?) AND NOT " + AUTOPAY_RUNNING,
                level, ts(accessUntil), ts(now), shopId, ts(accessUntil), ts(accessUntil), level, ts(now), ts(now)) == 1;
    }

    /**
     * The app opened the checkout after the owner picked Razorpay on Google's choice screen: Google's
     * externalTransactionToken, kept with the Razorpay subscription it opened ({@code subscriptionId}), so that
     * subscription's payments are reported to Google. A later checkout replaces both. The row locked.
     */
    public void saveAppBillingToken(UUID shopId, String subscriptionId, String token, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET app_billing_token = ?, app_billing_subscription_id = ?, "
                + "updated_at = ? WHERE shop_id = ?", token, subscriptionId, ts(now), shopId);
    }

    /** Whether any salon's subscription carries this token: Google takes each token for one purchase only. */
    public boolean tokenOnASubscription(String token) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_subscriptions "
                + "WHERE app_billing_token = ?)", Boolean.class, token);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * Google refused the first report made with this token: the salon's subscription is no longer the app's (its
     * later charges aren't reported with a token Google won't take). Only while it still carries that token.
     */
    public void forgetAppBilling(UUID shopId, String token, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET app_billing_token = NULL, app_billing_subscription_id = NULL, "
                + "updated_at = ? WHERE shop_id = ? AND app_billing_token = ?", ts(now), shopId, token);
    }

    /** Whether the app opened this subscription (it has Google's token). */
    public boolean openedInApp(UUID shopId, String subscriptionId) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM salon_subscriptions WHERE shop_id = ? "
                + "AND app_billing_subscription_id = ? AND app_billing_token IS NOT NULL)", Boolean.class, shopId,
                subscriptionId);
        return Boolean.TRUE.equals(yes);
    }

    /** The token of a subscription opened from the app, if this one was. */
    public Optional<String> appBillingToken(String subscriptionId) {
        return jdbc.queryForList("SELECT app_billing_token FROM salon_subscriptions WHERE app_billing_subscription_id = ? "
                + "AND app_billing_token IS NOT NULL", String.class, subscriptionId).stream().findFirst();
    }

    /** The salon's Google Play purchase token, if it bought one. */
    public Optional<String> playToken(UUID shopId) {
        return jdbc.queryForList("SELECT play_purchase_token FROM salon_subscriptions WHERE shop_id = ? "
                + "AND play_purchase_token IS NOT NULL", String.class, shopId).stream().findFirst();
    }

    /** The salon a Google Play purchase belongs to, its row locked. */
    public Optional<Row> lockByPlayToken(String purchaseToken) {
        return jdbc.query("SELECT " + COLUMNS + " FROM salon_subscriptions WHERE play_purchase_token = ? FOR UPDATE",
                ROW, purchaseToken).stream().findFirst();
    }

    /**
     * Google's word on the salon's Google Play subscription (the row locked), as Google gave it at {@code askedAt}:
     * its token, state, end, whether it renews and whether it is acknowledged. Not written when the row already holds
     * a newer answer about the same purchase (asked after {@code askedAt}: two answers crossing, the older one never
     * wins). Returns whether it was written. The paid-up end moves with {@link #paid} separately.
     */
    public boolean savePlay(UUID shopId, String purchaseToken, String state, Instant expiresAt, boolean autoRenewing,
                            boolean acknowledged, Instant askedAt, Instant now) {
        return jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = ?, play_state = ?, play_expires_at = ?, "
                        + "play_auto_renewing = ?, "
                        + "play_acknowledged = COALESCE(play_acknowledged AND play_purchase_token = ?, false) OR ?, "
                        + "play_checked_at = ?, updated_at = ? "
                        + "WHERE shop_id = ? AND (play_purchase_token IS DISTINCT FROM ? OR play_checked_at IS NULL "
                        + "OR play_checked_at <= ?)",
                purchaseToken, state, ts(expiresAt), autoRenewing, purchaseToken, acknowledged, ts(askedAt), ts(now),
                shopId, purchaseToken, ts(askedAt)) == 1;
    }

    /** We acknowledged the salon's purchase at Google. */
    public void playAcknowledged(String purchaseToken) {
        jdbc.update("UPDATE salon_subscriptions SET play_acknowledged = true WHERE play_purchase_token = ?",
                purchaseToken);
    }

    /** Google was asked about this purchase and doesn't know it (or not for this app): asked again much later. */
    public void playChecked(String purchaseToken, Instant now) {
        jdbc.update("UPDATE salon_subscriptions SET play_checked_at = ? WHERE play_purchase_token = ?", ts(now),
                purchaseToken);
    }

    /**
     * Google Play paid the salon up to {@code paidUntil} (the row locked): moved like {@link #paid} (never back), and
     * noted as Google Play's, so it can be taken back if Google refunds or revokes the purchase. Returns whether it
     * moved.
     */
    public boolean paidByPlay(Row row, Instant paidUntil, Instant now) {
        return paidByPlay(row, paidUntil, null, now);
    }

    /** As above, the month paid on {@code plan}. */
    public boolean paidByPlay(Row row, Instant paidUntil, String plan, Instant now) {
        boolean moved = paid(row, paidUntil, plan, now);
        if (moved) {
            jdbc.update("UPDATE salon_subscriptions SET play_paid_until = ? WHERE shop_id = ?", ts(paidUntil),
                    row.shopId());
        }
        return moved;
    }

    /**
     * Google took the salon's Google Play payment back (refunded, revoked, or never acknowledged): the paid-up end it
     * gave goes back to {@code until}, if nothing paid for later since (paid_until still the one Google Play gave).
     * The row locked. Returns whether it went back.
     */
    public boolean takeBackPlay(Row row, Instant until, Instant now) {
        if (row.playPaidUntil() == null || !row.playPaidUntil().equals(row.paidUntil())
                || !until.isBefore(row.paidUntil())) {
            return false;
        }
        Instant access = until.isAfter(row.trialEndsAt()) ? until : row.trialEndsAt();
        return jdbc.update("UPDATE salon_subscriptions SET paid_until = ?, play_paid_until = NULL, bookable_until = ?, "
                        + "updated_at = ? WHERE shop_id = ? AND paid_until = ?",
                ts(until), ts(bookableAfter(access)), ts(now), row.shopId(), ts(row.paidUntil())) == 1;
    }

    /**
     * The salon no longer has its Google Play purchase (it closed or changed hands, or bought another): forgotten here,
     * and kept in play_dropped_purchases, so it is cancelled at Google ({@link #dropsDue}) and Google's later
     * notices about it never attach it to a salon again.
     */
    public void dropPlay(UUID shopId, String purchaseToken, Instant now) {
        dropPlay(shopId, purchaseToken, null, DropReason.CLOSED, now);
    }

    /**
     * Why a Google Play purchase was dropped (play_dropped_purchases.reason, V245; Nikhil's F2). Only a purchase the
     * salon left for Razorpay, stopped, or bought again over is refunded if Google charges it later
     * (PlaySubscriptions.recoveredAfterDrop); one Google itself replaced (a plan change in Play) never is: refunding
     * its order with revoke could stop the owner's new plan at Google.
     */
    public enum DropReason {
        /** The owner paid with Razorpay (AutoPay approved) while Google was still retrying its renewal. */
        SWITCHED_TO_RAZORPAY,
        /** Stopped: by the owner or support, or the salon closed or changed hands. */
        CLOSED,
        /** Google replaced it with a new purchase that names it (linkedPurchaseToken: an upgrade or downgrade). */
        REPLACED,
        /** A newer purchase of the salon that doesn't name it took its place; this one is cancelled at Google. */
        SUPERSEDED
    }

    /**
     * As above, with the purchase's product (null: GOOGLE_PLAY_PRODUCT_ID) and why. A REPLACED one is retired here
     * and never cancelled at Google (that would stop the new one's plan change).
     */
    public void dropPlay(UUID shopId, String purchaseToken, String product, DropReason reason, Instant now) {
        jdbc.update("INSERT INTO play_dropped_purchases (purchase_token, shop_id, product_id, cancelled, next_try_at, "
                + "created_at, reason) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (purchase_token) DO NOTHING",
                purchaseToken, shopId, product, reason == DropReason.REPLACED, ts(now), ts(now), reason.name());
        jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = NULL, play_state = NULL, "
                        + "play_expires_at = NULL, play_auto_renewing = false, play_acknowledged = false, "
                        + "play_checked_at = NULL, play_paid_until = NULL, play_plan = NULL, play_next_plan = NULL, "
                        + "play_product = NULL, updated_at = ? "
                        + "WHERE shop_id = ? AND play_purchase_token = ?", ts(now), shopId, purchaseToken);
    }

    /** A dropped purchase's product (null: GOOGLE_PLAY_PRODUCT_ID, as before the plans). */
    public Optional<String> droppedProduct(String purchaseToken) {
        return jdbc.queryForList("SELECT product_id FROM play_dropped_purchases WHERE purchase_token = ? "
                + "AND product_id IS NOT NULL", String.class, purchaseToken).stream().findFirst();
    }

    /** Whether this purchase was dropped by a salon (never attached again). */
    public boolean dropped(String purchaseToken) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM play_dropped_purchases WHERE purchase_token = ?)",
                Boolean.class, purchaseToken);
        return Boolean.TRUE.equals(yes);
    }

    /**
     * The salon that dropped this purchase, when and why (its play_dropped_purchases row), if one did; reason null for
     * a row dropped before V245 (unknown: never refunded on its own, PlaySubscriptions.recoveredAfterDrop).
     */
    public record Dropped(UUID shopId, Instant at, DropReason reason) {
    }

    public Optional<Dropped> droppedBy(String purchaseToken) {
        return jdbc.query("SELECT shop_id, created_at, reason FROM play_dropped_purchases WHERE purchase_token = ?",
                (rs, i) -> new Dropped(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(),
                        rs.getString(3) == null ? null : DropReason.valueOf(rs.getString(3))), purchaseToken)
                .stream().findFirst();
    }

    /** Dropped purchases still to cancel at Google, claimed until {@code claimedUntil} (SKIP LOCKED). */
    public List<String> dropsDue(Instant now, Instant claimedUntil, int limit) {
        // Siddharth's J1: = ANY(ARRAY(...)) takes the tokens once (never more than the limit); ordered by the CTE
        return jdbc.queryForList("WITH c AS (UPDATE play_dropped_purchases SET next_try_at = ?, attempts = attempts + 1 "
                + "WHERE purchase_token = ANY(ARRAY(SELECT purchase_token FROM play_dropped_purchases WHERE NOT "
                + "cancelled AND next_try_at <= ? ORDER BY next_try_at LIMIT ? FOR UPDATE SKIP LOCKED)) "
                + "RETURNING purchase_token, created_at) SELECT purchase_token FROM c ORDER BY created_at, purchase_token",
                String.class, ts(claimedUntil), ts(now), limit);
    }

    /** Google stopped the dropped purchase renewing (or it was over already). */
    public void dropCancelled(String purchaseToken) {
        jdbc.update("UPDATE play_dropped_purchases SET cancelled = true WHERE purchase_token = ?", purchaseToken);
    }

    /**
     * Google Play purchases to ask Google about again, the least recently asked first: any not yet acknowledged
     * (asked again after 5 minutes: Google refunds one not acknowledged within 3 days), and the renewing ones near or
     * just past their end (after 6 hours).
     */
    public List<String> playTokensToCheck(Instant now, int limit) {
        return jdbc.queryForList("SELECT play_purchase_token FROM salon_subscriptions WHERE play_purchase_token IS NOT "
                        + "NULL AND ((NOT play_acknowledged AND play_state IN ('SUBSCRIPTION_STATE_ACTIVE', "
                        + "'SUBSCRIPTION_STATE_IN_GRACE_PERIOD', 'SUBSCRIPTION_STATE_CANCELED', "
                        + "'SUBSCRIPTION_STATE_PENDING') AND (play_checked_at IS NULL "
                        + "OR play_checked_at < ?::timestamptz - INTERVAL '5 minutes')) "
                        + "OR (play_expires_at < ?::timestamptz + INTERVAL '1 day' "
                        + "AND play_expires_at > ?::timestamptz - INTERVAL '7 days' "
                        + "AND (play_checked_at IS NULL OR play_checked_at < ?::timestamptz - INTERVAL '6 hours'))) "
                        + "ORDER BY play_checked_at NULLS FIRST LIMIT ?", String.class, ts(now), ts(now), ts(now),
                ts(now), limit);
    }

    /** The salon's PIN code (its state, for the tax address Google needs). */
    public Optional<String> pincode(UUID shopId) {
        return jdbc.queryForList("SELECT pincode FROM shops WHERE id = ?", String.class, shopId).stream().findFirst();
    }

    /** The salon's owners (normally one), for its messages. */
    public List<UUID> owners(UUID shopId) {
        return jdbc.queryForList("SELECT user_id FROM shop_members WHERE shop_id = ? AND role = 'OWNER'", UUID.class,
                shopId);
    }

    /** Whether the salon's owner is a test account (users.test_account: made by an OTP test-mode sign-in). */
    public boolean ownedByTestAccount(UUID shopId) {
        Boolean yes = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM shop_members m JOIN users u ON u.id = m.user_id "
                + "WHERE m.shop_id = ? AND m.role = 'OWNER' AND u.test_account)", Boolean.class, shopId);
        return Boolean.TRUE.equals(yes);
    }

    /** Remembers a webhook; false if it was handled before (Razorpay retries until it gets a 2xx). */
    public boolean firstTime(String eventId, Instant now) {
        return jdbc.update("INSERT INTO razorpay_events (event_id, received_at) VALUES (?, ?) "
                + "ON CONFLICT (event_id) DO NOTHING", eventId, ts(now)) == 1;
    }

    /** Forgets webhooks older than {@code before} (Razorpay stops retrying long before), a batch at a time. */
    public int forgetEvents(Instant before, int limit) {
        return jdbc.update("DELETE FROM razorpay_events WHERE event_id IN (SELECT event_id FROM razorpay_events "
                + "WHERE received_at < ? LIMIT ?)", ts(before), limit);
    }

    /**
     * Deepak's 1: something only a person can finish, met where nothing else keeps it (payment_attention, V246): on
     * the admin's By hand list until someone marks it done. Once per (kind, refId): false when it was there. In the caller's transaction.
     */
    public boolean needsAttention(String kind, String refId, UUID shopId, String detail, Instant now) {
        return jdbc.update("INSERT INTO payment_attention (kind, ref_id, shop_id, detail, created_at) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (kind, ref_id) DO NOTHING", kind, refId, shopId,
                detail == null || detail.length() <= 300 ? detail : detail.substring(0, 300), ts(now)) == 1;
    }

    /** Deepak's 3: the owner stopped AutoPay in the app: a line on the salon's timeline (shop_events). */
    public void ownerStoppedAutoPay(UUID shopId, UUID ownerId, Instant now) {
        jdbc.update("INSERT INTO shop_events (id, shop_id, at, by_user, by_admin, event, note) "
                + "VALUES (?, ?, ?, ?, false, 'NOTE', 'AutoPay stopped by the owner in the app')", UUID.randomUUID(),
                shopId, ts(now), ownerId);
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
