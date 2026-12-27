package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.LoyaltyStore;
import in.apnidukan.salon.repo.LoyaltyStore.Done;
import in.apnidukan.salon.repo.LoyaltyStore.Position;
import in.apnidukan.salon.repo.LoyaltyStore.Settled;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Pro loyalty's work in the background (Loyalty says the rules):
 * <ul>
 *   <li>every minute, the rewards held by visits that are over: used when the visit was done, given back when it was
 *       cancelled or missed;</li>
 *   <li>every minute, the visits completed and not read yet (online bookings and walk-ins with a number, from
 *       visit_follow_ups and walk_in_follow_ups, which get a row in the statement that completes the visit, read from
 *       30 minutes before the last one read, each once: loyalty_seen): each one at a salon on Pro, with a priced
 *       service, counted, and a reward earned at the count that earns it. The re-read window covers completions that
 *       commit late with an older stamp (a long automatic-end round stamps its batches with one moment);</li>
 *   <li>every hour, the salons loyalty thinks are on Pro, each checked against its plan in effect: one that left Pro
 *       gets the end of the day its plan changed (SalonFeatures.proEndedAt; the day it was seen off when its subscription
 *       can't say), and its earned rewards are given for 30 days from then;</li>
 *   <li>every minute, the rewards that expired when a salon came back to Pro after its 30 days, with the visits
 *       that earned them ({@link #expire}, Siddharth's F1);</li>
 *   <li>at night (3 AM India time), the rows of customers with no visit counted in 12 months are deleted.</li>
 * </ul>
 * One server at a time (JobLeases), each batch its own short transaction; the read position is in loyalty_marks.
 */
@Component
public class LoyaltyJob {

    private static final Logger log = LoggerFactory.getLogger(LoyaltyJob.class);

    static final int BATCH = 500;
    /** Expired rewards deleted per transaction (with their visits). */
    static final int EXPIRE_BATCH = 5_000;
    /** The expiry's share of a round (Imran's F6), inside the round's 5-minute lease. */
    static final Duration EXPIRE_ROUND = Duration.ofMinutes(2);
    /** Visits are read up to this long ago. */
    static final Duration LAG = Duration.ofMinutes(1);
    /**
     * And from this long before the last one read: the automatic end stamps every batch of a round (up to 5 minutes)
     * with the round's start, so later batches commit with an older stamp; loyalty_seen keeps each visit read once.
     */
    static final Duration RESCAN = Duration.ofMinutes(30);
    private static final Duration MAX_ROUND = Duration.ofMinutes(5);
    private static final UUID FIRST = new UUID(0, 0);

    private final LoyaltyStore store;
    private final Loyalty loyalty;
    private final SalonFeatures features;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean enabled;
    /** The India day of the last night's delete on this server. */
    private volatile LocalDate forgotOn;

    public LoyaltyJob(LoyaltyStore store, Loyalty loyalty, SalonFeatures features, JobLeases leases,
                      LongStatements statements, Clock clock, @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.loyalty = loyalty;
        this.features = features;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 50_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("loyalty", MAX_ROUND, this::runOnce);
        }
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 600_000)
    public void hourly() {
        if (enabled) {
            leases.runExclusively("loyalty-plans", MAX_ROUND, this::checkPlans);
        }
    }

    /** One round: held rewards settled, then new visits counted; returns how many visits it read. Tests call it. */
    public int runOnce() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        int settled = 0;
        int batch;
        do {
            batch = statements.run(() -> settle(now));
            settled += batch;
        } while (batch == BATCH);
        SalonFeatures.Cache plans = features.cache();
        Instant until = now.minus(LAG);
        int read = 0;
        do {
            batch = statements.run(() -> count(now, until, plans));
            read += batch;
        } while (batch == BATCH);
        expire();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        if (LocalTime.ofInstant(now, SalonTime.ZONE).getHour() == 3 && !today.equals(forgotOn)) {
            int gone;
            do {
                gone = statements.run(() -> store.forgetOld(now.minus(Loyalty.KEEP), now.minus(Duration.ofDays(7)), 5_000));
            } while (gone >= 5_000);
            do {
                gone = statements.run(() -> store.forgetSeen(now.minus(Duration.ofDays(2)), 5_000));
            } while (gone >= 5_000);
            forgotOn = today;
        }
        if (settled + read > 0) {
            log.info("Loyalty: {} held rewards settled, {} completed visits read", settled, read);
        }
        return read;
    }

    /**
     * Siddharth's F1: the rewards that expired when a salon came back to Pro after its 30 days (LoyaltyStore.onPro
     * only marks them, in O(1), so no booking waits for this), deleted with the visits that earned them, {@link
     * #EXPIRE_BATCH} rewards a transaction with the jobs' longer statement limit; a salon's expiry is finished (its
     * mark cleared) once none of them is left, a HELD one included. Before the nightly delete, in the same round:
     * never at the same moment as it. Returns how many rewards went.
     */
    public int expire() {
        return expire(EXPIRE_ROUND);
    }

    /**
     * As above, for at most {@code budget} (Imran's F6: the round's own stopAt, as recheck's): what isn't reached goes
     * on in the next round (each batch is its own transaction; a salon's mark stays until it is finished).
     */
    public int expire(Duration budget) {
        long stopAt = System.nanoTime() + budget.toNanos();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        int gone = 0;
        UUID after = null;
        List<LoyaltyStore.Expiring> page;
        outer:
        do {
            page = store.expiring(after, 200);
            for (LoyaltyStore.Expiring e : page) {
                int batch;
                do {
                    if (System.nanoTime() - stopAt > 0) {
                        break outer;   // out of time: the rest next round
                    }
                    batch = statements.run(() -> store.expireBatch(e.shopId(), e.before(), now, EXPIRE_BATCH));
                    gone += batch;
                } while (batch == EXPIRE_BATCH);
                statements.run(() -> store.expiryDone(e.shopId(), e.before()));
            }
            after = page.isEmpty() ? after : page.get(page.size() - 1).shopId();
        } while (page.size() == 200);
        if (gone > 0) {
            log.info("Loyalty: {} rewards expired after a return to Pro deleted, with their visits", gone);
        }
        return gone;
    }

    private int settle(Instant now) {
        List<Settled> over = store.heldAndOver(BATCH);
        for (Settled h : over) {
            if ("COMPLETED".equals(h.status())) {
                loyalty.used(h, now);
            } else {
                store.giveBack(h.rewardId(), h.bySalon(), now);   // cancelled or missed: it stays for the next visit
            }
        }
        return over.size();
    }

    private int count(Instant now, Instant until, SalonFeatures.Cache plans) {
        Position last = store.lockMark().orElse(null);
        if (last == null) {
            // The first round ever: visits are counted from now on (Pro launches with this)
            store.saveMark(new Position(until, FIRST));
            return 0;
        }
        // From well before the last position: a completion that committed late with an older stamp is still read
        List<Done> done = store.unread(last.at().minus(RESCAN), until, BATCH);
        plans.load(done.stream().map(Done::shopId).toList());   // the batch's salons' plans in one read
        for (Done d : done) {
            // A reward visit is settled by itself (settle); a free visit or a salon not on Pro counts nothing, nor does one
            // done while loyalty was switched off (Loyalty.counted)
            if (!d.reward() && d.priced() && plans.pro(d.shopId())) {
                loyalty.counted(d.shopId(), d.who(), d.appointmentId(), d.day(), d.doneAt(), now);
            }
        }
        store.seen(done.stream().map(Done::appointmentId).toList(), now);
        if (!done.isEmpty()) {
            Done newest = done.get(done.size() - 1);
            if (newest.completedAt().isAfter(last.at())) {
                store.saveMark(new Position(newest.completedAt(), newest.appointmentId()));
            }
        }
        return done.size();
    }

    /** The hourly check: salons that left Pro get the moment it changed. Returns how many left. Tests call it. */
    public int checkPlans() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        store.endSwitchedOff(Loyalty.endOfDay(now));   // before the plans: these are on Pro
        int left = 0;
        UUID after = null;
        List<UUID> page;
        do {
            page = store.onProAfter(after, 200);
            SalonFeatures.Cache plans = features.cache();
            plans.load(page);   // the page's plans in one read, not one a salon
            for (UUID shop : page) {
                if (!plans.pro(shop)) {
                    // The day it changed, not now (Neha's 3a), to its end
                    store.offPro(shop, Loyalty.endOfDay(features.proEndedAt(shop, now)));
                    left++;
                }
            }
            after = page.isEmpty() ? after : page.get(page.size() - 1);
        } while (page.size() == 200);
        if (left > 0) {
            log.info("Loyalty: {} salons left Pro", left);
        }
        return left;
    }
}
