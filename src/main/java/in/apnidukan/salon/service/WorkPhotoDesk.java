package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.UserDirectory.Person;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.files.FileRefs.Away;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.privacy.Retention;
import in.apnidukan.salon.api.SalonPageViews.Decided;
import in.apnidukan.salon.api.WorkPhotoViews.DecidePhoto;
import in.apnidukan.salon.api.WorkPhotoViews.PhotoDecision;
import in.apnidukan.salon.api.WorkPhotoViews.PhotoReportView;
import in.apnidukan.salon.api.WorkPhotoViews.TeamPhoto;
import in.apnidukan.salon.api.WorkPhotoViews.TeamPhotos;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.CardCheck.LockedKind;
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
import in.apnidukan.salon.repo.WorkPhotoStore.How;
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
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Work photos our team must look at (403 SUPPORT_ONLY for others): those customers told us of and those the check left to a person,
 * in one list, the most urgent first. A decision settles both at once, is kept with who and when (salon_page_decisions), and the
 * owner is told what became of his photo, never by whom. One he took away while it was said to be nude, faked or of somebody under 18 is
 * here too, until we decided: a decision counts as for any other, and one that was fine is gone then.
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
    private final WorkPictures pictures;
    private final WorkPhotoReports reports;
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
                  WorkPhotoStore photos, WorkPictures pictures, WorkPhotoReports reports, PageCheckStore checks, SalonPageStore pages,
                  SalonServiceItemRepository services, CardVerdicts cards, CardCheckBudget budget, SalonOwnCardStore owners, FileRefs files, Notifications notifications, Clock clock) {
        this.desk = desk;
        this.users = users;
        this.shops = shops;
        this.memberships = memberships;
        this.appointments = appointments;
        this.photos = photos;
        this.pictures = pictures;
        this.reports = reports;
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
        return new TeamPhotos(views(adminId, all.stream().sorted(Comparator.comparing((Photo p) -> due(p, of.apply(p), asked.get(p.checkId())))
                .thenComparing(p -> since(p, of.apply(p), asked.get(p.checkId()))).thenComparing(Photo::id)).skip(skip).limit(LISTED).toList()));
    }

    /** By when our team decides on it; null when nothing waits. */
    private static Instant due(Photo p, List<Report> told, PageCheck check) {
        return Stream.concat(Stream.concat(told.stream().map(r -> r.at().plus(r.reason().within())), hiddenAt(p).map(t ->
                t.plus(p.hiddenFor().within()))), askedAt(check).map(t -> t.plus(PhotoReport.OTHER.within())))
                .min(Comparator.naturalOrder()).orElse(null);
    }

    private static Instant since(Photo p, List<Report> told, PageCheck check) {
        return Stream.concat(Stream.concat(told.stream().map(Report::at), hiddenAt(p)), askedAt(check)).min(Comparator.naturalOrder())
                .orElse(null);
    }

    /** While it is hidden; also when who told us has deleted their account. */
    private static Stream<Instant> hiddenAt(Photo p) {
        return p.state() == State.HIDDEN ? Stream.of(p.hiddenAt()) : Stream.empty();
    }

    /** When its check left it to a person, while it does. */
    private static Stream<Instant> askedAt(PageCheck check) {
        return check != null && check.state() == CardCheck.State.PERSON ? Stream.of(check.personSince()) : Stream.empty();
    }

    /** What our team took or kept off in the last 30 days, the latest first: BACK undoes it. */
    public TeamPhotos takenOff(UUID adminId, int page) {
        desk.requireSupport(adminId);
        return new TeamPhotos(views(adminId, photos.takenOff(now().minus(UNDO_FOR), SalonPageDesk.skip(page), LISTED)));
    }

    /** One salon's photos, whatever their state, for its page on the admin website. */
    public TeamPhotos ofSalon(UUID adminId, UUID shopId) {
        desk.requireSupport(adminId);
        return new TeamPhotos(views(adminId, photos.ofSalon(shopId)));
    }

    /** What was decided about this salon's page, photos, words, numbers and women staff, the latest first. */
    public List<Decided> decisions(UUID adminId, UUID shopId, int page) {
        desk.requireSupport(adminId);
        return desk.decided(pages.decisions(shopId, SalonPageDesk.skip(page), LISTED));
    }

    /**
     * A covered one, on a tap of its own (in the security log). 409 PHOTO_KEPT for one that is locked, or that we took off after it was up:
     * nobody sees that again, our team neither. What we took off by mistake is put back without looking (decide, BACK).
     */
    public TeamPhoto show(UUID adminId, UUID id) {
        desk.requireSupport(adminId);
        Photo p = photos.find(id).filter(x -> !x.removed()).orElseThrow(WorkPhotos::noPhoto);
        TeamPhoto v = view(adminId, p);
        if (v.locked() || v.keptUntil() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "PHOTO_KEPT", "Nobody can see this photo any more.");
        }
        return v.uncovered(files.teamLinks(List.of(p.fileId()), false).get(p.fileId()));
    }

    /**
     * 404 PHOTO_NOT_FOUND; 403 OWN_SHOP; 409 PHOTO_OVER: somebody else decided, or there was nothing to decide. BACK also undoes a take-off of
     * the last 30 days, and OFF takes down any photo that is on the page, whether or not anybody told us in the app.
     */
    @Transactional
    public TeamPhotos decide(UUID adminId, UUID id, DecidePhoto d) {
        desk.requireSupport(adminId);
        PhotoDecision what = d.decision();
        CardRefusal why = d.reason();
        if (what == PhotoDecision.OFF && (why == null || !why.ofWorkPhoto())) {
            throw SalonCalendar.invalid("reason", "choose why, one for a photo");
        }
        Photo p = held(adminId, id);
        if (d.version() != null && d.version() != p.version()) {
            throw over();   // his screen is from before somebody else's decision
        }
        Instant now = now();
        PageCheck check = checks.find(p.checkId()).orElse(null);
        boolean asked = check != null && check.state() == CardCheck.State.PERSON;
        List<Report> open = photos.open(List.of(id));
        boolean told = !open.isEmpty() || p.state() == State.HIDDEN;
        Away away = files.away(List.of(p.fileId())).get(p.fileId());
        boolean locked = away != null && away.lockedAway();
        boolean undo = what == PhotoDecision.BACK && p.state() == State.REFUSED && check != null && check.state() == CardCheck.State.REFUSED
                && check.decidedAt() != null && check.decidedAt().isAfter(now.minus(UNDO_FOR)) && files.storageKey(p.fileId()).isPresent();
        boolean down = what == PhotoDecision.OFF && p.state() == State.ON;
        boolean up = what == PhotoDecision.BACK || what == PhotoDecision.FALSE_REPORT;
        if (!asked && !told && !undo && !down || locked && up) {
            throw over();
        }
        boolean quiet = !up && Boolean.FALSE.equals(d.tellOwner());
        switch (what) {
            case BACK, FALSE_REPORT -> {
                if (what == PhotoDecision.FALSE_REPORT) {
                    photos.decideFalse(id, chosen(open, d.falseReportsOf()), now);
                }
                back(p, check, adminId, now);
            }
            case OFF, CANT_TELL -> {
                boolean off = what == PhotoDecision.OFF;
                CardRefusal reason = off ? why : CardRefusal.UNSURE;
                photos.decide(id, off ? "RIGHT" : "FINE", now);
                checks.takenOff(p.checkId(), adminId, reason, off && reason.counts(), now);
                pictures.takenOff(p, now);
                photos.refused(id, reason);
                if (!quiet) {
                    tellOff(p, off, now);
                }
            }
        }
        photos.decided(id, quiet);
        pages.decided(p.shopId(), new Decision(PHOTO, id, what.name(), adminId, what == PhotoDecision.OFF ? why.name() : null, now));
        return waiting(adminId, 1);
    }

    /** It is fine: on, or gone when its owner took it away meanwhile. He is told only when he knew that something was wrong. */
    private void back(Photo p, PageCheck check, UUID adminId, Instant now) {
        photos.fine(p.id());
        photos.decide(p.id(), "FINE", now);
        checks.putBack(p.checkId(), adminId, now);
        if (p.taken()) {
            pictures.fineAfterAll(p, now);
            return;
        }
        files.useAgain(p.fileId());
        if (p.state() == State.ON) {
            return;
        }
        photos.on(p.id());
        // One that only waited for its first check was never away
        if (!p.untold() && (p.state() != State.CHECKING || check != null && check.reason() != null)) {
            tell(p, "SALON_WORK_PHOTO_BACK", "Your photo is back on your page", "We looked, and it's fine.", now);
        }
    }

    /** @param counts false: we couldn't tell; of one that isn't on his page any more he hears nothing then */
    private void tellOff(Photo p, boolean counts, Instant now) {
        if (!p.taken()) {
            tell(p, PageVerdicts.PHOTO_REFUSED, "We couldn't use a photo", "See why, or choose another one.", now);
        } else if (counts) {
            tell(p, "SALON_WORK_PHOTO_GONE_BAD", "A photo you removed", "Our team looked at it. It isn't allowed on Clozest.", now);
        }
    }

    /** What he wasn't told when we decided: now. 409 NOTHING_TO_TELL. */
    @Transactional
    public TeamPhotos tellOwner(UUID adminId, UUID id) {
        desk.requireSupport(adminId);
        Photo p = held(adminId, id);
        if (!p.quiet()) {
            throw new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_TELL", "There is nothing to tell the salon about this photo now.");
        }
        Instant now = now();
        photos.toldNow(id);
        tellOff(p, p.reason() != CardRefusal.UNSURE, now);
        pages.decided(p.shopId(), new Decision(PHOTO, id, "OWNER_TOLD", adminId, null, now));
        return waiting(adminId, 1);
    }

    /** Longer ago than this somebody else would have acted on it, or the date is a mistake. */
    private static final Duration TOLD_AT_MOST = Duration.ofDays(7);

    /**
     * Somebody told us by email, phone or chat: kept with how and when, never who, and the time we have runs from then. Said to be nude, faked,
     * of somebody under 18 or of the person themselves, it is off the page at once. 409 PHOTO_OVER: it isn't on the page.
     *
     * @param at when they told us; null: now
     */
    @Transactional
    public TeamPhotos told(UUID adminId, UUID id, PhotoReport why, How how, Instant at, String note) {
        desk.requireSupport(adminId);
        if (how == How.APP) {
            throw SalonCalendar.invalid("how", "EMAIL, PHONE or CHAT");
        }
        Instant now = now();
        Instant when = at == null ? now : at.truncatedTo(ChronoUnit.MICROS);
        if (when.isAfter(now) || when.isBefore(now.minus(TOLD_AT_MOST))) {
            throw SalonCalendar.invalid("at", "must be within the last 7 days");
        }
        Photo p = held(adminId, id);
        if (p.state() != State.ON && p.state() != State.HIDDEN) {
            throw over();
        }
        boolean hid = reports.hideFor(p, why, now);
        if (photos.toldUs(p, why, how, hid, when, adminId, note == null || note.isBlank() ? null : note.strip(), now)) {
            pages.decided(p.shopId(), new Decision(PHOTO, id, "TOLD", adminId, how.name() + ": " + why.name(), now));
        }
        return waiting(adminId, 1);
    }

    private static List<UUID> chosen(List<Report> open, List<UUID> liars) {
        List<UUID> all = open.stream().map(Report::userId).filter(Objects::nonNull).toList();
        boolean said = liars != null && !liars.isEmpty();
        if (said ? !all.containsAll(liars) : all.size() > 1) {
            throw SalonCalendar.invalid("falseReportsOf", "say whose reports were false, of those who told us of this photo");
        }
        return said ? liars : all;
    }

    /**
     * Nobody may see it any more, by the written procedure: off, locked away, and the super admins are told; the owner isn't, until our team
     * tells him ({@link #tellOwner}). For every one our team can see, whatever its state. Again: nothing changes.
     */
    @Transactional
    public TeamPhotos lock(UUID adminId, UUID id) {
        desk.requireSupport(adminId);
        Photo p = held(adminId, id);
        Away away = files.away(List.of(p.fileId())).get(p.fileId());
        if (away != null && away.lockedAway()) {
            return waiting(adminId, 1);
        }
        Instant now = now();
        Instant keptUntil = pictures.wasUp(p) ? now.plus(Retention.EVIDENCE) : null;
        photos.decide(id, "RIGHT", now);
        checks.takenOff(p.checkId(), adminId, CardRefusal.OTHER, true, now);
        photos.refused(id, CardRefusal.OTHER);
        photos.decided(id, p.untold() || p.state() != State.REFUSED);
        cards.lock(LockedKind.WORK, p.fileId(), p.shopId(), p.ownerId(), WhyLocked.TEAM, adminId, keptUntil);
        pages.decided(p.shopId(), new Decision(PHOTO, id, "LOCKED", adminId, null, now));
        budget.lockedEmail(LockedKind.WORK, WhyLocked.TEAM, p.fileId());
        return waiting(adminId, 1);
    }

    /** The salon and its owner first, as every change of the salon's page, then the photo. 403 OWN_SHOP. */
    private Photo held(UUID adminId, UUID id) {
        Photo p = photos.find(id).filter(x -> !x.removed()).orElseThrow(WorkPhotos::noPhoto);
        OwnShop.refuse(memberships, adminId, p.shopId());
        appointments.lockSalonCalendar(p.shopId());
        memberships.lockOwner(p.shopId(), p.ownerId());
        return photos.lock(id).filter(x -> !x.removed()).orElseThrow(WorkPhotos::noPhoto);
    }

    private static ApiException over() {
        return new ApiException(HttpStatus.CONFLICT, "PHOTO_OVER", "Someone else decided this.");
    }

    private void tell(Photo p, String type, String title, String body, Instant now) {
        // Not whoever has the salon now, when he took his photos along
        owners.ownerOf(p.shopId()).filter(p.ownerId()::equals).ifPresent(owner -> notifications.queue(new Notice(owner, type, p.id(), now, title, body, PageVerdicts.PAGE,
                Map.of()).in(type, Map.of())));
    }

    // ---------- what our team sees ----------

    private TeamPhoto view(UUID adminId, Photo p) {
        return views(adminId, List.of(p)).stream().findFirst().orElseThrow(WorkPhotos::noPhoto);
    }

    private List<TeamPhoto> views(UUID adminId, List<Photo> list) {
        if (list.isEmpty()) {
            return List.of();
        }
        // We never tell a salon who told us, so neither one of our team who belongs to it
        UUID own = memberships.find(adminId).map(ShopMemberships.Membership::shopId).orElse(null);
        List<UUID> ids = list.stream().map(Photo::id).toList();
        Map<UUID, List<Report>> told = photos.open(ids).stream().collect(Collectors.groupingBy(Report::photoId));
        Map<UUID, Person> people = told.isEmpty() ? Map.of() : users.find(told.values().stream().flatMap(List::stream).map(Report::userId)
                .filter(Objects::nonNull).distinct().toList());
        Map<UUID, ShopCard> salons = shops.findAll(list.stream().map(Photo::shopId).distinct().toList());
        Map<UUID, Long> codes = photos.shopCodes(salons.keySet());
        Map<UUID, String> names = services.findAllById(list.stream().map(Photo::serviceId).distinct().toList()).stream()
                .collect(Collectors.toMap(SalonServiceItem::getId, s -> s.details().name()));
        Map<UUID, PageCheck> asked = checks.findAll(list.stream().map(Photo::checkId).toList()).stream()
                .collect(Collectors.toMap(PageCheck::id, Function.identity()));
        List<UUID> fileIds = list.stream().map(Photo::fileId).toList();
        Map<UUID, String> urls = files.teamLinks(fileIds, false);
        Map<UUID, Away> away = files.away(fileIds);
        List<TeamPhoto> out = new ArrayList<>();
        for (Photo p : list) {
            ShopCard salon = salons.get(p.shopId());
            if (salon == null) {
                continue;
            }
            List<Report> of = told.getOrDefault(p.id(), List.of());
            PageCheck check = asked.get(p.checkId());
            boolean person = check != null && check.state() == CardCheck.State.PERSON;
            Away gone = away.get(p.fileId());
            boolean his = p.shopId().equals(own);
            boolean covered = gone == null && covered(p, of, check);   // out of everybody's reach there is nothing to uncover
            out.add(new TeamPhoto(p.id(), p.shopId(), salon.name(), codes.getOrDefault(p.shopId(), 0L), names.get(p.serviceId()),
                    covered || gone != null ? null : urls.get(p.fileId()), covered, p.state(), person ? check.whyPerson() : null,
                    p.reason() != null ? p.reason() : person ? check.reason() : null, of.stream().map(r -> new PhotoReportView(his ? null : r.userId(),
                    !his && r.userId() != null && people.containsKey(r.userId()) ? people.get(r.userId()).name() : null, r.reason(), r.at(), r.hid(),
                    r.falseBefore(), r.how(), his ? null : r.note()))
                    .toList(), p.reply(), p.repliedAt(), since(p, of, check), due(p, of, check), p.taken(), p.version(),
                    gone != null && gone.lockedAway(), gone == null ? null : gone.until(), !p.untold(), his));
        }
        return out;
    }

    /** Not to be met by surprise: said to be nude, found indecent or violent, or seen by nobody yet. */
    private static boolean covered(Photo p, List<Report> told, PageCheck check) {
        return p.hiddenFor() == PhotoReport.NUDITY_OR_FAKE || told.stream().anyMatch(r -> r.reason() == PhotoReport.NUDITY_OR_FAKE) || check != null && (check.reason() == CardRefusal.SEXUAL
                || check.reason() == CardRefusal.VIOLENT || check.whyPerson() == WhyPerson.NO_ANSWER && check.state() == CardCheck.State.PERSON);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
