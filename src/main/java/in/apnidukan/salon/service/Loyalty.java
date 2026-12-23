package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.salon.repo.LoyaltyStore;
import in.apnidukan.salon.repo.LoyaltyStore.Counted;
import in.apnidukan.salon.repo.LoyaltyStore.Reward;
import in.apnidukan.salon.repo.LoyaltyStore.Settings;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Pro loyalty (design: partner design/plan-features, Y01-Y06, W08-W11, C08, C09): every {@code every}th visit
 * {@code percent}% off at the salon, by default every 6th visit 50% off; the owner changes the two numbers (4-10
 * visits, 10-100%), helpers see them.
 * <ul>
 *   <li><b>Counting.</b> A visit counts once it is done (LoyaltyJob, as visits complete), with a priced service, one a
 *       day per customer: online customers by their account, walk-ins only by their number. Only while the salon is
 *       on Pro: from the day it is on Pro (F2), never visits from before. After {@code every - 1} counted visits the
 *       customer has earned a reward, which the next visit uses: so every 6th visit is the one with the discount.
 *       Visits count for 12 months after the customer's last one (a longer gap starts again from none).</li>
 *   <li><b>Pricing</b> ({@link #price}): at the counter (the walk-in and its price list) and in the customer app's
 *       booking, as offers are: the reward's price of a service is its list price less the reward's percent, to the
 *       nearest rupee (half up), never below one rupee unless 100% (then free). Never with an offer on the same
 *       service: each service takes the lower of the two. The reward is used when it makes at least one service
 *       cheaper; when the offer is lower on every service the reward stays for the next visit ("loyaltyKept", W10).
 *       The backend works the money out; the app shows it. A reward priced into a visit is HELD by it: used when the
 *       visit is done, given back when it is cancelled or missed (LoyaltyJob).</li>
 *   <li><b>Leaving Pro.</b> No new visits count; an earned reward is still given for 30 days after the salon left Pro
 *       (the terms: "if this reward ends at the salon, a reward you've earned stays for 30 days"), counted from the
 *       moment its plan changed (SalonFeatures.proEndedAt), to the same clock time 30 days later. Then the rewards
 *       earned before it expire: not given, and not brought back if the salon comes back to Pro later (the rewards
 *       go then, with the visits that earned them: LoyaltyStore.onPro).</li>
 *   <li><b>A change of the rule</b> counts for new visits: visits already counted stay, a reward already earned keeps
 *       its percent (Y06's changeNote). A customer who already has as many visits as the new rule asks gets their
 *       reward at their next visit.</li>
 * </ul>
 * The salon's time on Pro is kept in loyalty_settings (pro_from, pro_until): written the first time a visit, the
 * Loyalty screen or a walk-in sees the salon on Pro, and when it is seen not on Pro (the hourly check, or any of
 * these). A customer is {@code who}: 'P' + the walk-in's 10-digit number or 'U' + the user id.
 */
@Service
public class Loyalty {

    /** An earned reward is given this long after the salon left Pro. */
    static final Duration HONOUR = LoyaltyStore.HONOUR;
    /** Visits count for this long after the customer's last visit. */
    static final Duration KEEP = Duration.ofDays(365);
    /** Rewards given per page. */
    static final int PAGE = 30;
    /** Counted visits read at most per customer (a reward comes after at most 9). */
    private static final int VISITS_READ = 50;

    /** Where the salon is with loyalty now. */
    public enum State {
        /** On Pro: visits count, rewards are earned and given. */
        PRO,
        /** Left Pro less than 30 days ago: earned rewards are still given, nothing new counts. */
        HONOUR,
        /** Not on Pro (or left more than 30 days ago). */
        OFF
    }

    /** The salon's state and rule (the rule null when it never had one). */
    record Standing(State state, Settings settings) {

        int every() {
            return settings == null ? LoyaltyStore.DEFAULT_EVERY : settings.every();
        }

        int percent() {
            return settings == null ? LoyaltyStore.DEFAULT_PERCENT : settings.percent();
        }
    }

    // ---------- answers ----------

    /** A reward given, as the owner's list shows it. */
    /** {@code customerId}: opens the customer as on Customers (the visit it was used on); null once their number went. */
    public record RewardItem(String name, int percent, long offPaise, LocalDate day, String barber, UUID customerId) {
    }

    /** The next page of rewards given, after this one's last. */
    public record RewardsNext(Instant afterAt, UUID afterId) {
    }

    /**
     * The Loyalty screen (Y01-Y06): available only on Pro; then the rule, since when visits count, and the first page
     * of rewards given.
     */
    public record Overview(boolean available, Integer every, Integer percent, Instant proFrom,
                           List<RewardItem> rewards, RewardsNext rewardsNext) {

        public Overview {
            rewards = rewards == null ? null : List.copyOf(rewards);
        }
    }

    /** A page of rewards given. */
    public record RewardsPage(List<RewardItem> rewards, RewardsNext rewardsNext) {

        public RewardsPage {
            rewards = List.copyOf(rewards);
        }
    }

    /** An earned reward waiting for the customer's next visit. */
    public record RewardDue(int percent) {
    }

    /**
     * A walk-in's number at the counter (W08-W11). {@code count}: the visits already counted for this number since its
     * last reward, not this visit (done visits only, one a day, within 12 months of each other): this visit is number
     * {@code count + 1} of {@code every}. With an earned reward ({@code reward} set) this visit is the reward visit and
     * {@code count} is 0 (the reward's own visits were counted before it). Within 30 days after Pro: only an earned
     * {@code reward} (available false, the rest null).
     */
    public record NumberState(boolean available, Integer count, Integer every, Integer percent, RewardDue reward,
                              LocalDate countedSince) {
        /** Kavya: {@code countedSince} as on the customer side (see {@link #countedSince}); null when not counting. */
        public NumberState(boolean available, Integer count, Integer every, Integer percent, RewardDue reward) {
            this(available, count, every, percent, reward, null);
        }
    }

    /**
     * A visit priced with or without a reward.
     * @param lines   the services as they are to be saved (with the reward: its price, the list price kept)
     * @param reward  the reward used (held once the visit is saved: {@link #hold}); null when none is used
     * @param percent the reward's percent when used; null otherwise
     * @param kept    an earned reward was there, but the offer's total was lower: the reward stays (W10)
     * @param offPaise what the reward takes off the list prices (0 when none is used)
     */
    public record Priced(List<BookedService> lines, Reward reward, Integer percent, boolean kept, long offPaise) {

        public Priced {
            lines = List.copyOf(lines);
        }

        static Priced unchanged(List<BookedService> lines) {
            return new Priced(lines, null, null, false, 0);
        }

        public long total() {
            return lines.stream().mapToLong(BookedService::pricePaise).sum();
        }
    }

    private final SalonAccess access;
    private final LoyaltyStore store;
    /** Who a customer of the Customers list is (their key). */
    private final CustomerStore customers;
    private final SalonFeatures features;
    private final Clock clock;

    public Loyalty(SalonAccess access, LoyaltyStore store, CustomerStore customers, SalonFeatures features,
                   Clock clock) {
        this.access = access;
        this.store = store;
        this.customers = customers;
        this.features = features;
        this.clock = clock;
    }

    /** A walk-in's key: 'P' + the 10-digit number. */
    public static String walkIn(String phone) {
        return "P" + phone;
    }

    /** An app customer's key: 'U' + the user id. */
    public static String online(UUID userId) {
        return "U" + userId;
    }

    // ---------- the Loyalty screen ----------

    /** The Loyalty screen: owner and helpers (barbers: 403 NOT_ALLOWED). */
    @Transactional
    public Overview overview(UUID userId) {
        Caller c = access.ownerOrHelper(userId);
        return overview(c.shopId(), clock.instant());
    }

    private Overview overview(UUID shopId, Instant now) {
        Standing s = standing(shopId, now);
        if (s.state() != State.PRO) {
            return new Overview(false, null, null, null, null, null);
        }
        RewardsPage page = rewards(shopId, null, null);
        return new Overview(true, s.every(), s.percent(), s.settings().proFrom(), page.rewards(), page.rewardsNext());
    }

    /**
     * The owner changes the rule: 4-10 visits and 10-100% (400 VALIDATION_FAILED with details.every or
     * details.percent), on Pro only (409 PLAN_FEATURE). Answers the screen as it is after.
     */
    @Transactional
    public Overview change(UUID userId, Integer every, Integer percent) {
        Map<String, Object> bad = new LinkedHashMap<>();
        if (every == null || every < 4 || every > 10) {
            bad.put("every", "must be from 4 to 10");
        }
        if (percent == null || percent < 10 || percent > 100) {
            bad.put("percent", "must be from 10 to 100");
        }
        if (!bad.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid", bad);
        }
        Caller c = access.owner(userId);
        Instant now = clock.instant();
        if (standing(c.shopId(), now).state() != State.PRO) {
            throw planFeature();
        }
        store.saveRule(c.shopId(), every, percent, userId, now);
        // Customers who already have the visits the new rule asks for get their reward now (shown is charged)
        store.earnDue(c.shopId(), every, percent, now);
        return overview(c.shopId(), now);
    }

    /** More rewards given, after the previous page's last (both or neither). Owner and helpers, on Pro. */
    @Transactional
    public RewardsPage rewardsPage(UUID userId, Instant afterAt, UUID afterId) {
        if ((afterAt == null) != (afterId == null)) {
            throw SalonCalendar.invalid(afterAt == null ? "afterAt" : "afterId", "send afterAt and afterId together");
        }
        Caller c = access.ownerOrHelper(userId);
        if (standing(c.shopId(), clock.instant()).state() != State.PRO) {
            return new RewardsPage(List.of(), null);
        }
        return rewards(c.shopId(), afterAt, afterId);
    }

    private RewardsPage rewards(UUID shopId, Instant afterAt, UUID afterId) {
        List<LoyaltyStore.Given> rows = store.given(shopId, afterAt, afterId, PAGE + 1);
        boolean more = rows.size() > PAGE;
        List<LoyaltyStore.Given> shown = more ? rows.subList(0, PAGE) : rows;
        LoyaltyStore.Given last = shown.isEmpty() ? null : shown.get(shown.size() - 1);
        return new RewardsPage(shown.stream().map(g -> new RewardItem(g.name(), g.percent(), g.offPaise(), g.day(),
                g.barber(), g.customerId())).toList(), more && last != null ? new RewardsNext(last.usedAt(), last.id()) : null);
    }

    // ---------- the counter ----------

    /** A walk-in's number at the counter (anyone who may add walk-ins): 400 INVALID_PHONE for a wrong number. */
    @Transactional
    public NumberState number(UUID userId, String phone) {
        Caller c = access.walkIns(userId);
        String who = walkIn(SalonDayService.walkInPhone(phone));
        Instant now = clock.instant();
        Standing s = standing(c.shopId(), now);
        if (s.state() == State.OFF) {
            return new NumberState(false, null, null, null, null);
        }
        if (s.state() == State.PRO) {
            earnIfDue(c.shopId(), who, s, now);
        }
        Optional<Reward> open = store.openReward(c.shopId(), who, false).filter(r -> "EARNED".equals(r.status()));
        RewardDue due = open.map(r -> new RewardDue(r.percent())).orElse(null);
        if (s.state() == State.HONOUR) {
            return new NumberState(false, null, null, null, due);
        }
        return new NumberState(true, count(c.shopId(), who, now), s.every(), s.percent(), due,
                countedSince(s, c.shopId(), who));
    }

    /**
     * A customer's loyalty on their page (C08, C09).
     * @param countsForLoyalty false for a walk-in known only by name (walk-ins count only by number): the rest null
     * @param count  visits already counted since their last reward (as {@link NumberState})
     * @param reward their earned reward waiting for their next visit; null when none
     * @param given  rewards they were given at this salon
     * @param countedSince Kavya: the India day their count started here, the later of the salon's Pro start and
     *                     their last reward (as the customer side's)
     */
    public record CustomerLoyalty(boolean countsForLoyalty, Integer count, Integer every, Integer percent,
                                  RewardDue reward, Integer given, LocalDate countedSince) {
    }

    /**
     * A customer's loyalty, by their id as on Customers: owner and helpers (barbers: 403 NOT_ALLOWED), 404
     * CUSTOMER_NOT_FOUND, on Pro (409 PLAN_FEATURE otherwise).
     */
    @Transactional
    public CustomerLoyalty customer(UUID userId, UUID customerRef) {
        Caller c = access.ownerOrHelper(userId);
        CustomerStore.Key key = customers.key(c.shopId(), customerRef).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "No visits to show for this customer."));
        Instant now = clock.instant();
        Standing s = standing(c.shopId(), now);
        if (s.state() != State.PRO) {
            throw planFeature();
        }
        String who = key.customerId() != null ? online(key.customerId())
                : key.phone() != null ? walkIn(key.phone()) : null;
        if (who == null) {
            return new CustomerLoyalty(false, null, null, null, null, null, null);
        }
        earnIfDue(c.shopId(), who, s, now);
        RewardDue due = store.openReward(c.shopId(), who, false).filter(r -> "EARNED".equals(r.status()))
                .map(r -> new RewardDue(r.percent())).orElse(null);
        return new CustomerLoyalty(true, count(c.shopId(), who, now), s.every(), s.percent(), due,
                store.given(c.shopId(), who), countedSince(s, c.shopId(), who));
    }

    /** Kavya: the salon side's countedSince (as the customer side's); null without the salon's Pro start. */
    private LocalDate countedSince(Standing s, UUID shopId, String who) {
        if (s.settings() == null || s.settings().proFrom() == null) {
            return null;
        }
        return countedSince(s.settings().proFrom(), store.lastEarned(shopId, who));
    }

    // ---------- pricing (the walk-in and the booking) ----------

    /**
     * These services priced for the customer {@code who} (null: a walk-in without a number, never a reward), after the
     * offers: with their earned reward when its total is lower (see the class). The reward's row is locked until the
     * caller's transaction ends, so two visits at once never use one reward; save the visit, then {@link #hold}.
     */
    public Priced price(UUID shopId, String who, List<BookedService> offerPriced, Instant now) {
        if (who == null) {
            return Priced.unchanged(offerPriced);
        }
        Standing s = standing(shopId, now);
        if (s.state() == State.OFF) {
            return Priced.unchanged(offerPriced);
        }
        if (s.state() == State.PRO) {
            earnIfDue(shopId, who, s, now);
        }
        Optional<Reward> open = store.openReward(shopId, who, true).filter(r -> "EARNED".equals(r.status()));
        if (open.isEmpty()) {
            return Priced.unchanged(offerPriced);
        }
        return better(offerPriced, open.get());
    }

    /**
     * The reward's percent of each of these visits that has a service priced with a loyalty reward (a list price kept
     * without an offer), for every later read of them (one indexed read, only when there are such visits).
     */
    public java.util.Map<UUID, Integer> percents(java.util.Map<UUID, List<BookedService>> services) {
        List<UUID> rewarded = services.entrySet().stream()
                .filter(e -> e.getValue().stream().anyMatch(l -> l.offerId() == null && l.listPricePaise() != null))
                .map(java.util.Map.Entry::getKey).toList();
        return rewarded.isEmpty() ? java.util.Map.of() : store.percents(rewarded);
    }

    /**
     * The customer app's free times: the reward the customer's next booking here would use, read only: nothing is
     * written, locked or held. Shown is charged: a reward is EARNED when the visit that makes it is counted
     * (LoyaltyJob) or when the owner's new rule makes it due (change: LoyaltyStore.earnDue), and price() uses an
     * EARNED one while the salon is on Pro or within the 30 days after. The same read and the same rule as
     * {@link #forFreeTimes} (Siddharth's G6: one rule, {@link #shown}).
     */
    public Optional<Reward> rewardToShow(UUID shopId, String who, Instant now) {
        return forFreeTimes(shopId, who, now).reward();
    }

    /** What the customer app's free times show: the reward their next booking uses, and the salon's rule (H2). */
    public record FreeTimes(Optional<Reward> reward, Optional<in.apnidukan.salon.api.BookingResponses.LoyaltyRule> rule) {
    }

    /**
     * The free times' loyalty in one read (Pooja's H2): the reward ({@link #shown}); and the rule with this
     * customer's count while the salon's loyalty counts (on Pro as loyalty last saw it: loyalty_settings, kept up to
     * date at each booking, walk-in and loyalty page; a Pro salon whose loyalty was never used yet shows none, H2's
     * accepted case). Read only.
     */
    public FreeTimes forFreeTimes(UUID shopId, String who, Instant now) {
        LoyaltyStore.FreeTimesRead c = store.freeTimesRead(shopId, who, VISITS_READ);
        Optional<Reward> reward = Optional.empty();
        if (c.rewardPercent() != null && shown(c.proFrom(), c.proUntil(), c.expiredBefore(), c.rewardEarnedAt(), now,
                () -> features.pro(shopId))) {
            reward = Optional.of(new Reward(null, shopId, who, c.rewardPercent(), "EARNED", now, null));
        }
        Optional<in.apnidukan.salon.api.BookingResponses.LoyaltyRule> rule =
                c.every() != null && c.proFrom() != null && c.proUntil() == null
                        ? Optional.of(new in.apnidukan.salon.api.BookingResponses.LoyaltyRule(c.every(), c.percent(),
                                count(c.visits(), now), countedSince(c.proFrom(), c.lastEarned())))
                        : Optional.empty();
        return new FreeTimes(reward, rule);
    }

    /**
     * The one rule for whether an EARNED reward (earned at {@code earnedAt}) is still given, from the salon's
     * loyalty_settings as loyalty last saw them (Siddharth's G6: the free times and every other read go through it):
     * <ul>
     *   <li>expired: earned before expired_before (back on Pro after its 30 days closed: LoyaltyStore.onPro, F1);</li>
     *   <li>given: loyalty knows it is on Pro, or it left less than 30 days ago (Loyalty.HONOUR);</li>
     *   <li>expired: it left and those 30 days are over, whenever the reward was earned (F6: nobody earns while off
     *       Pro, so no EARNED reward outlives them), whatever the plan now;</li>
     *   <li>else (loyalty never saw it on Pro) given only when its plan is Pro now ({@code proNow}, asked only
     *       then).</li>
     * </ul>
     * The same 30 days as {@link #windowClosed}; LoyaltyStore.openReward leaves out the first case in SQL for
     * pricing, which reads the plan itself (standing).
     */
    static boolean shown(Instant proFrom, Instant proUntil, Instant expiredBefore, Instant earnedAt, Instant now,
                         java.util.function.BooleanSupplier proNow) {
        if (expiredBefore != null && earnedAt.isBefore(expiredBefore)) {
            return false;
        }
        if (proFrom != null && (proUntil == null || proUntil.isAfter(now.minus(HONOUR)))) {
            return true;
        }
        return proUntil == null && proNow.getAsBoolean();
    }

    /**
     * Kavya's countedSince: the India day this customer's count started at the salon, the later of its time on Pro's
     * start and their last reward (of any status).
     */
    static LocalDate countedSince(Instant proFrom, Instant lastEarned) {
        Instant from = lastEarned != null && lastEarned.isAfter(proFrom) ? lastEarned : proFrom;
        return LocalDate.ofInstant(from, in.apnidukan.salon.domain.SalonTime.ZONE);
    }

    /**
     * Kavya's rewardEnds: when the reward each of these visits holds stops being valid (LoyaltyStore.heldEnds); only
     * the visits with an end set are in the map.
     */
    public Map<UUID, Instant> heldEnds(java.util.Collection<UUID> appointmentIds) {
        return appointmentIds.isEmpty() ? Map.of() : store.heldEnds(appointmentIds);
    }

    /** The reward a booking being moved holds (read only), for its free times' prices; empty when none. */
    public Optional<Reward> heldToShow(UUID appointmentId) {
        return store.heldReadOnly(appointmentId);
    }

    /**
     * These offer-priced services with the reward, as the booking prices them; null when it lowers none of them (then
     * the reward is kept).
     */
    public static List<BookedService> linesWith(List<BookedService> offerPriced, Reward reward) {
        Priced p = better(offerPriced, reward);
        return p.kept() ? null : p.lines();
    }

    /** The reward priced into this visit, now saved, is held by it (nothing when none was used). */
    public void hold(Priced priced, UUID appointmentId, UUID staffId) {
        if (priced.reward() == null || priced.kept()) {
            return;
        }
        if (!store.hold(priced.reward().id(), appointmentId, staffId, priced.offPaise())) {
            // Its row was locked by price(): only a bug gets here; the visit isn't saved with a price nobody gave
            throw new IllegalStateException("A loyalty reward priced into a visit wasn't earned any more");
        }
    }

    /**
     * A booking moved to another time and priced again with the offers there ({@code offerPriced}, from its list
     * prices): a reward it holds is priced in again when it still gives the lower total, else given back for the next
     * visit. Returns the lines to save.
     */
    public List<BookedService> reprice(UUID appointmentId, List<BookedService> offerPriced) {
        Optional<Reward> held = store.heldBy(appointmentId);
        if (held.isEmpty()) {
            return offerPriced;
        }
        Priced p = better(offerPriced, held.get());
        if (p.kept()) {
            store.giveBack(held.get().id());
            return offerPriced;
        }
        store.reheld(held.get().id(), p.offPaise());
        return p.lines();
    }

    /**
     * Each service at the lower of its price now (the offer's, or its own) and the reward's price; the reward is used
     * when it makes at least one service cheaper, else it is kept for the next visit.
     */
    private static Priced better(List<BookedService> offerPriced, Reward reward) {
        List<BookedService> lines = new java.util.ArrayList<>();
        boolean used = false;
        long off = 0;
        for (BookedService s : offerPriced) {
            long list = s.listPricePaise() == null ? s.pricePaise() : s.listPricePaise();
            long withReward = rewardPrice(list, reward.percent());
            if (withReward < s.pricePaise()) {
                lines.add(new BookedService(s.serviceId(), s.name(), s.durationMin(), withReward, s.priceIsFrom(), null,
                        list));
                used = true;
                off += list - withReward;
            } else {
                lines.add(s);
            }
        }
        return used ? new Priced(lines, reward, reward.percent(), false, off)
                : new Priced(offerPriced, reward, null, true, 0);
    }

    /**
     * A service's price with the reward: {@code percent}% off its list price, to the nearest rupee (half a rupee up),
     * never below one rupee unless the reward is 100% (that visit is free) or the service is free.
     */
    public static long rewardPrice(long listPaise, int percent) {
        if (listPaise <= 0) {
            return listPaise;
        }
        return percent >= 100 ? 0 : SalonOffer.nearestPriceOf(listPaise, percent);
    }

    // ---------- counting (LoyaltyJob) ----------

    /**
     * A visit done at a salon on Pro, with a priced service: counted (once, one a day), and the customer's reward
     * earned when it makes {@code every - 1}. False when it wasn't counted (counted already, or that day already).
     */
    boolean counted(UUID shopId, String who, UUID appointmentId, LocalDate day, Instant now) {
        Settings s = store.settings(shopId).filter(r -> r.proFrom() != null && r.proUntil() == null)
                .orElseGet(() -> store.onPro(shopId, now));
        if (!store.countVisit(appointmentId, shopId, who, day, now, false)) {
            return false;
        }
        earnIfDue(shopId, who, new Standing(State.PRO, s), now);
        return true;
    }

    /** A reward visit done: its reward used, and the visit takes its day's place (it counts towards nothing). */
    void used(LoyaltyStore.Settled held, Instant now) {
        if (store.use(held.rewardId(), now)) {
            store.countVisit(held.appointmentId(), held.shopId(), held.who(), held.day(), now, true);
        }
    }

    /** The customer's counted visits since their last reward, within 12 months of each other and of now. */
    int count(UUID shopId, String who, Instant now) {
        return count(store.visitsAfter(shopId, who, store.lastEarned(shopId, who), VISITS_READ), now);
    }

    /** As above, of visits already read (newest first). */
    static int count(List<Counted> visits, Instant now) {
        int n = 0;
        Instant newer = now;
        for (Counted v : visits) {
            if (Duration.between(v.at(), newer).compareTo(KEEP) > 0) {
                break;   // a gap of more than 12 months: what came before doesn't count any more
            }
            if (!v.reward()) {
                n++;
            }
            newer = v.at();
        }
        return n;
    }

    private void earnIfDue(UUID shopId, String who, Standing s, Instant now) {
        if (count(shopId, who, now) >= s.every() - 1) {
            store.earn(shopId, who, s.percent(), now);   // nothing when one is open already
        }
    }

    /**
     * Where the salon is now, by its plan in effect: on Pro (its row says so from now if it didn't), within 30 days
     * after Pro, or neither. Seen not on Pro, its row says since when.
     */
    Standing standing(UUID shopId, Instant now) {
        Optional<Settings> row = store.settings(shopId);
        if (features.pro(shopId)) {
            Settings s = row.filter(r -> r.proFrom() != null && r.proUntil() == null)
                    .orElseGet(() -> store.onPro(shopId, now));
            return new Standing(State.PRO, s);
        }
        if (row.isEmpty() || row.get().proFrom() == null) {
            return new Standing(State.OFF, row.orElse(null));
        }
        Settings s = row.get();
        if (s.proUntil() == null) {
            // From the moment the plan changed, not when it was noticed (Neha's 3a); another server may have written it
            Instant ended = features.proEndedAt(shopId, now);
            store.offPro(shopId, ended);
            Settings seen = s;
            s = store.settings(shopId).filter(r -> r.proUntil() != null)
                    .orElseGet(() -> new Settings(seen.every(), seen.percent(), seen.proFrom(), ended));
        }
        return new Standing(windowClosed(s, now) ? State.OFF : State.HONOUR, s);
    }

    /**
     * The 30 days after the salon left Pro are over (now at or after pro_until + 30 days, the same clock time, no
     * rounding to midnight): the rewards earned are no longer given, and coming back to Pro later doesn't bring them
     * back (the owner's rule: "usable for 30 days after leaving Pro"; a HELD one given back after it is deleted).
     * The same rule: {@link #shown} and, in SQL, LoyaltyStore.onPro.
     */
    static boolean windowClosed(Settings s, Instant now) {
        return s != null && s.proUntil() != null && !now.isBefore(s.proUntil().plus(HONOUR));
    }

    static ApiException planFeature() {
        return new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Pro.");
    }
}
