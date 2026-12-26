package in.apnidukan.salon.service;

import in.apnidukan.common.context.PublicNumberConsent;
import in.apnidukan.common.context.PublicPhotos;
import in.apnidukan.common.context.ReviewAccounts;
import in.apnidukan.common.context.SalonPageConsent;
import in.apnidukan.common.context.SalonLinks;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.salon.api.BookingResponses.BrandShown;
import in.apnidukan.salon.api.BookingResponses.CardFacts;
import in.apnidukan.salon.api.BookingResponses.DayHours;
import in.apnidukan.salon.api.BookingResponses.KnownForService;
import in.apnidukan.salon.api.BookingResponses.RatingSummary;
import in.apnidukan.salon.api.BookingResponses.Says;
import in.apnidukan.salon.api.SalonOfferResponses.OfferPriceView;
import in.apnidukan.salon.api.SalonWebPageViews.DayState;
import in.apnidukan.salon.api.SalonWebPageViews.WebAddress;
import in.apnidukan.salon.api.SalonWebPageViews.WebCard;
import in.apnidukan.salon.api.SalonWebPageViews.WebDate;
import in.apnidukan.salon.api.SalonWebPageViews.WebDay;
import in.apnidukan.salon.api.SalonWebPageViews.WebFree;
import in.apnidukan.salon.api.SalonWebPageViews.WebHours;
import in.apnidukan.salon.api.SalonWebPageViews.WebOffer;
import in.apnidukan.salon.api.SalonWebPageViews.WebPage;
import in.apnidukan.salon.api.SalonWebPageViews.WebPraise;
import in.apnidukan.salon.api.SalonWebPageViews.WebProfile;
import in.apnidukan.salon.api.SalonWebPageViews.WebRating;
import in.apnidukan.salon.api.SalonWebPageViews.WebRegistration;
import in.apnidukan.salon.api.SalonWebPageViews.WebService;
import in.apnidukan.salon.api.SalonWebPageViews.WebTime;
import in.apnidukan.salon.api.SalonWebPageViews.WebWeekday;
import in.apnidukan.salon.api.SalonWebPageViews.WebWorkPhoto;
import in.apnidukan.salon.domain.Availability;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.DayLoad;
import in.apnidukan.salon.domain.Interval;
import in.apnidukan.salon.domain.PhoneInText;
import in.apnidukan.salon.domain.PublicPage;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.RatingStore;
import in.apnidukan.salon.repo.SalonCardStore;
import in.apnidukan.salon.repo.SalonOpenDayRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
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
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Works out the salon web page's data, from the same sums as the app: prices and their lowest before an offer (SalonOffer),
 * opening hours as on a salon's card, free times as they are booked (SalonCalendar, Availability). {@link SalonWebPage}
 * keeps the answers and limits how many are worked out at once.
 */
@Service
public class SalonWebPageReads {

    /** Somebody who isn't signed in: a test salon is hidden from them, as from every real customer. */
    private static final UUID NOBODY = new UUID(0, 0);
    /** Days named at most: two weeks, as a small calendar. */
    static final int DAYS = 14;
    /** Free times in {@code times}, at most. */
    static final int TIMES = 3;

    /** @param changesAt when the page is no longer right by itself: it opens or closes, a pause ends, midnight */
    public record Facts(WebPage page, Instant changesAt) {
    }

    private final ShopDirectory shops;
    private final ReviewAccounts reviewAccounts;
    private final SalonSetups setups;
    private final SalonCalendar calendar;
    private final SalonLoads loads;
    private final SalonCardStore cards;
    private final SalonRegistrations registrations;
    private final PublicPhotos photos;
    private final SalonOwnCards ownCards;
    private final SalonLinks links;
    private final SalonOpenDayRepository openDays;
    private final AppointmentStore appointments;
    private final RatingStore ratings;
    private final SalonPageConsent consent;
    private final PublicNumberConsent profileConsent;
    private final PublicNumberRule numbers;
    private final Clock clock;

    public SalonWebPageReads(ShopDirectory shops, ReviewAccounts reviewAccounts, SalonSetups setups, SalonCalendar calendar,
                      SalonLoads loads, SalonCardStore cards, SalonRegistrations registrations, PublicPhotos photos,
                      SalonOwnCards ownCards, SalonLinks links, SalonOpenDayRepository openDays,
                      AppointmentStore appointments, RatingStore ratings, SalonPageConsent consent,
                      PublicNumberConsent profileConsent, PublicNumberRule numbers, Clock clock) {
        this.openDays = openDays;
        this.appointments = appointments;
        this.ratings = ratings;
        this.consent = consent;
        this.profileConsent = profileConsent;
        this.numbers = numbers;
        this.shops = shops;
        this.reviewAccounts = reviewAccounts;
        this.setups = setups;
        this.calendar = calendar;
        this.loads = loads;
        this.cards = cards;
        this.registrations = registrations;
        this.photos = photos;
        this.ownCards = ownCards;
        this.links = links;
        this.clock = clock;
    }

    /** The page without a day; empty for anything but a live salon that customers can find. */
    @Transactional(readOnly = true)
    public Optional<Facts> facts(UUID salonId) {
        Optional<ShopCard> found = shops.find(salonId)
                .filter(c -> "SALON".equals(c.type()) && "APPROVED".equals(c.status()))
                .filter(c -> !reviewAccounts.hiddenFrom(NOBODY, salonId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ShopCard card = found.get();
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        Instant midnight = Availability.dayStart(today);
        Instant tomorrow = Availability.dayStart(today.plusDays(1));
        int minute = LocalTime.ofInstant(now, SalonTime.ZONE).toSecondOfDay() / 60;
        SalonSetups.Current current = setups.current(salonId);
        SalonCardStore.Facts stored = cards.facts(List.of(salonId), today.getDayOfWeek().getValue(), midnight, tomorrow,
                null).get(salonId);
        CardFacts shown = BookingService.cardFacts(stored, today, minute, null);
        boolean paused = current.pausedAt(now);
        List<SalonOffer> offers = stillToCome(current.setup(), today, minute);
        List<WebService> services = current.setup().bookable().stream()
                .map(s -> service(current.setup(), s, offers)).toList();
        PublicPhotos.Links pictures = photos.of(salonId);
        Photos shownPhotos = saidNothing(pictures, ownCards.madeWithAi(salonId));
        boolean whole = consent.wholeSalonPage(salonId);   // its owner knows that anybody can read these
        WebProfile profile = profileConsent.numberShown(salonId) ? profile(card, current.setup(), pictures) : null;
        // Only a brand's salon has one to read
        ShopDirectory.Brand brand = !whole || card.level() == null || !card.level().isBrand() ? null : shops.salonLooks(salonId).brand();
        Instant windowEnd = calendar.window(current.setup(), now).end();
        // Nothing to come back for while it takes no bookings
        SalonOwnCards.Going own = current.closedAt(now) ? null : ownCards.onWebPage(salonId).orElse(null);
        WebPage page = new WebPage(card.id(), card.name(), card.area(), card.city(), card.category(),
                rating(shown.rating()), hours(shown, stored, minute), !current.closedAt(now),
                // A salon that takes none for another reason has no end to name
                paused && !current.stoppedAt(now) ? current.pausedUntil() : null, SalonNotices.mapLink(card), services,
                new WebRegistration(registrations.shown(salonId).paper()),
                shownPhotos.front(), shownPhotos.inside(), shownPhotos.front(),
                card(own, pictures), null,
                links.number(salonId), null, 0,
                whole ? new WebAddress(line(card.addressLine()), card.area(), card.city(), card.pincode()) : null,
                whole && profile == null ? card.level() : null,
                brand == null ? null : new BrandShown(brand.name(), brand.branchName(), brand.branches()),
                !whole ? null : shown.rating().average() == null ? List.of()
                        : BookingService.ratingSummary(ratings.totals(salonId), true).tags().stream()
                                .map(t -> new WebPraise(t.tag(), t.count())).toList(),
                week(BookingService.weekHours(openDays.findByShopIdOrderByWeekdayAsc(salonId), current.setup())),
                whole ? BookingService.closedDates(appointments.closedDays(salonId, now, windowEnd)) : null, today,
                LocalDate.ofInstant(windowEnd.minusNanos(1), SalonTime.ZONE), false, profile);
        // shown.today() is there only with stored hours; an offer's last minute today ends its price on the page
        Stream<Instant> offersEnd = offers.stream().filter(o -> today.equals(o.endsOn()) && o.toMin() != null)
                .map(o -> midnight.plusSeconds(60L * o.toMin()));
        Instant changesAt = Stream.concat(offersEnd, Stream.of(tomorrow, paused ? current.pausedUntil() : null,
                        shown.today() == null ? null : midnight.plusSeconds(60L * stored.openMin()),
                        shown.today() == null ? null : midnight.plusSeconds(60L * stored.closeMin())))
                .filter(Objects::nonNull).filter(t -> t.isAfter(now)).min(Comparator.naturalOrder()).orElse(tomorrow);
        return Optional.of(new Facts(page, changesAt));
    }

    /** Only the number he chose for everybody: one shown because of "Show my number", the rule of before, was a yes for the app only. */
    private WebProfile profile(ShopCard card, SalonSetups.Setup setup, PublicPhotos.Links pictures) {
        PublicPage said = setup.page();
        PublicNumberRule.Shown number = numbers.of(card.id());
        Map<UUID, String> names = setup.services().stream().collect(Collectors.toMap(BookedService::serviceId, BookedService::name));
        return new WebProfile(Says.of(said), setup.knownFor().stream().map(k -> new KnownForService(k.serviceId(), k.name(),
                setup.icon(k.serviceId()))).toList(), BookingService.goodToKnow(said, setup, card.category()),
                said.photos().stream().filter(p -> pictures.byFile().containsKey(p.fileId())).map(p -> new WebWorkPhoto(p.id(),
                        pictures.byFile().get(p.fileId()), names.get(p.serviceId()))).toList(),
                number.chosen() ? number.number() : null, said.landmark(), said.priceGroup());
    }

    /** Without a phone number in it: that needs a yes of its own. */
    private static String line(String address) {
        return address == null || PhoneInText.in(address) ? null : address;
    }

    /** Seven days, Monday first; none when it has no hours at all. */
    private static List<WebWeekday> week(List<DayHours> open) {
        if (open.isEmpty()) {
            return List.of();
        }
        Map<Integer, DayHours> byDay = open.stream().collect(Collectors.toMap(DayHours::weekday, Function.identity()));
        return IntStream.rangeClosed(1, 7).mapToObj(d -> byDay.containsKey(d)
                ? new WebWeekday(d, byDay.get(d).open(), byDay.get(d).close()) : new WebWeekday(d, null, null)).toList();
    }

    /** Its offers with time left: one whose last minute today is over isn't among them. */
    static List<SalonOffer> stillToCome(SalonSetups.Setup setup, LocalDate today, int minute) {
        return setup.offersFrom(today).stream()
                .filter(o -> !today.equals(o.endsOn()) || o.toMin() == null || o.toMin() > minute).toList();
    }

    /**
     * Its photo is one of the salon's, so it has a public copy already; while that isn't up, the card has none. A card that
     * is only his own picture waits for its copy (PublicPhotosJob, a minute): null until then.
     */
    private static WebCard card(SalonOwnCards.Going own, PublicPhotos.Links pictures) {
        if (own == null) {
            return null;
        }
        String photo = own.photoFileId() == null ? null : pictures.byFile().get(own.photoFileId());
        if (photo == null && own.card().content().own()) {
            return null;
        }
        return new WebCard(own.card().content().design(), own.line(), own.card().content().words(), own.services(), photo,
                photo != null && own.madeWithAi());
    }

    /**
     * The salon's photos, the front one first, without those the owner said on a card were made with AI: neither the row, nor
     * the front place, nor a link's preview says so. Only his card shows such a photo, with its label. The next photo takes
     * the place of such a front one; while a front photo's copy isn't up yet, the place stays empty.
     */
    static Photos saidNothing(PublicPhotos.Links pictures, Set<UUID> madeWithAi) {
        Set<String> not = madeWithAi.stream().map(pictures.byFile()::get).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<String> inside = pictures.inside().stream().filter(p -> !not.contains(p)).toList();
        if (pictures.front() == null || !not.contains(pictures.front())) {
            return new Photos(pictures.front(), inside);
        }
        return new Photos(inside.isEmpty() ? null : inside.get(0), inside.stream().skip(1).toList());
    }

    /** @param front null: none, or not up yet */
    record Photos(String front, List<String> inside) {
    }

    private static WebRating rating(RatingSummary r) {
        boolean few = r.count() > 0 && r.average() == null;
        return new WebRating(r.average(), few ? null : r.count(), few);
    }

    private static WebHours hours(CardFacts c, SalonCardStore.Facts stored, int minute) {
        boolean open = Boolean.TRUE.equals(c.openNow());
        boolean later = !open && c.today() != null && minute < stored.openMin();
        return new WebHours(c.openNow(), open ? c.today().close() : null, later ? c.today().open() : null,
                c.closedToday());
    }

    /**
     * How the day and the next two weeks look for this service (one that isn't there any more: the first), and all
     * its free times: that day's, else the first day's that has any. Empty when nothing can be booked. {@code date}: any; its
     * state says so when it is past or too far.
     */
    @Transactional(readOnly = true)
    public Optional<WebDay> day(UUID salonId, LocalDate date, UUID serviceId) {
        SalonSetups.Current current = setups.current(salonId);
        Instant now = clock.instant();
        List<BookedService> bookable = current.setup().bookable();
        if (current.closedAt(now) || bookable.isEmpty()) {
            return Optional.empty();
        }
        BookedService service = bookable.stream().filter(s -> s.serviceId().equals(serviceId)).findFirst()
                .orElse(bookable.get(0));
        Duration length = Duration.ofMinutes(service.durationMin());
        List<SalonSetups.Barber> able = calendar.barbersFor(current.setup(), List.of(service.serviceId()));
        Interval window = calendar.window(current.setup(), now);
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        List<SalonLoads.DayStatus> looks = loads.days(current, able, length, now, null);
        List<WebDate> dates = looks.stream().limit(DAYS).map(d -> new WebDate(d.date(), state(current, able, length, d)))
                .toList();
        if (date.isBefore(today)) {
            return Optional.of(new WebDay(date, DayState.OVER, first(current, able, service, length, window, looks), dates));
        }
        if (date.isAfter(LocalDate.ofInstant(window.end().minusNanos(1), SalonTime.ZONE))) {
            return Optional.of(new WebDay(date, DayState.NOT_YET, first(current, able, service, length, window, looks),
                    dates));
        }
        Interval day = new Interval(Availability.dayStart(date), Availability.dayStart(date.plusDays(1)));
        Instant from = window.start().isAfter(day.start()) ? window.start() : day.start();
        List<Availability.BarberDay> days = calendar.setupDays(current, able, date);
        List<Instant> starts = Availability.starts(days, length, from, day.end());
        if (!starts.isEmpty()) {
            return Optional.of(new WebDay(date, DayState.FREE, free(current, service, length, date, starts), dates));
        }
        List<DayLoad.Chair> chairs = days.stream().map(b -> new DayLoad.Chair(b, length)).toList();
        DayState state = DayLoad.of(chairs, from, day.end()).isPresent() ? DayState.FULL
                : DayLoad.of(chairs, day.start(), day.end()).isPresent() ? DayState.OVER : DayState.CLOSED;
        return Optional.of(new WebDay(date, state, first(current, able, service, length, window, looks), dates));
    }

    /** As the state of a day asked for. Its busy time is in memory: SalonLoads has just read these days. */
    private DayState state(SalonSetups.Current current, List<SalonSetups.Barber> able, Duration length,
                           SalonLoads.DayStatus d) {
        if (d.level() != null) {
            return d.level() == DayLoad.Level.FULL ? DayState.FULL : DayState.FREE;
        }
        List<DayLoad.Chair> chairs = calendar.setupDays(current, able, d.date()).stream()
                .map(b -> new DayLoad.Chair(b, length)).toList();
        return DayLoad.of(chairs, Availability.dayStart(d.date()), Availability.dayStart(d.date().plusDays(1))).isPresent()
                ? DayState.OVER : DayState.CLOSED;
    }

    /** The first day with a free time, today included, as far as the app colours its day buttons; null: none. */
    private WebFree first(SalonSetups.Current current, List<SalonSetups.Barber> able, BookedService service,
                          Duration length, Interval window, List<SalonLoads.DayStatus> looks) {
        for (SalonLoads.DayStatus d : looks) {
            if (d.level() == null || d.level() == DayLoad.Level.FULL) {
                continue;
            }
            Instant start = Availability.dayStart(d.date());
            List<Instant> starts = Availability.starts(calendar.setupDays(current, able, d.date()), length,
                    window.start().isAfter(start) ? window.start() : start, Availability.dayStart(d.date().plusDays(1)));
            if (!starts.isEmpty()) {
                return free(current, service, length, d.date(), starts);
            }
        }
        return null;
    }

    private WebFree free(SalonSetups.Current current, BookedService service, Duration length, LocalDate date,
                         List<Instant> starts) {
        SalonSetups.Setup setup = current.setup();
        List<SalonOffer> offers = setup.offersFrom(date);
        List<SalonOffer> then = offers.stream().filter(o -> starts.stream().anyMatch(o::appliesAt)).toList();
        List<WebTime> all = starts.stream()
                .map(t -> new WebTime(t, SalonTime.format(LocalTime.ofInstant(t, SalonTime.ZONE).toSecondOfDay() / 60),
                        SalonOffer.price(List.of(service), offers, t).get(0).pricePaise())).toList();
        List<Instant> three = apart(starts, length);
        return new WebFree(date, service(setup, service, then),
                all.stream().filter(t -> three.contains(t.startAt())).toList(),
                all);   // for every salon, whatever its owner agreed to: the app offers them to anybody who books
    }

    /** The first of these starts, then the next that begins once the one before would be over: at most {@value #TIMES}. */
    static List<Instant> apart(List<Instant> starts, Duration length) {
        List<Instant> out = new ArrayList<>();
        for (Instant t : starts) {
            if (out.isEmpty() || !t.isBefore(out.get(out.size() - 1).plus(length))) {
                out.add(t);
            }
            if (out.size() == TIMES) {
                break;
            }
        }
        return out;
    }

    /**
     * The service with the offer it is cheapest in, as in the app; no offer when that price isn't really lower, so the page
     * can't call it one.
     */
    static WebService service(SalonSetups.Setup setup, BookedService s, Collection<SalonOffer> offers) {
        SalonOffer cheapest = offers.stream().filter(o -> o.priced(s) != null)
                .min(Comparator.comparingLong(o -> o.priced(s).pricePaise())).orElse(null);
        WebOffer offer = null;
        if (cheapest != null && cheapest.priced(s).reallyLower()) {
            offer = new WebOffer(OfferPriceView.of(cheapest.priced(s)), cheapest.startsOn(), cheapest.endsOn(),
                    cheapest.fromMin() == null ? null : SalonTime.format(cheapest.fromMin()),
                    cheapest.toMin() == null ? null : SalonTime.format(cheapest.toMin()));
        }
        return new WebService(s.serviceId(), s.name(), setup.icon(s.serviceId()), s.durationMin(), s.pricePaise(),
                s.priceIsFrom(), offer);
    }
}
