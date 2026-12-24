package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.jobs.LongStatements;
import in.apnidukan.salon.repo.CardCheckStore;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.SalonAdStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every hour: which cards went to whom, and what they did with them, goes 90 days after it was sent (as the messages:
 * app.notifications.keep-days), as who saw a salon's ad, or at once when the salon closed; then the versions of a card that nobody can see any more, and own pictures on no card. In slices, each its own short
 * statement; one server at a time; safe to run twice.
 */
@Component
public class SalonCardCleanupJob {

    static final int BATCH = 5_000;
    /** A version just replaced may still be going with a message at this moment. */
    static final Duration JUST_REPLACED = Duration.ofDays(1);
    /** What our team took off can't be chosen again for this long. */
    static final Duration KEEP_TAKEN_OFF = Duration.ofDays(365);
    /** A card replaced or refused: chosen again without a check, or not to be tried again, as long; then its picture goes. */
    static final Duration KEEP_UNUSED = Duration.ofDays(30);
    /** The checks themselves, without pictures or words: a little longer than the limits look back. */
    static final Duration KEEP_CHECKS = Duration.ofDays(40);
    /** Own pictures and words of a salon never approved. */
    static final Duration KEEP_DRAFTS = Duration.ofDays(90);
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(SalonCardCleanupJob.class);

    private final SalonOwnCardStore cards;
    private final CardSendStore sends;
    private final SalonAdStore ads;
    private final OwnCardReads reads;
    private final CardCheckStore checks;
    private final OwnPictures pictures;
    private final SalonFeatures features;
    private final JobLeases leases;
    private final LongStatements statements;
    private final Clock clock;
    private final boolean jobs;

    public SalonCardCleanupJob(SalonOwnCardStore cards, CardSendStore sends, SalonAdStore ads, OwnCardReads reads,
                               CardCheckStore checks, OwnPictures pictures, SalonFeatures features,
                               JobLeases leases,
                               LongStatements statements, Clock clock, @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.cards = cards;
        this.sends = sends;
        this.ads = ads;
        this.reads = reads;
        this.checks = checks;
        this.pictures = pictures;
        this.features = features;
        this.leases = leases;
        this.statements = statements;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 900_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("salon-cards", MAX_ROUND, this::runOnce);
        }
    }

    /** With the plan, the public copy of an own picture comes and goes: nothing else is written when a plan changes. */
    @Scheduled(fixedDelay = 300_000, initialDelay = 90_000)
    public void scheduledPlans() {
        if (jobs) {
            leases.runExclusively("salon-card-plans", Duration.ofMinutes(4), this::plans);
        }
    }

    public void plans() {
        Map<UUID, Boolean> marked = cards.ownOnCard();
        SalonFeatures.Cache plans = features.cache();
        plans.load(marked.keySet());
        marked.forEach((shopId, in) -> {
            boolean now = SalonOwnCards.sends(plans.plan(shopId));
            if (now != in) {
                cards.inPlan(shopId, now);
            }
        });
    }

    /** One round; returns how many rows went. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        int gone = 0;
        int n;
        do {
            n = statements.run(() -> sends.purge(reads.oldest(), BATCH));
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> ads.purge(now.minus(SalonAds.KEPT), BATCH));
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> ads.purgeHides(BATCH));
            gone += n;
        } while (n == BATCH);
        statements.run(() -> cards.forgetRefused(now.minus(KEEP_UNUSED), now));
        statements.run(() -> checks.giveUp(now.minus(KEEP_DRAFTS), now));
        do {
            n = statements.run(() -> cards.purge(now.minus(JUST_REPLACED), now.minus(KEEP_UNUSED),
                    now.minus(KEEP_TAKEN_OFF), BATCH));
            gone += n;
        } while (n == BATCH);
        do {
            n = statements.run(() -> checks.purge(now.minus(KEEP_CHECKS), BATCH));
            gone += n;
        } while (n == BATCH);
        gone += pictures(now.minus(JUST_REPLACED));
        if (gone > 0) {
            log.info("Salon cards past their time deleted: {} rows", gone);
        }
        return gone;
    }

    /** Own pictures on no card, each in a transaction of its own. */
    private int pictures(Instant before) {
        int gone = 0;
        List<UUID> unused;
        int released;
        do {
            unused = statements.run(() -> pictures.unused(before));
            released = (int) unused.stream().filter(pictures::releaseUnused).count();
            gone += released;
        } while (unused.size() == OwnPictures.SLICE && released > 0);
        return gone;
    }
}
