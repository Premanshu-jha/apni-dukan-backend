package in.apnidukan.salon.service;

import in.apnidukan.common.context.OnlineBookings;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.ShownPhotos;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.files.FileRefs.Away;
import in.apnidukan.common.privacy.Retention;
import in.apnidukan.salon.api.PublicNumberViews.Bookings;
import in.apnidukan.salon.api.PublicNumberViews.TeamNumber;
import in.apnidukan.salon.api.PublicNumberViews.WaitingNumber;
import in.apnidukan.salon.api.SalonPageViews.FoundSalon;
import in.apnidukan.salon.api.SalonPageViews.NewWords;
import in.apnidukan.salon.api.SalonPageViews.ShopPhoto;
import in.apnidukan.salon.api.SalonPageViews.TeamPage;
import in.apnidukan.salon.domain.CardCheck.LockedKind;
import in.apnidukan.salon.domain.CardCheck.WhyLocked;
import in.apnidukan.salon.domain.SalonServiceItem;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PublicNumberStore;
import in.apnidukan.salon.repo.PublicNumberStore.Answer;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonPageStore.Decision;
import in.apnidukan.salon.repo.SalonPageStore.Row;
import in.apnidukan.salon.repo.SalonServiceItemRepository;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * One salon for "Salon checks" (403 SUPPORT_ONLY): found by its number, what its page says, and its number for customers taken off when
 * its owner wrote to us that he wants none.
 */
@Service
public class SalonChecksDesk {

    private final SalonPageDesk desk;
    private final ShopDirectory shops;
    private final ShopMemberships memberships;
    private final AppointmentStore appointments;
    private final SalonPageStore pages;
    private final PublicNumberStore numbers;
    private final PublicNumberRule rule;
    private final SalonOwnCardStore owners;
    private final SalonServiceItemRepository services;
    private final WorkPhotoStore codes;
    private final ShownPhotos shopPhotos;
    private final CardVerdicts locks;
    private final CardCheckBudget emails;
    private final FileRefs files;
    private final OnlineBookings bookings;
    private final Clock clock;

    SalonChecksDesk(SalonPageDesk desk, ShopDirectory shops, ShopMemberships memberships, AppointmentStore appointments, SalonPageStore pages,
                    PublicNumberStore numbers, PublicNumberRule rule, SalonOwnCardStore owners, SalonServiceItemRepository services, WorkPhotoStore codes,
                    ShownPhotos shopPhotos, CardVerdicts locks, CardCheckBudget emails, FileRefs files, OnlineBookings bookings,
                    Clock clock) {
        this.bookings = bookings;
        this.locks = locks;
        this.emails = emails;
        this.desk = desk;
        this.shops = shops;
        this.memberships = memberships;
        this.appointments = appointments;
        this.pages = pages;
        this.numbers = numbers;
        this.rule = rule;
        this.owners = owners;
        this.services = services;
        this.codes = codes;
        this.shopPhotos = shopPhotos;
        this.files = files;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public FoundSalon byCode(UUID adminId, String typed) {
        desk.requireSupport(adminId);
        String code = typed.strip();
        if (!code.matches("[0-9]{1,12}")) {
            throw SalonCalendar.invalid("code", "digits only");
        }
        ShopCard s = shops.findByCode(Long.parseLong(code)).filter(x -> "SALON".equals(x.type())).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon."));
        return new FoundSalon(s.id(), s.name(), Long.parseLong(code), s.area(), s.city(), s.status());
    }

    @Transactional(readOnly = true)
    public TeamPage page(UUID adminId, UUID shopId) {
        desk.requireSupport(adminId);
        return view(desk.salon(shopId));
    }

    /**
     * No number shows from now on, in the app, on bookings and on the web page (which may keep a copy for a minute), and new online bookings
     * stop, as for every salon without one. Bookings already made stay. He can choose one again any time. 409 NUMBER_CHANGED when it isn't
     * the one our team saw: he chose another meanwhile, or somebody did this already.
     */
    @Transactional
    public TeamPage takeNumberOff(UUID adminId, UUID shopId, String number, String note) {
        desk.requireMayDecide(adminId, shopId);
        ShopCard salon = desk.salon(shopId);
        // Held as when he answers himself, so his new answer and this are one after the other
        UUID owner = owners.ownerOf(shopId).filter(o -> memberships.lockOwner(shopId, o)).orElseThrow(SalonChecksDesk::changed);
        Answer a = numbers.of(shopId).filter(x -> x.ownerId().equals(owner)).orElse(null);
        String his = a != null && a.settled() ? rule.number(a) : rule.shown(shopId);
        if (!number.strip().equals(his) && (a == null || !number.strip().equals(a.next()))) {
            throw changed();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        numbers.takeBack(shopId, owner, now);
        pages.decided(shopId, new Decision("NUMBER", null, "TAKEN_BACK", adminId, note.strip(), now));
        desk.tellOwner(shopId, "SALON_NUMBER_OFF", "Your number is off your salon's page", rule.missing(shopId)
                ? "As you asked us. New online bookings have stopped; bookings already made stay. Choose a number and they start again."
                : "As you asked us. You can choose a number again any time.", rule.missing(shopId) ? "SALON_NUMBER_OFF" : "SALON_NUMBER_OFF_ONLY",
                "/setup/number");
        return view(salon);
    }

    /** Off his page, and the same words can't come back. He is told. 409 LANDMARK_CHANGED: it says something else now. */
    @Transactional
    public TeamPage takeLandmarkOff(UUID adminId, UUID shopId, String landmark, String note) {
        desk.requireMayDecide(adminId, shopId);
        ShopCard salon = desk.salon(shopId);
        appointments.lockSalonCalendar(shopId);   // as his own save
        if (!pages.landmarkOff(shopId, landmark.strip())) {
            throw new ApiException(HttpStatus.CONFLICT, "LANDMARK_CHANGED", "Someone else did this, or the owner wrote something else.");
        }
        pages.decided(shopId, new Decision("LANDMARK", null, "TAKEN_OFF", adminId, note.strip(),
                clock.instant().truncatedTo(ChronoUnit.MICROS)));
        desk.tellOwner(shopId, "SALON_LANDMARK_OFF", "We took \"How to find us\" off your page", "Write only what is near your door.",
                "SALON_LANDMARK_OFF", PageVerdicts.PAGE);
        return view(salon);
    }

    @Transactional(readOnly = true)
    public List<ShopPhoto> shopPhotos(UUID adminId, UUID shopId) {
        desk.requireSupport(adminId);
        desk.salon(shopId);
        return photosNow(shopId);
    }

    /** At once: until now only a re-check that waited, or suspending the salon, could take one of these away. The owner is told, never by whom. */
    @Transactional
    public List<ShopPhoto> takeShopPhotoOff(UUID adminId, UUID shopId, UUID photoId, ShownPhotos.Why why, String note) {
        desk.requireMayDecide(adminId, shopId);
        desk.salon(shopId);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (!shopPhotos.takeOff(shopId, photoId, why, adminId, note.strip(), now)) {
            throw new ApiException(HttpStatus.CONFLICT, "PHOTO_OVER", "Customers don't see this photo any more.");
        }
        files.keepAway(photoId, now.plus(Retention.EVIDENCE));
        pages.decided(shopId, new Decision("SHOP_PHOTO", photoId, "OFF", adminId, why.name() + ": " + note.strip(), now));
        boolean open = bookings.open(shopId);   // one that is paused, not live, unpaid or without a number isn't told it stays open
        desk.tellOwner(shopId, "SALON_PHOTO_TAKEN_OFF", "We took a photo of your salon down", "Take another one, and we look at it soon."
                + (open ? " Your salon stays open for bookings." : ""), open ? "SALON_PHOTO_TAKEN_OFF" : "SALON_PHOTO_TAKEN_OFF_ONLY",
                "/setup/photos");
        return photosNow(shopId);
    }

    /** Nobody may see it any more, by the written procedure: also one that waits for us or that we took off. The owner isn't told why. */
    @Transactional
    public List<ShopPhoto> lockShopPhoto(UUID adminId, UUID shopId, UUID photoId, String note) {
        desk.requireMayDecide(adminId, shopId);
        desk.salon(shopId);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Away away = files.away(List.of(photoId)).get(photoId);
        boolean wasUp = away != null || shopPhotos.of(shopId).stream().anyMatch(p -> p.fileId().equals(photoId));
        if (away != null && away.lockedAway() || !shopPhotos.lockedAway(shopId, photoId, adminId, note.strip(), now)) {
            throw new ApiException(HttpStatus.CONFLICT, "PHOTO_OVER", "This photo isn't the salon's any more, or is locked already.");
        }
        UUID owner = owners.ownerOf(shopId).or(() -> files.find(photoId).map(FileRefs.FileRef::uploadedBy)).orElseThrow();
        locks.lock(LockedKind.SHOP, photoId, shopId, owner, WhyLocked.TEAM, adminId, wasUp ? now.plus(Retention.EVIDENCE) : null);
        pages.decided(shopId, new Decision("SHOP_PHOTO", photoId, "LOCKED", adminId, note.strip(), now));
        emails.lockedEmail(LockedKind.SHOP, WhyLocked.TEAM, photoId);
        return photosNow(shopId);
    }

    private List<ShopPhoto> photosNow(UUID shopId) {
        List<ShownPhotos.Shown> shown = shopPhotos.of(shopId);
        List<ShownPhotos.Shown> others = shopPhotos.notShown(shopId);
        List<UUID> all = Stream.concat(shown.stream(), others.stream()).map(ShownPhotos.Shown::fileId).distinct().toList();
        Map<UUID, Away> away = files.away(all);
        Map<UUID, String> urls = all.isEmpty() ? Map.of() : files.teamLinks(all, false);
        return Stream.concat(shown.stream().map(p -> view(p, true, away.get(p.fileId()), urls)), others.stream().map(p -> view(p, false,
                away.get(p.fileId()), urls))).toList();
    }

    private static ShopPhoto view(ShownPhotos.Shown p, boolean shown, Away away, Map<UUID, String> urls) {
        return new ShopPhoto(p.fileId(), p.front() ? "FRONT" : "INSIDE", away == null ? urls.get(p.fileId()) : null, shown,
                away != null && away.lockedAway(), away == null ? null : away.until());
    }

    private static ApiException changed() {
        return new ApiException(HttpStatus.CONFLICT, "NUMBER_CHANGED", "Someone else did this, or the owner chose another number.");
    }

    private TeamPage view(ShopCard salon) {
        UUID shopId = salon.id();
        Row r = pages.of(shopId);
        Map<UUID, String> names = services.findAllById(r.knownFor()).stream().filter(SalonServiceItem::isActive)
                .collect(Collectors.toMap(SalonServiceItem::getId, s -> s.details().name()));
        NewWords words = r.nextWords() == null ? null : new NewWords(r.nextWords(), r.nextRefused() == null ? NewWords.State.CHECKING
                : NewWords.State.REFUSED, r.nextRefused(), r.nextRefused() == null && !shops.needsEditCode(shopId));
        return new TeamPage(shopId, salon.name(), codes.shopCodes(List.of(shopId)).getOrDefault(shopId, 0L), salon.status(), number(shopId),
                r.readyLine(), r.ownWords(), words, r.knownFor().stream().map(names::get).filter(java.util.Objects::nonNull).toList(),
                r.ticks().stream().filter(t -> t.fits(salon.category())).sorted().toList(), SalonPages.state(r), r.landmark());
    }

    private TeamNumber number(UUID shopId) {
        PublicNumberRule.Shown shown = rule.of(shopId);
        Answer a = numbers.of(shopId).orElse(null);
        boolean stopped = !shown.chosen() && rule.missing(shopId);
        LocalDate on = shown.chosen() || stopped ? null : rule.stopsOn();
        return new TeamNumber(shown.number(), shown.chosen(), a != null && a.same(), a != null && a.landline(), a == null || a.next() == null
                ? null : new WaitingNumber(a.next(), a.nextLandline()), a != null && a.takenBack(), stopped ? Bookings.STOPPED
                : on != null ? Bookings.STOP_ON_A_DAY : Bookings.ON, on);
    }
}
