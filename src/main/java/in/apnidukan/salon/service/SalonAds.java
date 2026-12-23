package in.apnidukan.salon.service;

import in.apnidukan.common.context.MessageCards;
import in.apnidukan.common.context.AdsConsent;
import in.apnidukan.common.context.ReviewAccounts;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.SalonOwnCardViews.AdPage;
import in.apnidukan.salon.api.SalonOwnCardViews.AdView;
import in.apnidukan.salon.api.SalonOwnCardViews.Hidden;
import in.apnidukan.salon.api.SalonOwnCardViews.HomeAd;
import in.apnidukan.salon.api.SalonOwnCardViews.OpenedAd;
import in.apnidukan.salon.api.SalonOwnCardViews.Report;
import in.apnidukan.salon.api.SalonOwnCardViews.Reported;
import in.apnidukan.salon.api.SalonOwnCardViews.SeenCard;
import in.apnidukan.salon.domain.AdTurn;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardDesign;
import in.apnidukan.salon.domain.CardDid;
import in.apnidukan.salon.domain.CardKind;
import in.apnidukan.salon.domain.CardSalon;
import in.apnidukan.salon.domain.SalonCard;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.SalonAdStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonOwnCardStore.Ad;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * "Featured nearby": the ads of salons near a person, one on Home and all of them in a list. An ad is a card the owner made
 * himself (CardKind.NEW_PEOPLE; Pro and the free trial), and salons take turns ({@link AdTurn}); nothing can be paid to be
 * shown more. The salon list knows nothing of all this: its order never depends on an ad or a plan.
 *
 * <p><b>Who gets which:</b> ads of salons within the list's 2 km of the place they chose, that can be booked now, and that
 * aren't theirs already: booked on Clozest before (whatever came of it: the ad says "you haven't booked it"), saved, stopped,
 * hidden, where they work, or whose ad they told us isn't right to show. Nothing else about the person is used or kept: which ads they saw (90 days) and hid.
 *
 * <p><b>Only who agreed</b> to the privacy policy that says so gets ads ({@link AdsConsent}); for anybody else there are none,
 * and nothing is written. The owners make theirs before that.
 *
 * <p><b>When two servers do this at once:</b> whose turn it is is worked out, not counted, so there is nothing to disagree
 * about; a person has one row a salon, so the same showing told by two phones is one.
 */
@Service
public class SalonAds {

    /** Ads a page of the list. */
    static final int PAGE = 20;
    /** Kept, and counted as seen, as long. */
    static final Duration KEPT = Duration.ofDays(90);
    /** Home's ad is looked for among so many first, then among twice as many: salons full for a week are passed over. */
    private static final int LOOK_AT = 5;
    /** Salons whose owner's number one person gets a day by opening ads: a made-up place lists every ad there. */
    static final int NUMBERS_A_DAY = 100;
    /** What they did with an ad counts so long after the owner changed it. */
    private static final Duration JUST_CHANGED = Duration.ofHours(1);
    /** A list may be paged through so long. */
    private static final Duration PAGED = Duration.ofDays(1);
    private static final int HOMES_PER_MINUTE = 60;
    private static final Logger log = LoggerFactory.getLogger(SalonAds.class);

    private final NearbyAds nearby;
    private final SalonAdStore ads;
    private final SalonOwnCardStore cards;
    private final SalonOwnCards own;
    private final CardSendStore sends;
    private final CustomerCards reports;
    private final SalonSetups setups;
    private final SalonLoads loads;
    private final SalonFeatures features;
    private final BookingService bookings;
    private final AppointmentStore appointments;
    private final ShopDirectory shops;
    private final ReviewAccounts reviewAccounts;
    private final FileRefs files;
    private final RateLimiter limits;
    private final AdsConsent consent;
    private final Clock clock;

    SalonAds(NearbyAds nearby, SalonAdStore ads, SalonOwnCardStore cards, SalonOwnCards own, CardSendStore sends,
             CustomerCards reports, SalonSetups setups, SalonLoads loads, SalonFeatures features, BookingService bookings,
             AppointmentStore appointments, ShopDirectory shops, ReviewAccounts reviewAccounts, FileRefs files,
             RateLimiter limits, AdsConsent consent, Clock clock) {
        this.consent = consent;
        this.nearby = nearby;
        this.ads = ads;
        this.cards = cards;
        this.own = own;
        this.sends = sends;
        this.reports = reports;
        this.setups = setups;
        this.loads = loads;
        this.features = features;
        this.bookings = bookings;
        this.appointments = appointments;
        this.shops = shops;
        this.reviewAccounts = reviewAccounts;
        this.files = files;
        this.limits = limits;
        this.clock = clock;
    }

    /** The ads this person may get here: who hasn't what, and the first two salons of the list there. */
    private record Mine(Map<UUID, ShopCard> ads, Set<UUID> nearest, Map<UUID, SalonAdStore.Seen> seen) {
        static final Mine NONE = new Mine(Map.of(), Set.of(), Map.of());
    }

    // ---------- seeing them ----------

    /**
     * The ad for Home. Not one of the first two salons of the list below it, unless there is no other. No transaction: a few
     * single statements, each of which sees its own moment, as for the salon list.
     */
    public HomeAd home(UUID userId, BigDecimal latitude, BigDecimal longitude, Set<SalonCategory> categories,
                       Set<SalonLevel> levels) {
        BookingService.requireInIndia(latitude, longitude);
        requireHomesLeft(userId);
        Instant now = now();
        Mine mine = !consent.given(userId) ? Mine.NONE
                : mine(userId, latitude, longitude, categories, levels, now).orElse(Mine.NONE);
        List<AdTurn> turns = AdTurn.home(turns(mine, now), userId, LocalDate.ofInstant(now, SalonTime.ZONE), mine.nearest());
        for (int from = 0, most = LOOK_AT; from < turns.size(); from += most, most *= 2) {
            List<UUID> next = turns.subList(from, Math.min(turns.size(), from + most)).stream().map(AdTurn::shopId).toList();
            Ready ready = ready(next, now);
            UUID chosen = next.stream().filter(id -> ready.ads().containsKey(id) && ready.busy().containsKey(id)
                    && ready.busy().get(id).nextFree() != null).findFirst().orElse(null);
            if (chosen != null) {
                return new HomeAd(views(List.of(chosen), mine, ready, now, now).get(0), turns.size() > 1);
            }
        }
        return new HomeAd(null, false);
    }

    /**
     * All of them, {@value #PAGE} a page: those they haven't seen in turn order, then those they have, the last seen first.
     * The order is that of the moment the first page was read ({@code asOf}), though they are seen while paging.
     * @param after the salon of the page's last ad; null, with asOf: the first page
     */
    public AdPage all(UUID userId, BigDecimal latitude, BigDecimal longitude, Set<SalonCategory> categories,
                      Set<SalonLevel> levels, UUID after, Instant asOf) {
        BookingService.requireInIndia(latitude, longitude);
        bookings.requireReadsLeft(userId);
        Instant now = now();
        if ((after == null) != (asOf == null)) {
            throw SalonCalendar.invalid("asOf", "send after and asOf together");
        }
        if (asOf != null && (asOf.isBefore(now.minus(PAGED)) || asOf.isAfter(now.plusSeconds(60)))) {
            throw SalonCalendar.invalid("asOf", "read the first page again");
        }
        Instant then = asOf == null ? now : asOf;
        if (!consent.given(userId)) {
            return new AdPage(List.of(), then, false);
        }
        Mine mine = mine(userId, latitude, longitude, categories, levels, now)
                .orElseThrow(() -> new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                        "We're having a short problem. Try again in a few seconds.").retryAfter(2));
        Comparator<AdTurn> order = AdTurn.list(userId, LocalDate.ofInstant(then, SalonTime.ZONE));
        List<UUID> rest = turns(mine, then).stream().sorted(order)
                .filter(t -> after == null || order.compare(t, turn(after, mine, then)) > 0).map(AdTurn::shopId).toList();
        List<UUID> page = rest.subList(0, Math.min(PAGE, rest.size()));
        return new AdPage(views(page, mine, ready(page, now), then, now), then, rest.size() > PAGE);
    }

    /** Empty: too much is being read at this moment. */
    private Optional<Mine> mine(UUID userId, BigDecimal latitude, BigDecimal longitude, Set<SalonCategory> categories,
                      Set<SalonLevel> levels, Instant now) {
        NearbyAds.Near near = nearby.at(latitude, longitude, reviewAccounts.seesTestSalons(userId), categories, levels)
                .orElse(null);
        if (near == null) {
            return Optional.empty();
        }
        if (near.ads().isEmpty()) {
            return Optional.of(Mine.NONE);
        }
        SalonAdStore.Hers hers = ads.hers(userId, now.minus(KEPT));
        return Optional.of(new Mine(near.ads().entrySet().stream().filter(e -> !hers.not().contains(e.getKey()))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)), near.nearest(), hers.seen()));
    }

    private static List<AdTurn> turns(Mine mine, Instant then) {
        return mine.ads().keySet().stream().map(id -> turn(id, mine, then)).toList();
    }

    private static AdTurn turn(UUID shopId, Mine mine, Instant then) {
        SalonAdStore.Seen seen = mine.seen().get(shopId);
        return new AdTurn(shopId, seen == null ? null : seen.by(then));
    }

    /**
     * What is kept a minute asked again, for the few that are shown: taken off, stopped, changed or paused since.
     * @param busy of those that take bookings
     */
    private record Ready(Map<UUID, Ad> ads, Map<UUID, SalonSetups.Current> currents, Map<UUID, SalonLoads.CardLoad> busy) {
    }

    private Ready ready(Collection<UUID> shopIds, Instant now) {
        Map<UUID, Ad> on = cards.ads(shopIds);
        Map<UUID, SalonSetups.Current> open = on.isEmpty() ? Map.of() : setups.currentAll(on.keySet()).entrySet().stream()
                .filter(e -> NearbyAds.bookable(e.getValue(), now))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        on.keySet().retainAll(open.keySet());
        return new Ready(on, open, loads.forCards(open.values(), now));
    }

    /** The ads of these salons that are ready, in this order. */
    private List<AdView> views(List<UUID> shopIds, Mine mine, Ready ready, Instant then, Instant now) {
        List<UUID> shown = shopIds.stream().filter(ready.ads()::containsKey).toList();
        if (shown.isEmpty()) {
            return List.of();
        }
        Map<UUID, SalonSummary> salons = bookings.summaries(shown.stream().map(mine.ads()::get).toList(), null, null,
                ready.currents(), ready.busy(), now).stream().collect(Collectors.toMap(SalonSummary::id, Function.identity()));
        Map<UUID, String> photos = photos(shown.stream().map(ready.ads()::get).toList());
        return shown.stream().map(id -> view(ready.ads().get(id), salons.get(id), ready.currents().get(id).setup(), photos,
                turn(id, mine, then).seenAt() != null, now)).toList();
    }

    private Map<UUID, String> photos(List<Ad> shown) {
        List<UUID> ids = shown.stream().map(Ad::photoFileId).filter(Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? Map.of() : files.links(ids);
    }

    private static AdView view(Ad ad, SalonSummary salon, SalonSetups.Setup setup, Map<UUID, String> photos, boolean seen,
                               Instant now) {
        CardContent c = ad.card().content();
        return new AdView(ad.card().id(), salon, CardSalon.of(salon.category(), salon.level()), c.design(), c.line(), c.words(),
                SalonOwnCards.prices(setup, SalonOwnCards.priced(c, setup.bookable()), now),
                c.design() == CardDesign.PRICES.number() ? LocalDate.ofInstant(now, SalonTime.ZONE) : null,
                ad.photoFileId() == null ? null : photos.get(ad.photoFileId()), ad.madeWithAi(), seen);
    }

    // ---------- one of them ----------

    /**
     * Full screen, with the link and the number; whoever they are to the salon by now. Changed, stopped, taken off, hidden (also for
     * them alone, as they told us), or not in the plan any more: {@code available} false, with the salon's name. A salon that is only paused or full keeps its ad
     * here: its page says so. 404 CARD_NOT_FOUND.
     * @param latitude both null: without a distance
     */
    @Transactional(readOnly = true)
    public OpenedAd open(UUID userId, UUID cardId, BigDecimal latitude, BigDecimal longitude) {
        bookings.requireReadsLeft(userId);
        if (latitude != null) {
            BookingService.requireInIndia(latitude, longitude);
        }
        SalonCard card = find(userId, cardId);
        ShopCard shop = shops.find(card.shopId()).orElseThrow(SalonAds::notFound);
        MessageCards.Salon salon = new MessageCards.Salon(shop.id(), shop.name(), shop.area(), shop.city());
        Optional<CardSendStore.Told> told = sends.toldAd(userId, cardId);
        boolean reported = told.isPresent();
        Ad ad = cards.ads(List.of(shop.id())).get(shop.id());
        if (ad == null || !ad.card().id().equals(cardId) || !CardKind.NEW_PEOPLE.on(features.plan(shop.id()))
                || told.filter(CardSendStore.Told::notRight).isPresent()) {
            return new OpenedAd(cardId, false, salon, null, null, null, reported);
        }
        Instant now = now();
        Map<UUID, SalonSetups.Current> current = Map.of(shop.id(), setups.current(shop.id()));
        SalonSummary summary = bookings.summaries(List.of(latitude == null ? shop : MySalons.away(shop, latitude, longitude)),
                null, null, current, loads.forCards(current.values().stream().filter(c -> !c.closedAt(now)).toList(), now), now)
                .get(0);
        CardContent c = card.content();
        return new OpenedAd(cardId, true, salon, view(ad, summary, current.get(shop.id()).setup(), photos(List.of(ad)), true,
                now), c.link(), c.showPhone() && numberLeft(userId, shop.id()) ? own.phoneOf(card.ownerId())
                : null, reported);
    }

    /**
     * On their screen for three seconds, opened, the link or Call tapped: once a day each, whoever sends it how often. That
     * the phone was really sent the ad isn't checked: it names its own place anyway, and an account counts once a salon.
     */
    @Transactional
    public void seen(UUID userId, List<SeenCard> what) {
        reports.requireCountsLeft(userId);
        if (!consent.given(userId)) {
            return;
        }
        appointments.lockCustomer(userId);   // two phones one after the other, and never beside an account deletion
        bookings.requireLiveAccount(userId);
        Instant now = now();
        Instant today = Availability.dayStart(LocalDate.ofInstant(now, SalonTime.ZONE));
        for (CardDid did : CardDid.values()) {
            List<UUID> ids = what.stream().filter(s -> s.what() == did).map(SeenCard::id).distinct().sorted().toList();
            if (!ids.isEmpty()) {
                ads.did(userId, ids, did, now, today, now.minus(JUST_CHANGED));
            }
        }
    }

    /** "Don't show me this ad": no ad of this salon any more. 404 SALON_NOT_FOUND. */
    @Transactional
    public Hidden hide(UUID userId, UUID salonId) {
        bookings.requireReadsLeft(userId);
        if (shops.find(salonId).filter(s -> "SALON".equals(s.type())).isEmpty() || reviewAccounts.hiddenFrom(userId, salonId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon.");
        }
        appointments.lockCustomer(userId);
        bookings.requireLiveAccount(userId);
        ads.hide(userId, salonId, now());
        return new Hidden(true);
    }

    /** "Undo". Not hidden: fine too. */
    @Transactional
    public Hidden showAgain(UUID userId, UUID salonId) {
        bookings.requireReadsLeft(userId);
        appointments.lockCustomer(userId);
        ads.showAgain(userId, salonId);
        return new Hidden(false);
    }

    /**
     * "Tell us": as for a card in a message (CustomerCards.report), with the same limit a day for both; our team finds it in
     * the same list. Again too, and for an ad that isn't shown any more.
     */
    @Transactional
    public Reported report(UUID userId, UUID cardId, Report in) {
        bookings.requireReadsLeft(userId);
        appointments.lockCustomer(userId);
        bookings.requireLiveAccount(userId);
        SalonCard card = find(userId, cardId);
        Optional<CardSendStore.Told> before = sends.toldAd(userId, cardId);
        Instant now = now();
        if (!CustomerCards.twice(before, in, now)) {
            UUID id = UUID.randomUUID();
            reports.tell(userId, id, "About the ad from " + shops.find(card.shopId()).map(ShopCard::name).orElse("a salon"), in,
                    now);
            if (before.isPresent()) {
                sends.report(userId, before.get().id(), in.reason().name(), now);
            } else {
                sends.reportAd(id, userId, cardId, card.shopId(), in.reason().name(), now);
            }
        }
        return new Reported(true);
    }

    /** An ad of a salon this person may see, whatever became of it. */
    private SalonCard find(UUID userId, UUID cardId) {
        return cards.find(cardId).filter(c -> c.kind() == CardKind.NEW_PEOPLE && c.check() == SalonCard.Check.OK)
                .filter(c -> !reviewAccounts.hiddenFrom(userId, c.shopId())).orElseThrow(SalonAds::notFound);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "CARD_NOT_FOUND", "This card isn't here any more.");
    }

    /** The same salon again is free. No answer from Redis: no number, as for a script that waits for that; the ad opens. */
    private boolean numberLeft(UUID userId, UUID shopId) {
        try {
            return limits.tryAddDistinct("ad-numbers:" + userId, shopId.toString(), NUMBERS_A_DAY, Duration.ofDays(1));
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the ads' numbers ({}); opened without", redisDown.getClass().getSimpleName());
            return false;
        }
    }

    /** Counted apart from the salon reads, so opening Home never uses those up. While Redis doesn't answer: let through. */
    private void requireHomesLeft(UUID userId) {
        String key = "home-ads:" + userId;
        try {
            if (!limits.tryHit(key, HOMES_PER_MINUTE, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many tries. Wait a few seconds and try again.").retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the ads' count ({}); letting it through", redisDown.getClass().getSimpleName());
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
