package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.LoyaltyStore;
import in.apnidukan.salon.repo.LoyaltyStore.ToTell;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Loyalty ended at a salon (its owner switched it off, or it left Pro or the trial): each app customer with an earned
 * reward there is told its last day, once each time loyalty ends, but never the same reward within 7 days (loyalty_rewards.ends_told_at, V325), from 10 AM the next day (Kabir's
 * M1). We promised them that reward; without a word they would lose it.
 * <ul>
 *   <li>Not told: a reward held by a booking (told if it comes back and has days left), a used one, nobody once loyalty is on
 *       again, and nobody who stopped all messages from that salon. All of it is asked again just before each message goes
 *       (SalonStopCheck).</li>
 *   <li>While customers can't book there (paused, not paid, hidden, no number to call) it waits: "book in the app" wouldn't
 *       be true. So it does while the salon hasn't paid for a month yet and would be hidden within {@link #TIME_TO_USE_IT} (Pooja,
 *       27 Dec): it goes once a payment is in, if the reward is still good then; never when that payment is for Pro, or never
 *       comes. With more days than that left she has time to use it, and hears of it.</li>
 *   <li>Not told: a customer whose own online booking is paused beyond the last day.</li>
 *   <li>Many salons may end on one day: at most app.loyalty.messages-per-round (600) of these wait to be sent at any time,
 *       and the sender takes messages about bookings first. What isn't reached by 8 PM goes on the next morning.</li>
 * </ul>
 */
@Component
public class LoyaltyEndsJob {

    private static final Logger log = LoggerFactory.getLogger(LoyaltyEndsJob.class);

    /** In the customer app's list (Audience: BOOKING) and as a push. */
    public static final String TYPE = "BOOKING_LOYALTY_ENDS";
    static final LocalTime FROM = LocalTime.of(10, 0);
    static final LocalTime UNTIL = LocalTime.of(20, 0);
    /** So long customers must still be able to book there, or the message waits. */
    static final Duration TIME_TO_USE_IT = Duration.ofDays(10);
    /** Customers of one salon told in one transaction. */
    static final int SLICE = 100;
    private static final int SALONS = 200;
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);
    /** A round starts no new slice after this long, inside its lease. */
    private static final Duration WORK_FOR = Duration.ofMinutes(4);

    private final LoyaltyStore store;
    private final ShopDirectory shops;
    private final SalonSetups setups;
    private final SalonFeatures features;
    private final BookingPauses pauses;
    private final Notifications notifications;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final int perRound;
    private final boolean enabled;

    public LoyaltyEndsJob(LoyaltyStore store, ShopDirectory shops, SalonSetups setups, SalonFeatures features, BookingPauses pauses,
                          Notifications notifications,
                          JobLeases leases, LongStatements statements, Clock clock,
                          @Value("${app.loyalty.messages-per-round:600}") int perRound,
                          @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.shops = shops;
        this.setups = setups;
        this.features = features;
        this.pauses = pauses;
        this.notifications = notifications;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.perRound = Math.max(1, perRound);   // 0 would never send any
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 70_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("loyalty-ends", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; returns how many messages it queued. Tests call it. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        LocalTime t = LocalTime.ofInstant(now, SalonTime.ZONE);
        if (t.isBefore(FROM) || !t.isBefore(UNTIL)) {
            return 0;
        }
        int left = perRound - notifications.waiting(TYPE, now, perRound);   // slow push services: the queued ones first
        // pro_until is the midnight that closed the day it ended: from 10 AM on, all that ended yesterday or before
        Instant endedBy = now.minus(Duration.ofHours(FROM.getHour()));
        long stopAt = System.nanoTime() + WORK_FOR.toNanos();
        int told = 0;
        UUID after = null;
        List<UUID> page;
        do {
            page = left <= 0 ? List.of() : store.endedToTell(endedBy, now, after, SALONS);
            for (UUID shop : page) {
                int slice;
                Slice done;
                do {
                    if (left <= 0 || System.nanoTime() - stopAt >= 0) {
                        return sum(told);
                    }
                    slice = Math.min(SLICE, left);
                    done = slice(shop, now, slice);
                    told += done.queued();
                    left -= done.queued();
                } while (done.taken() == slice);
                after = shop;
            }
        } while (page.size() == SALONS);
        return sum(told);
    }

    private static int sum(int told) {
        if (told > 0) {
            log.info("Told {} customers their loyalty reward's last day", told);
        }
        return told;
    }

    /** @param taken customers looked at; queued: those of them who get the message */
    private record Slice(int taken, int queued) {
        static final Slice NOTHING = new Slice(0, 0);
    }

    private Slice slice(UUID shop, Instant now, int most) {
        try {
            return statements.run(() -> tell(shop, now, most));
        } catch (RuntimeException e) {
            // This salon alone: tried again in a minute, the salons after it don't wait for it
            log.warn("Loyalty's end at salon {} waits: {}", shop, e.getClass().getSimpleName());
            return Slice.NOTHING;
        }
    }

    /** In one transaction: the messages exist only if their customers are marked told. */
    private Slice tell(UUID shop, Instant now, int most) {
        Optional<ShopCard> salon = shops.find(shop).filter(s -> "APPROVED".equals(s.status()));
        if (salon.isEmpty() || setups.current(shop).closedAt(now)) {
            return Slice.NOTHING;
        }
        Optional<LoyaltyStore.Settings> loyalty = store.settings(shop).filter(s -> s.proUntil() != null);
        if (loyalty.isEmpty() || !loyalty.get().off() && features.pro(shop)
                || features.hiddenUnlessPaid(shop).filter(now.plus(TIME_TO_USE_IT)::isAfter).isPresent()) {
            return Slice.NOTHING;   // on again, not noted yet; or nobody knows whether they can still book in some days
        }
        List<ToTell> due = store.toTell(shop, now, most);
        if (due.isEmpty()) {
            return Slice.NOTHING;
        }
        store.told(due.stream().map(ToTell::rewardId).toList(), now);
        List<Notice> notices = due.stream().filter(d -> !d.stopped() && Loyalty.canUse(d.ends(), pauses.until(d.userId(), now)))
                .map(d -> notice(d, salon.get(), now)).toList();
        if (!notices.isEmpty()) {
            notifications.queueAll(notices);
        }
        return new Slice(due.size(), notices.size());
    }

    private static Notice notice(ToTell d, ShopCard salon, Instant now) {
        Map<String, Object> values = Map.of("percent", d.percent(), "salon", salon.name(),
                "day", new Notifications.Day(Loyalty.lastDay(d.ends()), "d MMMM"));
        Notifications.Text text = Notifications.Text.of(TYPE, values);
        return new Notice(d.userId(), TYPE, d.rewardId(), now,
                NoticeTexts.title(Language.EN, text).orElseThrow(), NoticeTexts.body(Language.EN, text).orElseThrow(),
                "/salons/" + salon.id(), Map.of()).in(TYPE, values);
    }
}
