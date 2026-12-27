package in.apnidukan.salon.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.BookingResponses.LoyaltyEnded;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;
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
import java.time.temporal.ChronoUnit;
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
 *       end of the India day its plan changed (SalonFeatures.proEndedAt), so it is good all of its last day. Then the
 *       rewards expire: not given, and not brought back if the salon comes back to Pro later (the rewards go then, with
 *       the visits that earned them: LoyaltyStore.onPro).</li>
 *   <li><b>Switched off</b> by the owner ({@link #switchTo}, V325): exactly as leaving Pro, from the end of that day; asked
 *       before the plan, so no plan change starts it again or starts new 30 days. Visits done while it is off never
 *       count; those before stand still and go on once it is on again.</li>
 *   <li><b>A booking the salon cancels</b> after its reward's last day: that reward is good for 30 more days
 *       (loyalty_return, V325).</li>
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

    /** An earned reward is given this long after the end of the day loyalty ended. */
    static final Duration HONOUR = LoyaltyStore.HONOUR;
    /** Visits count for this long after the customer's last visit. */
    static final Duration KEEP = Duration.ofDays(365);
    /** A customer is told at the free times that loyalty ended, this long after it (Kabir: not everybody comes monthly). */
    static final Duration SAY_ENDED = Duration.ofDays(90);
    /** Rewards given per page. */
    static final int PAGE = 30;
    /** Counted visits read at most per customer (a reward comes after at most 9). */
    private static final int VISITS_READ = 50;

    /** Where the salon is with loyalty now. */
    public enum State {
        /** On Pro and switched on: visits count, rewards are earned and given. */
        PRO,
        /** Left Pro, or was switched off, less than 30 days ago: earned rewards are still given, nothing new counts. */
        HONOUR,
        /** Not on Pro, or switched off, for longer. */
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

        /** Its owner switched loyalty off. */
        boolean switchedOff() {
            return settings != null && settings.off();
        }

        /** Whether a reward may still be good: also one with an end of its own (LoyaltyStore.Reward), after the 30 days. */
        boolean mayGive() {
            return state != State.OFF || settings != null && settings.proUntil() != null;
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
     * The Loyalty screen (Y01-Y06): available while loyalty runs; then the rule, since when visits count, and the first page
     * of rewards given.
     * @param off          the owner switched it off (on Pro only): available false, but the rule and the rewards given are here
     * @param lastDay      it ended: the last India day an earned reward is given; null while it runs, and once that is over
     * @param lastDayIfOff while it runs: what lastDay would be if it were switched off now
     */
    public record Overview(boolean available, Integer every, Integer percent, Instant proFrom,
                           List<RewardItem> rewards, RewardsNext rewardsNext, boolean off, LocalDate lastDay,
                           LocalDate lastDayIfOff) {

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

    /** An earned reward waiting for the customer's next visit; {@code lastDay} left out when it has none. */
    public record RewardDue(int percent, @JsonInclude(JsonInclude.Include.NON_NULL) LocalDate lastDay) {
    }

    private static RewardDue due(Reward r) {
        return new RewardDue(r.percent(), lastDay(r.ends()));
    }

    /**
     * A walk-in's number at the counter (W08-W11). {@code count}: the visits already counted for this number since its
     * last reward, not this visit (done visits only, one a day, within 12 months of each other): this visit is number
     * {@code count + 1} of {@code every}. With an earned reward ({@code reward} set) this visit is the reward visit and
     * {@code count} is 0 (the reward's own visits were counted before it). Once loyalty ended (Pro, or the owner's
     * switch): only an earned {@code reward} still good (available false, the rest null).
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
        LocalDate lastDay = s.state() == State.HONOUR ? lastDay(s.settings().proUntil().plus(HONOUR)) : null;
        if (s.state() != State.PRO && !(s.switchedOff() && features.pro(shopId))) {
            return new Overview(false, null, null, null, null, null, false, lastDay, null);
        }
        RewardsPage page = rewards(shopId, null, null);
        if (s.switchedOff()) {
            return new Overview(false, s.every(), s.percent(), null, page.rewards(), page.rewardsNext(), true, lastDay,
                    null);
        }
        return new Overview(true, s.every(), s.percent(), s.settings().proFrom(), page.rewards(), page.rewardsNext(),
                false, null, lastDay(endOfDay(now).plus(HONOUR)));
    }

    /**
     * The owner changes the rule: 4-10 visits and 10-100% (400 VALIDATION_FAILED with details.every or
     * details.percent), on Pro only (409 PLAN_FEATURE), not while it is switched off (409 LOYALTY_OFF: another phone
     * switched it off meanwhile; new numbers alone never switch it on). Answers the screen as it is after.
     */
    @Transactional
    public Overview change(UUID userId, Integer every, Integer percent) {
        requireValid(badRule(every, percent));
        Caller c = access.owner(userId);
        Instant now = clock.instant();
        requirePro(c.shopId(), now);
        // One change at a time: switched off a moment ago, no new rule may give anybody a reward any more
        if (store.lockSettings(c.shopId()).filter(Settings::off).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "LOYALTY_OFF", "Loyalty is switched off. Switch it on first.");
        }
        saveRule(c.shopId(), every, percent, userId, now);
        return overview(c.shopId(), now);
    }

    /**
     * The owner switches loyalty off, or on again (with the two numbers he sees, or as they are). As it is already: nothing
     * changes, so a second tap, or the other owner's phone, never starts new 30 days. 400 VALIDATION_FAILED (details.on,
     * every, percent), on Pro only (409 PLAN_FEATURE). Answers the screen as it is after.
     */
    @Transactional
    public Overview switchTo(UUID userId, Boolean on, Integer every, Integer percent) {
        boolean numbers = every != null || percent != null;
        if (on == null) {
            throw SalonCalendar.invalid("on", "must be true or false");
        }
        if (!on && numbers) {
            throw SalonCalendar.invalid(every != null ? "every" : "percent", "only when switching on");
        }
        if (numbers) {
            requireValid(badRule(every, percent));
        }
        Caller c = access.owner(userId);
        requirePro(c.shopId(), clock.instant());
        Settings was = store.lockSettings(c.shopId()).orElseThrow();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);   // his tap's turn, after whoever held the row
        if (!on) {
            if (!was.off()) {
                store.switchOff(c.shopId(), now, endOfDay(now), userId);
            }
        } else {
            if (was.off()) {
                store.switchOn(c.shopId(), now, userId);
            }
            if (numbers) {
                saveRule(c.shopId(), every, percent, userId, now);
            }
        }
        return overview(c.shopId(), now);
    }

    private static Map<String, Object> badRule(Integer every, Integer percent) {
        Map<String, Object> bad = new LinkedHashMap<>();
        if (every == null || every < 4 || every > 10) {
            bad.put("every", "must be from 4 to 10");
        }
        if (percent == null || percent < 10 || percent > 100) {
            bad.put("percent", "must be from 10 to 100");
        }
        return bad;
    }

    private static void requireValid(Map<String, Object> bad) {
        if (!bad.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid", bad);
        }
    }

    /** On Pro, with loyalty on or switched off; else 409 PLAN_FEATURE. Afterwards the salon has its loyalty_settings row. */
    private Standing requirePro(UUID shopId, Instant now) {
        Standing s = standing(shopId, now);
        if (s.state() != State.PRO && !(s.switchedOff() && features.pro(shopId))) {
            throw planFeature();
        }
        return s;
    }

    private void saveRule(UUID shopId, int every, int percent, UUID by, Instant now) {
        store.saveRule(shopId, every, percent, by, now);
        // Customers who already have the visits the new rule asks for get their reward now (shown is charged)
        store.earnDue(shopId, every, percent, now);
    }

    /** More rewards given, after the previous page's last (both or neither). Owner and helpers, on Pro, also while off. */
    @Transactional
    public RewardsPage rewardsPage(UUID userId, Instant afterAt, UUID afterId) {
        if ((afterAt == null) != (afterId == null)) {
            throw SalonCalendar.invalid(afterAt == null ? "afterAt" : "afterId", "send afterAt and afterId together");
        }
        Caller c = access.ownerOrHelper(userId);
        Standing s = standing(c.shopId(), clock.instant());
        if (s.state() != State.PRO && !(s.switchedOff() && features.pro(c.shopId()))) {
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
        if (s.state() == State.PRO) {
            earnIfDue(c.shopId(), who, s, now);
        }
        RewardDue due = goodReward(c.shopId(), who, s, false, now).map(Loyalty::due).orElse(null);
        if (s.state() != State.PRO) {
            return new NumberState(false, null, null, null, due);
        }
        Tally t = tally(c.shopId(), who, now);
        return new NumberState(true, t.count(), s.every(), s.percent(), due, t.since(s.settings().proFrom()));
    }

    /** Whether a visit with a number counts now, for the walk-in form (anyone who may add walk-ins). */
    boolean counts(UUID shopId, Instant now) {
        return standing(shopId, now).state() == State.PRO;
    }

    /**
     * A customer's loyalty on their page (C08, C09).
     * @param countsForLoyalty false for a walk-in known only by name (walk-ins count only by number): the rest null
     * @param count  visits already counted since their last reward (as {@link NumberState})
     * @param reward their earned reward waiting for their next visit; null when none
     * @param given  rewards they were given at this salon
     * @param countedSince Kavya: the India day their count started here, the later of the salon's Pro start and
     *                     their last reward (as the customer side's)
     * @param off    the owner switched loyalty off: only {@code reward} and {@code given}
     */
    public record CustomerLoyalty(boolean countsForLoyalty, Integer count, Integer every, Integer percent,
                                  RewardDue reward, Integer given, LocalDate countedSince, boolean off) {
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
        Standing s = requirePro(c.shopId(), now);
        boolean on = s.state() == State.PRO;
        String who = key.customerId() != null ? online(key.customerId())
                : key.phone() != null ? walkIn(key.phone()) : null;
        if (who == null) {
            return new CustomerLoyalty(false, null, null, null, null, null, null, !on);
        }
        if (on) {
            earnIfDue(c.shopId(), who, s, now);
        }
        RewardDue due = goodReward(c.shopId(), who, s, false, now).map(Loyalty::due).orElse(null);
        int given = store.given(c.shopId(), who);
        if (!on) {
            return new CustomerLoyalty(true, null, null, null, due, given, null, true);
        }
        Tally t = tally(c.shopId(), who, now);
        return new CustomerLoyalty(true, t.count(), s.every(), s.percent(), due, given,
                t.since(s.settings().proFrom()), false);
    }

    /** A customer's visits since their last reward, as the counter and their page show them. */
    private record Tally(List<Counted> visits, Instant lastEarned, Instant now) {

        int count() {
            return Loyalty.count(visits, now);
        }

        LocalDate since(Instant proFrom) {
            return proFrom == null ? null : countedSince(proFrom, lastEarned, visits, now);
        }
    }

    private Tally tally(UUID shopId, String who, Instant now) {
        Instant lastEarned = store.lastEarned(shopId, who);
        return new Tally(store.visitsAfter(shopId, who, lastEarned, VISITS_READ), lastEarned, now);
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
        if (s.state() == State.PRO) {
            earnIfDue(shopId, who, s, now);
        }
        Optional<Reward> open = goodReward(shopId, who, s, true, now);
        if (open.isEmpty()) {
            return Priced.unchanged(offerPriced);
        }
        return better(offerPriced, open.get());
    }

    /**
     * The customer's earned reward their visit now would use; {@code lock}: to use it. One with an end is good until then
     * (its own, or the 30 days'), one without while loyalty runs. A salon that never had loyalty costs no read.
     */
    private Optional<Reward> goodReward(UUID shopId, String who, Standing s, boolean lock, Instant now) {
        if (!s.mayGive()) {
            return Optional.empty();
        }
        return store.openReward(shopId, who, lock).filter(r -> "EARNED".equals(r.status()))
                .filter(r -> r.ends() == null ? s.state() != State.OFF : now.isBefore(r.ends()));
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

    /**
     * Whether a customer can still book here with a reward that is good until {@code ends} (null: no end set). Where they can't, they aren't
     * shown it at all: "book in the app by ..." would be for nothing. Not while the salon takes no new bookings without an end to name
     * (not paid, no number), nor when the salon's or the customer's own pause lasts until the reward's end.
     */
    static boolean canUse(SalonSetups.Current salon, Instant ends, java.util.function.Supplier<Optional<Instant>> customersPause, Instant now) {
        return !salon.stoppedAt(now) && (ends == null || (!salon.pausedAt(now) || salon.pausedUntil().isBefore(ends))
                && canUse(ends, customersPause.get()));
    }

    static boolean canUse(Instant ends, Optional<Instant> customersPause) {
        return ends == null || customersPause.isEmpty() || customersPause.get().isBefore(ends);
    }

    /**
     * What the customer app's free times show: the reward their next booking uses, the salon's rule while it runs (H2), and
     * that it ended, for a customer it matters to (Kabir's T9, T9b).
     */
    public record FreeTimes(Optional<Reward> reward, Optional<in.apnidukan.salon.api.BookingResponses.LoyaltyRule> rule,
                            Optional<LoyaltyEnded> ended) {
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
        if (c.rewardPercent() != null && (c.rewardGoodUntil() != null ? now.isBefore(c.rewardGoodUntil())
                : shown(c.proFrom(), c.proUntil(), c.expiredBefore(), c.rewardEarnedAt(), now,
                        () -> features.pro(shopId)))) {
            reward = Optional.of(new Reward(null, shopId, who, c.rewardPercent(), "EARNED", now, null, c.rewardEnds()));
        }
        Optional<in.apnidukan.salon.api.BookingResponses.LoyaltyRule> rule =
                c.every() != null && c.proFrom() != null && c.proUntil() == null
                        ? Optional.of(new in.apnidukan.salon.api.BookingResponses.LoyaltyRule(c.every(), c.percent(),
                                count(c.visits(), now), countedSince(c.proFrom(), c.lastEarned(), c.visits(), now)))
                        : Optional.empty();
        return new FreeTimes(reward, rule, reward.isPresent() ? Optional.empty() : ended(c, now));
    }

    /**
     * Loyalty ended here less than 90 days ago, and this customer has no reward (any more): their reward that ended unused,
     * or that the visits they had counted don't go on. Empty when there is nothing they could miss.
     */
    private static Optional<LoyaltyEnded> ended(LoyaltyStore.FreeTimesRead c, Instant now) {
        if (c.proUntil() == null || !now.isBefore(c.proUntil().plus(SAY_ENDED))) {
            return Optional.empty();
        }
        if (c.rewardPercent() != null && c.rewardEnds() != null) {
            return Optional.of(new LoyaltyEnded(c.rewardPercent(), lastDay(c.rewardEnds())));
        }
        return count(c.visits(), now) > 0 ? Optional.of(new LoyaltyEnded(null, null)) : Optional.empty();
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
     * The same 30 days as {@link #windowClosed}, and as loyalty_reward_end (V325) for pricing ({@link #goodReward}), which
     * reads the plan itself (standing). A reward with an end of its own (good_until) isn't asked about here.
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
     * Kavya's countedSince: the India day this customer's count started at the salon, the later of loyalty's start there and
     * their last reward (of any status). Null when visits from before that start count on (the salon came back to Pro, or its
     * owner switched loyalty on again): that day would be wrong.
     */
    static LocalDate countedSince(Instant proFrom, Instant lastEarned, List<Counted> visits, Instant now) {
        if (lastEarned != null && lastEarned.isAfter(proFrom)) {
            return LocalDate.ofInstant(lastEarned, SalonTime.ZONE);
        }
        int counted = count(visits.stream().filter(v -> !v.at().isBefore(proFrom)).toList(), now);
        return counted < count(visits, now) ? null : LocalDate.ofInstant(proFrom, SalonTime.ZONE);
    }

    /** The India midnight that closes {@code t}'s day ({@code t} itself at midnight): from there the 30 days run. */
    static Instant endOfDay(Instant t) {
        return LocalDate.ofInstant(t.minusNanos(1_000), SalonTime.ZONE).plusDays(1).atStartOfDay(SalonTime.ZONE)
                .toInstant();
    }

    /** The last India day before {@code end} (null: none), all of which a reward is good. */
    public static LocalDate lastDay(Instant end) {
        return end == null ? null : LocalDate.ofInstant(end.minusNanos(1_000), SalonTime.ZONE);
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
    public List<BookedService> reprice(UUID appointmentId, List<BookedService> offerPriced, Instant now) {
        Optional<Reward> held = store.heldBy(appointmentId);
        if (held.isEmpty()) {
            return offerPriced;
        }
        Priced p = better(offerPriced, held.get());
        if (p.kept()) {
            store.giveBack(held.get().id(), false, now);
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
     * A visit done (at {@code doneAt}) at a salon on Pro, with a priced service: counted (once, one a day), and the
     * customer's reward earned when it makes {@code every - 1}. False when it wasn't counted (counted already, that day
     * already, or done while its owner had loyalty switched off). Done before he switched it off counts, also when it is
     * read after.
     */
    boolean counted(UUID shopId, String who, UUID appointmentId, LocalDate day, Instant doneAt, Instant now) {
        Optional<Settings> row = store.settings(shopId);
        if (row.isPresent() && row.get().doneWhileOff(doneAt)) {
            return false;
        }
        Settings s = row.filter(r -> r.off() || r.proFrom() != null && r.proUntil() == null)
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
     * Where the salon is now, by its owner's switch, then its plan in effect: on Pro (its row says so from now if it
     * didn't), within 30 days after loyalty ended, or neither. Seen not on Pro, its row says since when.
     */
    Standing standing(UUID shopId, Instant now) {
        Optional<Settings> row = store.settings(shopId);
        if (row.isPresent() && row.get().off()) {
            return switchedOff(shopId, row.get(), now);   // before the plan: no plan starts it again
        }
        if (features.pro(shopId)) {
            Settings s = row.filter(r -> r.proFrom() != null && r.proUntil() == null)
                    .orElseGet(() -> store.onPro(shopId, now));
            return s.off() ? switchedOff(shopId, s, now)   // a moment ago
                    : new Standing(State.PRO, s);
        }
        if (row.isEmpty() || row.get().proFrom() == null) {
            return new Standing(State.OFF, row.orElse(null));
        }
        Settings s = row.get();
        if (s.proUntil() == null) {
            // From the day the plan changed, not when it was noticed (Neha's 3a); another server may have written it
            Instant ended = endOfDay(features.proEndedAt(shopId, now));
            store.offPro(shopId, ended);
            Settings seen = s;
            s = store.settings(shopId).filter(r -> r.proUntil() != null)
                    .orElseGet(() -> new Settings(seen.every(), seen.percent(), seen.proFrom(), ended));
        }
        return new Standing(windowClosed(s, now) ? State.OFF : State.HONOUR, s);
    }

    private Standing switchedOff(UUID shopId, Settings row, Instant now) {
        Settings s = row;
        if (s.proUntil() == null) {   // LoyaltyStore.endSwitchedOff says when
            Instant ended = endOfDay(now);
            store.offPro(shopId, ended);
            s = new Settings(row.every(), row.percent(), row.proFrom(), ended, row.offFrom(), row.offUntil());
        }
        return new Standing(windowClosed(s, now) ? State.OFF : State.HONOUR, s);
    }

    /**
     * The 30 days after loyalty ended are over (now at or after pro_until + 30 days; pro_until is an India midnight): the rewards earned are no longer given, and coming back to Pro later doesn't bring them
     * back (the owner's rule: "usable for 30 days after leaving Pro"; a HELD one given back after it is deleted, unless the
     * salon cancelled its booking: loyalty_return, V325).
     * The same rule: {@link #shown} and, in SQL, LoyaltyStore.onPro.
     */
    static boolean windowClosed(Settings s, Instant now) {
        return s != null && s.proUntil() != null && !now.isBefore(s.proUntil().plus(HONOUR));
    }

    static ApiException planFeature() {
        return new ApiException(HttpStatus.CONFLICT, "PLAN_FEATURE", "This is part of Clozest Pro.");
    }
}
