package in.apnidukan.shops.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.shops.domain.ShopRole;
import in.apnidukan.shops.repo.GoogleListingStore;
import in.apnidukan.shops.repo.GoogleListingStore.Due;
import in.apnidukan.shops.repo.ShopMemberRepository;
import in.apnidukan.shops.service.GooglePlaces.Listing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * "Get found on Google Maps too": every half hour, on one server at a time, asks Google Places whether approved salons
 * are on Google Maps ({@link GooglePlaces}), a few at a time with no transaction open, and writes each answer in its
 * own short transaction:
 * <ul>
 *   <li>a salon never asked: FOUND or UNSURE, done (nothing said); MISSING, its owner is told once (a message, and a
 *       card on Today until he answers it) and it is asked again in a week; ERROR (Google couldn't answer), asked
 *       again the next day {@value #MAX_CHECKS} times, then once a week (a key set up wrong and fixed later still
 *       reaches every salon);</li>
 *   <li>a week later, still MISSING and not answered: one reminder, then nothing more. FOUND: the card goes.</li>
 *   <li>after "I've added it": asked again in a few days, only to know (nothing said either way).</li>
 * </ul>
 * Only the owner hears of it (it is his to add). Without GOOGLE_GEOCODING_KEY nothing is asked. At most
 * {@value #BATCH} salons a round: a few cents' worth of Google calls, and a new salon is asked within half an hour of
 * its approval.
 */
@Component
public class SalonGoogleListingJob {

    private static final Logger log = LoggerFactory.getLogger(SalonGoogleListingJob.class);
    static final String TOLD_TYPE = "SALON_GOOGLE_LISTING";
    static final String REMINDER_TYPE = "SALON_GOOGLE_LISTING_AGAIN";
    static final String URL = "/salon/day";
    static final int BATCH = 20;
    static final int MAX_CHECKS = 5;
    static final Duration RECHECK_AFTER = Duration.ofDays(7);
    static final Duration RETRY_AFTER = Duration.ofDays(1);
    static final Duration AFTER_ADDED = Duration.ofDays(4);
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);

    private final GooglePlaces places;
    private final GoogleListingStore store;
    private final ShopMemberRepository members;
    private final Notifications notifications;
    private final JobLeases leases;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;

    @Autowired
    public SalonGoogleListingJob(@Value("${app.geocoding.google-key:}") String googleKey,
                                 @Value("${app.places.google-url:}") String googleUrl,
                                 GoogleListingStore store, ShopMemberRepository members, Notifications notifications,
                                 JobLeases leases, PlatformTransactionManager transactions, Clock clock,
                                 @Value("${app.jobs.enabled:true}") boolean enabled) {
        this(googleKey.isBlank() ? null : new GooglePlaces(googleKey.strip(),
                        googleUrl.isBlank() ? GooglePlaces.GOOGLE : URI.create(googleUrl.strip())),
                store, members, notifications, leases, transactions, clock, enabled);
    }

    /** @param places null when there is no key */
    SalonGoogleListingJob(GooglePlaces places, GoogleListingStore store, ShopMemberRepository members,
                          Notifications notifications, JobLeases leases, PlatformTransactionManager transactions,
                          Clock clock, boolean enabled) {
        this.places = places;
        this.store = store;
        this.members = members;
        this.notifications = notifications;
        this.leases = leases;
        this.transactions = new TransactionTemplate(transactions);
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 30 * 60_000, initialDelay = 90_000)
    public void scheduled() {
        if (enabled && places != null) {
            leases.runExclusively("salon-google-listing", MAX_ROUND, this::runOnce);
        }
    }

    /** One round: up to {@value #BATCH} salons. Returns how many were asked about. Called by tests too. */
    public int runOnce() {
        if (places == null) {
            return 0;
        }
        Instant now = now();
        List<Due> due = transactions.execute(s -> store.due(now, BATCH));
        for (Due d : due) {
            Listing listing;
            try {
                listing = places.check(d.name(), d.latitude(), d.longitude());
            } catch (RuntimeException e) {   // never one salon's problem stopping the round
                log.warn("Google listing check of shop {} failed: {}", d.shopId(), e.getClass().getSimpleName());
                listing = Listing.ERROR;
            }
            Listing answer = listing;
            transactions.executeWithoutResult(s -> save(d, answer, now()));
        }
        return due.size();
    }

    private void save(Due d, Listing listing, Instant now) {
        int checks = d.checks() + 1;
        boolean wasMissing = "MISSING".equals(d.status());
        switch (listing) {
            case FOUND -> store.save(d.shopId(), "FOUND", checks, now, null, false, false, d.answered());
            case UNSURE -> {
                // Can't tell: nothing said. One that was missing stays so (its card stays until he answers it)
                store.save(d.shopId(), wasMissing ? "MISSING" : "UNSURE", checks, now, null, false, false,
                        d.answered());
            }
            case ERROR -> {
                // A few tries a day apart, then once a week (a key fixed later still reaches every salon)
                Instant next = now.plus(checks >= MAX_CHECKS ? RECHECK_AFTER : RETRY_AFTER);
                store.save(d.shopId(), wasMissing ? "MISSING" : "ERROR", checks, now, next, false, false,
                        d.answered());
            }
            case MISSING -> {
                if (d.answered()) {
                    store.save(d.shopId(), "MISSING", checks, now, null, false, false, d.answered());
                } else if (!d.told()) {
                    if (store.save(d.shopId(), "MISSING", checks, now, now.plus(RECHECK_AFTER), true, false,
                            d.answered())) {
                        tellOwner(d, TOLD_TYPE, now);
                    }
                } else if (!d.reminded()) {
                    if (store.save(d.shopId(), "MISSING", checks, now, null, false, true, d.answered())) {
                        tellOwner(d, REMINDER_TYPE, now);
                    }
                } else {
                    store.save(d.shopId(), "MISSING", checks, now, null, false, false, d.answered());
                }
            }
        }
    }

    private void tellOwner(Due d, String type, Instant now) {
        members.findByShopIdOrderByCreatedAtAscIdAsc(d.shopId()).stream()
                .filter(m -> m.getRole() == ShopRole.OWNER)
                .findFirst()
                .ifPresent(owner -> notifications.queue(notice(owner.getUserId(), type, d.name(), now)));
    }

    static Notice notice(java.util.UUID owner, String type, String salon, Instant now) {
        boolean first = TOLD_TYPE.equals(type);
        String title = first ? "Get found on Google Maps too" : "Still not on Google Maps";
        String body = first
                ? "People searching \"salon near me\" on Google can't see " + salon + " yet. Add it for free, and "
                        + "more new customers will find you."
                : salon + " isn't on Google Maps yet. Adding it is free and takes a few minutes. Open the app to "
                        + "see how.";
        return new Notice(owner, type, null, now, title, body, URL, Map.of()).in(type, Map.of("salon", salon));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
