package in.apnidukan.salon.service;

import in.apnidukan.common.context.CityList;
import in.apnidukan.common.context.CityList.BrandTag;
import in.apnidukan.common.context.CityList.Listed;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.ReviewAccounts;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.MySalonsResponses.MessagesView;
import in.apnidukan.salon.api.MySalonsResponses.SaveView;
import in.apnidukan.salon.api.MySalonsResponses.SavedSalon;
import in.apnidukan.salon.api.MySalonsResponses.SavedSalons;
import in.apnidukan.salon.api.MySalonsResponses.SavedState;
import in.apnidukan.salon.api.MySalonsResponses.StoppedSalon;
import in.apnidukan.salon.api.MySalonsResponses.StoppedSalons;
import in.apnidukan.salon.api.SalonListResponses;
import in.apnidukan.salon.domain.ListedSalon;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.SalonOfferStore;
import in.apnidukan.salon.repo.SalonSaveStore;
import in.apnidukan.salon.repo.SalonStopStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The salons a customer saved, and those whose messages they stopped. Both lists are theirs alone: the salon is never
 * told (its owner sees how many saved it, SalonDashboard), nothing here is logged, and both go with the account
 * (SalonAccountDeletion).
 *
 * Every change is made under the person's lock (AppointmentStore.lockCustomer, also taken by an account deletion), so
 * two phones at once are one after the other and nothing is written for an account just deleted.
 */
@Service
public class MySalons {

    /** Salons per page of both lists, as the salon list. */
    static final int PAGE = BookingService.SALONS_PAGE;
    /** How many salons one person can save. */
    static final int MAX_SAVED = 100;

    private final SalonSaveStore saves;
    private final SalonStopStore stops;
    private final SalonOfferStore offers;
    private final AppointmentStore appointments;
    private final BookingService bookings;
    private final ShopDirectory shops;
    private final ReviewAccounts reviewAccounts;
    private final SalonSetups setups;
    private final SalonLoads loads;
    private final FileRefs files;
    private final CityList cityList;
    private final ListCards listCards;
    private final Clock clock;

    public MySalons(SalonSaveStore saves, SalonStopStore stops, SalonOfferStore offers, AppointmentStore appointments,
                    BookingService bookings, ShopDirectory shops, ReviewAccounts reviewAccounts, SalonSetups setups,
                    SalonLoads loads, FileRefs files, CityList cityList, ListCards listCards, Clock clock) {
        this.saves = saves;
        this.stops = stops;
        this.offers = offers;
        this.appointments = appointments;
        this.bookings = bookings;
        this.shops = shops;
        this.reviewAccounts = reviewAccounts;
        this.setups = setups;
        this.loads = loads;
        this.files = files;
        this.cityList = cityList;
        this.listCards = listCards;
        this.clock = clock;
    }

    // ---------- saved ----------

    /** Saves the salon (again: nothing changes). 404 SALON_NOT_FOUND, 409 TOO_MANY_SAVED. */
    @Transactional
    public SaveView save(UUID userId, UUID salonId) {
        bookings.requireReadsLeft(userId);
        requireOnceLive(userId, salonId);
        appointments.lockCustomer(userId);
        bookings.requireLiveAccount(userId);
        if (!saves.saved(userId, salonId)) {
            if (saves.count(userId) >= MAX_SAVED) {
                throw new ApiException(HttpStatus.CONFLICT, "TOO_MANY_SAVED", "You can save up to " + MAX_SAVED
                        + " salons. Take one off, then save this one.", Map.of("max", MAX_SAVED));
            }
            saves.save(userId, salonId, now());
        }
        return new SaveView(true, saves.count(userId));
    }

    /** Takes the salon off the list; one that isn't on it (or doesn't exist) is fine too. */
    @Transactional
    public SaveView remove(UUID userId, UUID salonId) {
        bookings.requireReadsLeft(userId);
        appointments.lockCustomer(userId);
        saves.remove(userId, salonId);
        return new SaveView(false, saves.count(userId));
    }

    /**
     * A page of the saved salons, the last saved first, each with the salon list's own card and next free time, and
     * whether it can be booked now. The same few reads however many salons are on the page (BookingService.summaries); no
     * transaction around them, as for the salon list.
     * @param latitude both null, or a point in India: how far each salon is from it
     */
    public SavedSalons saved(UUID userId, BigDecimal latitude, BigDecimal longitude, ListedSalon after) {
        bookings.requireReadsLeft(userId);
        if (latitude != null) {
            BookingService.requireInIndia(latitude, longitude);
        }
        List<ListedSalon> rows = saves.page(userId, after, PAGE + 1);
        List<ListedSalon> page = rows.subList(0, Math.min(PAGE, rows.size()));
        Map<UUID, ShopCard> found = shops.findAll(ids(page));
        List<ShopCard> live = live(userId, page, found).stream()
                .map(c -> latitude == null ? c : away(c, latitude, longitude)).toList();
        Map<UUID, ShopCard> liveById = live.stream().collect(Collectors.toMap(ShopCard::id, Function.identity()));

        Instant now = now();
        Map<UUID, SalonSetups.Current> currents = setups.currentAll(live.stream().map(ShopCard::id).toList());
        // A salon that takes no bookings has no "next free" time to show
        Map<UUID, SalonLoads.CardLoad> busy = loads.forCards(currents.values().stream()
                .filter(c -> !c.closedAt(now)).toList(), now);
        List<SalonSummary> summaries = bookings.summaries(live, null, null, currents, busy, now);
        Map<UUID, SalonSummary> cards = summaries.stream().collect(Collectors.toMap(SalonSummary::id, Function.identity()));
        Map<UUID, BrandTag> brands = cityList.brands(liveById.keySet());
        List<Listed> listed = live.stream().map(c -> new Listed(c, priceGroup(currents.get(c.id())), brands.get(c.id()), false))
                .toList();
        Map<UUID, SalonListResponses.ListedSalon> asListed = listCards.of(listed, summaries, currents, false, now).stream()
                .collect(Collectors.toMap(SalonListResponses.ListedSalon::id, Function.identity()));
        List<SavedSalon> out = page.stream().map(row -> {
            UUID id = row.shopId();
            SavedState state = liveById.containsKey(id) ? state(currents.get(id), now) : SavedState.NOT_ON_CLOZEST;
            return new SavedSalon(id, found.get(id).name(), row.at(), state,
                    state == SavedState.PAUSED ? currents.get(id).pausedUntil() : null,
                    liveById.containsKey(id) ? liveById.get(id).distanceKm() : null, cards.get(id), asListed.get(id));
        }).toList();
        return new SavedSalons(saves.count(userId), rows.size() > PAGE, out);
    }

    private static PriceGroup priceGroup(SalonSetups.Current current) {
        return current == null ? null : current.setup().page().priceGroup();
    }

    /** Whether a live salon takes bookings; a stopped one says so also while it is paused (the pause's end changes nothing). */
    static SavedState state(SalonSetups.Current current, Instant now) {
        if (current != null && current.stoppedAt(now)) {
            return SavedState.NOT_TAKING_BOOKINGS;
        }
        return current != null && current.pausedAt(now) ? SavedState.PAUSED : SavedState.BOOKABLE;
    }

    // ---------- stopped ----------

    /**
     * "Stop messages from this salon" ({@code on} false) and "Start again": its come-back reminders, birthday wishes
     * and offers. Starting again brings back what there was before, so offers stopped on their own stay stopped, and the
     * general switches (salon preferences) are never touched. A message waiting to go is checked when it goes
     * (SalonMessageStops).
     */
    @Transactional
    public MessagesView setMessages(UUID userId, UUID salonId, boolean on) {
        bookings.requireStopsLeft(userId);
        if (!on) {
            requireOnceLive(userId, salonId);   // starting again works for any salon, whatever became of it
        }
        appointments.lockCustomer(userId);
        bookings.requireLiveAccount(userId);
        if (on) {
            stops.startAgain(userId, salonId);
        } else {
            stops.stop(userId, salonId, now());
        }
        return new MessagesView(on, offers.visited(userId, salonId) ? !stops.of(userId, salonId).offers() : null);
    }

    /** A page of the salons whose messages they stopped, the last stopped first. */
    public StoppedSalons stopped(UUID userId, ListedSalon after) {
        bookings.requireReadsLeft(userId);
        List<ListedSalon> rows = stops.page(userId, after, PAGE + 1);
        List<ListedSalon> page = rows.subList(0, Math.min(PAGE, rows.size()));
        Map<UUID, ShopCard> found = shops.findAll(ids(page));
        Map<UUID, ShopCard> live = live(userId, page, found).stream()
                .collect(Collectors.toMap(ShopCard::id, Function.identity()));
        Map<UUID, String> photos = files.links(live.values().stream().map(ShopCard::shopPhotoFileId)
                .filter(Objects::nonNull).toList());
        List<StoppedSalon> out = page.stream().map(row -> {
            ShopCard card = live.get(row.shopId());
            return new StoppedSalon(row.shopId(), found.get(row.shopId()).name(),
                    card == null || card.shopPhotoFileId() == null ? null : photos.get(card.shopPhotoFileId()),
                    row.at(), card != null);
        }).toList();
        return new StoppedSalons(stops.count(userId), rows.size() > PAGE, out);
    }

    // ---------- shared ----------

    private static List<UUID> ids(List<ListedSalon> page) {
        return page.stream().map(ListedSalon::shopId).toList();
    }

    /** The page's salons customers can open now, in its order. */
    private List<ShopCard> live(UUID userId, List<ListedSalon> page, Map<UUID, ShopCard> found) {
        Set<UUID> hidden = reviewAccounts.hiddenAmong(userId, ids(page));
        return page.stream().map(row -> found.get(row.shopId()))
                .filter(c -> "APPROVED".equals(c.status()) && !hidden.contains(c.id())).toList();
    }

    /**
     * A salon customers can see, or could before it left (Undo in the saved list; Stop on a message it once sent);
     * anything else is 404, as on the salon's page.
     */
    private void requireOnceLive(UUID userId, UUID salonId) {
        boolean known = shops.find(salonId).filter(c -> "SALON".equals(c.type())).isPresent()
                && shops.needsEditCode(salonId) && !reviewAccounts.hiddenFrom(userId, salonId);
        if (!known) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon.");
        }
    }

    /** The card with its distance from this point, rounded as in the salon list. */
    static ShopCard away(ShopCard c, BigDecimal latitude, BigDecimal longitude) {
        return away(c, metres(latitude.doubleValue(), longitude.doubleValue(), c.latitude().doubleValue(),
                c.longitude().doubleValue()));
    }

    static ShopCard away(ShopCard c, double metres) {
        return new ShopCard(c.id(), c.name(), c.addressLine(), c.area(), c.city(), c.pincode(), c.latitude(),
                c.longitude(), c.status(), c.type(), c.shopPhotoFileId(), Math.round(metres / 100.0) / 10.0, metres,
                c.category(), c.level(), c.brandName());
    }

    /** As the crow flies (haversine): within 0.5% of the salon list's, which the database measures. */
    static double metres(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1) / 2;
        double dLng = Math.toRadians(lng2 - lng1) / 2;
        double a = Math.pow(Math.sin(dLat), 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.pow(Math.sin(dLng), 2);
        return 2 * 6_371_009 * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Cut to microseconds, what the database stores: the next page's cursor compares equal. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
