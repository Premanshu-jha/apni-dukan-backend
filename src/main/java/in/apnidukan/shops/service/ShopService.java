package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.PhotoState;
import in.apnidukan.shops.domain.PhotoKind;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.config.KiranaSwitch;
import in.apnidukan.common.context.EditUnlocks;
import in.apnidukan.common.context.KiranaFacts;
import in.apnidukan.common.context.SalonFacts;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.context.ShopChangeListener;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.text.TextCleaner.TextField;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.files.FileRefs.FileRef;
import in.apnidukan.shops.api.ShopRequests;
import in.apnidukan.shops.api.ShopRequests.CreateShop;
import in.apnidukan.shops.api.ShopRequests.SetPhotos;
import in.apnidukan.shops.api.ShopRequests.UpdateShop;
import in.apnidukan.shops.api.ShopResponse;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.shops.domain.LicenceCheckStatus;
import in.apnidukan.shops.repo.LicenceCheckStore;
import in.apnidukan.shops.domain.RegistrationDocType;
import in.apnidukan.shops.domain.Shop;
import in.apnidukan.shops.domain.ShopDetails;
import in.apnidukan.shops.domain.ShopEventType;
import in.apnidukan.shops.domain.ShopMember;
import in.apnidukan.shops.domain.ShopRole;
import in.apnidukan.shops.domain.ShopStatus;
import in.apnidukan.shops.domain.ShopType;
import in.apnidukan.shops.repo.ShopMemberRepository;
import in.apnidukan.shops.repo.ShopRepository;
import in.apnidukan.shops.repo.ShopReviewStore;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import static in.apnidukan.common.error.DatabaseErrors.violated;
import static in.apnidukan.common.text.TextCleaner.clean;

/**
 * Shop registration (step 1) and My shop. The person always comes from the sign-in token; the shop is looked up
 * from their membership in the database, never taken from the request.
 */
@Service
public class ShopService implements ShopMemberships {

    /** 2-digit state code, PAN (5 letters, 4 digits, 1 letter), entity number, 'Z', check character. */
    private static final Pattern GSTIN = Pattern.compile("[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]");
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ShopService.class);
    private static final String TYPE_CHANGES_KEY = "shop-type-changes:";
    static final int TYPE_CHANGES_PER_DAY = 10;
    private static final String GSTIN_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    /** Unique key that allows one shop per person (named in V3). */
    static final String ONE_SHOP_PER_PERSON = "ux_shop_members_user";

    /** Each text field's allowed length after cleaning; max is the column size in V3. */
    static final TextField NAME = new TextField("name", 2, 100);
    static final TextField OWNER_NAME = new TextField("ownerName", 2, 100);
    private static final TextField BRAND_NAME = new TextField("brandName", 2, 60);
    private static final TextField BRANCH_NAME = new TextField("branchName", 2, 60);
    static final TextField ADDRESS_LINE = new TextField("addressLine", 5, 200);
    static final TextField AREA = new TextField("area", 2, 100);
    static final TextField CITY = new TextField("city", 2, 60);

    private final ShopRepository shops;
    private final ShopMemberRepository members;
    private final FileRefs files;
    private final List<ShopChangeListener> listeners;
    private final UserDirectory users;
    private final ShopReviewStore review;
    private final Clock clock;
    private final ShopInvitesService invites;
    private final ShopAssignments assignments;
    private final SalonFacts salons;
    private final KiranaFacts kiranas;
    private final EditUnlocks editUnlocks;
    private final LicenceCheckStore licences;
    private final RateLimiter limits;
    private final DashboardCounts dashboardCounts;
    private final KiranaSwitch kirana;
    private final ShopPhotos photos;
    /** How many licence checks one salon may start a day (each is a paid AI read). */
    static final int CHECKS_PER_DAY = 10;
    static final String CHECKS_KEY = "licence-checks:";

    public ShopService(ShopRepository shops, ShopMemberRepository members, FileRefs files, UserDirectory users,
                       List<ShopChangeListener> listeners, ShopReviewStore review, Clock clock,
                       ShopInvitesService invites,
                       ShopAssignments assignments, SalonFacts salons, KiranaFacts kiranas,
                       EditUnlocks editUnlocks, LicenceCheckStore licences, RateLimiter limits,
                       DashboardCounts dashboardCounts, KiranaSwitch kirana, ShopPhotos photos) {
        this.photos = photos;
        this.kirana = kirana;
        this.dashboardCounts = dashboardCounts;
        this.licences = licences;
        this.limits = limits;
        this.salons = salons;
        this.kiranas = kiranas;
        this.editUnlocks = editUnlocks;
        this.invites = invites;
        this.assignments = assignments;
        this.review = review;
        this.users = users;
        this.shops = shops;
        this.members = members;
        this.files = files;
        this.listeners = listeners;
        this.clock = clock;
    }

    /**
     * Registration step 1: creates the shop as DRAFT with the caller as its OWNER. A kirana unless the app asks for a
     * salon; changeable only while registering (changeType).
     * The caller's current access token doesn't carry the shop yet: the app calls POST /auth/refresh next.
     */
    @Transactional
    public ShopResponse create(UUID userId, CreateShop in) {
        // Holds the person's row: deleting the account at this moment waits, then sees them as an owner and refuses;
        // a deletion already running is waited for, and then this refuses. Never a shop with a nameless owner.
        if (!users.lockIfActive(userId)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "NOT_SIGNED_IN", "Sign in first.");
        }
        users.requireCompleteProfile(userId);   // verified email (for recovery) and a name
        if (members.existsByUserId(userId)) {
            throw alreadyHasShop();
        }
        Instant now = now();
        // No type sent: a kirana as before, but a salon while kirana is switched off (only salons register then)
        ShopType type = in.type() != null ? in.type() : kirana.on() ? ShopType.KIRANA : ShopType.SALON;
        if (type == ShopType.KIRANA) {
            kirana.requireOn(HttpStatus.BAD_REQUEST);   // switched off: only salons register (400 KIRANA_OFF)
        }
        boolean salon = type == ShopType.SALON;
        // No shop gives a Udyam number now, and a salon no GSTIN either (its trade licence is what counts): anything
        // sent is ignored. A kirana's GSTIN stays optional (a GST-registered shop shows it on its bills)
        ShopDetails details = new ShopDetails(clean(NAME, in.name()), clean(OWNER_NAME, in.ownerName()),
                clean(ADDRESS_LINE, in.addressLine()), clean(AREA, in.area()), clean(CITY, in.city()),
                in.pincode(), coordinate(in.latitude()), coordinate(in.longitude()),
                salon ? null : gstin(in.gstin()), null);
        Shop shop = new Shop(shops.nextShopCode(), type, details, now);
        if (salon) {
            shop.describeSalon(in.category(), in.staffCount(), now);
            pickLevel(shop, in.level(), in.brandName(), in.branchName(), now);
        }
        try {
            shops.saveAndFlush(shop);   // new entity (id still null) → INSERT; Hibernate fills shop.getId()
            members.saveAndFlush(new ShopMember(shop.getId(), userId, ShopRole.OWNER, now));
        } catch (DataIntegrityViolationException e) {
            // The same person registering twice at the same moment: the unique user_id lets only one through.
            // Any other database refusal is a real error, not "you already have a shop".
            if (violated(e, ONE_SHOP_PER_PERSON)) {
                throw alreadyHasShop();
            }
            throw e;
        }
        return ShopResponse.from(shop, ShopRole.OWNER);
    }

    @Transactional(readOnly = true)
    public ShopResponse mine(UUID userId) {
        ShopMember member = membership(userId);
        ShopResponse shop = ShopResponse.from(shops.findById(member.getShopId()).orElseThrow(), member.getRole());
        // A barber sees where he works, not the owner's business papers or photo
        return member.getRole() == ShopRole.BARBER ? shop.forBarber() : shop;
    }

    /** My shop edits. Owner only. A stale version (someone saved in between) is refused rather than overwritten. */
    @Transactional
    public ShopResponse update(UUID userId, UpdateShop in) {
        ShopMember member = membership(userId);
        if (member.getRole() != ShopRole.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the shop owner can change these details.");
        }
        assignments.lockForAssignment();   // before the shop's row: a new address may assign it below
        Shop shop = shops.lockById(member.getShopId()).orElseThrow();   // fresh: see ownedShop
        if (in.version() != shop.getVersion()) {
            throw shopChanged();
        }
        ShopDetails old = shop.details();
        boolean salon = shop.getType() == ShopType.SALON;
        ShopDetails updated = new ShopDetails(
                in.name() == null ? old.name() : clean(NAME, in.name()),
                in.ownerName() == null ? old.ownerName() : clean(OWNER_NAME, in.ownerName()),
                in.addressLine() == null ? old.addressLine() : clean(ADDRESS_LINE, in.addressLine()),
                in.area() == null ? old.area() : clean(AREA, in.area()),
                in.city() == null ? old.city() : clean(CITY, in.city()),
                in.pincode() == null ? old.pincode() : in.pincode(),
                in.latitude() == null ? old.latitude() : coordinate(in.latitude()),
                in.longitude() == null ? old.longitude() : coordinate(in.longitude()),
                // A salon's GSTIN and anyone's Udyam number are never changed (none is asked for now; one saved before
                // stays as it was, unshown)
                in.gstin() == null || salon ? old.gstin() : gstin(in.gstin()),
                old.udyamNumber());
        // Only what the owner says of his salon: nothing to check again, and no code for it
        boolean described = salon && ((in.category() != null && in.category() != shop.salonCategory())
                || (in.staffCount() != null && in.staffCount() != shop.salonStaffCount()));
        if (described) {
            shop.describeSalon(in.category() == null ? shop.salonCategory() : in.category(),
                    in.staffCount() == null ? shop.salonStaffCount() : in.staffCount(), now());
        }
        boolean askedBrand = false;
        if (salon && (in.level() != null || in.brandName() != null || in.branchName() != null)) {
            askedBrand = pickLevel(shop, in.level(), in.brandName(), in.branchName(), now());
            described = true;
            if (!askedBrand) {
                endRecheckIfNothingLeft(shop);   // a brand he no longer asks for was all that waited
            }
        }
        if (updated.equals(old)) {
            if (described) {
                boolean waits = askedBrand && recheck(shop, userId);   // our team looks at a brand before customers see it
                saveShop(shop);
                if (waits) {
                    assignments.startedWaiting(shop.getId(), "RECHECK");
                }
            }
            return ShopResponse.from(shop, member.getRole());
        }
        boolean moved = !sameLocation(old, updated);
        if (moved && shop.addressLocked()) {
            // Verified by the field team: only they change it now (POST /shops/me/address-request asks them)
            throw new ApiException(HttpStatus.CONFLICT, "ADDRESS_LOCKED", "Your address was verified by our field "
                    + "team, so only they can change it. Ask them with Request address change.");
        }
        requireUnlocked(shop, userId);
        shop.apply(updated, now());
        // The trade licence was checked against the old name, owner or address: checked again against the new ones
        boolean recheckLicence = !sameLicenceFacts(old, updated) && shop.restartLicenceCheck(now());
        // The field team checked the old papers: a live shop waits for them to check the new ones (a shop not live yet
        // is checked at its visit anyway)
        boolean waitsNow = (!sameRegistrations(old, updated) || askedBrand) && recheck(shop, userId);
        try {
            shops.saveAndFlush(shop);
        } catch (ObjectOptimisticLockingFailureException e) {
            throw shopChanged();
        }
        if (recheckLicence) {
            startCheck(shop.getId());
        }
        if (moved) {
            listeners.forEach(l -> l.locationChanged(shop.getId()));   // e.g. salon reminders with the new address
        }
        if (waitsNow) {
            assignments.startedWaiting(shop.getId(), "RECHECK");
        } else if (!old.pincode().equals(updated.pincode())) {
            assignments.pincodeChanged(shop.getId());   // waiting for a visit: the agent may not cover the new one
        }
        return ShopResponse.from(shop, member.getRole());
    }

    /**
     * Sets the owner's photo and/or the shop's photo (owner only). Each must be a photo uploaded by this shop for
     * that purpose (POST /files with purpose OWNER_PHOTO or SHOP_PHOTO); otherwise 400 naming the field.
     */
    @Transactional
    public ShopResponse setPhotos(UUID userId, SetPhotos in) {
        Shop shop = ownedShop(userId, in.version());
        UUID owner = in.ownerPhotoFileId() == null ? shop.getOwnerPhotoFileId()
                : photo("ownerPhotoFileId", in.ownerPhotoFileId(), shop, "OWNER_PHOTO");
        UUID front = in.shopPhotoFileId() == null ? shop.getShopPhotoFileId()
                : photo("shopPhotoFileId", in.shopPhotoFileId(), shop, "SHOP_PHOTO");
        List<UUID> inside = in.insidePhotoFileIds() == null ? null : insidePhotos(in.insidePhotoFileIds(), front, shop);
        java.util.Set<UUID> camera = in.fromCamera() == null ? java.util.Set.of() : java.util.Set.copyOf(in.fromCamera());
        boolean newOwner = !java.util.Objects.equals(owner, shop.getOwnerPhotoFileId());
        boolean newFront = !java.util.Objects.equals(front, shop.getShopPhotoFileId());
        boolean newInside = inside != null && photos.newInside(shop.getId(), inside);
        boolean reordered = inside != null && !newInside && !inside.equals(photos.inside(shop.getId()));
        if (newOwner || newFront || newInside || reordered) {
            boolean toCheck = newOwner || newFront || newInside;   // only another order, or fewer: nothing new to look at
            if (toCheck) {
                requireUnlocked(shop, userId);
            }
            Instant now = now();
            if (newFront && shop.getType() == ShopType.SALON && shop.isEverApproved()
                    && shop.customerPhotoFileId() != null && shop.customerPhotoFileId().equals(shop.getShopPhotoFileId())) {
                shop.showPhoto(approvedFront(shop));   // customers go on seeing it until a person approved the new one
            }
            shop.setPhotos(owner, front, now);
            // The field team checked the old photos: check the new ones
            boolean waitsNow = toCheck && recheck(shop, userId);
            try {
                if (newOwner) {
                    photos.changed(shop, PhotoKind.OWNER, owner, camera.contains(owner) ? Boolean.TRUE : null, now);
                }
                if (newFront) {
                    photos.changed(shop, PhotoKind.FRONT, front, camera.contains(front) ? Boolean.TRUE : null, now);
                }
                if (newInside || reordered) {
                    photos.setInside(shop, inside, camera, now);
                }
                if (!toCheck) {
                    endRecheckIfNothingLeft(shop);   // the one that waited was taken away
                }
                saveShop(shop);
                if (waitsNow) {
                    assignments.startedWaiting(shop.getId(), "RECHECK");
                }
            } catch (DataIntegrityViolationException deletedMeanwhile) {
                // A chosen file was deleted at the same moment: the database's foreign key refused the link
                Map<String, Object> fields = new java.util.LinkedHashMap<>();
                if (in.ownerPhotoFileId() != null) {
                    fields.put("ownerPhotoFileId", "may have just been deleted; upload it again");
                }
                if (in.shopPhotoFileId() != null) {
                    fields.put("shopPhotoFileId", "may have just been deleted; upload it again");
                }
                if (inside != null) {
                    fields.put("insidePhotoFileIds", "one may have just been deleted; upload it again");
                }
                throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                        fields);
            }
        }
        return ShopResponse.from(shop, ShopRole.OWNER);
    }

    /**
     * Sets the shop's video (the owner, a salon's or a kirana's): a SHOP_VIDEO file of this shop (POST
     * /files/video-uploads/{id}/complete); otherwise 400 naming fileId. Like a new photo, a new video on an approved
     * shop puts it in the field team's re-check (it stays live). In the same transaction the new video is kept (off
     * the deletion queue) and the one it replaces goes (its row now, its bytes queued for deletion due now); a refused
     * save changes neither.
     */
    @Transactional
    public ShopResponse setVideo(UUID userId, ShopRequests.SetVideo in) {
        Shop shop = ownedShop(userId, in.version());
        UUID video = files.find(in.fileId())
                .filter(x -> shop.getId().equals(x.shopId()) && "SHOP_VIDEO".equals(x.purpose()) && x.isVideo())
                .map(FileRef::id)
                .orElseThrow(() -> files.expiredVideo(in.fileId())
                        ? new ApiException(HttpStatus.CONFLICT, "UPLOAD_GONE", "This video expired. Upload it again.")
                        : invalid("fileId", "must be a video uploaded with POST /files/video-uploads"));
        UUID old = shop.getShopVideoFileId();
        if (!video.equals(old)) {
            requireUnlocked(shop, userId);
            files.keep(video);   // first: 409 UPLOAD_GONE if it was purged meanwhile, and the shop stays as it was
            shop.setVideo(video, now());
            photos.changed(shop, PhotoKind.VIDEO, video, in.fromCamera(), now());
            boolean waitsNow = recheck(shop, userId);   // the field team checked the old video: check the new one
            try {
                saveShop(shop);
                if (waitsNow) {
                    assignments.startedWaiting(shop.getId(), "RECHECK");
                }
            } catch (DataIntegrityViolationException deletedMeanwhile) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                        Map.of("fileId", "may have just been deleted; upload it again"));
            }
            if (old != null && !kiranas.usesFile(old)) {
                // The shop no longer points at it (saved above), so its row can go, unless the kirana's FSSAI
                // certificate is the same upload (the same bytes share one file)
                files.release(old);
            }
        }
        return ShopResponse.from(shop, ShopRole.OWNER);
    }

    /**
     * Sets a kirana's document (owner only): its TRADE_LICENCE or SHOPS_ESTABLISHMENT (any other: 400 naming type), and a
     * REG_DOC file of this shop (a photo or a PDF); otherwise
     * 400 naming fileId. The shop stays as it is (an approved one stays live): the document is optional. The new one waits for the automatic check
     * (LicenceCheckJob); customers see "Licensed" once it passed. The document it replaces stays as an upload the
     * owner can delete. 409 LICENCE_NOT_NEEDED for a salon: none is asked for, read or shown since December 2026.
     */
    @Transactional
    public ShopResponse setRegistrationDoc(UUID userId, ShopRequests.SetRegistrationDoc in) {
        Shop shop = ownedShop(userId, in.version());
        if (shop.getType() == ShopType.SALON) {
            throw new ApiException(HttpStatus.CONFLICT, "LICENCE_NOT_NEEDED",
                    "You don't need a trade licence on Clozest any more. Nothing to add here.");
        }
        if (in.type() == null || !shop.checkable(in.type())) {
            throw invalid("type", "must be TRADE_LICENCE or SHOPS_ESTABLISHMENT");
        }
        UUID doc = files.find(in.fileId())
                .filter(x -> shop.getId().equals(x.shopId()) && "REG_DOC".equals(x.purpose()))
                .map(FileRef::id)
                .orElseThrow(() -> invalid("fileId", "must be a photo or PDF uploaded with purpose REG_DOC"));
        boolean same = doc.equals(shop.getRegistrationDocFileId()) && in.type() == shop.getRegistrationDocType();
        // The same licence again (a double tap, a retry): as it is, unless it failed, then it is checked again (the
        // owner may have fixed the salon's name or address it was matched against)
        if (same && shop.getLicenceCheckStatus() != LicenceCheckStatus.FAILED) {
            return ShopResponse.from(shop, ShopRole.OWNER);
        }
        requireUnlocked(shop, userId);
        // Each check is a paid AI read: at most CHECKS_PER_DAY a day per salon (a real owner needs a few)
        if (!limits.tryHit(CHECKS_KEY + shop.getId(), CHECKS_PER_DAY, Duration.ofDays(1))) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_CHECKS", "Your licence was sent for "
                    + "checking " + CHECKS_PER_DAY + " times today. Try again tomorrow, or write to support.");
        }
        shop.setRegistrationDoc(in.type(), doc, now());
        try {
            saveShop(shop);
            licences.start(shop.getId(), now(), now());
        } catch (DataIntegrityViolationException deletedMeanwhile) {
            limits.giveBack(CHECKS_KEY + shop.getId());   // nothing was sent for checking
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("fileId", "may have just been deleted; upload it again"));
        } catch (RuntimeException notSaved) {   // SHOP_CHANGED and the like: a retry mustn't use up the day's checks
            limits.giveBack(CHECKS_KEY + shop.getId());
            throw notSaved;
        }
        return ShopResponse.from(shop, ShopRole.OWNER);
    }

    /**
     * Removes a salon's registration document (owner only): no "Licensed" badge from now on. The salon
     * stays as it is. The upload stays, for the owner to delete. Nothing to remove: the shop as it is.
     */
    @Transactional
    public ShopResponse removeRegistrationDoc(UUID userId, long version) {
        Shop shop = ownedShop(userId, version);
        if (shop.getRegistrationDocFileId() != null) {
            requireUnlocked(shop, userId);
            shop.setRegistrationDoc(null, null, now());
            saveShop(shop);
        }
        return ShopResponse.from(shop, ShopRole.OWNER);
    }

    /**
     * The owner picked the wrong kind at registration (owner only): a draft never approved changes kirana ↔ salon, any
     * time before Submit for visit (also after the field team sent it back, as it is still being signed up). The
     * photos and video stay. The document stays and is checked again for the new kind; a Shops and
     * Establishments certificate (a kirana's only) is released when it becomes a salon. A kirana's GSTIN stays stored
     * (a salon never shows or uses one) for if it changes back. The same type again: the shop as it is. 409
     * WRONG_STATUS once submitted or ever approved; 409 HAS_BARBERS for a salon whose barbers have their own sign-in or
     * are invited (a kirana has no barbers: they are taken out first); 429 TOO_MANY_REQUESTS past
     * {@value #TYPE_CHANGES_PER_DAY} changes a day. Locked like every owner change (the shop's row first, then its
     * members, as accepting or sending an invitation does), so an invitation accepted or sent at this moment is seen.
     */
    @Transactional
    public ShopResponse changeType(UUID userId, ShopRequests.ChangeType in) {
        Shop shop = ownedShop(userId, in.version());
        if (shop.getType() == in.type()) {
            return ShopResponse.from(shop, ShopRole.OWNER);
        }
        if (in.type() == ShopType.KIRANA) {
            kirana.requireOn(HttpStatus.BAD_REQUEST);   // switched off: nothing becomes a kirana (400 KIRANA_OFF)
        }
        if (shop.getStatus() != ShopStatus.DRAFT || shop.isEverApproved()) {
            throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS",
                    "The kind of shop can only be changed while you're registering, before you submit it.");
        }
        if (in.type() == ShopType.KIRANA) {
            members.lockMembers(shop.getId());
            boolean barbers = members.findByShopIdOrderByCreatedAtAscIdAsc(shop.getId()).stream()
                    .anyMatch(m -> m.getRole() == ShopRole.BARBER);
            if (barbers || !invites.waitingBarbers(shop.getId()).isEmpty()) {
                throw new ApiException(HttpStatus.CONFLICT, "HAS_BARBERS",
                        "Your barbers have their own sign-in. Remove it, and cancel their invitations, before changing"
                                + " to a kirana.");
            }
        }
        if (in.type() == ShopType.SALON) {
            // A kirana sent back after its visit may have billed meanwhile (its counter works from Submit): a salon
            // would hide its bills, products, khata book and helpers, so it stays a kirana
            members.lockMembers(shop.getId());
            boolean helpers = members.findByShopIdOrderByCreatedAtAscIdAsc(shop.getId()).stream()
                    .anyMatch(m -> m.getRole() == ShopRole.HELPER);
            if (helpers || invites.helperWaiting(shop.getId()) || kiranas.hasCounterData(shop.getId())) {
                throw new ApiException(HttpStatus.CONFLICT, "HAS_COUNTER_DATA",
                        "Your shop already has bills, products, its list of products, khata customers or helpers (or a "
                                + "helper invited), so it "
                                + "stays a kirana. If it really is a salon, write to support.");
            }
        }
        requireTypeChangesLeft(shop.getId());
        ShopType from = shop.getType();
        Shop.Dropped dropped = shop.changeType(in.type(), now());
        photos.forgetInside(shop);   // a kirana has none; a salon's draft starts with its own
        saveShop(shop);
        if (shop.getType() == ShopType.KIRANA && shop.getLicenceCheckStatus() == LicenceCheckStatus.PENDING) {
            startCheck(shop.getId());   // the document kept is checked again for the new kind (a paid read: counted)
        }
        dashboardCounts.clearAfterCommit();   // the admin dashboard counts each kind's groups apart
        // On the field team's timeline: a registration sent back and changed to the other kind is seen at its next visit
        review.addEvent(shop.getId(), now(), userId, false, ShopEventType.NOTE, null,
                "Owner changed it from " + kind(from) + " to " + kind(in.type()) + " while registering", List.of());
        // The shop no longer points at it (saved above), so its row can go: the new kind has no screen for it, and a
        // certificate carries the owner's name and address
        if (dropped.document() != null && !kiranas.usesFile(dropped.document())) {
            files.release(dropped.document());   // kept when it is also the FSSAI certificate (one upload of both)
        }
        return ShopResponse.from(shop, ShopRole.OWNER);
    }

    /**
     * Registration step 2: the owner asks for the field team's visit. DRAFT → PENDING_VISIT. Needs the owner's and
     * the shop's photo, and a salon's video (409 PHOTOS_REQUIRED, naming what is missing); then a salon also
     * needs at least one active service and its opening hours, and a kirana its UPI ID (409 REGISTRATION_INCOMPLETE,
     * naming what is missing). The registration document is optional. From any other status, 409 WRONG_STATUS.
     */
    @Transactional
    public ShopResponse submitForVisit(UUID userId, long version) {
        Shop shop = ownedShop(userId, version);
        if (shop.getStatus() != ShopStatus.DRAFT) {
            throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS",
                    "Only a shop still in DRAFT can be submitted; this one is " + shop.getStatus() + ".");
        }
        if (shop.getType() == ShopType.KIRANA) {
            kirana.requireOn(HttpStatus.CONFLICT);   // switched off: no kirana goes to the field team (409 KIRANA_OFF)
        }
        if (!shop.readyForVisit()) {
            Map<String, Object> missing = new java.util.LinkedHashMap<>();
            if (shop.getOwnerPhotoFileId() == null) {
                missing.put("ownerPhotoFileId", "add the owner's photo");
            }
            if (shop.getShopPhotoFileId() == null) {
                missing.put("shopPhotoFileId", "add a photo of the shop");
            }
            boolean salon = shop.getType() == ShopType.SALON;
            if (shop.getShopVideoFileId() == null) {
                missing.put("shopVideoFileId", salon ? "add a short video of the salon" : "add a short video of the shop");
            }
            throw new ApiException(HttpStatus.CONFLICT, "PHOTOS_REQUIRED", salon
                    ? "Add the owner's photo, a photo of the shop and a short video of the salon first."
                    : "Add the owner's photo, a photo of the shop and a short video of the shop first.", missing);
        }
        requirePhotosDone(shop);
        if (shop.getType() == ShopType.SALON) {
            requireSalonSetUp(shop);
        } else {
            // Its UPI ID (the walk-in QR, later Clozest's payouts), whether it sells food, and if it does its FSSAI
            // licence (one still being checked will do: the field team sees how it went at the visit)
            Map<String, String> gaps = kiranas.registrationGaps(shop.getId());
            if (!gaps.isEmpty()) {
                throw new ApiException(HttpStatus.CONFLICT, "REGISTRATION_INCOMPLETE", gaps.containsKey("upiId")
                        ? "Add the shop's UPI ID first." : gaps.containsKey("sellsFood")
                        ? "Say whether the shop sells any food items first."
                        : "Fix the shop's FSSAI licence first: " + gaps.get("fssai") + ".",
                        new java.util.LinkedHashMap<String, Object>(gaps));
            }
        }
        shop.submitForVisit(now());
        saveShop(shop);
        review.addEvent(shop.getId(), now(), userId, false, ShopEventType.SUBMITTED, null, null, List.of());
        assignments.startedWaiting(shop.getId(), "SUBMITTED");
        return ShopResponse.from(shop, ShopRole.OWNER);
    }

    /**
     * What a salon needs besides its photos and video before the field team's visit: at least one active service
     * (with its time) and its opening hours. 409 REGISTRATION_INCOMPLETE naming each missing one (services, hours).
     * The registration document is optional (many salons aren't registered): customers see "Registered" only for a
     * salon that has one.
     */
    private void requireSalonSetUp(Shop shop) {
        Map<String, Object> missing = new java.util.LinkedHashMap<>();
        if (salons.size(shop.getId()).services() == 0) {
            missing.put("services", "add the services the salon offers");
        }
        if (!salons.hasOpeningHours(shop.getId())) {
            missing.put("hours", "set the salon's opening hours");
        }
        if (shop.salonCategory() != null && shop.salonLevel() == null && shop.salonLevelRequested() == null) {
            missing.put("level", "pick the salon's level");
        }
        if (!missing.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "REGISTRATION_INCOMPLETE",
                    missing.containsKey("services") || missing.containsKey("hours")
                            ? "Add the salon's services and its opening hours first." : "Pick your salon's level first.",
                    missing);
        }
    }

    /**
     * True if this file is the owner's or the shop's photo, the salon video or the registration document of some shop
     * (then it stays).
     */
    @Transactional(readOnly = true)
    public boolean usesFile(UUID fileId) {
        // A photo of the last approved version stays too: the field team compares it with the new one. An old video
        // doesn't: it is replaced, not compared, and too big to keep for nothing
        return shops.existsByOwnerPhotoFileIdOrShopPhotoFileIdOrShopVideoFileId(fileId, fileId, fileId)
                || shops.existsByRegistrationDocFileId(fileId)
                || shops.existsByShownPhotoFileId(fileId) || photos.uses(fileId)
                || review.isLastApprovedPhoto(fileId);
    }

    /** The shop's photos one by one, with what our team said of each; the owner's own only for the owner. */
    @Transactional(readOnly = true)
    public MyPhotos photos(UUID userId) {
        ShopMember member = membership(userId);
        Shop shop = shops.findById(member.getShopId()).orElseThrow();
        List<ShopPhotos.PhotoView> all = photos.views(photos.now(shop).stream()
                        .filter(p -> p.kind() != PhotoKind.OWNER || member.getRole() == ShopRole.OWNER).toList()).stream()
                .map(p -> new ShopPhotos.PhotoView(p.id(), p.kind(), p.url(), p.state(), p.reasons(), null)).toList();
        return new MyPhotos(all, all.stream().anyMatch(p -> p.state() == PhotoState.CHECKING),
                (int) all.stream().filter(p -> p.state() == PhotoState.SENT_BACK).count());
    }

    /**
     * @param waiting  some are being checked by our team
     * @param sentBack how many the owner has to take again
     */
    public record MyPhotos(List<ShopPhotos.PhotoView> photos, boolean waiting, int sentBack) {
        public MyPhotos {
            photos = List.copyOf(photos);
        }
    }

    /**
     * A salon's inside photos as sent: SHOP_PHOTO uploads of this salon, each once and none its front photo; at most 6, and at
     * least 2 once it was approved (while signing up they are saved as they come). 400 naming the field.
     */
    private List<UUID> insidePhotos(List<UUID> ids, UUID front, Shop shop) {
        String field = "insidePhotoFileIds";
        if (shop.getType() != ShopType.SALON) {
            throw invalid(field, "only a salon has inside photos");
        }
        int least = shop.isEverApproved() ? ShopPhotos.INSIDE_MIN : 0;
        if (ids.size() < least || ids.size() > ShopPhotos.INSIDE_MAX) {
            throw invalid(field, least == 0 ? "at most " + ShopPhotos.INSIDE_MAX + " photos"
                    : least + " to " + ShopPhotos.INSIDE_MAX + " photos");
        }
        if (new java.util.HashSet<>(ids).size() != ids.size() || ids.contains(front)) {
            throw invalid(field, "each photo once, and not the front photo again");
        }
        Map<UUID, FileRef> found = files.findAll(ids);
        for (UUID id : ids) {
            FileRef f = found.get(id);
            if (f == null || !shop.getId().equals(f.shopId()) || !"SHOP_PHOTO".equals(f.purpose()) || !f.isPhoto()) {
                throw invalid(field, "each must be a photo uploaded with purpose SHOP_PHOTO");
            }
        }
        return List.copyOf(ids);
    }

    /** The front photo our team approved last; the one there now for a salon approved before its history was kept. */
    private UUID approvedFront(Shop shop) {
        return review.lastApproved(shop.getId()).map(ShopReviewStore.Snapshot::shopPhotoFileId)
                .orElse(shop.getShopPhotoFileId());
    }

    /**
     * The level the owner picks, with his brand's and branch's names for a brand's (all optional: what is left out stays).
     * True when a brand waits for our team now. 400 naming brandName or branchName when a brand level lacks one.
     */
    private static boolean pickLevel(Shop shop, SalonLevel wanted, String brandName, String branchName, Instant now) {
        SalonLevel level = wanted != null ? wanted
                : shop.salonLevelRequested() != null ? shop.salonLevelRequested() : shop.salonLevel();
        if (level == null) {
            return false;   // names without a level: nothing they could be for
        }
        if (!level.isBrand()) {
            return wanted != null && shop.pickLevel(level, null, null, now);
        }
        String brand = brandName == null ? shop.salonBrandName() : clean(BRAND_NAME, brandName);
        String branch = branchName == null ? shop.salonBranchName() : clean(BRANCH_NAME, branchName);
        if (brand == null || branch == null) {
            throw invalid(brand == null ? "brandName" : "branchName", "needed with a brand level");
        }
        return shop.pickLevel(level, brand, branch, now);
    }

    /**
     * Before Submit: no photo our team sent back is still there, and a salon that said what kind it is has its inside photos
     * (only the app that asks for the kind asks for these; today's app signs up as before). 409 PHOTOS_REQUIRED.
     */
    private void requirePhotosDone(Shop shop) {
        List<in.apnidukan.shops.repo.ShopPhotoStore.Photo> now = photos.now(shop);
        List<String> again = now.stream().filter(p -> p.state() == PhotoState.SENT_BACK).map(p -> p.fileId().toString())
                .toList();
        if (!again.isEmpty()) {
            throw new ApiException(HttpStatus.CONFLICT, "PHOTOS_REQUIRED",
                    "Take the photos we sent back again first.", Map.of("photoIds", again));
        }
        long inside = now.stream().filter(p -> p.kind() == PhotoKind.INSIDE).count();
        if (shop.salonCategory() != null && inside < ShopPhotos.INSIDE_MIN) {
            throw new ApiException(HttpStatus.CONFLICT, "PHOTOS_REQUIRED", "Add " + ShopPhotos.INSIDE_MIN
                    + " photos of the inside of your salon first.", Map.of("insidePhotoFileIds", "add "
                    + (ShopPhotos.INSIDE_MIN - inside) + " more"));
        }
    }

    /**
     * A live shop changed what the field team checked: it waits for their re-check (Shop.requestRecheck).
     * True when it started waiting now (the caller assigns it after saving); its timeline says so then. False when it
     * already waits (it keeps its place in the queue; the field team sees every change since the last check) or isn't
     * live.
     */
    boolean recheck(Shop shop, UUID ownerId) {
        if (!shop.requestRecheck(now())) {
            return false;
        }
        review.addEvent(shop.getId(), now(), ownerId, false, ShopEventType.EDITED, null, null, List.of());
        return true;
    }

    /**
     * At most {@value #TYPE_CHANGES_PER_DAY} kind changes a day per shop: each one writes the field team's timeline and
     * the audit. Redis down: let it through (a change is rare, and the version still orders them).
     */
    private void requireTypeChangesLeft(UUID shopId) {
        String key = TYPE_CHANGES_KEY + shopId;
        try {
            if (!limits.tryHit(key, TYPE_CHANGES_PER_DAY, Duration.ofDays(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "You've changed the kind of shop many times today. Try again tomorrow, or write to support.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (org.springframework.dao.DataAccessException redisDown) {
            log.warn("Redis didn't answer the kind-change count ({}); letting it through", redisDown.toString());
        }
    }

    private static String kind(ShopType t) {
        return t == ShopType.SALON ? "salon" : "kirana";
    }

    private Shop ownedShop(UUID userId, long version) {
        ShopMember member = membership(userId);
        if (member.getRole() != ShopRole.OWNER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the shop owner can change these details.");
        }
        assignments.lockForAssignment();   // before the shop's row: the change may assign it to a field agent
        // Its row locked and read fresh: the licence check's answer (plain SQL, no new version) written a moment ago
        // is in what this saves, never undone or broken by a stale copy
        Shop shop = shops.lockById(member.getShopId()).orElseThrow();
        if (version != shop.getVersion()) {
            throw shopChanged();
        }
        return shop;
    }

    /** The file, if it is a photo this shop uploaded for this purpose; 400 naming the field otherwise. */
    private UUID photo(String field, UUID fileId, Shop shop, String purpose) {
        FileRef f = files.find(fileId)
                .filter(x -> shop.getId().equals(x.shopId()) && purpose.equals(x.purpose()) && x.isPhoto())
                .orElseThrow(() -> invalid(field, "must be a photo uploaded with purpose " + purpose));
        return f.id();
    }

    private void saveShop(Shop shop) {
        try {
            shops.saveAndFlush(shop);
        } catch (ObjectOptimisticLockingFailureException e) {
            throw shopChanged();
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Membership> find(UUID userId) {
        // One query for the membership and the shop's type (it runs on every sign-in, refresh and salon screen)
        return members.findMembershipWithType(userId).stream().findFirst()
                .map(row -> new Membership((UUID) row[0], ((ShopRole) row[1]).name(), ((ShopType) row[2]).name()));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Membership> findAll(java.util.Collection<UUID> userIds) {
        Map<UUID, Membership> out = new java.util.HashMap<>();
        if (userIds.isEmpty()) {
            return out;
        }
        for (Object[] row : members.findMembershipsWithType(userIds)) {
            out.put((UUID) row[0], new Membership((UUID) row[1], ((ShopRole) row[2]).name(),
                    ((ShopType) row[3]).name()));
        }
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Member> members(UUID shopId) {
        return members.findByShopIdOrderByCreatedAtAscIdAsc(shopId).stream()
                .sorted(Comparator.comparing((ShopMember m) -> m.getRole() != ShopRole.OWNER))   // owner first
                .map(m -> new Member(m.getUserId(), m.getRole().name()))
                .toList();
    }

    @Override
    @Transactional
    public String inviteBarber(UUID shopId, UUID ownerId, UUID staffId, String phone) {
        return invites.inviteBarber(shopId, ownerId, staffId, phone).phone();
    }

    @Override
    @Transactional
    public void cancelBarberInvite(UUID shopId, UUID staffId, UUID by) {
        invites.cancelBarber(shopId, staffId, by);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> waitingBarberInvites(UUID shopId) {
        return invites.waitingBarbers(shopId);
    }

    @Override
    @Transactional
    public boolean lockOwner(UUID shopId, UUID userId) {
        // The shop's row first (shared), as a hand-over or closing takes it before the member rows: our later insert
        // of a barber profile needs a key lock on it, so taking it last could deadlock with them
        if (shops.findForShare(shopId).isEmpty()) {
            return false;
        }
        return members.lockRole(shopId, userId).filter(ShopRole.OWNER.name()::equals).isPresent();
    }

    @Override
    @Transactional
    public void removeMember(UUID shopId, UUID userId) {
        // The role under the row's lock: a helper who accepted a hand-over a moment ago is the owner now, and the
        // shop must never be left without one (their account deletion or leaving is then refused)
        Optional<String> role = members.lockRole(shopId, userId);
        if (role.isEmpty()) {
            return;
        }
        if (ShopRole.OWNER.name().equals(role.get())) {
            throw new ApiException(HttpStatus.CONFLICT, "SHOP_OWNER",
                    "You own this shop now. Close it or hand it over first.");
        }
        members.findByShopIdAndUserId(shopId, userId).ifPresent(m -> {
            members.delete(m);
            members.flush();
        });
    }

    /**
     * The field team changes a shop's address or pin (ShopAdminService.changeAddress; the caller checked who may and
     * the version, and holds the team lock): the same limits as the owner's edit; no re-check (they checked it). Its
     * pending messages get the new address, and a shop waiting for a visit whose pincode changed goes by the rule
     * again. Returns the old details, or null when nothing changed.
     */
    ShopDetails moveByFieldTeam(Shop shop, String addressLine, String area, String city, String pincode,
                                BigDecimal latitude, BigDecimal longitude) {
        ShopDetails old = shop.details();
        ShopDetails moved = new ShopDetails(old.name(), old.ownerName(), clean(ADDRESS_LINE, addressLine),
                clean(AREA, area), clean(CITY, city), pincode, coordinate(latitude), coordinate(longitude), old.gstin(),
                old.udyamNumber());
        if (sameLocation(old, moved)) {
            return null;
        }
        shop.apply(moved, now());
        // The trade licence was matched against the old address: checked again against the new one
        boolean recheckLicence = !sameLicenceFacts(old, moved) && shop.restartLicenceCheck(now());
        try {
            shops.saveAndFlush(shop);
        } catch (ObjectOptimisticLockingFailureException e) {
            throw shopChanged();
        }
        if (recheckLicence) {
            startCheck(shop.getId());
        }
        listeners.forEach(l -> l.locationChanged(shop.getId()));
        if (!old.pincode().equals(moved.pincode())) {
            assignments.pincodeChanged(shop.getId());
        }
        return old;
    }

    /**
     * A verified shop's details (Shop.addressLocked: its name, papers, photos, video, document, an address change
     * request) change only within 15 minutes of the owner entering a code sent to his phone (POST /auth/me/edit-code,
     * then /auth/me/edit-unlock), so a phone left signed in can't be used to change them. A draft (also one sent back
     * after being approved before) and a first visit don't ask: the owner is registering, on the registration screens.
     * 403 EDIT_LOCKED otherwise.
     */
    void requireUnlocked(Shop shop, UUID userId) {
        if (shop.addressLocked() && shop.getStatus() != ShopStatus.DRAFT
                && editUnlocks.unlockedUntil(userId).isEmpty()) {
            throw editLocked();
        }
    }

    private static ApiException editLocked() {
        return new ApiException(HttpStatus.FORBIDDEN, "EDIT_LOCKED",
                "Your shop is verified: confirm it's you with the code we send to your phone first.");
    }

    /**
     * As requireUnlocked, before the shop's row is read (a hand-over checks the code before counting the day's
     * requests). The caller checks again under the row lock: the shop may have been approved in between.
     */
    void requireUnlocked(UUID shopId, UUID userId) {
        if (shops.needsEditCode(shopId) && editUnlocks.unlockedUntil(userId).isEmpty()) {
            throw editLocked();
        }
    }

    /**
     * A live shop waiting for its re-check whose only change was an address request that is now gone (taken back,
     * declined, or answered by the field team's own change): nothing is left to check, so it stops waiting (the caller
     * saves it). What starts a re-check besides the address: the GSTIN, the Udyam number, the photos and the video,
     * compared with the version last checked.
     */
    void endRecheckIfNothingLeft(Shop shop) {
        if (shop.getRecheckSince() == null) {
            return;
        }
        ShopReviewStore.Snapshot checked = review.lastApproved(shop.getId()).orElse(null);
        ShopDetails d = shop.details();
        if (shop.salonLevelRequested() != null || shop.getType() == ShopType.SALON && photos.now(shop).stream().anyMatch(p -> p.state() != PhotoState.OK)) {
            return;   // a brand or a photo still waits
        }
        if (checked != null && java.util.Objects.equals(checked.gstin(), d.gstin())
                && java.util.Objects.equals(checked.udyamNumber(), d.udyamNumber())
                && java.util.Objects.equals(checked.ownerPhotoFileId(), shop.getOwnerPhotoFileId())
                && java.util.Objects.equals(checked.shopPhotoFileId(), shop.getShopPhotoFileId())
                && java.util.Objects.equals(checked.shopVideoFileId(), shop.getShopVideoFileId())) {
            shop.endRecheck(now());
        }
    }

    /**
     * Starts the check of the salon's trade licence again after its details changed: due now, or, past
     * CHECKS_PER_DAY today, tomorrow (the change itself is never refused; the AI reads are what is limited).
     */
    void startCheck(UUID shopId) {
        Instant now = now();
        boolean allowed = limits.tryHit(CHECKS_KEY + shopId, CHECKS_PER_DAY, Duration.ofDays(1));
        licences.start(shopId, now, allowed ? now : now.plus(Duration.ofDays(1)));
    }

    /** What a salon's trade licence is matched against (LicenceRules): its name, owner, address, area and pincode. */
    private static boolean sameLicenceFacts(ShopDetails a, ShopDetails b) {
        return a.name().equals(b.name()) && a.ownerName().equals(b.ownerName())
                && a.addressLine().equals(b.addressLine()) && a.area().equals(b.area())
                && a.pincode().equals(b.pincode());
    }

    /** The GSTIN and Udyam number: the field team checks them like the address. */
    private static boolean sameRegistrations(ShopDetails a, ShopDetails b) {
        return java.util.Objects.equals(a.gstin(), b.gstin()) && java.util.Objects.equals(a.udyamNumber(), b.udyamNumber());
    }

    /** Address, area, city, pincode and the map pin: what the field team visits and checks. */
    static boolean sameLocation(ShopDetails a, ShopDetails b) {
        return a.addressLine().equals(b.addressLine()) && a.area().equals(b.area()) && a.city().equals(b.city())
                && a.pincode().equals(b.pincode()) && a.latitude().compareTo(b.latitude()) == 0
                && a.longitude().compareTo(b.longitude()) == 0;
    }

    /** Cut to microseconds, what the database stores, so the response right after saving matches a later GET. */
    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    ShopMember membership(UUID userId) {
        return members.findByUserId(userId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NO_SHOP",
                "You haven't registered or joined a shop yet."));
    }

    /** Stored to 6 decimals (about 10 cm), the column's precision. */
    static BigDecimal coordinate(BigDecimal value) {
        return value.setScale(6, RoundingMode.HALF_UP);
    }

    /** Optional. Blank → none. Otherwise must be a valid-looking GSTIN; stored upper-case without spaces. */
    static String gstin(String value) {
        String v = compact(value);
        if (v == null) {
            return null;
        }
        if (!GSTIN.matcher(v).matches() || !validGstinState(v) || gstinCheckChar(v) != v.charAt(14)) {
            throw invalid("gstin", "is not a valid GSTIN (15 characters, e.g. 27AAPFU0939F1ZV); check for a typo");
        }
        return v;
    }

    /** State codes 01-38, plus 97 (other territory) and 99 (centre jurisdiction). */
    private static boolean validGstinState(String gstin) {
        int state = Integer.parseInt(gstin.substring(0, 2));
        return (state >= 1 && state <= 38) || state == 97 || state == 99;
    }

    /**
     * The 15th character of a GSTIN is calculated from the first 14 (the government's "Luhn mod 36" rule).
     * A typo in any one character gives a different answer, so a mistyped GSTIN is caught here.
     * Example: for 27AAPFU0939F1ZV the first 14 characters give 'V', which matches the 15th, so it is valid.
     */
    static char gstinCheckChar(String gstin) {
        int sum = 0;
        for (int position = 0; position < 14; position++) {
            int value = GSTIN_CHARS.indexOf(gstin.charAt(position));  // '0'-'9' are 0-9, 'A'-'Z' are 10-35
            int weight = (position % 2 == 0) ? 1 : 2;                   // 1st x1, 2nd x2, 3rd x1, 4th x2, ...
            sum += addDigitsInBase36(value * weight);
        }
        int checkValue = (36 - sum % 36) % 36;   // what must be added to sum to reach a multiple of 36
        return GSTIN_CHARS.charAt(checkValue);
    }

    /** Adds the two "digits" of a number written in base 36, e.g. 70 = 1 x 36 + 34, so it becomes 1 + 34 = 35. */
    private static int addDigitsInBase36(int number) {
        return number / 36 + number % 36;
    }

    private static String compact(String value) {
        if (value == null) {
            return null;
        }
        String v = value.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        return v.isEmpty() ? null : v;
    }

    private static ApiException invalid(String field, String problem) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of(field, problem));
    }

    private static ApiException alreadyHasShop() {
        return new ApiException(HttpStatus.CONFLICT, "ALREADY_HAS_SHOP", "You already have a shop.");
    }

    static ApiException shopChanged() {
        return new ApiException(HttpStatus.CONFLICT, "SHOP_CHANGED",
                "Someone else saved changes to this shop. Reload and try again.");
    }
}
