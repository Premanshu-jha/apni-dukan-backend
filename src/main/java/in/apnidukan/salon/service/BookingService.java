package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.CityAreas;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.text.TextCleaner;
import in.apnidukan.common.text.TextCleaner.TextField;
import in.apnidukan.salon.api.BookingRequests.Book;
import in.apnidukan.salon.api.BookingRequests.RateVisit;
import in.apnidukan.salon.api.BookingResponses.BarberCard;
import in.apnidukan.salon.api.BookingResponses.BarberChoice;
import in.apnidukan.salon.api.BookingResponses.BarberShown;
import in.apnidukan.salon.api.BookingResponses.BestAt;
import in.apnidukan.salon.api.BookingResponses.BookingView;
import in.apnidukan.salon.api.BookingResponses.BrandShown;
import in.apnidukan.salon.api.BookingResponses.CancelResult;
import in.apnidukan.salon.api.BookingResponses.CardFacts;
import in.apnidukan.salon.api.BookingResponses.DayHours;
import in.apnidukan.salon.api.BookingResponses.DayBusyView;
import in.apnidukan.salon.api.BookingResponses.KnownForService;
import in.apnidukan.salon.api.BookingResponses.LoadView;
import in.apnidukan.salon.api.BookingResponses.MyRating;
import in.apnidukan.salon.api.BookingResponses.OfferBadge;
import in.apnidukan.salon.api.BookingResponses.OfferMessagesView;
import in.apnidukan.salon.api.BookingResponses.PriceLine;
import in.apnidukan.salon.api.BookingResponses.PriceQuestion;
import in.apnidukan.salon.api.BookingResponses.RewardPriceView;
import in.apnidukan.salon.api.BookingResponses.RewardShown;
import in.apnidukan.salon.api.BookingResponses.RatingSummary;
import in.apnidukan.salon.api.BookingResponses.SalonDetails;
import in.apnidukan.salon.api.BookingResponses.Says;
import in.apnidukan.salon.api.BookingResponses.SalonMessages;
import in.apnidukan.salon.api.BookingResponses.SalonPreferencesView;
import in.apnidukan.salon.api.BookingResponses.SalonService;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.BookingResponses.ServiceLine;
import in.apnidukan.salon.api.BookingResponses.Slot;
import in.apnidukan.salon.api.BookingResponses.Slots;
import in.apnidukan.salon.api.BookingResponses.TagCount;
import in.apnidukan.salon.api.CantFindViews;
import in.apnidukan.salon.api.SalonOfferResponses.OfferPriceView;
import in.apnidukan.salon.api.SalonOfferResponses.OfferView;
import in.apnidukan.salon.api.SalonPageViews.SalonAsCustomer;
import in.apnidukan.salon.api.WorkPhotoViews.WorkPhoto;
import in.apnidukan.salon.domain.Appointment;
import in.apnidukan.salon.domain.AppointmentCursor;
import in.apnidukan.salon.domain.AppointmentKind;
import in.apnidukan.salon.domain.AppointmentStatus;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.Availability.BarberDay;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.CancelReasonCode;
import in.apnidukan.salon.domain.GoodToKnow;
import in.apnidukan.salon.domain.Interval;
import in.apnidukan.salon.domain.PublicPage;
import in.apnidukan.salon.domain.RatingTag;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonOpenDay;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.domain.Shift;
import in.apnidukan.salon.domain.StrikeKind;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.BookingAlertStore;
import in.apnidukan.salon.repo.EarlierSlotAlertStore;
import in.apnidukan.salon.repo.PriceAnswerStore;
import in.apnidukan.salon.repo.RatingStore;
import in.apnidukan.salon.repo.SalonCardStore;
import in.apnidukan.salon.repo.FormerPersonStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonOfferStore;
import in.apnidukan.salon.repo.SalonSaveStore;
import in.apnidukan.salon.repo.SalonStopStore;
import in.apnidukan.salon.repo.SalonOpenDayRepository;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.repo.VisitFollowUpStore;
import in.apnidukan.salon.repo.SalonAccessStore;
import in.apnidukan.salon.repo.StrikeStore;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import in.apnidukan.common.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static in.apnidukan.common.error.DatabaseErrors.hasSqlState;

/**
 * The customer side: salons near me, a salon's services and free times, booking, my bookings, cancel and
 * reschedule. Any signed-in person can book; the customer is always the caller (from the sign-in token).
 *
 * The customer picks services and a time, and may choose the barber; with "Any barber" the backend picks him (the least
 * busy one that day who does all the services and is free). A chosen barber is never swapped for another one here. Two people booking the last free barber at once can't both get him: the
 * database's no-overlap rule lets one insert through and the other moves on to the next barber or gets
 * 409 SLOT_TAKEN with the nearest free times.
 */
@Service
public class BookingService {

    /** Salons are listed within this distance of the customer. */
    static final int RADIUS_METRES = 2_000;
    /** Salons per page of the list; the app asks for the next page with the last card's distance and id. */
    static final int SALONS_PAGE = 30;
    /** Bookings a customer may hold at once (CONFIRMED, not yet started). */
    static final int MAX_ACTIVE_BOOKINGS = 2;
    /** Cancelling closer to the start than this counts as a late cancel (a strike). */
    static final Duration LATE_CANCEL = Duration.ofHours(1);
    /**
     * A cancel this soon after booking never counts as late, whatever the start: someone who booked for 40 minutes
     * from now and at once sees the wrong time or salon must not get a strike for putting it right.
     */
    static final Duration FREE_CANCEL_AFTER_BOOKING = Duration.ofMinutes(10);
    /** 3 strikes within 60 days stop online booking until 30 days after the latest of them. */
    static final int STRIKES_TO_BLOCK = 3;
    static final Duration STRIKE_WINDOW = Duration.ofDays(60);
    static final Duration BLOCK_FOR = Duration.ofDays(30);
    /** Upcoming bookings are at most a few (2 waiting, plus any in the chair): one list, at most this many. */
    static final int MY_BOOKINGS_LIMIT = 50;
    /** Past bookings per page (the next page with the last one's startsAt and id). */
    public static final int PAST_PAGE = 30;
    /**
     * New bookings and moves per customer per day. Each one messages the salon (push, and SMS when set up), so a
     * book-and-cancel loop would otherwise use up the salon's and everyone's SMS budget.
     */
    static final int CHANGES_PER_DAY = 10;
    /**
     * Booking numbers tried for one booking when the random one is already taken (each try is a fresh random number;
     * with 31^7 numbers a clash is already rare, five in a row never happens).
     */
    static final int BOOKING_NO_TRIES = 5;
    /** A completed visit can be rated (and the rating changed) for this long after it ended. */
    static final Duration RATE_FOR = Duration.ofDays(14);
    /** Customers see a salon's average only from this many ratings on ("New" before). */
    static final int RATINGS_FOR_AVERAGE = 5;
    static final TextField COMMENT = new TextField("comment", 1, 300);

    private final ShopDirectory shops;
    private final SalonCalendar calendar;
    private final AppointmentStore appointments;
    private final StrikeStore strikes;
    private final BookingAlertStore bookingAlerts;
    private final SalonAccessStore salonAccess;
    private final StartCodes codes;
    private final SalonNotices notices;
    private final FileRefs files;
    private final UserDirectory users;
    private final Clock clock;
    private final RateLimiter limits;
    private final SalonSetups setups;
    private final BookingNumbers numbers;
    private final EarlierSlotAlertStore alerts;
    private final EarlierSlotAlerts earlierSlots;
    private final RatingStore ratings;
    private final SalonCardStore cards;
    private final SalonOpenDayRepository openDays;
    private final SalonStaffRepository staff;
    private final CityAreas cities;
    private final VisitFollowUpStore followUps;
    private final Notifications notifications;
    private final ShopMemberships memberships;
    private final SalonOfferStore offers;
    private final SalonLoads loads;
    private final SalonSaveStore saves;
    private final SalonStopStore stops;
    private final SalonRegistrations registrations;
    private final PublicNumberRule publicNumbers;
    private final OwnerNumbers ownerNumbers;
    private final PriceAnswerStore priceAnswers;
    private final CantFind cantFind;
    private final SalonPageStore pages;
    private final FormerPersonStore formerPersons;
    private final BookingPauses pauses;
    /** Pro loyalty: an earned reward in the booking's price (Loyalty.price). */
    private final Loyalty loyalty;
    private final int readsPerMinute;
    private final int searchesPerMinute;

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);

    /** G1: the Play review account books only at test salons. */
    private final in.apnidukan.common.context.ReviewAccounts reviewAccounts;
    private final in.apnidukan.common.context.SalonLinks links;

    public BookingService(ShopDirectory shops, SalonCalendar calendar, AppointmentStore appointments,
                          StrikeStore strikes, BookingAlertStore bookingAlerts, SalonAccessStore salonAccess,
                          StartCodes codes, SalonNotices notices, FileRefs files, UserDirectory users, Clock clock,
                          RateLimiter limits, SalonSetups setups, BookingNumbers numbers,
                          EarlierSlotAlertStore alerts, EarlierSlotAlerts earlierSlots, RatingStore ratings,
                          SalonCardStore cards, SalonOpenDayRepository openDays, VisitFollowUpStore followUps,
                          Notifications notifications, ShopMemberships memberships, SalonOfferStore offers,
                          SalonLoads loads, Loyalty loyalty, in.apnidukan.common.context.ReviewAccounts reviewAccounts,
                          SalonStaffRepository staff, CityAreas cities, SalonSaveStore saves, SalonStopStore stops,
                          SalonRegistrations registrations, PublicNumberRule publicNumbers, OwnerNumbers ownerNumbers,
                          PriceAnswerStore priceAnswers, CantFind cantFind, SalonPageStore pages, FormerPersonStore formerPersons,
                          BookingPauses pauses,
                          in.apnidukan.common.context.SalonLinks links,
                          @Value("${app.salon.reads-per-minute:60}") int readsPerMinute,
                          @Value("${app.salon.searches-per-minute:30}") int searchesPerMinute) {
        this.links = links;
        this.staff = staff;
        this.saves = saves;
        this.stops = stops;
        this.registrations = registrations;
        this.publicNumbers = publicNumbers;
        this.ownerNumbers = ownerNumbers;
        this.priceAnswers = priceAnswers;
        this.cantFind = cantFind;
        this.pages = pages;
        this.formerPersons = formerPersons;
        this.pauses = pauses;
        this.cities = cities;
        this.memberships = memberships;
        this.reviewAccounts = reviewAccounts;
        this.offers = offers;
        this.loads = loads;
        this.loyalty = loyalty;
        this.ratings = ratings;
        this.cards = cards;
        this.openDays = openDays;
        this.followUps = followUps;
        this.notifications = notifications;
        this.alerts = alerts;
        this.earlierSlots = earlierSlots;
        this.limits = limits;
        this.setups = setups;
        this.numbers = numbers;
        this.readsPerMinute = readsPerMinute;
        this.searchesPerMinute = searchesPerMinute;
        this.shops = shops;
        this.calendar = calendar;
        this.appointments = appointments;
        this.strikes = strikes;
        this.bookingAlerts = bookingAlerts;
        this.salonAccess = salonAccess;
        this.codes = codes;
        this.notices = notices;
        this.files = files;
        this.users = users;
        this.clock = clock;
    }

    // ---------- finding a salon ----------

    /**
     * Approved salons within 2 km, nearest first, leaving out those that paused online bookings, one page at a time:
     * `after` is the last salon of the previous page (null for the first). Three database reads per page however
     * many salons there are: the page (PostGIS), the photos' links, and the cards' ratings, services and hours.
     * With `q` (what the customer typed in the search box; null or blank for all), only the salons whose name or one
     * of whose services matches it (see SalonSearch): the same radius, order, pages and cards, in the same reads,
     * the services it matched named first on each card. A search counts towards the person's searches (429
     * TOO_MANY_REQUESTS with Retry-After past app.salon.searches-per-minute); the list without one never does.
     *
     * A search also finds, further away, the salons of the customer's city whose own name matches (someone looking for
     * a salon by name knows which one they want); a service is only looked for within 2 km. Nearest first all the same.
     * With {@code categories}, only salons of those kinds; with {@code levels}, only those.
     *
     * No transaction around the three: each is one statement anyway (each saw its own moment before too), and the
     * page and its cards' facts are read from the read copy when there is one (ReadCopy), so a busy list then holds
     * none of the main database's connections.
     */
    public List<SalonSummary> salonsNear(UUID customerId, BigDecimal latitude, BigDecimal longitude,
                                         ShopDirectory.Cursor after, String q, Set<SalonCategory> categories,
                                         Set<SalonLevel> levels) {
        requireInIndia(latitude, longitude);
        ShopDirectory.Search search = SalonSearch.parse(q);
        if (search != null) {
            requireSearchesLeft(customerId);
        }
        Optional<CityAreas.Area> city = search == null ? Optional.empty()
                : cities.around(latitude.doubleValue(), longitude.doubleValue());
        // Deepak 7: test salons (the Play review salon) only for test accounts
        List<ShopCard> page = shops.nearby("SALON", latitude, longitude, RADIUS_METRES, SALONS_PAGE, after, true,
                search, reviewAccounts.seesTestSalons(customerId), new ShopDirectory.Reach(city.map(CityAreas.Area::pincodes)
                        .orElse(List.of()), categories, levels));
        Instant now = now();
        // How busy each salon is, and its offer, from the main database's counters (never the read copy: it decides
        // nothing about free times or prices), and from memory while the salons are unchanged
        Map<UUID, SalonSetups.Current> currents = setups.currentAll(page.stream().map(ShopCard::id).toList());
        Map<UUID, SalonLoads.CardLoad> busy = loads.forCards(currents.values(), now);
        return summaries(page, search, city.map(CityAreas.Area::name).orElse(null), currents, busy, now);
    }

    /**
     * These salons' cards, in this order: the photos' links in one read and the cards' ratings, services and hours in one.
     * For the salon list, and a customer's saved salons (MySalons).
     * @param search   the services it matched are named first; null for none
     * @param city     where a salon further than the near ones was looked for; null for none
     * @param currents their setups and counters
     * @param busy     how busy each is; one left out has no label
     */
    public List<SalonSummary> summaries(List<ShopCard> page, ShopDirectory.Search search, String city,
                                        Map<UUID, SalonSetups.Current> currents,
                                        Map<UUID, SalonLoads.CardLoad> busy, Instant now) {
        Map<UUID, String> photos = files.links(page.stream().map(ShopCard::shopPhotoFileId)
                .filter(java.util.Objects::nonNull).toList());
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        Map<UUID, SalonCardStore.Facts> facts = cards.facts(page.stream().map(ShopCard::id).toList(),
                today.getDayOfWeek().getValue(), Availability.dayStart(today), Availability.dayStart(today.plusDays(1)),
                search);
        int minuteNow = LocalTime.ofInstant(now, SalonTime.ZONE).toSecondOfDay() / 60;
        return page.stream()
                .map(card -> SalonSummary.from(card, card.shopPhotoFileId() == null ? null
                        : photos.get(card.shopPhotoFileId()), cardFacts(facts.get(card.id()), today, minuteNow,
                                offerBadge(currents.get(card.id()), today)),
                        LoadView.of(busy.get(card.id())), city != null && card.distanceMetres() != null
                        && card.distanceMetres() > RADIUS_METRES ? city : null))
                .toList();
    }

    /** How many salons salonsNear would list with these filters are counted up to here. */
    static final int COUNT_MAX = 500;

    /**
     * How many salons salonsNear lists for the same point, words and filters, for the button that shows them ("Show 12
     * salons"): counted to {@value #COUNT_MAX}. Counts with the person's salon reads; not as a search, which it only goes
     * with. One statement, on the read copy when there is one.
     */
    public SalonCount salonCount(UUID customerId, BigDecimal latitude, BigDecimal longitude, String q,
                                 Set<SalonCategory> categories, Set<SalonLevel> levels) {
        requireInIndia(latitude, longitude);
        requireReadsLeft(customerId);
        ShopDirectory.Search search = SalonSearch.parse(q);
        List<String> pincodes = search == null ? List.of() : cities.around(latitude.doubleValue(),
                longitude.doubleValue()).map(CityAreas.Area::pincodes).orElse(List.of());
        int n = shops.countNearby("SALON", latitude, longitude, RADIUS_METRES, COUNT_MAX + 1, true, search,
                reviewAccounts.seesTestSalons(customerId), new ShopDirectory.Reach(pincodes, categories, levels));
        return new SalonCount(Math.min(n, COUNT_MAX), n > COUNT_MAX);
    }

    /** @param more there are more than {@code count} */
    public record SalonCount(int count, boolean more) {
    }

    static void requireInIndia(BigDecimal latitude, BigDecimal longitude) {
        if (latitude.doubleValue() < 6 || latitude.doubleValue() > 37.6
                || longitude.doubleValue() < 68 || longitude.doubleValue() > 97.5) {
            throw SalonCalendar.invalid("lat", "the point must be in India");
        }
    }

    /** A card's facts as customers see them (see SalonSummary). */
    static CardFacts cardFacts(SalonCardStore.Facts f, LocalDate today, int minuteNow, OfferBadge offer) {
        if (f == null) {
            return new CardFacts(ratingSummary(RatingStore.Totals.NONE, false), List.of(), 0, null, null, false, false,
                    null);
        }
        // No working barber that day: closed, whatever the salon's hours say (nobody can be booked)
        boolean openToday = f.openMin() != null && !f.closedDay() && f.worksToday();
        boolean closedToday = f.closedDay() || (f.hasHours() && !openToday);
        DayHours hours = openToday ? new DayHours(today.getDayOfWeek().getValue(), SalonTime.format(f.openMin()),
                SalonTime.format(f.closeMin())) : null;
        Boolean openNow = !f.hasHours() ? null
                : openToday && minuteNow >= f.openMin() && minuteNow < f.closeMin();
        return new CardFacts(ratingSummary(new RatingStore.Totals(f.ratings(), f.starsSum(), Map.of()), false),
                f.top().stream().map(t -> new PriceLine(t.name(), t.pricePaise(), t.priceIsFrom())).toList(),
                f.services(), hours, openNow, closedToday, false, offer);
    }

    /**
     * The card's offer: the salon's soonest running or coming one (its setup has them in that order) that is really
     * lower, so a repeat that is no cut never hides one that is; when none is, the soonest; null if it has none.
     */
    static OfferBadge offerBadge(SalonSetups.Current current, LocalDate today) {
        List<SalonOffer> offers = current == null ? List.of() : current.setup().offersFrom(today);
        if (offers.isEmpty()) {
            return null;
        }
        List<BookedService> bookable = current.setup().bookable();
        SalonOffer shown = offers.stream().filter(o -> o.lowers(bookable)).findFirst().orElse(offers.get(0));
        return OfferBadge.of(shown, bookable);
    }

    /**
     * Ratings as customers see them: the average and (when asked) the tags someone ticked only from RATINGS_FOR_AVERAGE
     * ratings on. With fewer the owner could tell whose word it is.
     */
    static RatingSummary ratingSummary(RatingStore.Totals t, boolean withTags) {
        boolean enough = t.ratings() >= RATINGS_FOR_AVERAGE;
        return new RatingSummary(t.ratings(), enough ? t.average() : null, enough && withTags ? tags(t) : List.of());
    }

    /** The tags someone ticked, most mentioned first, however few the ratings: the salon's own view only. */
    static List<TagCount> tags(RatingStore.Totals t) {
        return t.tagCounts().entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<RatingTag, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry.<RatingTag, Integer>comparingByKey()))
                .map(e -> new TagCount(e.getKey(), e.getKey().label(), e.getValue()))
                .toList();
    }

    /** Its open days: the salon's own hours; one that hasn't set them yet: the earliest start and latest end of its barbers. */
    static List<DayHours> weekHours(List<SalonOpenDay> own, SalonSetups.Setup setup) {
        if (!own.isEmpty()) {
            return own.stream().map(d -> new DayHours(d.day().weekday(), SalonTime.format(d.day().startMin()),
                    SalonTime.format(d.day().endMin()))).toList();
        }
        Map<Integer, int[]> byDay = new HashMap<>();
        for (SalonSetups.Barber b : setup.barbers()) {
            for (Shift sh : b.week()) {
                byDay.merge(sh.weekday(), new int[] {sh.startMin(), sh.endMin()},
                        (x, y) -> new int[] {Math.min(x[0], y[0]), Math.max(x[1], y[1])});
            }
        }
        return byDay.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new DayHours(e.getKey(), SalonTime.format(e.getValue()[0]), SalonTime.format(e.getValue()[1])))
                .toList();
    }

    static List<LocalDate> closedDates(List<Instant> starts) {
        return starts.stream().map(t -> LocalDate.ofInstant(t, SalonTime.ZONE)).distinct().toList();
    }

    /**
     * A salon's page: address, map link, opening hours (the salon's own; one that hasn't set them yet: from its
     * barbers' weekly hours, from the setup kept in memory: SalonSetups, read with the pause), its closed days within
     * its booking window, its ratings, how many days ahead it takes bookings (the app's day chips), its offers running
     * or to come, and whether this customer gets its offer messages (null if they never completed a visit there).
     */
    @Transactional(readOnly = true)
    public SalonDetails salon(UUID customerId, UUID salonId) {
        requireReadsLeft(customerId);
        ShopCard card = visible(customerId, salonId);
        ownerNumbers.requirePageLeft(customerId, salonId);
        SalonSetups.Current current = setups.current(salonId);
        return details(customerId, card, current, current.setup().page(), facesLeft(customerId));
    }

    /**
     * The same page for the salon's own owner, as a customer who was never there sees it, whether or not it is live
     * ("See it as a customer").
     * @param page what customers see of it, or will once it is approved
     */
    @Transactional(readOnly = true)
    public SalonAsCustomer asCustomer(UUID ownerId, UUID salonId, PublicPage page) {
        requireReadsLeft(ownerId);
        ShopCard card = shops.find(salonId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon."));
        SalonSetups.Current current = setups.current(salonId);
        return new SalonAsCustomer(details(null, card, current, page, true), services(current.setup()));
    }

    /** @param customerId null: somebody new, nothing of whom is read */
    private SalonDetails details(UUID customerId, ShopCard card, SalonSetups.Current current, PublicPage page, boolean faces) {
        UUID salonId = card.id();
        Instant now = now();
        List<DayHours> hours = weekHours(openDays.findByShopIdOrderByWeekdayAsc(salonId), current.setup());
        List<LocalDate> closed = closedDates(appointments.closedDays(salonId, now, calendar.window(current.setup(), now).end()));
        List<BookedService> bookable = current.setup().bookable();
        List<OfferView> running = current.setup().offersFrom(LocalDate.ofInstant(now, SalonTime.ZONE)).stream()
                .map(o -> OfferView.of(o, bookable)).toList();
        ShopDirectory.SalonLooks looks = shops.salonLooks(salonId);
        List<SalonSetups.Barber> people = !faces ? List.of() : current.setup().barbers().stream()
                .filter(SalonSetups.Barber::bookable).toList();
        List<UUID> work = page.photos().stream().map(PublicPage.Photo::fileId).toList();
        List<UUID> pictures = Stream.of(looks.insidePhotoFileIds().stream(), people.stream().map(SalonSetups.Barber::photoFileId),
                work.stream()).flatMap(x -> x).filter(Objects::nonNull).distinct().toList();
        Map<UUID, String> inside = pictures.isEmpty() ? Map.of() : files.links(pictures);   // one read for all of them
        List<UUID> rooms = looks.insidePhotoFileIds().stream().filter(inside::containsKey).toList();
        List<UUID> copied = Stream.of(Stream.ofNullable(card.shopPhotoFileId()), rooms.stream(), work.stream()).flatMap(x -> x)
                .distinct().toList();
        Map<UUID, String> small = copied.isEmpty() ? Map.of() : files.smallLinks(copied);   // and one for their copies
        // As the list's cards; nothing is read while nothing of the salon changed
        LoadView load = current.closedAt(now) ? null : LoadView.of(loads.forCards(List.of(current), now).get(salonId));
        boolean known = customerId != null;
        String phone = known ? publicNumber(customerId, salonId) : publicNumbers.shown(salonId);
        SalonStopStore.Stops stopped = known ? stops.of(customerId, salonId) : SalonStopStore.Stops.NONE;
        Boolean offerMessages = !known || !offers.visited(customerId, salonId) ? null : !stopped.offers();
        return new SalonDetails(card.id(), card.name(), card.addressLine(), card.area(), card.city(), card.pincode(),
                card.latitude(), card.longitude(), SalonNotices.mapLink(card), hours,
                current.pausedAt(now) ? current.pausedUntil() : null, photo(card), current.setup().maxDaysAhead(),
                closed, ratingSummary(ratings.totals(salonId), true), running, offerMessages,
                null,   // licensedUntil: no salon is asked for a licence any more; older apps show no badge
                current.stoppedAt(now),
                // Kavya: the customer's earned reward here, before picking services (one read, this page only)
                !known ? null : loyalty.rewardToShow(salonId, Loyalty.online(customerId), now)
                        .filter(r -> Loyalty.canUse(current, r.ends(), () -> pauses.until(customerId, now), now))
                        .map(r -> new RewardShown(r.percent(), Loyalty.lastDay(r.ends()))).orElse(null), card.category(), card.level(),
                looks.brand() == null ? null : new BrandShown(looks.brand().name(),
                        looks.brand().branchName(), looks.brand().branches()),
                rooms.stream().map(inside::get).toList(),
                known && saves.saved(customerId, salonId), stopped.all(),
                known ? salonMessages(customerId, salonId, stopped) : SalonMessages.NONE,
                registrations.shown(salonId), phone, phone,
                page.priceGroup(), Says.of(page), current.setup().knownFor().stream().map(k -> new KnownForService(k.serviceId(),
                        k.name(), current.setup().icon(k.serviceId()))).toList(), goodToKnow(page, current.setup(), card.category()),
                page.landmark(), people.stream().map(b -> person(current.setup(), b, inside, null)).toList(),
                workPhotos(page, current.setup(), inside, small),
                card.shopPhotoFileId() == null ? null : small.get(card.shopPhotoFileId()), rooms.stream().map(small::get).toList(), load);
    }

    /** What is ticked and fits this kind of salon; "women staff" while one of them can be booked. */
    static List<GoodToKnow> goodToKnow(PublicPage page, SalonSetups.Setup setup, SalonCategory kind) {
        boolean women = setup.barbers().stream().anyMatch(b -> b.bookable() && setup.woman(b));
        return Arrays.stream(GoodToKnow.values()).filter(g -> g == GoodToKnow.WOMEN_STAFF ? women
                : page.ticks().contains(g) && g.fits(kind)).toList();
    }

    /** One whose file went a moment ago is left out. */
    private static List<WorkPhoto> workPhotos(PublicPage page, SalonSetups.Setup setup, Map<UUID, String> links, Map<UUID, String> small) {
        Map<UUID, String> names = setup.services().stream().collect(Collectors.toMap(BookedService::serviceId, BookedService::name));
        return page.photos().stream().filter(p -> links.containsKey(p.fileId())).map(p -> new WorkPhoto(p.id(), links.get(p.fileId()),
                small.get(p.fileId()), names.get(p.serviceId()))).toList();
    }

    /** As customers see somebody of the staff. @param links the photos' links */
    private static BarberCard person(SalonSetups.Setup setup, SalonSetups.Barber b, Map<UUID, String> links, Boolean free) {
        return new BarberCard(b.id(), b.name(), b.photoFileId() == null ? null : links.get(b.photoFileId()),
                setup.services().stream().filter(s -> b.bestAt().contains(s.serviceId()))
                        .map(s -> new BestAt(s.serviceId(), s.name())).toList(), free, setup.woman(b), b.person());
    }

    /**
     * The number the owner chose for everybody, always: whoever books must see it before. One he only switched on ("Show my number",
     * the rule of before) is null past a hundred salons a day (OwnerNumbers): nobody choosing a salon needs that many.
     */
    private String publicNumber(UUID customerId, UUID salonId) {
        PublicNumberRule.Shown shown = publicNumbers.of(salonId);
        return shown.number() != null && (shown.chosen() || ownerNumbers.allowed(customerId, salonId)) ? shown.number() : null;
    }

    /** Whether this salon can write to the customer; one that they stopped needs no read. */
    private SalonMessages salonMessages(UUID customerId, UUID salonId, SalonStopStore.Stops stopped) {
        if (stopped.all()) {
            return SalonMessages.STOPPED;
        }
        return stops.canWrite(customerId, salonId) ? SalonMessages.ON : SalonMessages.NONE;
    }

    /** The salon's active services that at least one active barber does, in the salon's order. */
    @Transactional(readOnly = true)
    public List<SalonService> salonServices(UUID customerId, UUID salonId) {
        requireReadsLeft(customerId);
        visible(customerId, salonId);
        return services(setups.of(salonId));
    }

    private List<SalonService> services(SalonSetups.Setup setup) {
        List<SalonOffer> running = setup.offersFrom(LocalDate.ofInstant(now(), SalonTime.ZONE));
        return setup.bookable().stream().map(s -> {
            BookedService cut = SalonOffer.best(s, running);
            return new SalonService(s.serviceId(), s.name(), s.durationMin(), s.pricePaise(), s.priceIsFrom(),
                    cut == null ? null : cut.pricePaise(), setup.icon(s.serviceId()),
                    cut == null ? null : OfferPriceView.of(cut));
        }).toList();
    }

    /**
     * The barbers who do all of these services, to choose from: photo, name and "Best at". From the setup kept in memory;
     * the photos' links are one read for all of them. 409 NO_BARBER_FOR_SERVICES as the free times say it.
     */
    @Transactional(readOnly = true)
    public BarberChoice barbers(UUID customerId, UUID salonId, List<UUID> serviceIds, LocalDate date) {
        requireReadsLeft(customerId);
        requireBarberListsLeft(customerId);
        visible(customerId, salonId);
        SalonSetups.Current current = setups.current(salonId);
        SalonSetups.Setup setup = current.setup();
        List<BookedService> services = calendar.chosenServices(setup, serviceIds);
        List<UUID> chosen = SalonDayService.ids(services);
        List<SalonSetups.Barber> able = calendar.barbersFor(setup, chosen).stream()
                .filter(SalonSetups.Barber::bookable).toList();
        // One alone needs no choosing, but whoever asked for a woman must see that it is one
        boolean choose = setup.barbers().stream().filter(SalonSetups.Barber::bookable).count() > 1
                || able.stream().anyMatch(setup::woman);
        List<UUID> photos = able.stream().map(SalonSetups.Barber::photoFileId).filter(Objects::nonNull).toList();
        Map<UUID, String> links = photos.isEmpty() ? Map.of() : files.links(photos);
        Set<UUID> free = date == null ? Set.of() : freeOn(date, current, able, SalonCalendar.length(services));
        return new BarberChoice(choose, able.stream().map(b -> person(setup, b, links,
                date == null ? null : free.contains(b.id()))).toList());
    }

    /**
     * Which of these barbers have any free time that day: the salon's busy time of the day once (from memory while
     * nothing changed there, as the free times read it), then worked out barber by barber without another read.
     */
    private Set<UUID> freeOn(LocalDate date, SalonSetups.Current current, List<SalonSetups.Barber> barbers,
                             Duration length) {
        Instant now = now();
        Interval day = dayInWindow(date, calendar.window(current.setup(), now), now);
        if (day == null || barbers.isEmpty()) {
            return Set.of();
        }
        return calendar.setupDays(current, barbers, date).stream()
                .filter(b -> !Availability.starts(List.of(b), length, day.start(), day.end()).isEmpty())
                .map(BarberDay::staffId).collect(Collectors.toSet());
    }

    /**
     * Who may serve them when they didn't say who: for a customer who chose a woman, those customers see as women; the one they asked for; and
     * the one the app sent by itself ({@code sent}), or without that the one it is with (not one who became somebody else, until they keep it).
     * 409 BARBER_NOT_AVAILABLE when none of these does the services.
     */
    private static List<SalonSetups.Barber> mayServe(Appointment a, List<SalonSetups.Barber> able, SalonSetups.Setup setup, UUID sent) {
        List<SalonSetups.Barber> them = able.stream().filter(b -> a.womanChosen() && setup.woman(b) || a.isWhomTheyAsked(b.id())
                || b.id().equals(sent) || sent == null && b.id().equals(a.staffId()) && !a.becameSomebodyElse()).toList();
        if (them.isEmpty()) {
            throw barberNotAvailable();
        }
        return them;
    }

    /**
     * Who is tried first while they haven't answered to a person the salon changed: whom they asked for; for one who chose a woman then the
     * women; the one it is with, or the app sent, before the others.
     */
    private static int turn(Appointment a, UUID who, SalonSetups.Setup setup, UUID sent) {
        if (a.isWhomTheyAsked(who)) {
            return 0;
        }
        if (a.womanChosen() && setup.barber(who).filter(setup::woman).isEmpty()) {
            return 3;
        }
        return who.equals(sent != null ? sent : a.staffId()) ? 1 : 2;
    }

    /**
     * Which person they mean: the number their app sends, or as the setup read a moment ago has it. 409 BARBER_NOT_AVAILABLE, or
     * PERSON_CHANGED when the profile is somebody else's by now.
     */
    private int seen(List<SalonSetups.Barber> able, UUID wanted, Integer person) {
        if (person != null && appointments.personOf(wanted) != person) {
            throw personChanged(wanted);
        }
        return only(able, wanted).get(0).person();
    }

    /** Under the row's lock: still the person of the setup in memory. One they chose: 409 PERSON_CHANGED; another: the next one is tried. */
    private boolean samePerson(SalonSetups.Setup setup, UUID who, boolean chosen) {
        if (setup.barber(who).filter(b -> b.person() == appointments.personOf(who)).isPresent()) {
            return true;
        }
        if (chosen) {
            throw personChanged(who);
        }
        return false;
    }

    private ApiException personChanged(UUID staffId) {
        SalonStaff now = staff.findById(staffId).orElseThrow(BookingService::barberNotAvailable);
        return new ApiException(HttpStatus.CONFLICT, "PERSON_CHANGED", "Somebody else works under this name now. Choose who serves you again.",
                Map.of("staffId", staffId, "person", appointments.personOf(staffId), "name", now.getName()));
    }

    /** mayServe, as it is now that the person's row is ours: a woman's profile may have been given to somebody else a moment ago. */
    private boolean stillServes(Appointment a, UUID who) {
        return a.isWhomTheyAsked(who) || who.equals(a.staffId()) || pages.ticked(a.shopId(), who);
    }

    /** The one barber asked for, of those who do the services; 409 BARBER_NOT_AVAILABLE when he isn't one of them. */
    private static List<SalonSetups.Barber> only(List<SalonSetups.Barber> barbers, UUID staffId) {
        List<SalonSetups.Barber> him = barbers.stream().filter(b -> b.id().equals(staffId)).toList();
        if (him.isEmpty()) {
            throw barberNotAvailable();
        }
        return him;
    }

    private static ApiException barberNotAvailable() {
        return new ApiException(HttpStatus.CONFLICT, "BARBER_NOT_AVAILABLE",
                "This person can't be booked for these services now. Choose someone else, or 'Anyone'.");
    }

    /**
     * The start times free for these services on this date (India), each on a quarter hour, inside the salon's
     * booking window, each with what the services cost at that start (the salon's offer, where one applies). 409
     * NO_BARBER_FOR_SERVICES if no single barber does them all.
     * @param moving one of the customer's own bookings being moved (or null): its own time counts as free, so a
     *               move by a few minutes onto it is offered, and the times are for the services and lengths it was
     *               booked with (what the move will keep), not the salon's current ones. 404 if it isn't theirs, or
     *               isn't at this salon; 409 WRONG_STATUS once it can't move (cancelled, done, started). Times that
     *               overlap the customer's own other booking are left out by the app, from the bookings it holds:
     *               reading them here would add a statement to every check (SalonScaleIntegrationTest).
     * @param staffId the barber the customer chose: only his free times, and the days coloured for him (409
     *               BARBER_NOT_AVAILABLE when he doesn't do them all here); null: any barber
     * @param anyone  as when moving: the times of a booking for which they chose a woman are otherwise those of mayServe
     */
    @Transactional(readOnly = true)
    public Slots availability(UUID customerId, UUID salonId, List<UUID> serviceIds, LocalDate date, UUID moving,
                              UUID staffId, boolean anyone) {
        requireReadsLeft(customerId);
        // Theirs, and a booking at this salon: another salon's booking is no booking here (its services aren't this
        // salon's), 404 as for someone else's
        Instant now = now();
        Appointment movingOne = moving == null ? null
                : mine(customerId, appointments.find(moving).filter(a -> salonId.equals(a.shopId())));
        // Cancelled, done, missed or started: it can't move, so it has no free times (as reschedule answers)
        // After nobody answered "I can't find the salon" it still can, to a later time (CantFind)
        boolean later = movingOne != null && cantFind.mayMoveLater(movingOne, now);
        if (movingOne != null && !later) {
            requireChangeable(movingOne, now);
        }
        UUID except = movingOne == null ? null : movingOne.id();
        // Three reads: the salon, its counters with its pause, and that day's busy time. The barbers, what they do,
        // their weeks and the booking settings come from memory while the salon's setup is unchanged
        visible(customerId, salonId);
        SalonSetups.Current current = setups.current(salonId);
        // Moving a booking already made is allowed while the salon's subscription lapsed (only new ones aren't)
        requireNotPaused(current, now, movingOne != null);
        SalonSetups.Setup setup = current.setup();
        // A booking being moved keeps the services (and their lengths) it was booked with, as move() does: the free
        // times and their end are for that length, even after the salon changed or switched off a service since
        List<BookedService> booked = except == null ? List.of()
                : appointments.services(List.of(except)).getOrDefault(except, List.of());
        List<BookedService> chosen = booked.isEmpty() ? calendar.chosenServices(setup, serviceIds) : booked;
        Duration length = SalonCalendar.length(chosen);
        List<SalonSetups.Barber> able = calendar.barbersFor(setup, SalonDayService.ids(chosen));
        List<SalonSetups.Barber> barbers = staffId != null ? only(able, staffId)
                : movingOne != null && movingOne.womanChosen() && !anyone ? mayServe(movingOne, able, setup, null) : able;
        Interval window = calendar.window(setup, now);
        Interval day = dayInWindow(date, window, now);
        // The day buttons' colours for the whole window first: one read of its busy time (none while the salon is
        // unchanged), which the chosen day then uses too. A booking being moved: its window read fresh, without it
        LocalDate coloured = loads.colouredUntil(current, now);
        // A move reads the coloured days and the chosen day together, once, without its own booking
        LocalDate lastRead = date.isAfter(coloured) ? date : coloured;
        List<AppointmentStore.Busy> movingRows = except == null ? null
                : appointments.busy(barbers.stream().map(SalonSetups.Barber::id).toList(),
                        Availability.dayStart(LocalDate.ofInstant(now, SalonTime.ZONE)),
                        Availability.dayStart(lastRead.plusDays(1)), except);
        List<DayBusyView> days = loads.days(current, barbers, length, now, movingRows).stream()
                .map(DayBusyView::of).toList();
        List<Instant> starts = day == null ? List.of()
                : Availability.starts(except == null ? calendar.setupDays(current, barbers, date)
                        : SalonCalendar.daysFrom(barbers, date, movingRows), length, day.start(), day.end()).stream()
                        .filter(t -> !later || t.isAfter(movingOne.startsAt())).toList();
        List<SalonOffer> running = setup.offersFrom(date);   // from memory with the setup: no read
        // A booking being moved is priced as the move will price it: from the prices it was booked at
        List<BookedService> base = booked.isEmpty() ? chosen : listPrices(booked);
        // The customer's earned loyalty reward, which a new booking here uses (a booking being moved keeps its own)
        // (a booking being moved: the reward it holds, priced in again where still lower, as move() prices it)
        // (Pooja's H2: a new booking's reward and the salon's rule in one read)
        Loyalty.FreeTimes freeTimes = except != null ? null : loyalty.forFreeTimes(salonId, Loyalty.online(customerId), now);
        Optional<in.apnidukan.salon.repo.LoyaltyStore.Reward> reward = starts.isEmpty() ? Optional.empty()
                : except != null ? loyalty.heldToShow(except) : freeTimes.reward()
                        .filter(r -> Loyalty.canUse(current, r.ends(), () -> pauses.until(customerId, now), now));
        Set<OfferPriceView> offerPrices = new LinkedHashSet<>();
        Set<RewardPriceView> rewardPrices = new LinkedHashSet<>();
        List<Slot> slots = new ArrayList<>();
        for (Instant t : starts) {
            List<BookedService> priced = SalonOffer.price(base, running, t);
            List<BookedService> rewarded = reward.map(r -> Loyalty.linesWith(priced, r)).orElse(null);
            List<BookedService> paid = rewarded == null ? priced : rewarded;
            paid.stream().map(OfferPriceView::of).filter(Objects::nonNull).forEach(offerPrices::add);
            paid.stream().map(RewardPriceView::of).filter(Objects::nonNull).forEach(rewardPrices::add);
            slots.add(Slot.of(t, t.minus(LATE_CANCEL), priced, rewarded));
        }
        return new Slots(date, (int) length.toMinutes(), (int) FREE_CANCEL_AFTER_BOOKING.toMinutes(), slots, days,
                reward.map(r -> new RewardShown(r.percent(), Loyalty.lastDay(r.ends()))).orElse(null),
                freeTimes == null ? null : freeTimes.rule().orElse(null), List.copyOf(offerPrices),
                List.copyOf(rewardPrices), freeTimes == null ? null : freeTimes.ended().orElse(null));
    }

    /**
     * 429 TOO_MANY_REQUESTS (with Retry-After) after app.salon.reads-per-minute salon pages, service lists and
     * free-time checks by one person in a minute: each check reads every barber's day, and nobody browsing needs that
     * many. If Redis doesn't answer, the read goes ahead.
     */
    public void requireReadsLeft(UUID customerId) {
        requireLeft("salon-reads:" + customerId);
    }

    private void requireLeft(String key) {
        try {
            if (!limits.tryHit(key, readsPerMinute, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many salon pages at once. Wait a few seconds and try again.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the salon-read count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    /**
     * Stopping a salon's messages, or starting them again: as many a minute as reads, counted on their own, so somebody
     * who looked at many salons can still stop one.
     */
    public void requireStopsLeft(UUID customerId) {
        requireLeft("salon-stops:" + customerId);
    }

    /**
     * 429 TOO_MANY_REQUESTS after {@value #BARBER_LISTS_PER_DAY} lists of barbers in a day by one person: these are
     * people's names and faces, and nobody choosing a barber needs that many, only someone collecting them.
     */
    private void requireBarberListsLeft(UUID customerId) {
        String key = "salon-barbers:" + customerId;
        try {
            if (!limits.tryHit(key, BARBER_LISTS_PER_DAY, Duration.ofDays(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "You've looked at a lot of salons today. Book with 'Anyone', or try again tomorrow.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the barber-list count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    static final int BARBER_LISTS_PER_DAY = 200;

    /** The same for the faces on salons' pages, counted apart; past it the page comes without them. */
    private boolean facesLeft(UUID customerId) {
        try {
            return limits.tryHit("salon-faces:" + customerId, BARBER_LISTS_PER_DAY, Duration.ofDays(1));
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the faces count ({}); letting it through", redisDown.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * 429 TOO_MANY_REQUESTS (with Retry-After) after app.salon.searches-per-minute searches of the salon list by one
     * person in a minute, as for the salon pages (requireReadsLeft) but counted apart, so searching never uses up
     * the salon pages. The app searches when typing pauses; each search checks every salon within 2 km by its
     * services, so a script or a stuck key can't load the database. If Redis doesn't answer, the search goes ahead.
     */
    void requireSearchesLeft(UUID customerId) {
        String key = "salon-searches:" + customerId;
        try {
            if (!limits.tryHit(key, searchesPerMinute, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many searches at once. Wait a few seconds and try again.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the salon-search count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    // ---------- ratings and come-back reminders ----------

    /**
     * Rates my completed visit, or changes my rating (the stars, the tags and the comment all replace the earlier
     * ones). Until 14 days after the visit ended (rateUntil on the booking): later, 409 RATING_CLOSED. A booking that
     * isn't completed (still to come, cancelled, missed): 409 NOT_RATEABLE. Someone working in that salon (owner,
     * helper, barber): 409 OWN_SALON. Someone else's booking: 404. A rating
     * request still waiting to go out isn't sent. Returns the booking with the rating.
     */
    @Transactional
    public BookingView rate(UUID customerId, UUID bookingId, RateVisit in) {
        appointments.lockCustomer(customerId);   // two saves of the same rating (a double tap) run one after the other
        requireLiveAccount(customerId);
        Appointment a = mineOrAsked(customerId, appointments.find(bookingId));
        Instant now = now();
        if (a.status() != AppointmentStatus.COMPLETED) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_RATEABLE", "You can rate a visit once it's done.");
        }
        if (memberships.find(customerId).filter(m -> m.shopId().equals(a.shopId())).isPresent()) {
            // The owner, a helper or a barber booking his own salon from his customer account
            throw new ApiException(HttpStatus.CONFLICT, "OWN_SALON", "You can't rate the salon you work in.");
        }
        if (!a.isBooking() && ratings.ratedElseSince(customerId, a.shopId(), a.id(), now.minus(WALK_IN_RATING_GAP))) {
            // A walk-in visit typed with this account's number: one rating of a salon in 30 days (Nikhil's H1), checked
            // under the customer's lock, so two at once can't both pass
            throw new ApiException(HttpStatus.CONFLICT, "RATED_RECENTLY",
                    "You rated this salon in the last 30 days. You can rate it again later.");
        }
        if (!now.isBefore(rateUntil(a))) {
            throw new ApiException(HttpStatus.CONFLICT, "RATING_CLOSED",
                    "Visits can be rated for " + RATE_FOR.toDays() + " days. This one can't be rated any more.");
        }
        String comment = in.comment() == null || in.comment().isBlank() ? null
                : TextCleaner.clean(COMMENT, in.comment());
        int tags = RatingTag.mask(in.tags() == null ? List.of() : in.tags());
        Optional<RatingStore.Rating> before = ratings.find(a.id());
        RatingStore.Rating rating = new RatingStore.Rating(a.id(), a.shopId(), customerId, in.stars(), tags, comment,
                before.map(RatingStore.Rating::createdAt).orElse(now), now);
        ratings.save(rating, before.orElse(null));
        followUps.ratedNow(a.id());   // waits for a round about to queue the request, so the cancel below sees it
        notifications.cancelPending(a.id(), VisitFollowUpJob.RATE_TYPE);
        BookingView view = view(a, now, customerId);
        if (asksPrice(a, view)) {
            priceAnswers.save(a.id(), a.shopId(), customerId, in.paidMore(), now);
        }
        return asked(a, view);
    }

    /** Only where one price was said: a booking, completed, without a "from" price, while it can be rated. */
    private static boolean asksPrice(Appointment a, BookingView v) {
        return a.isBooking() && v.rateUntil() != null && !v.priceIsFrom() && v.totalPricePaise() > 0;
    }

    private BookingView asked(Appointment a, BookingView v) {
        return asksPrice(a, v) ? v.withPriceQuestion(new PriceQuestion(v.totalPricePaise(), priceAnswers.of(a.id()).orElse(null))) : v;
    }

    /** A booking's services at the prices they were booked at before any offer (a move prices them again). */
    static List<BookedService> listPrices(List<BookedService> booked) {
        return booked.stream().map(s -> new BookedService(s.serviceId(), s.name(), s.durationMin(),
                s.listPricePaise() == null ? s.pricePaise() : s.listPricePaise(), s.priceIsFrom())).toList();
    }

    /** A walk-in visit's rater may rate the same salon once in this long (as VisitFollowUpStore's RATER asks). */
    static final Duration WALK_IN_RATING_GAP = Duration.ofDays(30);

    /** When this visit can no longer be rated: 14 days after it ended. */
    static Instant rateUntil(Appointment a) {
        return a.endsAt().plus(RATE_FOR);
    }

    /** My salon preferences: come-back reminders and offer messages (each on unless switched off). */
    @Transactional(readOnly = true)
    public SalonPreferencesView preferences(UUID customerId) {
        return new SalonPreferencesView(followUps.wantsReminders(customerId), offers.wantsOffers(customerId));
    }

    /**
     * Switches my come-back reminders and/or offer messages on or off (null keeps one; both null: 400). Reminders
     * already due are checked against this when sent.
     */
    @Transactional
    public SalonPreferencesView setPreferences(UUID customerId, Boolean comeBackReminders, Boolean salonOffers) {
        if (comeBackReminders == null && salonOffers == null) {
            throw SalonCalendar.invalid("comeBackReminders", "send comeBackReminders, salonOffers or both");
        }
        appointments.lockCustomer(customerId);   // after an account deletion that ran meanwhile, not a new row
        requireLiveAccount(customerId);
        Instant now = now();
        if (comeBackReminders != null) {
            followUps.setWantsReminders(customerId, comeBackReminders, now);
        }
        if (salonOffers != null) {
            offers.setWantsOffers(customerId, salonOffers, now);
        }
        return preferences(customerId);
    }

    /**
     * Stops (on = false) or allows again this salon's offer messages for me. Its offers still show on its card and
     * page. While all of the salon's messages are stopped (MySalons) they stay off, and this only changes what "Start
     * again" brings back. 404 if the salon isn't live.
     */
    @Transactional
    public OfferMessagesView setOfferMessages(UUID customerId, UUID salonId, boolean on) {
        requireStopsLeft(customerId);
        appointments.lockCustomer(customerId);
        requireLiveAccount(customerId);
        visible(customerId, salonId);
        stops.setOffersStopped(customerId, salonId, !on, now());
        return new OfferMessagesView(!stops.of(customerId, salonId).offers());
    }

    // ---------- booking ----------

    /**
     * Books the chosen services at startAt. Checks, in order: the same Idempotency-Key (returns the booking already
     * made), strikes (403 BOOKING_BLOCKED), the 2-booking limit (409 TOO_MANY_BOOKINGS), the salon (409
     * SALON_NOT_BOOKABLE; 409 REVIEW_TEST_SALONS_ONLY for the Play review account at a salon whose owner isn't a test
     * account), the services, the time (400 OUTSIDE_WINDOW), then tries the free barbers in order.
     * 201 with the booking, or 409 SLOT_TAKEN with the nearest free starts that day.
     * With a barber chosen (staffId), only he is tried, and never another one instead: 409 SLOT_TAKEN with his own
     * nearest free starts and whether any other barber is free then (details.anyBarberFree), or 409
     * BARBER_NOT_AVAILABLE when he doesn't do these services here (any more).
     */
    @Transactional
    public BookingView book(UUID customerId, String idempotencyKey, Book in) {
        UUID requestId = SalonDayService.requestId(idempotencyKey);
        appointments.lockCustomer(customerId);   // this person's bookings run one after the other
        requireLiveAccount(customerId);
        users.requireCompleteProfile(customerId);   // verified email (for recovery) and a name for the salon
        Optional<Appointment> earlier = appointments.findByRequest(customerId, requestId);
        if (earlier.isPresent()) {
            requireSameBooking(earlier.get(), in);
            return view(earlier.get(), now());
        }
        Instant now = now();
        requireNotBlocked(customerId, now);
        if (appointments.activeBookings(customerId, now) >= MAX_ACTIVE_BOOKINGS) {
            throw new ApiException(HttpStatus.CONFLICT, "TOO_MANY_BOOKINGS",
                    "You already have " + MAX_ACTIVE_BOOKINGS + " upcoming bookings. Cancel one to book another.");
        }
        requireChangesLeft(customerId);
        if (!reviewAccounts.mayBookAt(customerId, in.salonId())) {
            // G1: Google's reviewer never books at a real salon (whose owner isn't a test account)
            throw new ApiException(HttpStatus.CONFLICT, "REVIEW_TEST_SALONS_ONLY",
                    "This review account can book only at the review salon, Clozest Review Salon.");
        }
        // The shop's row held until the booking is saved (see ShopDirectory.findForBooking); the setup from memory
        ShopCard salon = visibleSalon(shops.findForBooking(in.salonId()));
        requireNotHidden(customerId, salon.id());   // Deepak 7: a test salon books test accounts only
        SalonSetups.Current current = setups.current(salon.id());
        requireNotPaused(current, now);
        SalonSetups.Setup setup = current.setup();
        List<BookedService> listed = calendar.chosenServices(setup, in.serviceIds());
        Duration length = SalonCalendar.length(listed);
        List<SalonSetups.Barber> barbers = calendar.barbersFor(setup, SalonDayService.ids(listed));
        Interval window = calendar.window(setup, now);
        Instant start = in.startAt();
        requireInWindow(start, window);
        Interval slot = Interval.of(start, length);
        requireNoOverlap(customerId, slot, null);
        LocalDate date = LocalDate.ofInstant(start, SalonTime.ZONE);
        // Priced now, with the salon's offers as they stand: publishing or ending one waits for this booking (the shop's
        // row, held above) and moves the setup's version, so the setup read after it has them. Kept as booked. Then
        // the customer's earned loyalty reward (Pro) when it gives the lower total (its row locked until saved)
        Loyalty.Priced loyal = loyalty.price(salon.id(), Loyalty.online(customerId),
                SalonOffer.price(listed, setup.offersFrom(date), start), now);
        List<BookedService> chosen = loyal.lines();
        long total = chosen.stream().mapToLong(BookedService::pricePaise).sum();
        boolean from = chosen.stream().anyMatch(BookedService::priceIsFrom);
        if (in.expectedPricePaise() != null && in.expectedPricePaise() != total
                || in.expectedPriceIsFrom() != null && in.expectedPriceIsFrom() != from) {
            // An offer started or ended, the reward changed, or a fixed price is "from" now, after the app showed it: nothing is booked
            throw new ApiException(HttpStatus.CONFLICT, "PRICE_CHANGED",
                    "The price changed just now. Check the new price, then book again.",
                    java.util.Map.of("pricePaise", total, "priceIsFrom", from));
        }
        UUID wanted = in.staffId();
        // Whom they saw: as their app says, else (an older one) as it was when this began
        int person = wanted == null ? 0 : seen(barbers, wanted, in.person());
        // Kept with the booking: the salon then asks before it gives it to a man. Also while our team looks at a complaint: they may have
        // seen "Woman" a moment before that
        boolean woman = wanted != null && pages.ticked(salon.id(), wanted);
        List<BarberDay> days = calendar.setupDays(current, barbers, date);
        List<UUID> serviceIds = SalonDayService.ids(chosen);
        for (UUID barberId : Availability.barbersFor(days, slot)) {
            if (wanted != null && !wanted.equals(barberId)) {
                continue;
            }
            if (!appointments.lockActiveBarber(barberId)
                    || !calendar.stillFits(salon.id(), setup.version(), barberId, serviceIds, slot)
                    || woman && !pages.ticked(salon.id(), barberId) && appointments.personOf(barberId) == person) {
                // Switched off, new hours or services saved for him, or her profile given to somebody else a moment ago (the setup in
                // memory is checked against the database here, under his lock): the next barber
                continue;
            }
            if (wanted != null && appointments.personOf(wanted) != person) {
                throw personChanged(wanted);   // a moment ago
            }
            Appointment fresh = new Appointment(UUID.randomUUID(), salon.id(), barberId, AppointmentKind.BOOKING,
                    null, null, customerId, numbers.next(), null, codes.newCode(), slot.start(), slot.end(),
                    AppointmentStatus.CONFIRMED, null, null, null, customerId, requestId, now, now, wanted, null).withWomanChosen(woman);
            // A booking number already taken is tried again with a new one (BOOKING_NO_TRIES), never a 500
            Optional<Appointment> saved = appointments.insertBookingIfFree(fresh, numbers::next, BOOKING_NO_TRIES);
            if (saved.isPresent()) {
                Appointment a = saved.get();
                countChange(customerId);
                appointments.insertServices(a.id(), chosen);
                loyalty.hold(loyal, a.id(), a.staffId());
                // Only while it could be moved: within the last hour nothing could ever be offered
                if (Boolean.TRUE.equals(in.earlierAlert())
                        && Duration.between(now, a.startsAt()).compareTo(LATE_CANCEL) >= 0) {
                    alerts.on(a.id(), salon.id(), a.startsAt(), now);
                }
                appointments.event(a.id(), now, customerId, "BOOKED", null);
                notices.booked(a, salon, chosen, setup, now);
                return view(a, now).withLoyalty(loyal.percent(), loyal.kept());
            }
        }
        if (wanted != null) {
            throw hisTimeGone(salon.id(), serviceIds, wanted, length, start, window, date, null, now);
        }
        throw slotTaken(days, length, start, window, date, now);
    }

    /**
     * My bookings: upcoming (soonest first, up to 50: there are only a few), or past (latest first, PAST_PAGE a page
     * after the cursor; null: the first page).
     */
    @Transactional(readOnly = true)
    public List<BookingView> myBookings(UUID customerId, boolean upcoming, AppointmentCursor after) {
        if (upcoming && after != null) {
            throw SalonCalendar.invalid("afterStart", "pages are only for when=past");
        }
        Instant now = now();
        // Past ones include the walk-in visits this account was asked to rate (read-only; Ananya's FC7), seen as it
        return views(appointments.forCustomer(customerId, upcoming, now, after,
                upcoming ? MY_BOOKINGS_LIMIT : PAST_PAGE), now, customerId);
    }

    /** One of my bookings; 404 for anyone else's. */
    @Transactional(readOnly = true)
    public BookingView booking(UUID customerId, UUID bookingId) {
        Appointment a = mineOrAsked(customerId, appointments.find(bookingId));
        return asked(a, view(a, now(), customerId)).withSalon(publicNumbers.shown(a.shopId()), setups.of(a.shopId()).page().landmark());
    }

    /**
     * My booking, or a walk-in visit my account was asked to rate (its number is mine): that one may only be seen and
     * rated, never moved or cancelled (those take {@link #mine}).
     */
    private Appointment mineOrAsked(UUID customerId, Optional<Appointment> found) {
        if (found.isPresent() && !found.get().isBooking()
                && followUps.walkInRater(found.get().id()).filter(customerId::equals).isPresent()) {
            return found.get();
        }
        return mine(customerId, found);
    }

    /**
     * Cancels my booking, any time before its start. Less than 1 hour before counts as a late cancel (a strike),
     * which the reply says, except within 10 minutes of booking (see lateCancelFrom, also for one moved late).
     */
    @Transactional
    public CancelResult cancel(UUID customerId, UUID bookingId) {
        appointments.lockCustomer(customerId);
        Appointment a = lockMine(customerId, bookingId);
        Instant now = now();
        requireChangeable(a, now);
        CantFind.Sent sent = cantFind.sent(a, now);
        // Not when nobody of the salon knows of it yet, nor when nobody answered that they can't find the salon, once in 90 days
        boolean late = now.isAfter(lateCancelFrom(a, sent)) && bookingAlerts.notKnown(List.of(a.id())).isEmpty() && !cantFind.letOffCancel(sent, now);
        if (!appointments.close(a.id(), AppointmentStatus.CANCELLED_BY_CUSTOMER, null, now)) {
            throw SalonDayService.wrongStatus("It was changed in the meantime. Reload.");
        }
        if (late) {
            strikes.add(customerId, a.id(), StrikeKind.LATE_CANCEL, now);
        }
        appointments.event(a.id(), now, customerId, "CANCELLED_BY_CUSTOMER", late ? "late" : null);
        notices.cancelledByCustomer(a, shops.find(a.shopId()).orElseThrow(), late, now);
        earlierSlots.freed(a.shopId(), a.staffId(), a.time(), a.id(), customerId);   // offered once this commits
        return new CancelResult(view(appointments.find(a.id()).orElseThrow(), now), late);
    }

    /**
     * Moves my booking to another start. The same row moves (it can't clash with itself): to the same barber if
     * he is free then, otherwise to another free barber who does the services. 409 SLOT_TAKEN with the nearest
     * free starts if nobody is free.
     * @param staffId the barber they choose now, at this or another time: only he is tried (the same 409s as booking).
     *                Null: any barber, the one it is with first; if it lands with someone else, the customer took the
     *                time over the barber they had asked for, so the booking no longer asks for him
     * @param byName  they tapped staffId's name. While they haven't answered to a person the salon changed ({@link Appointment#barberChanged}),
     *                a new time is no yes to that person: only this, "Anyone", or somebody the salon never gave it to, is a choice of theirs.
     *                What an app sends by itself (whom it is with) isn't: whom they asked for is tried first, and with anybody else the question
     *                and the free cancel stay
     * @param anyone  a booking for which they chose a woman: they tapped "Anyone" themselves. Without it such a booking never goes to a man by
     *                itself (mayServe), as an app from before this doesn't say it
     * @param expectedPricePaise the total the app showed for the new time, or null: another price now (an offer ended
     *                meanwhile) is 409 PRICE_CHANGED, as when booking, and nothing moves
     */
    @Transactional
    public BookingView reschedule(UUID customerId, UUID bookingId, Instant newStart, UUID staffId,
                                  Long expectedPricePaise, boolean anyone, boolean byName, Integer person) {
        appointments.lockCustomer(customerId);
        requireLiveAccount(customerId);
        // The shop row (FOR SHARE) before the booking's row, the same order as booking and suspending a shop
        UUID shopId = mine(customerId, appointments.find(bookingId)).shopId();
        ShopCard salon = shops.findForBooking(shopId).orElseThrow();   // see ShopDirectory.findForBooking
        Appointment a = lockMine(customerId, bookingId);
        Instant now = now();
        boolean later = cantFind.mayMoveLater(a, now);   // the one exception to the two rules below
        if (!later) {
            requireChangeable(a, now);
        } else if (!newStart.isAfter(a.startsAt())) {
            throw outsideWindow("Choose a later time than your booking's.");
        }
        if (!later && Duration.between(now, a.startsAt()).compareTo(LATE_CANCEL) < 0) {
            // Otherwise moving first, then cancelling more than an hour ahead, would dodge the late-cancel strike
            throw new ApiException(HttpStatus.CONFLICT, "TOO_LATE_TO_MOVE",
                    "Less than 1 hour to go: this booking can't be moved any more. You can still cancel it.");
        }
        SalonSetups.Current current = setups.current(a.shopId());
        // A lapsed subscription, or no number for customers, stops new bookings only: one already made may still move
        if (!"APPROVED".equals(salon.status()) || current.pausedAt(now)) {
            throw new ApiException(HttpStatus.CONFLICT, "SALON_NOT_BOOKABLE",
                    "The salon isn't taking online changes right now (paused, or its details are being checked "
                            + "again). Your booking stays; you can still cancel it.");
        }
        boolean unanswered = a.barberChanged();
        boolean sameTime = newStart.equals(a.startsAt());
        // An app from before byName fills in whom it is with; also one the salon had given it to when that app last read it. Once the profile
        // they asked for is somebody else's, an app that doesn't say which person it showed means the one before: nobody is chosen by that
        boolean appsOwn = staffId != null && !a.isWhomTheyAsked(staffId) && (unanswered && a.askedForIsGone() && (person == null || !byName && staffId.equals(a.requestedStaffId()))
                || !byName && (unanswered && staffId.equals(a.staffId()) || (unanswered || sameTime) && appointments.givenTo(a.id(), staffId)));
        // Never the new one in place of the one they asked for, unless it is with that one already
        UUID sent = appsOwn && staffId.equals(a.requestedStaffId()) && !staffId.equals(a.staffId()) ? null : staffId;
        if (person != null && staffId != null && appointments.personOf(staffId) != person) {
            throw personChanged(staffId);
        }
        if (sameTime && (staffId == null || staffId.equals(a.staffId()) || appsOwn && !unanswered)) {
            if (unanswered && byName && staffId != null && !appsOwn) {
                appointments.keepBarber(a.id(), staffId, now);
                return view(appointments.find(a.id()).orElseThrow(), now);
            }
            if (unanswered && anyone && staffId == null) {
                appointments.request(a.id(), null, false, now);   // whoever it is: also the one it is with
                return view(appointments.find(a.id()).orElseThrow(), now);
            }
            return view(a, now).nothingChanged();   // appsOwn: this move was made already, and the app didn't hear of it
        }
        requireChangesLeft(customerId);
        List<BookedService> booked = appointments.services(List.of(a.id())).getOrDefault(a.id(), List.of());
        Duration length = SalonCalendar.length(booked);
        List<SalonSetups.Barber> barbers = calendar.barbersFor(current.setup(), SalonDayService.ids(booked));
        boolean chosen = staffId != null && !appsOwn;
        boolean womenOnly = !chosen && a.womanChosen() && !anyone;
        if (chosen) {
            only(barbers, staffId);
        } else if (womenOnly || appsOwn) {
            barbers = mayServe(a, barbers, current.setup(), sent);
        }
        Interval window = calendar.window(current.setup(), now);
        requireInWindow(newStart, window);
        Interval slot = Interval.of(newStart, length);
        requireNoOverlap(customerId, slot, a.id());
        LocalDate date = LocalDate.ofInstant(newStart, SalonTime.ZONE);
        List<BarberDay> days = calendar.setupDays(barbers, date, a.id());
        List<UUID> candidates = new ArrayList<>(Availability.barbersFor(days, slot));
        if (chosen) {
            candidates.retainAll(List.of(staffId));
        } else if (unanswered && !anyone) {
            candidates.sort(java.util.Comparator.comparingInt(who -> turn(a, who, current.setup(), sent)));
        } else if (candidates.remove(a.staffId())) {
            candidates.add(0, a.staffId());   // keep the same barber when he is free
        }
        // Lock the barber it goes to, his own one too: new hours or services saved for a barber take his row's lock,
        // so once we hold it, a change made meanwhile is seen (stillFits) and the move can't land outside them. The
        // first one still active who still fits under the setup as it is now.
        List<UUID> serviceIds = SalonDayService.ids(booked);
        while (!candidates.isEmpty() && (!appointments.lockActiveBarber(candidates.get(0))
                || !samePerson(current.setup(), candidates.get(0), chosen)
                || !calendar.stillFits(a.shopId(), current.setup().version(), candidates.get(0), serviceIds, slot)
                || womenOnly && !candidates.get(0).equals(staffId) && !stillServes(a, candidates.get(0)))) {
            candidates.remove(0);
        }
        if (candidates.isEmpty()) {
            throw chosen ? hisTimeGone(a.shopId(), serviceIds, staffId, length, newStart, window, date,
                    a.id(), now) : slotTaken(days, length, newStart, window, date, now);
        }
        try {
            if (!appointments.move(a.id(), candidates.get(0), slot.start(), slot.end(), now)) {
                throw SalonDayService.wrongStatus("It was changed in the meantime. Reload.");
            }
        } catch (DataIntegrityViolationException e) {
            if (hasSqlState(e, SalonDayService.OVERLAP)) {   // taken in between: everything here is undone
                // Worked out in memory, no SQL
                throw chosen ? hisSlotTaken(days, staffId, length, newStart, window, date, now)
                        : slotTaken(days, length, newStart, window, date, now);
            }
            throw e;
        } catch (PessimisticLockingFailureException e) {
            throw SalonDayService.tryAgain();   // two moves into each other's time: the database broke the tie
        }
        UUID with = candidates.get(0);
        if (chosen) {
            if (!a.isWhomTheyAsked(staffId)) {   // also the same profile, once it is somebody else's: he is their own choice now
                appointments.request(a.id(), staffId, pages.ticked(a.shopId(), staffId), now);
            }
        } else if (!unanswered || anyone) {
            UUID asked = a.isWhomTheyAsked(with) ? with
                    // The time over the woman they chose, not over a woman: with another one it is she now, with whom it was nothing changes
                    : !womenOnly ? null : with.equals(a.staffId()) ? a.requestedStaffId() : with;
            if (!Objects.equals(asked, a.requestedStaffId())) {
                appointments.request(a.id(), asked, womenOnly, now);
            }
        }   // else: a new time is no yes to a new person; back with whom they asked for, the question is over by itself
        // Priced again for its new time, from the prices it was booked at before any offer: the salon's offer there if
        // one applies (moved into it), the price without one if not (moved out of it: an offer's days and hours can't
        // be carried to any time by moving); a loyalty reward it holds stays when it still gives the lower total, else
        // it is given back for the next visit (Loyalty.reprice)
        List<BookedService> repriced = loyalty.reprice(a.id(),
                SalonOffer.price(listPrices(booked), current.setup().offersFrom(date), newStart), now);
        long total = repriced.stream().mapToLong(BookedService::pricePaise).sum();
        if (expectedPricePaise != null && expectedPricePaise != total) {
            throw new ApiException(HttpStatus.CONFLICT, "PRICE_CHANGED",   // everything here is undone
                    "The price changed just now. Check the new price, then move again.",
                    java.util.Map.of("pricePaise", total));
        }
        if (!repriced.equals(booked)) {
            appointments.reprice(a.id(), repriced);
        }
        if (later) {
            cantFind.movedLater(a, now);
        }
        Appointment moved = appointments.find(a.id()).orElseThrow();
        appointments.event(a.id(), now, customerId, "RESCHEDULED", a.startsAt() + " -> " + newStart);
        if (!moved.staffId().equals(a.staffId())) {
            // Another barber now: his own-only screens drop it (AppointmentStore.reassignedFrom), and he can't act on it
            appointments.event(a.id(), now, customerId, "BARBER_CHANGED", a.staffId() + " -> " + moved.staffId());
        }
        countChange(customerId);
        notices.rescheduled(a, moved, salon, now);
        alerts.moved(a.id(), moved.startsAt());   // its own alert follows it, and may be offered anything earlier again
        earlierSlots.freed(a.shopId(), a.staffId(), a.time(), a.id(), customerId);   // its old time, once committed
        return view(moved, now);
    }

    /**
     * Switches "tell me if an earlier slot opens" on or off for my booking (see EarlierSlotAlerts). On only while it
     * could still be moved: waiting, and at least 1 hour before its start (409 TOO_LATE_TO_MOVE otherwise: nothing could
     * be offered); off any time. Setting what is already set changes nothing. Counts towards the salon-page limit
     * (requireReadsLeft), so a switch flipped in a loop can't keep the database busy.
     */
    @Transactional
    public BookingView earlierAlert(UUID customerId, UUID bookingId, boolean on) {
        requireReadsLeft(customerId);
        appointments.lockCustomer(customerId);   // after this person's cancel or move, never in the middle of one
        Appointment a = mine(customerId, appointments.find(bookingId));
        Instant now = now();
        if (!on) {
            alerts.off(a.id());
            notices.withdrawEarlierSlot(a.id());   // an offer still waiting to go out (a retry) isn't sent
            return view(a, now);
        }
        requireChangeable(a, now);
        if (Duration.between(now, a.startsAt()).compareTo(LATE_CANCEL) < 0) {
            throw new ApiException(HttpStatus.CONFLICT, "TOO_LATE_TO_MOVE",
                    "Less than 1 hour to go: this booking can't be moved any more, so no earlier time can be offered.");
        }
        alerts.on(a.id(), a.shopId(), a.startsAt(), now);
        return view(a, now);
    }

    /**
     * "I can't find the salon": the salon is told. Again: nothing changes, or once more after 3 minutes without an answer. 409
     * WRONG_STATUS with details.reason TOO_EARLY, HELD_OVER or CHANGED.
     */
    @Transactional
    public BookingView sendCantFind(UUID customerId, UUID bookingId) {
        Appointment a = lockMine(customerId, bookingId);
        Instant now = now();
        cantFind.send(a, now);
        return view(a, now).withSalon(publicNumbers.shown(a.shopId()), setups.of(a.shopId()).page().landmark());
    }

    // ---------- rules ----------

    /**
     * Checked after taking the customer's lock: an account deleted while this request waited (or used with a
     * token from before the deletion while Redis is down) can't book or move. 401, like any signed-out call.
     */
    public void requireLiveAccount(UUID customerId) {
        if (!users.isActive(customerId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "NOT_SIGNED_IN", "Sign in first.");
        }
    }

    private static String changesKey(UUID customerId) {
        return "booking-changes:" + customerId;
    }

    /**
     * 429 TOO_MANY_CHANGES once CHANGES_PER_DAY bookings and moves were made in 24 hours. Only changes that
     * happened count (countChange): a refused attempt (a taken time, a closed day) never uses one up. If Redis
     * doesn't answer, the change goes ahead: the other limits (2 upcoming bookings, strikes) still hold.
     */
    private void requireChangesLeft(UUID customerId) {
        String key = changesKey(customerId);
        try {
            if (limits.current(key) >= CHANGES_PER_DAY) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_CHANGES",
                        "You've booked or moved " + CHANGES_PER_DAY + " times today. Try again tomorrow.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the booking-change count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    /** Counts one booking or move that was made (this customer's calls run one at a time, under their lock). */
    private void countChange(UUID customerId) {
        try {
            limits.hit(changesKey(customerId), Duration.ofHours(24));
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't take the booking-change count ({})", redisDown.getClass().getSimpleName());
        }
    }

    /** 409 OVERLAPS_YOUR_BOOKING if this person already holds a booking at that time (except the one moved). */
    private void requireNoOverlap(UUID customerId, Interval slot, UUID exceptId) {
        if (appointments.customerHasOverlap(customerId, slot.start(), slot.end(), exceptId)) {
            throw new ApiException(HttpStatus.CONFLICT, "OVERLAPS_YOUR_BOOKING",
                    "You already have a booking at that time. Pick another time, or cancel the other booking.");
        }
    }

    /**
     * 403 BOOKING_BLOCKED if 3 strikes fall within 60 days of each other and the latest of them was less than
     * 30 days ago, on this account or on one deleted since that had this number (BookingPauses); details.until says when booking
     * opens again. Walking in is never blocked.
     */
    void requireNotBlocked(UUID customerId, Instant now) {
        pauses.until(customerId, now).ifPresent(until -> {
            throw new ApiException(HttpStatus.FORBIDDEN, "BOOKING_BLOCKED", "Online booking is paused for you after 3 missed or "
                    + "late-cancelled bookings. You can still walk in.", Map.of("until", until.toString()));
        });
    }

    /**
     * "Keep it": the customer is fine with the barber the salon gave their booking to ({@code barberId}: the one they
     * were shown). They aren't asked about him again, and the ordinary cancelling rule counts from now on. Again, or
     * with nobody to keep: nothing changes. 409 BARBER_CHANGED when it was given to yet another one meanwhile, so they
     * never agree to someone they didn't see; 409 as for a cancel once it can't be changed.
     */
    @Transactional
    public BookingView keepBarber(UUID customerId, UUID bookingId, UUID barberId, Integer person) {
        Appointment a = lockMine(customerId, bookingId);
        Instant now = now();
        requireChangeable(a, now);
        if (!a.staffId().equals(barberId)) {
            throw new ApiException(HttpStatus.CONFLICT, "BARBER_CHANGED",
                    "The salon changed who will serve you again. See who it is now.");
        }
        if (person != null && appointments.personOf(barberId) != person) {
            throw personChanged(barberId);   // whoever changes it locks this booking first, so it can't change now
        }
        if (!a.barberChanged()) {
            return view(a, now);
        }
        appointments.keepBarber(a.id(), barberId, now);
        return view(appointments.find(a.id()).orElseThrow(), now);
    }

    /** The city a salon's name is searched in from here, when one is known ("Hyderabad"). */
    public Optional<String> cityAround(BigDecimal latitude, BigDecimal longitude) {
        return cities.around(latitude.doubleValue(), longitude.doubleValue()).map(CityAreas.Area::name);
    }

    /**
     * From when cancelling this booking counts as late (a strike): 1 hour before its start, but never within 10
     * minutes of it being made. Cancelling exactly at this moment is still on time. Never, while the salon has given it
     * to another barber than the one the customer asked for: they may cancel until its start.
     * <p>Once "I can't find the salon" was sent for it, those 10 minutes are over: else somebody could book, call the salon outside and
     * cancel, again and again. And one that was moved although it was too late for that counts as late from the move on. Whether it is let
     * off because nobody answered is CantFind's.
     */
    static Instant lateCancelFrom(Appointment a, CantFind.Sent sent) {
        if (a.barberChanged()) {
            return a.startsAt();
        }
        if (sent.movedFrom() != null) {
            return sent.movedFrom().movedAt();
        }
        Instant beforeStart = a.startsAt().minus(LATE_CANCEL);
        if (sent.atThisTime() != null) {
            return beforeStart;
        }
        Instant afterBooking = a.createdAt().plus(FREE_CANCEL_AFTER_BOOKING);
        return beforeStart.isAfter(afterBooking) ? beforeStart : afterBooking;
    }

    /** @param strikesLatestFirst the customer's strikes in the last 90 days, latest first */
    static Optional<Instant> blockedUntil(List<Instant> strikesLatestFirst, Instant now) {
        for (int i = 0; i + STRIKES_TO_BLOCK - 1 < strikesLatestFirst.size(); i++) {
            Instant latest = strikesLatestFirst.get(i);
            Instant oldest = strikesLatestFirst.get(i + STRIKES_TO_BLOCK - 1);
            if (Duration.between(oldest, latest).compareTo(STRIKE_WINDOW) <= 0) {
                Instant until = latest.plus(BLOCK_FOR);
                return until.isAfter(now) ? Optional.of(until) : Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * 409 SALON_NOT_BOOKABLE while the salon has paused online bookings, its subscription lapsed, or it has no number
     * customers can call (read with its counters: SalonSetups).
     */
    private static void requireNotPaused(SalonSetups.Current current, Instant now) {
        requireNotPaused(current, now, false);
    }

    /** As above; {@code moving} a booking already made: only the pause counts. */
    private static void requireNotPaused(SalonSetups.Current current, Instant now, boolean moving) {
        if (moving ? current.pausedAt(now) : current.closedAt(now)) {
            throw new ApiException(HttpStatus.CONFLICT, "SALON_NOT_BOOKABLE",
                    "This salon isn't taking online bookings right now. Try again later.");
        }
    }

    /** The lowest shop number (shops.shop_code starts at 1001) and the most digits a code may have. */
    static final long FIRST_SHOP_CODE = 1001;
    static final int MAX_CODE_DIGITS = 12;
    /** A salon's link code (shops.link_code), capitals too: at least one letter, digits alone are a number. */
    private static final java.util.regex.Pattern LINK_CODE = java.util.regex.Pattern.compile(
            "(?=.*[a-zA-Z])[2-9a-km-np-zA-KM-NP-Z]{7}");

    /**
     * The salon a link code names (clozest.in/?from=87v5vig, the WhatsApp thank-you), or a shop number (?from=1001, in those
     * sent before December 25, 2026), for the customer app to open its page: its id, the same answers for both. Counts as a salon read (429 TOO_MANY_REQUESTS past 60 a minute, as the page). 400
     * VALIDATION_FAILED (code) unless a link code, or 1 to 12 digits and at least 1001; 404 SALON_NOT_FOUND for an unknown one,
     * another kind of shop, one not approved, or one hidden for not paying (as the salon list leaves it out).
     */
    public UUID salonIdByCode(UUID customerId, String code) {
        if (code != null && LINK_CODE.matcher(code).matches()) {
            requireReadsLeft(customerId);
            return liveSalonId(customerId, links.find(code.toLowerCase(java.util.Locale.ROOT)).flatMap(shops::find));
        }
        if (code == null || code.isEmpty() || code.length() > MAX_CODE_DIGITS || !code.chars().allMatch(
                ch -> ch >= '0' && ch <= '9')) {
            throw SalonCalendar.invalid("code", "a link code, or digits only, at most " + MAX_CODE_DIGITS);
        }
        long number = Long.parseLong(code);
        if (number < FIRST_SHOP_CODE) {
            throw SalonCalendar.invalid("code", "at least " + FIRST_SHOP_CODE);
        }
        requireReadsLeft(customerId);
        return liveSalonId(customerId, shops.findByCode(number));
    }

    /** The salon's id if this customer may see it now; else 404, whatever the reason. */
    private UUID liveSalonId(UUID customerId, Optional<ShopCard> found) {
        ShopCard card = visibleSalon(found);
        requireNotHidden(customerId, card.id());   // Deepak 7
        if (setups.current(card.id()).lapsedAt(now())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon.");
        }
        return card.id();
    }

    /** An approved salon; anything else (including other shop types and unknown ids) is 404. */
    private ShopCard visible(UUID customerId, UUID salonId) {
        ShopCard card = visibleSalon(shops.find(salonId));
        requireNotHidden(customerId, card.id());
        return card;
    }

    /**
     * Deepak 7: a test salon (its owner a test account, as the Play review salon) is there for test accounts only;
     * to a real customer it is an unknown salon (404 SALON_NOT_FOUND, the same answer as for any other).
     */
    private void requireNotHidden(UUID customerId, UUID salonId) {
        if (reviewAccounts.hiddenFrom(customerId, salonId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon.");
        }
    }

    private static ShopCard visibleSalon(Optional<ShopCard> found) {
        return found
                .filter(c -> "SALON".equals(c.type()) && "APPROVED".equals(c.status()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon."));
    }

    private String photo(ShopCard card) {
        return card.shopPhotoFileId() == null ? null : files.link(card.shopPhotoFileId());
    }

    /** On the quarter-hour grid and inside the booking window, else 400 OUTSIDE_WINDOW. */
    private static void requireInWindow(Instant start, Interval window) {
        if (!Availability.onGrid(start)) {
            throw outsideWindow("Times go in steps of 15 minutes (:00, :15, :30, :45).");
        }
        if (start.isBefore(window.start()) || !start.isBefore(window.end())) {
            throw outsideWindow("That time is too soon or too far ahead for this salon.");
        }
    }

    /**
     * The part of this date inside the window, or null if nothing is left of it (late tonight). 400 OUTSIDE_WINDOW
     * for a date before today or after the salon's last bookable day.
     */
    private static Interval dayInWindow(LocalDate date, Interval window, Instant now) {
        Instant from = Availability.dayStart(date);
        Instant to = Availability.dayStart(date.plusDays(1));
        if (date.isBefore(LocalDate.ofInstant(now, SalonTime.ZONE)) || !from.isBefore(window.end())) {
            throw outsideWindow("Pick a date from today up to the salon's last bookable day.");
        }
        Instant start = from.isAfter(window.start()) ? from : window.start();
        Instant end = to.isBefore(window.end()) ? to : window.end();
        return end.isAfter(start) ? new Interval(start, end) : null;
    }

    private ApiException slotTaken(List<BarberDay> days, Duration length, Instant wanted, Interval window,
                                   LocalDate date, Instant now) {
        Interval day = dayInWindow(date, window, now);
        List<Instant> free = day == null ? List.of() : Availability.starts(days, length, day.start(), day.end());
        List<String> nearest = Availability.nearest(free, wanted, 3).stream().map(Instant::toString).toList();
        return new ApiException(HttpStatus.CONFLICT, "SLOT_TAKEN",
                "That time isn't free any more. Pick one of the nearest free times.", Map.of("nearest", nearest));
    }

    /**
     * Why a chosen barber couldn't be booked, read again now: whoever took his time, or switched him off, a moment ago
     * isn't in what was read before. 409 BARBER_NOT_AVAILABLE when he doesn't work here or do these services any more,
     * else 409 SLOT_TAKEN (hisSlotTaken).
     */
    private ApiException hisTimeGone(UUID salonId, List<UUID> serviceIds, UUID staffId, Duration length,
                                     Instant wanted, Interval window, LocalDate date, UUID except, Instant now) {
        List<SalonSetups.Barber> able = setups.of(salonId).barbers().stream()
                .filter(b -> b.serviceIds().containsAll(serviceIds)).toList();
        only(able, staffId);
        return hisSlotTaken(calendar.setupDays(able, date, except), staffId, length, wanted, window, date, now);
    }

    /**
     * 409 SLOT_TAKEN for a chosen barber: his own nearest free starts (never the time just asked for), and whether
     * another barber is free at that time (the app then offers "Any barber").
     */
    private static ApiException hisSlotTaken(List<BarberDay> days, UUID staffId, Duration length, Instant wanted,
                                             Interval window, LocalDate date, Instant now) {
        Interval day = dayInWindow(date, window, now);
        List<BarberDay> his = days.stream().filter(d -> d.staffId().equals(staffId)).toList();
        List<Instant> free = day == null ? List.of() : Availability.starts(his, length, day.start(), day.end())
                .stream().filter(t -> !t.equals(wanted)).toList();
        List<String> nearest = Availability.nearest(free, wanted, 3).stream().map(Instant::toString).toList();
        boolean anyBarberFree = Availability.barbersFor(days, Interval.of(wanted, length)).stream()
                .anyMatch(id -> !id.equals(staffId));
        return new ApiException(HttpStatus.CONFLICT, "SLOT_TAKEN",
                "This person isn't free at that time any more. Pick one of their nearest free times, or 'Anyone'.",
                Map.of("nearest", nearest, "anyBarberFree", anyBarberFree));
    }

    private static void requireChangeable(Appointment a, Instant now) {
        if (a.status() != AppointmentStatus.CONFIRMED || !now.isBefore(a.startsAt())) {
            throw SalonDayService.wrongStatus("This booking can't be changed any more.");
        }
    }

    /**
     * The same Idempotency-Key must mean the same booking: same salon, start, services and barber asked for. A retry gets the booking
     * already made; a different request with a used key gets 409 IDEMPOTENCY_KEY_REUSED (it was not booked).
     */
    private void requireSameBooking(Appointment earlier, Book in) {
        List<UUID> bookedIds = SalonDayService.ids(appointments.services(List.of(earlier.id()))
                .getOrDefault(earlier.id(), List.of()));
        // A booking moved since keeps its key: its original start is no longer known, so salon and services decide
        boolean sameTime = (earlier.startsAt().equals(in.startAt())
                && Objects.equals(earlier.requestedStaffId(), in.staffId()))
                || appointments.hasEvent(earlier.id(), "RESCHEDULED");
        boolean same = earlier.isBooking() && earlier.shopId().equals(in.salonId()) && sameTime
                && bookedIds.equals(new ArrayList<>(new java.util.LinkedHashSet<>(in.serviceIds())));
        if (!same) {
            throw SalonDayService.keyReused();
        }
    }

    /** Checks the booking is the caller's own before locking it, so nobody can lock other people's rows. */
    private Appointment lockMine(UUID customerId, UUID bookingId) {
        mine(customerId, appointments.find(bookingId));
        return mine(customerId, appointments.lock(bookingId));
    }

    /** The booking if it is the caller's own; 404 otherwise, so other people's ids can't be probed. */
    private static Appointment mine(UUID customerId, Optional<Appointment> found) {
        return found.filter(a -> a.isBooking() && customerId.equals(a.customerId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such booking."));
    }

    // ---------- views ----------

    private BookingView view(Appointment a, Instant now) {
        return views(List.of(a), now, null).get(0);
    }

    /** As seen by {@code viewer}: a walk-in visit has no customer, so whether it may be rated is the viewer's (the rater's). */
    private BookingView view(Appointment a, Instant now, UUID viewer) {
        return views(List.of(a), now, viewer).get(0);
    }

    /** @param viewer who looks (null: the bookings' own customer, all the same person's) */
    private List<BookingView> views(List<Appointment> list, Instant now, UUID viewer) {
        Map<UUID, List<BookedService>> booked = appointments.services(list.stream().map(Appointment::id).toList());
        // Every barber of the page (who each is with, and who was asked for) in one read
        Map<UUID, SalonStaff> barbers = list.isEmpty() ? Map.of() : staff.findAllById(list.stream()
                        .flatMap(a -> java.util.stream.Stream.of(a.staffId(), a.requestedStaffId()))
                        .filter(Objects::nonNull).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(SalonStaff::getId, b -> b));
        // Who had a profile before, only when one of these ever became somebody else's
        List<UUID> changedHands = barbers.values().stream().filter(b -> b.getPerson() > 1).map(SalonStaff::getId).toList();
        Map<UUID, List<FormerPersonStore.Former>> formers = changedHands.isEmpty() ? Map.of() : formerPersons.of(changedHands);
        // Every salon of the page and its pause in one query each (a customer's list holds a few salons, many bookings)
        Set<UUID> shopIds = list.stream().map(Appointment::shopId).collect(Collectors.toSet());
        Map<UUID, ShopCard> salons = shops.findAll(shopIds);
        // The photos of the salons, and of the barbers still to come, in one read (none when there are no photos)
        Set<UUID> photoIds = java.util.stream.Stream.concat(
                salons.values().stream().map(ShopCard::shopPhotoFileId),
                list.stream().filter(BookingService::ahead).map(a -> barbers.get(a.staffId()))
                        .filter(Objects::nonNull).map(SalonStaff::getPhotoFileId))
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, String> photos = photoIds.isEmpty() ? Map.of() : files.links(photoIds);
        Map<UUID, Instant> pauses = salonAccess.pausedUntil(shopIds);
        Map<UUID, CancelReasonCode> cancelled = appointments.cancelCodes(list, SalonDayService.NO_SHOW_UNDONE);
        Set<UUID> alertOn = alerts.switchedOn(list.stream().map(Appointment::id).toList());
        Map<UUID, RatingStore.Rating> rated = ratings.forAppointments(list.stream()
                .filter(a -> a.status() == AppointmentStatus.COMPLETED).map(Appointment::id).toList());
        // A customer's own list: the salon they work in, if any, isn't offered for rating (409 OWN_SALON)
        // (a walk-in visit has no customer: then the viewer, the account asked to rate it, as rate() checks it)
        UUID who = viewer != null ? viewer : list.isEmpty() ? null : list.get(0).customerId();
        UUID worksAt = who == null ? null
                : memberships.find(who).map(ShopMemberships.Membership::shopId).orElse(null);
        // A walk-in visit the viewer may not rate now (RATED_RECENTLY: another rating of that salon in the last 30 days):
        // no form (rateUntil null), as rate() would refuse it (Sneha's re-check). Walk-ins are few on a page: one read each
        Set<UUID> ratedRecently = new java.util.HashSet<>();
        if (who != null) {
            for (Appointment a : list) {
                if (!a.isBooking() && a.status() == AppointmentStatus.COMPLETED && now.isBefore(rateUntil(a))
                        && ratings.ratedElseSince(who, a.shopId(), a.id(), now.minus(WALK_IN_RATING_GAP))) {
                    ratedRecently.add(a.id());
                }
            }
        }
        Map<UUID, Boolean> pausedNow = new HashMap<>();
        for (UUID id : shopIds) {
            if (!salons.containsKey(id)) {
                throw new IllegalStateException("A booking's salon is missing: " + id);
            }
            Instant until = pauses.get(id);
            pausedNow.put(id, until != null && until.isAfter(now));
        }
        // A booking priced with a loyalty reward: its percent on those lines, on every read (Loyalty.percents)
        Map<UUID, Integer> rewarded = loyalty.percents(booked);
        // Kavya: when a held reward stops being valid (read only for visits priced with one)
        Map<UUID, Instant> rewardEnds = loyalty.heldEnds(rewarded.keySet());
        // "If you cancel, you can use it again until ...": only where that is so
        Map<UUID, LocalDate> usableUntil = list.stream().filter(a -> rewardEnds.get(a.id()) != null && a.customerId() != null)
                .filter(a -> Loyalty.canUse(setups.current(a.shopId()), rewardEnds.get(a.id()), () -> this.pauses.until(a.customerId(), now), now))
                .collect(Collectors.toMap(Appointment::id, a -> Loyalty.lastDay(rewardEnds.get(a.id()))));
        Set<UUID> missed = list.stream().filter(a -> a.status() == AppointmentStatus.NO_SHOW
                || a.status() == AppointmentStatus.CANCELLED_BY_CUSTOMER).map(Appointment::id).collect(Collectors.toSet());
        Set<UUID> struck = missed.isEmpty() ? Set.of() : strikes.struck(missed);
        Map<UUID, CantFind.Sent> lost = cantFind.sent(list, now);   // one read, none when all are over long ago
        // Cancelled now it wouldn't count (cancel() asks the same)
        Set<UUID> notKnown = bookingAlerts.notKnown(list.stream().filter(a -> a.isBooking() && a.status() == AppointmentStatus.CONFIRMED
                && now.isBefore(a.startsAt()) && !now.isBefore(a.startsAt().minus(LATE_CANCEL))).map(Appointment::id).toList());
        List<Appointment> changed = list.stream().filter(a -> ahead(a) && a.womanChosen() && a.barberChanged()).toList();
        Set<UUID> women = changed.isEmpty() ? Set.of() : pages.tickedOf(changed.stream().map(Appointment::staffId).toList());
        Set<UUID> notTold = changed.stream().filter(a -> !women.contains(a.staffId())).map(Appointment::id).collect(Collectors.toSet());
        return list.stream().map(a -> {
            ShopCard s = salons.get(a.shopId());
            List<BookedService> lines = booked.getOrDefault(a.id(), List.of());
            boolean changeable = a.status() == AppointmentStatus.CONFIRMED && now.isBefore(a.startsAt());
            boolean takesChanges = "APPROVED".equals(s.status()) && !pausedNow.get(s.id());
            CantFind.Sent sent = lost.getOrDefault(a.id(), CantFind.Sent.NOTHING);
            boolean movable = changeable && takesChanges
                    && Duration.between(now, a.startsAt()).compareTo(LATE_CANCEL) >= 0;
            return new BookingView(a.id(), a.bookingNo(), s.id(), s.name(),
                    s.fullAddress(), SalonNotices.mapLink(s),
                    ServiceLine.from(lines), lines.stream().mapToLong(BookedService::pricePaise).sum(),
                    lines.stream().noneMatch(l -> l.listPricePaise() != null) ? null : lines.stream()
                            .mapToLong(l -> l.listPricePaise() == null ? l.pricePaise() : l.listPricePaise()).sum(),
                    lines.stream().anyMatch(BookedService::priceIsFrom), a.startsAt(), a.endsAt(),
                    a.startsAt().plus(SalonDayService.LATE_ALLOWANCE), a.status(),
                    a.status() == AppointmentStatus.CONFIRMED ? a.startCode() : null,
                    a.cancelReason(), changeable, movable, a.createdAt(),
                    sent.cancelWontCount(now) || notKnown.contains(a.id()) || a.status() == AppointmentStatus.CANCELLED_BY_CUSTOMER && !struck.contains(a.id())
                            && lateCancelFrom(a, sent).isBefore(now) ? a.startsAt() : lateCancelFrom(a, sent),
                    a.status() == AppointmentStatus.CONFIRMED && alertOn.contains(a.id()),
                    myRating(rated.get(a.id())),
                    a.status() == AppointmentStatus.COMPLETED && now.isBefore(rateUntil(a))
                            && !a.shopId().equals(worksAt) && !ratedRecently.contains(a.id()) ? rateUntil(a) : null,
                    false, rewardEnds.get(a.id()), usableUntil.get(a.id()),
                    shown(a, barbers.get(a.staffId()), formers, ahead(a) ? photos : Map.of()),
                    a.requestedStaffId() == null ? null : a.askedForIsGone() ? new BarberShown(a.requestedStaffId(), a.askedName(), null,
                            a.askedPerson() == null ? 1 : a.askedPerson()) : shown(a, barbers.get(a.requestedStaffId()), formers, Map.of()),
                    ahead(a) && a.barberChanged(),
                    s.shopPhotoFileId() == null ? null : photos.get(s.shopPhotoFileId()),
                    BookedService.lowestTotal(lines), cancelled.get(a.id()), null, null, null,
                    a.isBooking() ? CantFindViews.CantFind.of(a, sent.atThisTime(), now, takesChanges, struck.contains(a.id())) : null, a.womanChosen(),
                    (a.status() == AppointmentStatus.CONFIRMED || a.status() == AppointmentStatus.NO_SHOW) && a.givenOnSalonsWord(), notTold.contains(a.id()), false)
                    .withLoyalty(rewarded.get(a.id()), false);
        }).toList();
    }

    /** Still to come or in the chair: the customer may need to recognise the barber. */
    private static boolean ahead(Appointment a) {
        return a.status() == AppointmentStatus.CONFIRMED || a.status() == AppointmentStatus.IN_SERVICE;
    }

    /**
     * This profile as the person it was for that booking: whoever has it now while it is still to come; else whoever had it when it began, or
     * ended before that.
     */
    private static BarberShown shown(Appointment a, SalonStaff b, Map<UUID, List<FormerPersonStore.Former>> formers, Map<UUID, String> photos) {
        if (b == null) {
            return null;
        }
        Instant then = a.updatedAt().isBefore(a.startsAt()) ? a.updatedAt() : a.startsAt();
        return (a.status() == AppointmentStatus.CONFIRMED ? List.<FormerPersonStore.Former>of() : formers.getOrDefault(b.getId(), List.of())).stream()
                .filter(f -> then.isBefore(f.until())).findFirst()
                .map(f -> new BarberShown(b.getId(), f.name(), null, f.person()))
                .orElseGet(() -> new BarberShown(b.getId(), b.getName(), b.getPhotoFileId() == null ? null : photos.get(b.getPhotoFileId()),
                        b.getPerson()));
    }

    private static MyRating myRating(RatingStore.Rating r) {
        return r == null ? null
                : new MyRating(r.stars(), RatingTag.of(r.tags()), r.comment(), r.createdAt(), r.updatedAt());
    }

    private static ApiException outsideWindow(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "OUTSIDE_WINDOW", message);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
