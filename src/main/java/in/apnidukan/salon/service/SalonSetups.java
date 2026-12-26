package in.apnidukan.salon.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.PublicPage;
import in.apnidukan.salon.domain.SalonOffer;
import in.apnidukan.salon.domain.SalonSettings;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.domain.Shift;
import in.apnidukan.salon.domain.StaffShift;
import in.apnidukan.salon.domain.StaffSkill;
import in.apnidukan.salon.repo.SalonOfferStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.domain.SalonServiceItem;
import in.apnidukan.salon.repo.SalonServiceItemRepository;
import in.apnidukan.salon.repo.SalonSettingsRepository;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.repo.SalonVersionStore;
import in.apnidukan.salon.repo.StaffShiftRepository;
import in.apnidukan.salon.repo.StaffSkillRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A salon's setup as booking uses it (its active barbers with their names, services and weekly hours, its active
 * services and its booking settings), kept in memory per server for the salons asked about most recently. Customers
 * check free times far more often than a salon changes its setup: each check, booking, move or walk-in then costs one
 * primary-key read (salon_versions, with the pause read in the same query) instead of five queries, and only the
 * barbers' busy time of that day is read fresh.
 *
 * An entry is used only while the salon's setup_version is the one it was read under. That number moves (by a
 * database trigger) with every change to barbers, their hours or services, the services or the settings, and is never
 * given out twice, so each server can keep its own copy safely: a change on any server is seen by all at their next
 * read. Bookings coming in don't move it (they move only salon_versions.version), so they don't throw the entry away.
 *
 * The entries live in a Caffeine cache: bounded by their size (app.salon.setup-cache-weight; the least used salons go
 * first), and read and written without one lock for the whole map, so free-time checks of different salons never
 * queue behind each other.
 */
@Component
public class SalonSetups {

    /**
     * An active barber: when he was added (ties in who is offered first), his name, what he does, his week and his own
     * sign-in (null if he has none: the salon's messages about his bookings go to it).
     * @param photoFileId his photo, or null
     * @param bestAt      the services the owner says he is best at (at most 3), each one he does
     * @param person      which person this profile is (SalonStaff.person)
     */
    public record Barber(UUID id, String name, Instant addedAt, Set<UUID> serviceIds, List<Shift> week, UUID login,
                         UUID photoFileId, Set<UUID> bestAt, int person) {

        public Barber {
            serviceIds = Set.copyOf(serviceIds);
            week = List.copyOf(week);
            bestAt = Set.copyOf(bestAt);
        }

        /** Without the photo and "Best at" (working out free times needs neither). */
        public Barber(UUID id, String name, Instant addedAt, Set<UUID> serviceIds, List<Shift> week, UUID login) {
            this(id, name, addedAt, serviceIds, week, login, null, Set.of(), 1);
        }

        /** Someone can be booked with him: he does a service and has weekly hours. */
        public boolean bookable() {
            return !serviceIds.isEmpty() && !week.isEmpty();
        }
    }

    /**
     * @param barbers      active barbers, oldest first
     * @param services     active services in the salon's order (sort order, then name), as a booking copies them
     * @param minLeadMin   earliest booking, minutes from now (the salon's settings, or the default)
     * @param maxDaysAhead latest booking, days from today
     * @param offers       its offers not ended early that lasted until the day it was read or later (each says itself
     *                     when it applies: SalonOffer.appliesAt), soonest first
     * @param icons        the active services' icons (ServiceIcon names; a service without one is left out)
     * @param page         what the salon tells customers of itself, and its price group
     */
    public record Setup(long version, List<Barber> barbers, List<BookedService> services, int minLeadMin,
                        int maxDaysAhead, List<SalonOffer> offers, Map<UUID, String> icons, PublicPage page) {

        /** Without a page (working out free times needs none). */
        public Setup(long version, List<Barber> barbers, List<BookedService> services, int minLeadMin, int maxDaysAhead,
                     List<SalonOffer> offers, Map<UUID, String> icons) {
            this(version, barbers, services, minLeadMin, maxDaysAhead, offers, icons, PublicPage.EMPTY);
        }

        public Setup {
            barbers = List.copyOf(barbers);
            services = List.copyOf(services);
            offers = List.copyOf(offers);
            icons = Map.copyOf(icons);
        }

        /** The icon of this service, or null. */
        public String icon(UUID serviceId) {
            return icons.get(serviceId);
        }

        /** The services customers can book: the active ones that an active barber does, in the salon's order. */
        public List<BookedService> bookable() {
            Set<UUID> done = barbers.stream().flatMap(b -> b.serviceIds().stream()).collect(Collectors.toSet());
            return services.stream().filter(s -> done.contains(s.serviceId())).toList();
        }

        /** What it is known for, in the owner's order: of what he chose only what customers can book. */
        public List<BookedService> knownFor() {
            if (page.knownFor().isEmpty()) {
                return List.of();
            }
            List<BookedService> bookable = bookable();
            return page.knownFor().stream().flatMap(id -> bookable.stream().filter(s -> s.serviceId().equals(id))).toList();
        }

        /** Customers may be told that a woman serves them with this person. */
        public boolean woman(Barber b) {
            return page.women().contains(b.id());
        }

        /** Its offers that still last until this date or later. */
        public List<SalonOffer> offersFrom(LocalDate date) {
            return offers.stream().filter(o -> !o.endsOn().isBefore(date)).toList();
        }

        /** An active barber of this salon, if he is one. */
        public Optional<Barber> barber(UUID staffId) {
            return barbers.stream().filter(b -> b.id().equals(staffId)).findFirst();
        }
    }

    /**
     * The setup and the pause, read together.
     * @param pausedUntil   set while online bookings are (or were) paused; it may have run out already
     * @param shopId        the salon
     * @param version       the salon's change counter when this was read (salon_versions.version): the barbers' busy
     *                      time kept in memory (SalonCalendar) is used only while it is the same
     * @param bookableUntil when its subscription lapses; null without a subscription row
     * @param noNumber      it needs a number customers can call, and has none (NumberNeeded)
     */
    public record Current(Setup setup, Instant pausedUntil, UUID shopId, long version, Instant bookableUntil, boolean noNumber) {

        public boolean pausedAt(Instant now) {
            return pausedUntil != null && pausedUntil.isAfter(now);
        }

        /** The salon's subscription lapsed (not paid after its trial or month and 3 days' grace): no new bookings. */
        public boolean lapsedAt(Instant now) {
            return bookableUntil != null && !bookableUntil.isAfter(now);
        }

        /** No new online bookings, with no end to name: it lapsed, or there is no number customers can call. */
        public boolean stoppedAt(Instant now) {
            return noNumber || lapsedAt(now);
        }

        /** No new online bookings now: paused by the salon, or stopped (moves: only the pause). */
        public boolean closedAt(Instant now) {
            return pausedAt(now) || stoppedAt(now);
        }
    }

    private final SalonVersionStore versions;
    private final SalonStaffRepository staff;
    private final StaffSkillRepository skills;
    private final StaffShiftRepository shifts;
    private final SalonServiceItemRepository services;
    private final SalonSettingsRepository settings;
    private final SalonOfferStore offers;
    private final SalonPageStore pages;
    private final Clock clock;
    private final Cache<UUID, Setup> cache;

    public SalonSetups(SalonVersionStore versions, SalonStaffRepository staff, StaffSkillRepository skills,
                       StaffShiftRepository shifts, SalonServiceItemRepository services,
                       SalonSettingsRepository settings, SalonOfferStore offers, SalonPageStore pages, Clock clock,
                       @Value("${app.salon.setup-cache-weight:2000000}") long maxWeight) {
        if (maxWeight < 1) {
            throw new IllegalStateException("app.salon.setup-cache-weight must be at least 1");
        }
        this.versions = versions;
        this.staff = staff;
        this.skills = skills;
        this.shifts = shifts;
        this.services = services;
        this.settings = settings;
        this.offers = offers;
        this.pages = pages;
        this.clock = clock;
        // Bounded by size, not by count: a 50-barber salon with 100 services weighs as much as dozens of small ones
        this.cache = Caffeine.newBuilder().maximumWeight(maxWeight).weigher(SalonSetups::weight).build();
    }

    /**
     * About how much memory an entry takes, in units of one barber, service or block of weekly hours (each well under
     * 100 bytes): 1 + barbers + their services + their hours + the salon's services + its offers and
     * their prices. The default 2,000,000 holds about 50,000 typical salons (some 40 units each) in about 100 MB per
     * server.
     */
    static int weight(UUID shopId, Setup setup) {
        long units = 1L + setup.services().size() + setup.page().photos().size();
        for (SalonOffer o : setup.offers()) {
            units += 1L + o.prices().size();
        }
        for (Barber b : setup.barbers()) {
            units += 1L + b.serviceIds().size() + b.week().size();
        }
        return (int) Math.min(Integer.MAX_VALUE, units);
    }

    /** Forgets every setup held (tests: a server just started). */
    void forgetAll() {
        cache.invalidateAll();
    }

    /** The salon's setup now: from memory while unchanged, else read again. */
    public Setup of(UUID shopId) {
        return current(shopId).setup();
    }

    /**
     * The setup and the pause: one query (the counters and the pause together), plus the setup's own reads only when
     * it changed since this server last read it.
     */
    public Current current(UUID shopId) {
        // First, so a change after it is never kept under it
        return current(shopId, versions.findWithPause(shopId));
    }

    /**
     * current() for a page of salons: their counters and pauses in one query, then each setup from memory (read
     * again only for a salon whose setup changed since this server last read it).
     */
    public Map<UUID, Current> currentAll(java.util.Collection<UUID> shopIds) {
        Map<UUID, SalonVersionStore.Now> all = versions.findAllWithPause(shopIds);
        // The setups this server doesn't hold (or holds under an older setup_version): read together, seven statements
        // for the whole page however many salons (a cold server, right after a deploy, isn't seven per salon)
        Map<UUID, Long> missing = new java.util.LinkedHashMap<>();
        for (Map.Entry<UUID, SalonVersionStore.Now> e : all.entrySet()) {
            Setup kept = cache.getIfPresent(e.getKey());
            long version = e.getValue().versions().setupVersion();
            if (kept == null || kept.version() != version) {
                missing.put(e.getKey(), version);
            }
        }
        if (!missing.isEmpty()) {
            loadAll(missing).forEach(cache::put);
        }
        Map<UUID, Current> out = new java.util.LinkedHashMap<>();
        for (UUID id : shopIds) {
            SalonVersionStore.Now now = all.get(id);
            if (now != null) {
                out.put(id, current(id, now));
            }
        }
        return out;
    }

    /** The setup under counters already read (first, so a change after them is never kept under them). */
    private Current current(UUID shopId, SalonVersionStore.Now now) {
        long version = now.versions().setupVersion();
        Setup kept = cache.getIfPresent(shopId);
        if (kept == null || kept.version() != version) {
            kept = load(shopId, version);
            cache.put(shopId, kept);
        }
        return new Current(kept, now.pausedUntil(), shopId, now.versions().version(), now.bookableUntil(), now.noNumber());
    }

    /** The offers that still cover some active service (one whose services were all switched off offers none). */
    static List<SalonOffer> stillOn(List<SalonOffer> all, List<BookedService> active) {
        Set<UUID> on = active.stream().map(BookedService::serviceId).collect(Collectors.toSet());
        return all.stream().filter(o -> on.stream().anyMatch(o::covers)).toList();
    }

    private Setup load(UUID shopId, long version) {
        return loadAll(Map.of(shopId, version)).get(shopId);
    }

    /**
     * The setups of these salons (each under the setup_version read for it): one statement per table for all of them
     * (barbers, what they do, their weeks, services, settings, offers, pages).
     */
    private Map<UUID, Setup> loadAll(Map<UUID, Long> versionsByShop) {
        java.util.Collection<UUID> shopIds = versionsByShop.keySet();
        List<SalonStaff> active = staff.findByShopIdInAndActiveTrueOrderByCreatedAtAscIdAsc(shopIds);
        List<UUID> ids = active.stream().map(SalonStaff::getId).toList();
        List<StaffSkill> allSkills = ids.isEmpty() ? List.of() : skills.findByStaffIdIn(ids);
        Map<UUID, Set<UUID>> does = allSkills.stream().collect(Collectors.groupingBy(StaffSkill::getStaffId,
                Collectors.mapping(StaffSkill::getServiceId, Collectors.toSet())));
        Map<UUID, Set<UUID>> best = allSkills.stream().filter(StaffSkill::isBestAt)
                .collect(Collectors.groupingBy(StaffSkill::getStaffId,
                        Collectors.mapping(StaffSkill::getServiceId, Collectors.toSet())));
        Map<UUID, List<Shift>> weeks = ids.isEmpty() ? Map.of() : shifts.findByStaffIdIn(ids).stream()
                .collect(Collectors.groupingBy(StaffShift::getStaffId,
                        Collectors.mapping(StaffShift::shift, Collectors.toList())));
        Map<UUID, List<SalonServiceItem>> servicesByShop = services
                .findByShopIdInAndActiveTrueOrderBySortOrderAscNameAsc(shopIds).stream()
                .collect(Collectors.groupingBy(SalonServiceItem::getShopId, java.util.LinkedHashMap::new,
                        Collectors.toList()));
        Map<UUID, SalonSettings> settingsByShop = settings.findAllById(shopIds).stream()
                .collect(Collectors.toMap(SalonSettings::getShopId, x -> x));
        // From yesterday: a server's clock a moment behind the database's day still has today's
        LocalDate yesterday = LocalDate.ofInstant(clock.instant(), SalonTime.ZONE).minusDays(1);
        Map<UUID, List<SalonOffer>> offersByShop = offers.currentAll(shopIds, yesterday).stream()
                .collect(Collectors.groupingBy(SalonOffer::shopId, java.util.LinkedHashMap::new, Collectors.toList()));
        Map<UUID, PublicPage> pageByShop = pages.shown(shopIds);
        Map<UUID, List<SalonStaff>> staffByShop = active.stream()
                .collect(Collectors.groupingBy(SalonStaff::getShopId, java.util.LinkedHashMap::new,
                        Collectors.toList()));
        Map<UUID, Setup> out = new java.util.HashMap<>();
        for (Map.Entry<UUID, Long> e : versionsByShop.entrySet()) {
            UUID shopId = e.getKey();
            List<Barber> barbers = staffByShop.getOrDefault(shopId, List.of()).stream()
                    .map(b -> new Barber(b.getId(), b.getName(), b.getCreatedAt(),
                            does.getOrDefault(b.getId(), Set.of()), weeks.getOrDefault(b.getId(), List.of()),
                            b.getUserId(), b.getPhotoFileId(), best.getOrDefault(b.getId(), Set.of()), b.getPerson()))
                    .toList();
            List<SalonServiceItem> activeServices = servicesByShop.getOrDefault(shopId, List.of());
            List<BookedService> offered = activeServices.stream()
                    .map(x -> new BookedService(x.getId(), x.details().name(), x.details().durationMin(),
                            x.details().pricePaise(), x.details().priceIsFrom()))
                    .toList();
            Map<UUID, String> icons = new java.util.HashMap<>();
            activeServices.stream().filter(x -> x.details().icon() != null)
                    .forEach(x -> icons.put(x.getId(), x.details().icon().name()));
            Optional<SalonSettings> saved = Optional.ofNullable(settingsByShop.get(shopId));
            out.put(shopId, new Setup(e.getValue(), barbers, offered,
                    saved.map(SalonSettings::getMinLeadMin).orElse(SalonSettings.DEFAULT_MIN_LEAD_MIN),
                    saved.map(SalonSettings::getMaxDaysAhead).orElse(SalonSettings.DEFAULT_MAX_DAYS_AHEAD),
                    stillOn(offersByShop.getOrDefault(shopId, List.of()), offered), icons, pageByShop.get(shopId)));
        }
        return out;
    }
}
