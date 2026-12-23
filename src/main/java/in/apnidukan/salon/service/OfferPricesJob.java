package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.domain.OfferPrice;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.SalonOfferStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Fixes the prices of offers published before V282 that still run or are to come: once each, as they were when the
 * offer was published. Also those an older server published while a new version was going out. Until an offer is
 * fixed, its prices are the percentage off the list prices, and no lowest price is told. One server at a time.
 */
@Component
public class OfferPricesJob {

    private static final Logger log = LoggerFactory.getLogger(OfferPricesJob.class);

    private static final Duration MAX_ROUND = Duration.ofMinutes(5);
    /** A round starts no new batch after this long, inside its lease. */
    private static final Duration WORK_FOR = Duration.ofMinutes(4);
    private static final UUID FIRST = new UUID(0, 0);

    private final SalonOfferStore offers;
    private final OfferPrices prices;
    private final ShopDirectory shops;
    private final JobLeases leases;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final int batchSize;
    private final boolean enabled;

    public OfferPricesJob(SalonOfferStore offers, OfferPrices prices, ShopDirectory shops, JobLeases leases,
                          TransactionTemplate transactions, Clock clock,
                          @Value("${app.jobs.offer-prices-batch:200}") int batchSize,
                          @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.batchSize = Math.max(1, batchSize);   // 0 would never end a round
        this.offers = offers;
        this.prices = prices;
        this.shops = shops;
        this.leases = leases;
        this.transactions = transactions;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 600_000, initialDelay = 15_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("offer-prices", MAX_ROUND, this::runOnce);
        }
    }

    /**
     * One round: every offer waiting, a batch at a time, each offer in its own short transaction. One that can't be
     * fixed (no history of its services) is passed, so it never holds up the others. Returns how many it fixed. Tests
     * call it.
     */
    public int runOnce() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), SalonTime.ZONE);
        int fixed = 0;
        long stopAt = System.nanoTime() + WORK_FOR.toNanos();
        LocalDate lastDay = today;
        UUID after = FIRST;
        List<SalonOffer> batch;
        do {
            batch = offers.unfixed(lastDay, after, batchSize);
            for (SalonOffer o : batch) {
                fixed += fixOne(o) ? 1 : 0;
                lastDay = o.endsOn();
                after = o.id();
            }
        } while (batch.size() == batchSize && System.nanoTime() - stopAt < 0);
        if (fixed > 0) {
            log.info("Fixed the prices of {} offers", fixed);
        }
        return fixed;
    }

    private boolean fixOne(SalonOffer o) {
        try {
            return Boolean.TRUE.equals(transactions.execute(t -> fix(o.shopId(), o.id())));
        } catch (DataAccessException e) {
            // A busy salon: the next round tries it again
            log.warn("Offer {} keeps its moving prices for now: {}", o.id(), e.getClass().getSimpleName());
            return false;
        }
    }

    private boolean fix(UUID shopId, UUID offerId) {
        // As ending an offer: a booking in progress finishes at the price it read, the next one reads the fixed one
        shops.holdAgainstBookings(shopId);
        Optional<SalonOffer> offer = offers.lock(shopId, offerId);
        if (offer.isEmpty() || offer.get().ended() || offer.get().pricesFixedAt() != null) {
            return false;
        }
        List<OfferPrice> its = prices.fixLate(offer.get());
        if (its.isEmpty()) {
            log.warn("Offer {} has no price history of any service in it: it keeps its moving prices", offerId);
            return false;
        }
        // Its own moment, not the round's: until now it was charged at the moving price (LowestPrice's fourth rule)
        offers.fixPrices(offerId, its, clock.instant().truncatedTo(ChronoUnit.MICROS));
        return true;
    }
}
