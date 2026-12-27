package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.SalonPageViews.NewWords;
import in.apnidukan.salon.api.SalonPageViews.PageView;
import in.apnidukan.salon.api.SalonPageViews.SalonAsCustomer;
import in.apnidukan.salon.api.SalonPageViews.SetWomen;
import in.apnidukan.salon.api.SalonPageViews.ShownAsWoman;
import in.apnidukan.salon.api.SalonPageViews.WomenStaff;
import in.apnidukan.salon.domain.GoodToKnow;
import in.apnidukan.salon.domain.PublicPage;
import in.apnidukan.salon.domain.SalonServiceItem;
import in.apnidukan.salon.domain.SalonStaff;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonPageStore.Row;
import in.apnidukan.salon.repo.SalonServiceItemRepository;
import in.apnidukan.salon.repo.SalonStaffRepository;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * "Your salon's page" for its owner (403 OWNER_ONLY): what the salon stands for, what it is known for, what is good to know, who of
 * the staff is a woman, and what is near its door. All of it optional, in every plan, from sign-up on, and it never moves a salon in
 * the list. Customers get it with the salon's setup (SalonSetups), whose version every change here moves.
 *
 * <p>Each save holds the salon's calendar lock, as a change of its services and staff does, then its owner: two phones are one after
 * the other, the second with an old version (409 PAGE_CHANGED), and a service or a person switched off at the same moment is either
 * refused here or leaves the page after.
 */
@Service
public class SalonPages {

    static final int WORDS_MAX = 80;
    static final int LANDMARK_MAX = 60;

    private final SalonAccess access;
    private final ShopMemberships memberships;
    private final AppointmentStore appointments;
    private final SalonPageStore pages;
    private final WorkPhotoStore photos;
    private final PageChecks checks;
    private final PageCheckStore checkStore;
    private final SalonServiceItemRepository services;
    private final SalonStaffRepository staff;
    private final ShopDirectory shops;
    private final BookingService bookings;
    private final SalonNotices notices;
    private final Clock clock;

    public SalonPages(SalonAccess access, ShopMemberships memberships, AppointmentStore appointments, SalonPageStore pages,
                      WorkPhotoStore photos, PageChecks checks, PageCheckStore checkStore, SalonServiceItemRepository services, SalonStaffRepository staff,
                      ShopDirectory shops, BookingService bookings, SalonNotices notices, Clock clock) {
        this.access = access;
        this.memberships = memberships;
        this.appointments = appointments;
        this.pages = pages;
        this.photos = photos;
        this.checks = checks;
        this.checkStore = checkStore;
        this.services = services;
        this.staff = staff;
        this.shops = shops;
        this.bookings = bookings;
        this.notices = notices;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public PageView mine(UUID userId) {
        return view(access.owner(userId).shopId());
    }

    /**
     * What it stands for. A ready line is there at once; his own words once they were checked, and what customers see goes on until
     * then. The same words again start nothing. 400 PAGE_TEXT_REFUSED; 409 CARD_REFUSED and the others of PageChecks.
     */
    @Transactional
    public PageView says(UUID userId, long version, String readyLine, String ownWords) {
        UUID shopId = access.owner(userId).shopId();
        String words = PageText.clean("ownWords", WORDS_MAX, false, ownWords);
        if (readyLine != null && words != null) {
            throw SalonCalendar.invalid("ownWords", "send a ready line or your own words, not both");
        }
        Row row = hold(shopId, userId);
        if (words != null && words.equals(row.nextWords()) && row.nextRefused() == null) {
            return view(shopId);   // a double tap: they are being checked
        }
        requireVersion(row, version);
        Instant now = now();
        if (words != null && !words.equals(row.ownWords())) {
            checks.requireNotRefused(shopId, words, now);
            checks.requireAllowed(shopId, userId, 1, now);
            drop(row);
            pages.begin(shopId, userId, now);
            pages.wordsWait(shopId, words, checks.start(shopId, userId, null, words, null, now), userId, now);
        } else if (!Objects.equals(readyLine, row.readyLine()) || !Objects.equals(words, row.ownWords()) || row.nextWords() != null) {
            drop(row);
            pages.begin(shopId, userId, now);
            pages.says(shopId, readyLine, words, userId, now);
        }
        return view(shopId);
    }

    /** What waited for a check is asked no more. */
    private void drop(Row row) {
        if (row.nextCheck() != null) {
            checkStore.drop(row.nextCheck());
        }
    }

    /** Up to three of the salon's own active services; one switched off later leaves by itself. */
    @Transactional
    public PageView knownFor(UUID userId, long version, List<UUID> serviceIds) {
        UUID shopId = access.owner(userId).shopId();
        Row row = hold(shopId, userId);
        requireVersion(row, version);
        if (new HashSet<>(serviceIds).size() < serviceIds.size()) {
            throw SalonCalendar.invalid("serviceIds", "has a service twice");
        }
        Set<UUID> offered = services.findAllById(serviceIds).stream().filter(s -> s.getShopId().equals(shopId) && s.isActive())
                .map(SalonServiceItem::getId).collect(Collectors.toSet());
        serviceIds.stream().filter(id -> !offered.contains(id)).findFirst().ifPresent(id -> {
            throw SalonCalendar.invalid("serviceIds", "has a service that doesn't exist in this salon or is switched off: " + id);
        });
        if (!serviceIds.equals(row.knownFor())) {
            Instant now = now();
            pages.begin(shopId, userId, now);
            pages.knownFor(shopId, serviceIds, userId, now);
        }
        return view(shopId);
    }

    /**
     * The ticks, and who of the staff is a woman, in one save. 400 on womenStaff.saidYes when somebody new is ticked without her yes; 409
     * WOMEN_STAFF_HIDDEN while our team looks at a complaint, WOMEN_STAFF_STOPPED once we took it off.
     */
    @Transactional
    public PageView goodToKnow(UUID userId, long version, List<GoodToKnow> ticks, SetWomen women) {
        UUID shopId = access.owner(userId).shopId();
        Row row = hold(shopId, userId);
        requireVersion(row, version);
        Set<GoodToKnow> wanted = Set.copyOf(new HashSet<>(ticks));
        List<GoodToKnow> fitting = GoodToKnow.ticksFor(kind(shopId));
        // One ticked before the salon became another kind may stay: nobody sees it
        wanted.stream().filter(t -> !fitting.contains(t) && !row.ticks().contains(t)).findFirst().ifPresent(t -> {
            throw SalonCalendar.invalid("goodToKnow", "has one that isn't for this salon: " + t);
        });
        Instant now = now();
        pages.begin(shopId, userId, now);
        if (women != null) {
            women(row, women, userId, now);
        }
        if (!wanted.equals(row.ticks())) {
            pages.ticks(shopId, wanted, userId, now);
        }
        return view(shopId);
    }

    private void women(Row row, SetWomen in, UUID userId, Instant now) {
        Set<UUID> wanted = Set.copyOf(new HashSet<>(in.staffIds()));
        if (wanted.equals(Set.copyOf(row.women()))) {
            return;
        }
        if (row.womenHiddenAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "WOMEN_STAFF_HIDDEN",
                    "This is hidden while our team looks at it. You can change it after that.");
        }
        if (row.womenStopped()) {
            throw new ApiException(HttpStatus.CONFLICT, "WOMEN_STAFF_STOPPED", "Our team took this off. Please write to us.");
        }
        Set<UUID> here = staff.findByShopIdOrderByCreatedAtAscIdAsc(row.shopId()).stream()
                .filter(s -> s.isActive() && !s.isRemoved()).map(SalonStaff::getId).collect(Collectors.toSet());
        wanted.stream().filter(id -> !here.contains(id)).findFirst().ifPresent(id -> {
            throw SalonCalendar.invalid("womenStaff.staffIds", "has somebody who isn't in this salon or is switched off: " + id);
        });
        if (!Boolean.TRUE.equals(in.saidYes()) && !row.women().containsAll(wanted)) {
            throw SalonCalendar.invalid("womenStaff.saidYes", "each of them must have said yes to customers seeing it");
        }
        pages.women(row.shopId(), wanted, userId, now);
        // Each new one is told, once for this tick: an owner who didn't ask her is found out
        ShopDirectory.ShopCard salon = shops.find(row.shopId()).orElseThrow();
        staff.findAllById(wanted.stream().filter(id -> !row.women().contains(id)).toList()).stream()
                .filter(s -> s.getUserId() != null && !s.getUserId().equals(userId))
                .forEach(s -> notices.shownAsWoman(salon, s.getId(), s.getUserId(), now));
    }

    /** Whether customers may see "Woman" under this person's own name; for somebody who works in no salon as one of the staff: no. */
    @Transactional(readOnly = true)
    public ShownAsWoman shownAsWoman(UUID userId) {
        return staff.findByUserId(userId).map(s -> new ShownAsWoman(pages.ticked(s.getShopId(), s.getId()),
                shops.find(s.getShopId()).map(ShopDirectory.ShopCard::name).orElse(null))).orElseGet(() -> new ShownAsWoman(false, null));
    }

    /** "Take it off", by herself: at once, also while our team looks at a complaint. The owner can only tick her again with her yes. */
    @Transactional
    public ShownAsWoman notAWoman(UUID userId) {
        pages.salonOf(userId).ifPresent(shopId -> {
            appointments.lockSalonCalendar(shopId);
            staff.findByUserId(userId).filter(s -> s.getShopId().equals(shopId)).ifPresent(s -> pages.notAWoman(shopId, s.getId()));
        });
        return shownAsWoman(userId);
    }

    @Transactional
    public PageView landmark(UUID userId, long version, String typed) {
        UUID shopId = access.owner(userId).shopId();
        String landmark = PageText.clean("landmark", LANDMARK_MAX, true, typed);
        Row row = hold(shopId, userId);
        requireVersion(row, version);
        if (!Objects.equals(landmark, row.landmark())) {
            if (landmark != null && pages.landmarkWasOff(shopId, landmark)) {
                throw new ApiException(HttpStatus.CONFLICT, "LANDMARK_TAKEN_OFF", "Our team took these words off. Write what is near your "
                        + "door.");
            }
            Instant now = now();
            pages.begin(shopId, userId, now);
            pages.landmark(shopId, landmark, userId, now);
        }
        return view(shopId);
    }

    /** His answer while "women staff" is hidden; written again, the new words count. 409 NOTHING_HIDDEN. */
    @Transactional
    public PageView replyAboutWomen(UUID userId, String words) {
        UUID shopId = access.owner(userId).shopId();
        hold(shopId, userId);
        if (!pages.womenReply(shopId, words.strip(), now())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOTHING_HIDDEN", "This isn't hidden any more.");
        }
        return view(shopId);
    }

    /**
     * "See it as a customer". Before the salon's first approval with the words and photos that still wait for their check: nobody else can see it, and he
     * wants to know how it will look.
     */
    public SalonAsCustomer asCustomer(UUID userId) {
        UUID shopId = access.owner(userId).shopId();
        PublicPage page = pages.shown(List.of(shopId)).get(shopId);
        if (!shops.needsEditCode(shopId)) {
            Row row = pages.of(shopId);
            page = row.nextWords() == null || row.nextRefused() != null ? page : page.withOwnWords(row.nextWords());
            page = page.withPhotos(photos.of(shopId).stream().filter(p -> p.state() == WorkPhotoStore.State.ON
                    || p.state() == WorkPhotoStore.State.CHECKING).map(p -> new PublicPage.Photo(p.id(), p.fileId(), p.serviceId())).toList());
        }
        return bookings.asCustomer(userId, shopId, page);
    }

    // ---------- shared ----------

    private Row hold(UUID shopId, UUID userId) {
        appointments.lockSalonCalendar(shopId);   // first, as everybody who changes the salon's services or staff
        if (!memberships.lockOwner(shopId, userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can do this.");
        }
        return pages.of(shopId);
    }

    private static void requireVersion(Row row, long version) {
        if (row.version() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "PAGE_CHANGED", "This changed meanwhile. Look at it again, then save.");
        }
    }

    private SalonCategory kind(UUID shopId) {
        return shops.find(shopId).map(ShopDirectory.ShopCard::category).orElse(null);
    }

    private PageView view(UUID shopId) {
        Row r = pages.of(shopId);
        SalonCategory kind = kind(shopId);
        Set<UUID> active = services.findAllById(r.knownFor()).stream().filter(SalonServiceItem::isActive).map(SalonServiceItem::getId)
                .collect(Collectors.toSet());
        NewWords words = r.nextWords() == null ? null : new NewWords(r.nextWords(), r.nextRefused() == null ? NewWords.State.CHECKING
                : NewWords.State.REFUSED, r.nextRefused(), r.nextRefused() == null && !shops.needsEditCode(shopId));
        return new PageView(r.version(), r.readyLine(), r.ownWords(), words, r.knownFor().stream().filter(active::contains).toList(),
                r.ticks().stream().filter(t -> t.fits(kind)).sorted().toList(), GoodToKnow.ticksFor(kind), women(r), r.landmark());
    }

    private WomenStaff women(Row r) {
        String off = r.womenOff() == null ? null : staff.findById(r.womenOff()).map(SalonStaff::getName).orElse(null);
        return new WomenStaff(state(r), r.women(), off, r.womenReply(), r.womenRepliedAt());
    }

    static WomenStaff.State state(Row r) {
        return r.womenStopped() ? WomenStaff.State.STOPPED : r.womenHiddenAt() != null ? WomenStaff.State.HIDDEN
                : r.women().isEmpty() ? WomenStaff.State.OFF : WomenStaff.State.ON;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
