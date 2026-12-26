package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.salon.api.SalonPageViews.Decided;
import in.apnidukan.salon.api.WorkPhotoViews.PhotoDecision;
import in.apnidukan.salon.api.WorkPhotoViews.PhotoReportView;
import in.apnidukan.salon.api.WorkPhotoViews.TeamPhoto;
import in.apnidukan.salon.api.WorkPhotoViews.TeamPhotos;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardCheck.WhyLocked;
import in.apnidukan.salon.domain.CardCheck.WhyPerson;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PageCheck;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.domain.SalonServiceItem;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonPageStore.Decision;
import in.apnidukan.salon.repo.SalonServiceItemRepository;
import in.apnidukan.salon.repo.WorkPhotoStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Photo;
import in.apnidukan.salon.repo.WorkPhotoStore.Report;
import in.apnidukan.salon.repo.WorkPhotoStore.State;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Work photos our team must look at (403 SUPPORT_ONLY for others): those customers told us of and those the check left to a person,
 * in one list, the most urgent first. A decision settles both at once, is kept with who and when (salon_page_decisions), and the
 * owner is told what became of his photo, never by whom.
 */
@Service
public class WorkPhotoDesk {

    static final int LISTED = 50;
    static final Duration UNDO_FOR = Duration.ofDays(30);
    /** Read and sorted before the first {@link #LISTED} are taken, so nothing urgent is behind older ones. */
    private static final int READ = 1_000;
    static final String PHOTO = "PHOTO";

    private final SalonPageDesk desk;
    private final UserDirectory users;
    private final ShopDirectory shops;
    private final ShopMemberships memberships;
    private final AppointmentStore appointments;
    private final WorkPhotoStore photos;
    private final PageCheckStore checks;
    private final SalonPageStore pages;
    private final SalonServiceItemRepository services;
    private final CardVerdicts cards;
    private final CardCheckBudget budget;
    private final SalonOwnCardStore owners;
    private final FileRefs files;
    private final Notifications notifications;
    private final Clock clock;

    WorkPhotoDesk(SalonPageDesk desk, UserDirectory users, ShopDirectory shops, ShopMemberships memberships, AppointmentStore appointments,
                  WorkPhotoStore photos, PageCheckStore checks, SalonPageStore pages, SalonServiceItemRepository services, CardVerdicts cards,
                  CardCheckBudget budget, SalonOwnCardStore owners, FileRefs files, Notifications notifications, Clock clock) {
        this.desk = desk;
        this.users = users;
        this.shops = shops;
        this.memberships = memberships;
        this.appointments = appointments;
        this.photos = photos;
        this.checks = checks;
        this.pages = pages;
        this.services = services;
        this.cards = cards;
        this.budget = budget;
        this.owners = owners;
        this.files = files;
        this.notifications = notifications;
        this.clock = clock;
    }

    /** What nobody decided on yet, the soonest due first. */
    public TeamPhotos waiting(UUID adminId, int page) {
        desk.requireSupport(adminId);
        int skip = SalonPageDesk.skip(page);
        List<Photo> all = photos.forTeam(READ);
        List<UUID> ids = all.stream().map(Photo::id).toList();
        Map<UUID, List<Report>> told = photos.open(ids).stream().collect(Collectors.groupingBy(Report::photoId));
        Map<UUID, PageCheck> asked = checks.findAll(all.stream().map(Photo::checkId).toList()).stream()
                .collect(Collectors.toMap(PageCheck::id, Function.identity()));
        Function<Photo, List<Report>> of = p -> told.getOrDefault(p.id(), List.of());
        // Sorted before anything else of them is read: links, names and people for one page only
        return new TeamPhotos(views(all.stream().sorted(Comparator.comparing((Photo p) -> due(of.apply(p), asked.get(p.checkId())))
                .thenComparing(p -> since(of.apply(p), asked.get(p.checkId()))).thenComparing(Photo::id)).skip(skip).limit(LISTED).toList()));
    }

    /** By when our team decides on it; null when nothing waits. */
    private static Instant due(List<Report> told, PageCheck check) {
        return Stream.concat(told.stream().map(r -> r.at().plus(r.reason().within())), askedAt(check).map(t ->
                t.plus(PhotoReport.OTHER.within()))).min(Comparator.naturalOrder()).orElse(null);
    }

    private static Instant since(List<Report> told, PageCheck check) {
        return Stream.concat(told.stream().map(Report::at), askedAt(check)).min(Comparator.naturalOrder()).orElse(null);
    }

    /** When its check left it to a person, while it does. */
    private static Stream<Instant> askedAt(PageCheck check) {
        return check != null && check.state() == CardCheck.State.PERSON ? Stream.of(check.personSince()) : Stream.empty();
    }

    /** What our team took or kept off in the last 30 days, the latest first: BACK undoes it. */
    public TeamPhotos takenOff(UUID adminId, int page) {
        desk.requireSupport(adminId);
        return new TeamPhotos(views(photos.takenOff(now().minus(UNDO_FOR), SalonPageDesk.skip(page), LISTED)));
    }

    /** One salon's photos, whatever their state, for its page on the admin website. */
    public TeamPhotos ofSalon(UUID adminId, UUID shopId) {
        desk.requireSupport(adminId);
        return new TeamPhotos(views(photos.of(shopId)));
    }

    /** What was decided about this salon's page, photos, words, numbers and women staff, the latest first. */
    public List<Decided> decisions(UUID adminId, UUID shopId, int page) {
        desk.requireSupport(adminId);
        return desk.decided(pages.decisions(shopId, SalonPageDesk.skip(page), LISTED));
    }

    /** A covered one, on a tap of its own (in the security log). */
    public TeamPhoto show(UUID adminId, UUID id) {
        desk.requireSupport(adminId);
        Photo p = photos.find(id).filter(x -> !x.removed()).orElseThrow(WorkPhotos::noPhoto);
        TeamPhoto v = view(p);
        return new TeamPhoto(v.id(), v.shopId(), v.salonName(), v.shopCode(), v.serviceName(), files.links(List.of(p.fileId())).get(p.fileId()),
                false, v.state(), v.check(), v.refusal(), v.reports(), v.reply(), v.repliedAt(), v.since(), v.dueBy());
    }

    /**
     * 404 PHOTO_NOT_FOUND; 409 PHOTO_OVER: somebody else decided, or there was nothing to decide. BACK also undoes a take-off of the last
     * 30 days.
     */
    @Transactional
    public TeamPhotos decide(UUID adminId, UUID id, PhotoDecision what, CardRefusal why) {
        desk.requireSupport(adminId);
        if (what == PhotoDecision.OFF && (why == null || !why.ofWorkPhoto())) {
            throw SalonCalendar.invalid("reason", "choose why, one for a photo");
        }
        Photo p = held(id);
        Instant now = now();
        PageCheck check = checks.find(p.checkId()).orElse(null);
        boolean asked = check != null && check.state() == CardCheck.State.PERSON;
        boolean told = !photos.open(List.of(id)).isEmpty();
        boolean undo = what == PhotoDecision.BACK && p.state() == State.REFUSED && check != null && check.state() == CardCheck.State.REFUSED
                && check.decidedAt() != null && check.decidedAt().isAfter(now.minus(UNDO_FOR))
                && !files.links(List.of(p.fileId())).isEmpty();   // never one that is locked away
        if (!asked && !told && !undo) {
            throw over();
        }
        boolean shown = p.state() == State.ON;
        switch (what) {
            case BACK, FALSE_REPORT -> {
                photos.fine(id);
                photos.decide(id, what == PhotoDecision.BACK ? "FINE" : "FALSE", now);
                checks.putBack(p.checkId(), adminId, now);
                if (!shown) {
                    photos.on(id);
                }
                // One that only waited for its first check was never away
                if (!shown && (p.state() != State.CHECKING || check != null && check.reason() != null)) {
                    tell(p, "SALON_WORK_PHOTO_BACK", "Your photo is back on your page", "We looked, and it's fine.", now);
                }
            }
            case OFF, CANT_TELL -> {
                boolean off = what == PhotoDecision.OFF;
                CardRefusal reason = off ? why : CardRefusal.UNSURE;
                photos.decide(id, off ? "RIGHT" : "FINE", now);
                checks.takenOff(p.checkId(), adminId, reason, off && reason.counts(), now);
                photos.refused(id, reason);
                tell(p, PageVerdicts.PHOTO_REFUSED, "We couldn't use a photo", "See why, or choose another one.", now);
            }
        }
        pages.decided(p.shopId(), new Decision(PHOTO, id, what.name(), adminId, what == PhotoDecision.OFF ? why.name() : null, now));
        return waiting(adminId, 1);
    }

    /** Nobody may see it any more, by the written procedure: off, locked away, and the super admins are told. */
    @Transactional
    public TeamPhotos lock(UUID adminId, UUID id) {
        desk.requireSupport(adminId);
        Photo p = held(id);
        Instant now = now();
        photos.decide(id, "RIGHT", now);
        checks.takenOff(p.checkId(), adminId, CardRefusal.OTHER, true, now);
        photos.refused(id, CardRefusal.OTHER);
        cards.lock(p.fileId(), p.shopId(), p.ownerId(), WhyLocked.TEAM, adminId);
        pages.decided(p.shopId(), new Decision(PHOTO, id, "LOCKED", adminId, null, now));
        budget.lockedEmail(WhyLocked.TEAM, p.fileId());
        return waiting(adminId, 1);
    }

    /** The salon and its owner first, as every change of the salon's page, then the photo. */
    private Photo held(UUID id) {
        Photo p = photos.find(id).filter(x -> !x.removed()).orElseThrow(WorkPhotos::noPhoto);
        appointments.lockSalonCalendar(p.shopId());
        memberships.lockOwner(p.shopId(), p.ownerId());
        return photos.lock(id).filter(x -> !x.removed()).orElseThrow(WorkPhotos::noPhoto);
    }

    private static ApiException over() {
        return new ApiException(HttpStatus.CONFLICT, "PHOTO_OVER", "Someone else decided this.");
    }

    private void tell(Photo p, String type, String title, String body, Instant now) {
        owners.ownerOf(p.shopId()).ifPresent(owner -> notifications.queue(new Notice(owner, type, p.id(), now, title, body, PageVerdicts.PAGE,
                Map.of()).in(type, Map.of())));
    }

    // ---------- what our team sees ----------

    private TeamPhoto view(Photo p) {
        return views(List.of(p)).stream().findFirst().orElseThrow(WorkPhotos::noPhoto);
    }

    private List<TeamPhoto> views(List<Photo> list) {
        if (list.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = list.stream().map(Photo::id).toList();
        Map<UUID, List<Report>> told = photos.open(ids).stream().collect(Collectors.groupingBy(Report::photoId));
        Map<UUID, Person> people = told.isEmpty() ? Map.of() : users.find(told.values().stream().flatMap(List::stream).map(Report::userId)
                .distinct().toList());
        Map<UUID, ShopCard> salons = shops.findAll(list.stream().map(Photo::shopId).distinct().toList());
        Map<UUID, Long> codes = photos.shopCodes(salons.keySet());
        Map<UUID, String> names = services.findAllById(list.stream().map(Photo::serviceId).distinct().toList()).stream()
                .collect(Collectors.toMap(SalonServiceItem::getId, s -> s.details().name()));
        Map<UUID, PageCheck> asked = checks.findAll(list.stream().map(Photo::checkId).toList()).stream()
                .collect(Collectors.toMap(PageCheck::id, Function.identity()));
        Map<UUID, String> urls = files.links(list.stream().map(Photo::fileId).toList());
        List<TeamPhoto> out = new ArrayList<>();
        for (Photo p : list) {
            ShopCard salon = salons.get(p.shopId());
            if (salon == null) {
                continue;
            }
            List<Report> of = told.getOrDefault(p.id(), List.of());
            PageCheck check = asked.get(p.checkId());
            boolean person = check != null && check.state() == CardCheck.State.PERSON;
            boolean covered = covered(of, check);
            out.add(new TeamPhoto(p.id(), p.shopId(), salon.name(), codes.getOrDefault(p.shopId(), 0L), names.get(p.serviceId()),
                    covered ? null : urls.get(p.fileId()), covered, p.state(), person ? check.whyPerson() : null,
                    p.reason() != null ? p.reason() : person ? check.reason() : null, of.stream().map(r -> new PhotoReportView(r.userId(),
                    people.containsKey(r.userId()) ? people.get(r.userId()).name() : null, r.reason(), r.at(), r.hid(), r.falseBefore()))
                    .toList(), p.reply(), p.repliedAt(), since(of, check), due(of, check)));
        }
        return out;
    }

    /** Not to be met by surprise: said to be nude, found indecent or violent, or seen by nobody yet. */
    private static boolean covered(List<Report> told, PageCheck check) {
        return told.stream().anyMatch(r -> r.reason() == PhotoReport.NUDITY_OR_FAKE) || check != null && (check.reason() == CardRefusal.SEXUAL
                || check.reason() == CardRefusal.VIOLENT || check.whyPerson() == WhyPerson.NO_ANSWER && check.state() == CardCheck.State.PERSON);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
