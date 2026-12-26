package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.common.context.CityAreas;
import in.apnidukan.common.context.CityList;
import in.apnidukan.common.context.CityList.Ask;
import in.apnidukan.common.context.CityList.CityFacts;
import in.apnidukan.common.context.CityList.Listed;
import in.apnidukan.common.context.CityList.Match;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.ReviewAccounts;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.Search;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.BookingResponses.PriceLine;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.SalonListResponses.FoundIn;
import in.apnidukan.salon.api.SalonListResponses.KnownFor;
import in.apnidukan.salon.api.SalonListResponses.ListedSalon;
import in.apnidukan.salon.api.SalonListResponses.SalonListPage;
import in.apnidukan.salon.api.SalonListResponses.Scope;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.CommonService;
import in.apnidukan.salon.domain.ListCursor;
import in.apnidukan.salon.domain.MatchedBy;
import in.apnidukan.salon.domain.SalonTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * GET /salons/list: every live salon of the customer's city, nearest first, with those within 2 km across its border; where the
 * city has none, or isn't known, the nearest ones wherever they are. Distance alone decides the order.
 *
 * <p>A search is by NAME or by SERVICE. By name: the filters are left out, and it leaves the open tab unless all it found is
 * there. By service: the filters count, and it stays in the tab while anything is there. Which one it is: as the app says; else a
 * word of our service list is a service, and other words are a name when a salon's name matches them.
 *
 * <p>At most {@code app.salon.list.at-once} of these run on a server at the same time (then 503 SERVICE_BUSY with Retry-After), so
 * that a flood of them leaves bookings their connections; and a person gets so many pages a minute and a day (429), so that
 * nobody quietly copies a city.
 */
@Service
public class CitySalons {

    static final int PAGE = 30;
    /** Below this many salons in the city, no tabs, and the app says how many there are. */
    static final int TABS_FROM = 10;
    static final int COUNT_MAX = 100;
    /** Prices on a card. */
    private static final int PRICES = 2;
    static final Duration FACTS_KEPT = Duration.ofSeconds(60);
    private static final Duration WAIT = Duration.ofMillis(200);

    private static final Logger log = LoggerFactory.getLogger(CitySalons.class);

    private record FactsKey(int cityId, boolean withTestSalons) {
    }

    private final CityList list;
    private final CityAreas cities;
    private final BookingService bookings;
    private final ReviewAccounts reviewAccounts;
    private final SalonSetups setups;
    private final SalonLoads loads;
    private final FileRefs files;
    private final RateLimiter limits;
    private final Clock clock;
    private final int pagesPerMinute;
    private final int pagesPerDay;
    /** Package-private for the test, which takes every place to see the busy answer. */
    final Semaphore places;
    private final Cache<FactsKey, CityFacts> facts;

    public CitySalons(CityList list, CityAreas cities, BookingService bookings, ReviewAccounts reviewAccounts,
                      SalonSetups setups, SalonLoads loads, FileRefs files, RateLimiter limits, Clock clock,
                      @Value("${app.salon.list.at-once:10}") int atOnce,
                      @Value("${app.salon.list.pages-per-minute:60}") int pagesPerMinute,
                      @Value("${app.salon.list.pages-per-day:400}") int pagesPerDay) {
        this.list = list;
        this.cities = cities;
        this.bookings = bookings;
        this.reviewAccounts = reviewAccounts;
        this.setups = setups;
        this.loads = loads;
        this.files = files;
        this.limits = limits;
        this.clock = clock;
        this.places = new Semaphore(Math.max(1, atOnce), true);
        this.pagesPerMinute = pagesPerMinute;
        this.pagesPerDay = pagesPerDay;
        this.facts = Caffeine.newBuilder().maximumSize(5_000).expireAfterWrite(FACTS_KEPT)
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis())).build();
    }

    /**
     * What a person asks for.
     *
     * @param kind       what the words are, when the app knows (a chip is a service); null: decided here
     * @param group      the open tab; null: all
     * @param categories only these kinds of salon; empty: all
     * @param cursor     the last page's next; null: the first page
     */
    public record Wanted(BigDecimal latitude, BigDecimal longitude, String words, MatchedBy kind, PriceGroup group,
                         Set<SalonCategory> categories, boolean womenStaff, String cursor) {
        public Wanted {
            categories = Set.copyOf(categories);
        }
    }

    /** Which salons to show, once that is decided. */
    private record Choice(Ask ask, MatchedBy matchedBy, FoundIn foundIn) {
    }

    /** What the database said, before the cards are made. */
    private record Found(Choice choice, List<Listed> salons, boolean everywhere, Optional<CityFacts> facts, Integer allCount) {
    }

    public SalonListPage page(UUID customerId, Wanted w) {
        BookingService.requireInIndia(w.latitude(), w.longitude());
        ListCursor cursor = w.cursor() == null || w.cursor().isEmpty() ? null : ListCursor.parse(w.cursor())
                .orElseThrow(() -> SalonCalendar.invalid("cursor", "send the next of the page before, as it was"));
        Search search = SalonSearch.parse(w.words());
        requirePagesLeft(customerId);
        if (search != null && cursor == null) {
            bookings.requireSearchesLeft(customerId);
        }
        Optional<CityAreas.City> city = cities.cityOf(w.latitude().doubleValue(), w.longitude().doubleValue());
        Ask asked = new Ask(city.map(CityAreas.City::id).orElse(null), w.latitude().doubleValue(),
                w.longitude().doubleValue(), w.group(), w.categories(), w.womenStaff(), search,
                reviewAccounts.seesTestSalons(customerId));

        Found found = placed(() -> cursor == null ? first(asked, w.kind()) : next(asked, cursor));

        boolean more = found.salons().size() > PAGE;
        List<Listed> page = more ? found.salons().subList(0, PAGE) : found.salons();
        Choice choice = found.choice();
        MatchedBy matchedBy = page.isEmpty() ? null : choice.matchedBy();
        String next = null;
        if (more) {
            ShopCard last = page.get(PAGE - 1).card();
            next = new ListCursor(found.everywhere(), choice.ask().group(), choice.matchedBy(),
                    new ShopDirectory.Cursor(last.distanceMetres(), last.id())).text();
        }
        return new SalonListPage(cards(page, search, matchedBy), next, city.map(CityAreas.City::name).orElse(null),
                !found.everywhere() ? Scope.CITY : city.isPresent() ? Scope.NEAREST_NO_SALON_IN_CITY : Scope.NEAREST_CITY_UNKNOWN,
                cursor != null || city.isEmpty() ? null : found.facts().map(CityFacts::total).filter(n -> n < TABS_FROM).orElse(null),
                cursor != null ? null : found.facts().map(CitySalons::tabs).orElse(List.of()), choice.ask().group(),
                choice.foundIn(), matchedBy, asked.filtered() && !choice.ask().filtered(), found.allCount());
    }

    /** How many salons the list gives for the same point, words, tab and filters: counted to {@value #COUNT_MAX}. */
    public BookingService.SalonCount count(UUID customerId, Wanted w) {
        BookingService.requireInIndia(w.latitude(), w.longitude());
        Search search = SalonSearch.parse(w.words());
        bookings.requireReadsLeft(customerId);
        Optional<CityAreas.City> city = cities.cityOf(w.latitude().doubleValue(), w.longitude().doubleValue());
        Ask asked = new Ask(city.map(CityAreas.City::id).orElse(null), w.latitude().doubleValue(),
                w.longitude().doubleValue(), w.group(), w.categories(), w.womenStaff(), search,
                reviewAccounts.seesTestSalons(customerId));
        int n = placed(() -> {
            Ask scoped = inScope(asked, cityFacts(asked));
            return list.count(search == null ? scoped : choose(scoped, w.kind()).ask(), COUNT_MAX + 1);
        });
        return new BookingService.SalonCount(Math.min(n, COUNT_MAX), n > COUNT_MAX);
    }

    /** "About 10 salons, in at least two groups" (design-direction-2026-12-26.md, C1). */
    static List<PriceGroup> tabs(CityFacts city) {
        return city.total() >= TABS_FROM && city.groups().size() >= 2 ? city.groups() : List.of();
    }

    // ---------- which salons ----------

    private Found first(Ask asked, MatchedBy kind) {
        Optional<CityFacts> city = cityFacts(asked);
        Ask scoped = inScope(asked, city);
        Choice choice = scoped.search() == null ? new Choice(scoped, null, null) : choose(scoped, kind);
        List<Listed> page = list.page(choice.ask(), null, PAGE + 1);
        if (page.isEmpty() && scoped.cityId() != null && scoped.search() == null && scoped.group() == null
                && !scoped.filtered()) {
            // The city had salons a moment ago (cityFacts), and has none now: the last one paused or closed
            facts.invalidate(new FactsKey(scoped.cityId(), scoped.withTestSalons()));
            city = cityFacts(asked);
            scoped = inScope(asked, city);
            choice = new Choice(scoped, null, null);
            page = list.page(scoped, null, PAGE + 1);
        }
        if (choice.ask().search() != null && choice.matchedBy() == MatchedBy.SERVICE && page.isEmpty()
                && choice.ask().group() != null) {
            choice = moved(choice.ask(), MatchedBy.SERVICE, list.matches(choice.ask().ofGroup(null)));
            page = choice.foundIn() == null ? page : list.page(choice.ask(), null, PAGE + 1);
        }
        if (choice.ask().search() != null && choice.matchedBy() == null) {
            choice = new Choice(choice.ask(), page.stream().anyMatch(Listed::byName) ? MatchedBy.NAME : MatchedBy.SERVICE, null);
        }
        Integer all = page.isEmpty() && choice.ask().search() == null && choice.ask().group() != null && choice.ask().filtered()
                ? list.count(choice.ask().ofGroup(null), COUNT_MAX) : null;
        return new Found(choice, page, scoped.cityId() == null, city, all);
    }

    private Found next(Ask asked, ListCursor cursor) {
        Ask ask = (cursor.everywhere() ? asked.everywhere() : asked).ofGroup(cursor.group());
        if (cursor.matchedBy() == MatchedBy.NAME) {
            ask = ask.unfiltered();
        }
        return new Found(new Choice(ask, cursor.matchedBy(), null), list.page(ask, cursor.after(), PAGE + 1),
                ask.cityId() == null, Optional.empty(), null);
    }

    /** The city's salons; everywhere's when it has none. */
    private static Ask inScope(Ask asked, Optional<CityFacts> city) {
        return city.isPresent() && city.get().total() > 0 ? asked : asked.everywhere();
    }

    /** Kept a minute for each city: how many salons it has (to 10), and in which groups. */
    private Optional<CityFacts> cityFacts(Ask asked) {
        if (asked.cityId() == null) {
            return Optional.empty();
        }
        FactsKey key = new FactsKey(asked.cityId(), asked.withTestSalons());
        CityFacts had = facts.getIfPresent(key);
        if (had == null) {   // two at once read it twice: a millisecond, cheaper than one waiting for the other
            had = list.facts(asked.cityId(), asked.withTestSalons(), TABS_FROM);
            facts.put(key, had);
        }
        return Optional.of(had);
    }

    /** What the search is about and which tab it opens; {@code matchedBy} null: nothing depends on it, the page will tell. */
    private Choice choose(Ask ask, MatchedBy said) {
        MatchedBy kind = said != null ? said : SalonSearch.namesAService(ask.search()) ? MatchedBy.SERVICE : null;
        if (kind == MatchedBy.SERVICE || kind == null && ask.group() == null && !ask.filtered()) {
            return new Choice(ask, kind, null);
        }
        if (kind == MatchedBy.NAME && ask.group() == null) {
            return new Choice(ask.unfiltered(), kind, null);
        }
        List<Match> matches = list.matches(ask.unfiltered().ofGroup(null));
        if (kind == null && !matches.isEmpty() && matches.stream().noneMatch(Match::byName)) {
            return new Choice(ask, MatchedBy.SERVICE, null);
        }
        return moved(ask.unfiltered(), MatchedBy.NAME, matches);
    }

    /** The tab to open for what was found: the one asked for when all of it is there (or nothing is), the only other one, or all. */
    private static Choice moved(Ask ask, MatchedBy kind, List<Match> matches) {
        Set<PriceGroup> groups = new HashSet<>();
        matches.forEach(m -> groups.add(m.group()));
        PriceGroup asked = ask.group();
        if (asked == null || groups.isEmpty() || groups.equals(Set.of(asked))) {
            return new Choice(ask, kind, null);
        }
        PriceGroup only = groups.size() == 1 ? groups.iterator().next() : null;
        return new Choice(ask.ofGroup(only), kind, new FoundIn(only == null ? FoundIn.Where.ALL : FoundIn.Where.GROUP, only));
    }

    // ---------- the cards ----------

    /** As the old list's cards (BookingService.salonsNear): how busy each is from the counters, the rest in one read for all. */
    private List<ListedSalon> cards(List<Listed> page, Search search, MatchedBy matchedBy) {
        if (page.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        List<ShopCard> cards = page.stream().map(Listed::card).toList();
        Map<UUID, SalonSetups.Current> currents = setups.currentAll(cards.stream().map(ShopCard::id).toList());
        List<SalonSummary> summaries = bookings.summaries(cards, search, null, currents,
                loads.forCards(currents.values(), now), now);
        Map<UUID, String> small = files.smallLinks(cards.stream().map(ShopCard::shopPhotoFileId).filter(Objects::nonNull)
                .toList());
        List<ListedSalon> out = new ArrayList<>();
        for (int i = 0; i < page.size(); i++) {
            UUID photo = cards.get(i).shopPhotoFileId();
            SalonSummary s = summaries.get(i);
            SalonSetups.Current current = currents.get(s.id());
            out.add(ListedSalon.of(s, page.get(i), photo == null ? null : small.get(photo),
                    prices(s, current, matchedBy == MatchedBy.SERVICE), offerFreeToday(s, current, now).orElse(null),
                    knownFor(current)));
        }
        return out;
    }

    /** What it is known for, from its setup in memory: no read. */
    static List<KnownFor> knownFor(SalonSetups.Current current) {
        return current == null ? List.of() : current.setup().knownFor().stream()
                .map(k -> new KnownFor(k.name(), current.setup().icon(k.serviceId()))).toList();
    }

    /**
     * The card's two prices: the service that was searched (the summary has those first), then the most common one for this
     * kind of salon, the first it is known for, the next common ones, then the salon's own order. From its setup in memory.
     */
    static List<PriceLine> prices(SalonSummary s, SalonSetups.Current current, boolean searched) {
        Map<String, PriceLine> out = new LinkedHashMap<>();
        if (searched && !s.topServices().isEmpty()) {
            PriceLine found = s.topServices().get(0);
            out.put(found.name(), found);
        }
        if (current != null) {
            List<BookedService> bookable = current.setup().bookable();
            List<BookedService> usual = new ArrayList<>();
            for (CommonService common : CommonService.of(s.category())) {
                bookable.stream().filter(b -> CommonService.recognise(b.name(), b.durationMin(), s.category())
                        .filter(common::equals).isPresent()).findFirst().ifPresent(usual::add);
            }
            current.setup().knownFor().stream().findFirst().ifPresent(k -> usual.add(Math.min(1, usual.size()), k));
            usual.forEach(b -> out.putIfAbsent(b.name(), new PriceLine(b.name(), b.pricePaise(), b.priceIsFrom())));
        }
        s.topServices().forEach(p -> out.putIfAbsent(p.name(), p));
        return out.values().stream().limit(PRICES).toList();
    }

    /**
     * Whether something in the card's offer can still be booked today inside its hours; empty when it doesn't run today. No
     * read: today's busy times are in memory already, for how busy the salon is (SalonLoads.forCards).
     */
    private Optional<Boolean> offerFreeToday(SalonSummary s, SalonSetups.Current current, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        if (s.offer() == null || !s.offer().lower() || current == null || today.isBefore(s.offer().startsOn())
                || today.isAfter(s.offer().endsOn())) {
            return Optional.empty();
        }
        return current.setup().offersFrom(today).stream().filter(o -> o.id().equals(s.offer().id())).findFirst()
                .map(o -> loads.part(current, current.setup().bookable().stream().filter(b -> o.priced(b) != null)
                        .map(BookedService::serviceId).collect(Collectors.toSet()), today, o.fromMin(), o.toMin(), now)
                        .filter(r -> r.firstFree() != null).isPresent());
    }

    // ---------- limits ----------

    private <T> T placed(Supplier<T> read) {
        if (!inTime()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(2);
        }
        try {
            return read.get();
        } finally {
            places.release();
        }
    }

    /** The next place is free within milliseconds as a rule: a short wait instead of a page refused. */
    private boolean inTime() {
        try {
            return places.tryAcquire(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void requirePagesLeft(UUID customerId) {
        requireLeft("salon-list:" + customerId, pagesPerMinute, Duration.ofMinutes(1),
                "Too many salons at once. Wait a few seconds and try again.");
        requireLeft("salon-list-day:" + customerId, pagesPerDay, Duration.ofDays(1),
                "You've looked at a lot of salons today. Try again tomorrow, or search for one by name.");
    }

    private void requireLeft(String key, int most, Duration window, String message) {
        try {
            if (!limits.tryHit(key, most, window)) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", message)
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the salon-list count ({}); letting it through", redisDown.getClass().getSimpleName());
        }
    }
}
