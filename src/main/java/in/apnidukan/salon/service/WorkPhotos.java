package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.api.WorkPhotoViews.AddPhoto;
import in.apnidukan.salon.api.WorkPhotoViews.OwnPhoto;
import in.apnidukan.salon.api.WorkPhotoViews.OwnPhotos;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.domain.SalonServiceItem;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.SalonPageStore;
import in.apnidukan.salon.repo.SalonServiceItemRepository;
import in.apnidukan.salon.repo.WorkPhotoStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Photo;
import in.apnidukan.salon.repo.WorkPhotoStore.State;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * "Our work" for its owner (403 OWNER_ONLY): up to 12 photos, each with a service. He uploads each (POST /files, WORK_PHOTO: drawn
 * again by us, so where it was taken is gone), then sends several with one tick. No customer sees one before it was checked
 * (PageCheckJob). The salon is held first, so twelve stays twelve when requests come together, and the same file sent again is the
 * same photo.
 */
@Service
public class WorkPhotos {

    public static final int MOST = 12;

    private final SalonAccess access;
    private final ShopMemberships memberships;
    private final AppointmentStore appointments;
    private final WorkPhotoStore photos;
    private final SalonPageStore pages;
    private final PageChecks checks;
    private final PageCheckStore checkStore;
    private final SalonServiceItemRepository services;
    private final WorkPictures pictures;
    private final FileRefs files;
    private final Clock clock;

    public WorkPhotos(SalonAccess access, ShopMemberships memberships, AppointmentStore appointments, WorkPhotoStore photos,
                      SalonPageStore pages, PageChecks checks, PageCheckStore checkStore, SalonServiceItemRepository services,
                      WorkPictures pictures, FileRefs files, Clock clock) {
        this.access = access;
        this.memberships = memberships;
        this.appointments = appointments;
        this.photos = photos;
        this.pages = pages;
        this.checks = checks;
        this.checkStore = checkStore;
        this.services = services;
        this.pictures = pictures;
        this.files = files;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public OwnPhotos mine(UUID userId) {
        return view(access.owner(userId).shopId());
    }

    /**
     * All of them or none. 409 TOO_MANY_PHOTOS; NO_PHOTOS_OF_CHILDREN for a service like "Kids haircut" (details index); CARD_REFUSED for a picture that was refused, hidden or taken off before (details index,
     * reason); 400 CARD_PICTURE_GONE, VALIDATION_FAILED; the limits of PageChecks.
     */
    @Transactional
    public OwnPhotos add(UUID userId, List<AddPhoto> in, boolean agreed) {
        UUID shopId = access.owner(userId).shopId();
        if (!agreed) {
            throw SalonCalendar.invalid("agreed", "must be ticked: his own work, everyone 18 or older, and they agreed");
        }
        hold(shopId, userId);
        List<Photo> now = photos.of(shopId);
        Set<UUID> there = now.stream().map(Photo::fileId).collect(Collectors.toSet());
        // Sent again after a lost answer: those already there are done
        List<AddPhoto> fresh = in.stream().filter(p -> !there.contains(p.fileId())).toList();
        if (new HashSet<>(fresh.stream().map(AddPhoto::fileId).toList()).size() < fresh.size()) {
            throw SalonCalendar.invalid("photos", "has a photo twice");
        }
        if (fresh.isEmpty()) {
            return view(shopId);
        }
        if (now.size() + fresh.size() > MOST) {
            throw new ApiException(HttpStatus.CONFLICT, "TOO_MANY_PHOTOS", MOST + " photos is the most. Remove one to add another.",
                    Map.of("max", MOST, "have", now.size()));
        }
        Map<UUID, SalonServiceItem> offered = active(shopId, fresh.stream().map(AddPhoto::serviceId).toList());
        Instant at = now();
        checks.requireAllowed(shopId, userId, fresh.size(), at);
        pages.begin(shopId, userId, at);
        for (AddPhoto p : fresh) {
            int index = in.indexOf(p);
            if (!offered.containsKey(p.serviceId())) {
                throw SalonCalendar.invalid("photos[" + index + "].serviceId", "isn't an active service of this salon");
            }
            requireNotForChildren(offered.get(p.serviceId()), index);
            String print = photos.print(p.fileId(), shopId, userId).filter(x -> files.tryKeep(p.fileId())).orElseThrow(() ->
                    new ApiException(HttpStatus.BAD_REQUEST, "CARD_PICTURE_GONE", "This picture isn't here any more. Send it again.",
                            Map.of("index", index)));
            photos.badBefore(print, shopId, userId).ifPresent(bad -> {
                throw new ApiException(HttpStatus.CONFLICT, "CARD_REFUSED", "This photo was looked at before and can't be used. Choose "
                        + "another one.", Map.of("part", "PICTURE", "index", index, "reason", bad.reason() == null
                        ? CardRefusal.UNSURE.name() : bad.reason().name()));
            });
            UUID id = UUID.randomUUID();
            // The file itself says it was made with AI: nobody has to look
            CardRefusal known = files.saysMadeWithAi(p.fileId()) ? CardRefusal.MADE_WITH_AI : null;
            UUID check = checks.start(shopId, userId, id, null, known, at);
            photos.add(new Photo(id, shopId, userId, p.fileId(), p.serviceId(), known == null ? State.CHECKING : State.REFUSED, known, null,
                    null, false, false, null, null, check, false, false, false, 0, null, false), print, at);
        }
        return view(shopId);
    }

    /** 409 NO_PHOTOS_OF_CHILDREN. */
    @Transactional
    public OwnPhotos service(UUID userId, UUID photoId, UUID serviceId) {
        Photo p = his(userId, photoId);
        SalonServiceItem service = active(p.shopId(), List.of(serviceId)).get(serviceId);
        if (service == null) {
            throw SalonCalendar.invalid("serviceId", "isn't an active service of this salon");
        }
        requireNotForChildren(service, 0);
        photos.service(photoId, serviceId);
        return view(p.shopId());
    }

    @Transactional
    public OwnPhotos first(UUID userId, UUID photoId) {
        Photo p = his(userId, photoId);
        photos.first(photoId, p.shopId());
        return view(p.shopId());
    }

    /**
     * Again: nothing changes (404 PHOTO_NOT_FOUND only for one that was never his). Gone from his page at once in every case; one that was
     * said to be nude, faked or of somebody under 18 stays for our team until we decided.
     */
    @Transactional
    public OwnPhotos remove(UUID userId, UUID photoId) {
        UUID shopId = access.owner(userId).shopId();
        hold(shopId, userId);
        Photo p = photos.lock(photoId).filter(x -> x.shopId().equals(shopId)).orElseThrow(WorkPhotos::noPhoto);
        if (!p.removed() && !p.taken()) {
            pictures.takeAway(p, now());
        }
        return view(shopId);
    }

    /**
     * What he writes about a refusal, once, for our team to look again; or while it is hidden, his side (written again, the new words
     * count). 409 NOTHING_TO_ANSWER.
     */
    @Transactional
    public OwnPhotos reply(UUID userId, UUID photoId, String words) {
        Photo p = his(userId, photoId);
        String said = words.strip();
        if (p.untold()) {
            throw nothing();   // for him it is being checked
        }
        switch (p.state()) {
            case HIDDEN -> photos.reply(photoId, said, now());
            case REFUSED -> {
                if (files.find(p.fileId()).isEmpty() || !checkStore.ask(p.checkId(), said, now())) {
                    throw nothing();
                }
                photos.checking(photoId);
                photos.reply(photoId, said, now());
            }
            case ON, CHECKING -> throw nothing();
        }
        return view(p.shopId());
    }

    private static ApiException nothing() {
        return new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_ANSWER", "There is nothing to write to us about this photo now.");
    }

    // ---------- shared ----------

    private Photo his(UUID userId, UUID photoId) {
        UUID shopId = access.owner(userId).shopId();
        hold(shopId, userId);
        return photos.lock(photoId).filter(p -> p.shopId().equals(shopId) && !p.removed() && !p.taken()).orElseThrow(WorkPhotos::noPhoto);
    }

    private void hold(UUID shopId, UUID userId) {
        appointments.lockSalonCalendar(shopId);
        if (!memberships.lockOwner(shopId, userId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can do this.");
        }
    }

    static ApiException noPhoto() {
        return new ApiException(HttpStatus.NOT_FOUND, "PHOTO_NOT_FOUND", "This photo isn't there any more.");
    }

    private Map<UUID, SalonServiceItem> active(UUID shopId, List<UUID> ids) {
        return services.findAllById(ids).stream().filter(s -> s.getShopId().equals(shopId) && s.isActive())
                .collect(Collectors.toMap(SalonServiceItem::getId, Function.identity()));
    }

    /** "Kids haircut" of our list, or a name he typed that says the same: a photo of it is one of a child, and nobody under 18 may be shown. */
    private static final Pattern FOR_CHILDREN = Pattern.compile("(?i)\\b(kids?|child|children)\\b");

    static boolean forChildren(String serviceName) {
        return FOR_CHILDREN.matcher(serviceName).find();
    }

    private static void requireNotForChildren(SalonServiceItem service, int index) {
        if (forChildren(service.details().name())) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_PHOTOS_OF_CHILDREN", "Photos of anyone under 18 can't be shown. Choose another "
                    + "service or photo.", Map.of("index", index));
        }
    }

    private OwnPhotos view(UUID shopId) {
        List<Photo> all = photos.of(shopId);
        List<UUID> ids = all.stream().map(Photo::fileId).toList();
        Map<UUID, String> urls = ids.isEmpty() ? Map.of() : files.links(ids);
        Map<UUID, String> small = ids.isEmpty() ? Map.of() : files.smallLinks(ids);
        Set<UUID> askable = checkStore.canAsk(all.stream().filter(p -> p.state() == State.REFUSED).map(Photo::checkId).toList());
        List<OwnPhoto> out = new ArrayList<>();
        for (Photo p : all) {
            if (p.untold()) {
                out.add(new OwnPhoto(p.id(), urls.get(p.fileId()), small.get(p.fileId()), p.serviceId(), State.CHECKING, null, null, false, null,
                        null));
                continue;
            }
            boolean refused = p.state() == State.REFUSED;
            out.add(new OwnPhoto(p.id(), urls.get(p.fileId()), small.get(p.fileId()), p.serviceId(), p.state(), p.reason(),
                    p.state() == State.HIDDEN ? OwnPhoto.Why.of(p.toldFor()) : null, p.state() == State.HIDDEN || refused
                    && askable.contains(p.checkId()) && urls.containsKey(p.fileId()), p.reply(), p.repliedAt()));
        }
        return new OwnPhotos(MOST, out);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** What the owner reads of why it is hidden: never that it was the person in it who told us. */
    static String told(PhotoReport why) {
        return switch (why) {
            case ME -> "We were told the person in this photo may not want it shown. We'll look within one working day.";
            case UNDER_18 -> "We were told someone in this photo may be under 18. We'll look within one working day.";
            case NUDITY_OR_FAKE, NOT_THEIRS, OTHER -> "We were told this photo isn't right to show. Our team is looking at it.";
        };
    }
}
