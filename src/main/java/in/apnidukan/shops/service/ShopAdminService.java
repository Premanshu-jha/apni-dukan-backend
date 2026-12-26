package in.apnidukan.shops.service;

import in.apnidukan.shops.repo.BrandStore;
import in.apnidukan.shops.domain.PhotoState;
import in.apnidukan.shops.domain.PhotoKind;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.SalonFacts;
import in.apnidukan.common.context.ShopChangeListener;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.common.text.TextCleaner;
import in.apnidukan.common.text.TextCleaner.TextField;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.shops.api.AdminShopDetail;
import in.apnidukan.shops.api.AdminShopDetail.Change;
import in.apnidukan.shops.api.AdminShopDetail.TimelineEntry;
import in.apnidukan.shops.api.AdminShopDetail.TimelineNext;
import in.apnidukan.shops.api.AdminShopDetail.TimelinePage;
import in.apnidukan.shops.api.AdminShopResponse;
import in.apnidukan.shops.domain.RegistrationDocType;
import in.apnidukan.shops.domain.ReviewGroup;
import in.apnidukan.shops.domain.ReviewReason;
import in.apnidukan.shops.domain.Shop;
import in.apnidukan.shops.domain.ShopDetails;
import in.apnidukan.shops.domain.ShopEventType;
import in.apnidukan.shops.domain.ShopRole;
import in.apnidukan.shops.domain.ShopStatus;
import in.apnidukan.shops.domain.ShopType;
import in.apnidukan.shops.domain.TimelineCursor;
import in.apnidukan.shops.domain.VisitIssue;
import in.apnidukan.shops.repo.ShopMemberRepository;
import in.apnidukan.shops.api.AddressRequestView;
import in.apnidukan.shops.repo.AddressRequestStore;
import in.apnidukan.shops.repo.ShopRepository;
import in.apnidukan.shops.repo.ShopReviewStore;
import in.apnidukan.shops.repo.ShopReviewStore.Snapshot;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Field-team pages: the shops waiting for a visit, with the owner's and the shop's photo; approving one after the
 * visit or sending it back with a reason; suspending a shop (off the app; a salon's upcoming online bookings are
 * cancelled) and reinstating it. Each decision carries the version the field team saw (409 SHOP_CHANGED if the
 * owner changed something since) and tells the owner. Only for the team: the security config refuses everyone else
 * (403), and the role is read again from the database here, because the one in a sign-in token can be up to 15
 * minutes old. A field agent sees and decides only the businesses assigned to them (any other: 404, as if it didn't
 * exist); suspending and reinstating are for super admins (ShopAssignments has the rules).
 */
@Service
public class ShopAdminService {

    static final TextField REASON = new TextField("reason", 2, 200);
    static final TextField NOTE = new TextField("note", 2, 500);
    /** Reads the stored licence extract (JSON written by LicenceCheckJob) for the shop page. */
    private static final tools.jackson.databind.json.JsonMapper READ_JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    private final ShopRepository shops;
    private final ShopMemberRepository members;
    private final UserDirectory users;
    private final FileRefs files;
    private final Notifications notifications;
    private final List<ShopChangeListener> listeners;
    private final ShopReviewStore review;
    private final SalonFacts salons;
    private final DashboardCounts dashboardCounts;
    private final ShopAssignments assignments;
    private final ShopService shopService;
    private final AddressRequestStore addressRequests;
    private final in.apnidukan.shops.repo.LicenceCheckStore licences;
    private final Clock clock;

    private final LicenceAiWatch licenceAi;
    private final SubscriptionService subscriptions;
    private final in.apnidukan.common.context.KiranaFacts kiranas;
    private final ShopPhotos photos;
    private final BrandStore brands;

    public ShopAdminService(ShopRepository shops, ShopMemberRepository members, UserDirectory users, FileRefs files,
                            Notifications notifications, List<ShopChangeListener> listeners, ShopReviewStore review,
                            SalonFacts salons, DashboardCounts dashboardCounts, ShopAssignments assignments,
                            ShopService shopService, AddressRequestStore addressRequests, Clock clock,
                            in.apnidukan.shops.repo.LicenceCheckStore licences, LicenceAiWatch licenceAi,
                            SubscriptionService subscriptions, in.apnidukan.common.context.KiranaFacts kiranas,
                            ShopPhotos photos, BrandStore brands) {
        this.photos = photos;
        this.brands = brands;
        this.kiranas = kiranas;
        this.subscriptions = subscriptions;
        this.licences = licences;
        this.licenceAi = licenceAi;
        this.shopService = shopService;
        this.addressRequests = addressRequests;
        this.dashboardCounts = dashboardCounts;
        this.assignments = assignments;
        this.review = review;
        this.salons = salons;
        this.shops = shops;
        this.members = members;
        this.users = users;
        this.files = files;
        this.notifications = notifications;
        this.listeners = listeners;
        this.clock = clock;
    }

    /**
     * The dashboard: how many shops of each type are in each group. Kept 30 seconds in Redis (one count over every
     * shop for each admin page open is too much at tens of thousands of shops); a field-team decision clears it, so
     * the admin who decided sees the new counts at once. Owners' own steps (submitting, a pin moved) show within
     * 30 seconds. If Redis doesn't answer, the counts come straight from the database.
     */
    @Transactional(readOnly = true)
    public Map<ShopType, Map<ReviewGroup, Long>> dashboard(UUID adminId) {
        TeamRole role = requireAdmin(adminId);
        // A field agent's own businesses: a small index range, counted fresh (never shared through Redis)
        return role == TeamRole.FIELD_AGENT ? review.counts(adminId) : dashboardCounts.get();
    }

    /**
     * One page (50) of a group's shops, longest waiting first, after the cursor (null: the first page); `q` searches
     * shop number, names and owner phone. A field agent gets only their own (whatever {@code assignedTo} says); a
     * super admin may narrow it to one agent's ({@code assignedTo}) or to those nobody is assigned
     * ({@code unassigned}).
     */
    @Transactional(readOnly = true)
    public List<AdminShopResponse> list(UUID adminId, ShopType type, ReviewGroup group, String q,
                                        Instant afterSince, UUID afterId, UUID assignedTo, boolean unassigned) {
        TeamRole role = requireAdmin(adminId);
        requireSearchable(q);
        if (role == TeamRole.FIELD_AGENT) {
            assignedTo = adminId;
            unassigned = false;
        }
        List<UUID> ids = review.search(type, group, q,
                afterId == null ? null : new ShopReviewStore.Cursor(afterSince, afterId), assignedTo, unassigned);
        Map<UUID, Shop> byId = shops.findAllById(ids).stream().collect(Collectors.toMap(Shop::getId,
                Function.identity()));
        return views(ids.stream().map(byId::get).filter(Objects::nonNull).toList());
    }

    /** One shop with what changed since it was last approved and its timeline. 404 if there's no such shop. */
    @Transactional(readOnly = true)
    public AdminShopDetail detail(UUID adminId, UUID shopId) {
        assignments.requireCanSee(adminId, shopId);
        Shop shop = shops.findById(shopId).orElseThrow(() -> ApiException.notFound("Shop"));
        Snapshot approved = review.lastApproved(shopId).orElse(null);
        List<Change> changes = new ArrayList<>();
        Long moved = null;
        String oldOwnerPhoto = null;
        String oldShopPhoto = null;
        if (approved != null) {
            ShopDetails now = shop.details();
            change(changes, "name", "Shop name", approved.name(), now.name());
            change(changes, "ownerName", "Owner's name", approved.ownerName(), now.ownerName());
            change(changes, "addressLine", "Address", approved.addressLine(), now.addressLine());
            change(changes, "area", "Area", approved.area(), now.area());
            change(changes, "city", "City", approved.city(), now.city());
            change(changes, "pincode", "Pincode", approved.pincode(), now.pincode());
            if (approved.latitude().compareTo(now.latitude()) != 0
                    || approved.longitude().compareTo(now.longitude()) != 0) {
                moved = Math.round(metresBetween(approved.latitude().doubleValue(), approved.longitude().doubleValue(),
                        now.latitude().doubleValue(), now.longitude().doubleValue()));
                changes.add(new Change("location", "Pin on the map", approved.latitude() + ", " + approved.longitude(),
                        now.latitude() + ", " + now.longitude()));
            }
            change(changes, "gstin", "GSTIN", approved.gstin(), now.gstin());
            change(changes, "udyamNumber", "Udyam number", approved.udyamNumber(), now.udyamNumber());
            if (!Objects.equals(approved.ownerPhotoFileId(), shop.getOwnerPhotoFileId())) {
                changes.add(new Change("ownerPhoto", "Owner's photo", null, null));
                oldOwnerPhoto = existingLink(approved.ownerPhotoFileId());
            }
            if (!Objects.equals(approved.shopPhotoFileId(), shop.getShopPhotoFileId())) {
                changes.add(new Change("shopPhoto", "Shop's photo", null, null));
                oldShopPhoto = existingLink(approved.shopPhotoFileId());
            }
            if (!Objects.equals(approved.shopVideoFileId(), shop.getShopVideoFileId())) {
                changes.add(new Change("shopVideo", "Salon video", null, null));
            }
            if (!Objects.equals(approved.registrationDocFileId(), shop.getRegistrationDocFileId())
                    || !Objects.equals(approved.registrationDocType(),
                            shop.getRegistrationDocType() == null ? null : shop.getRegistrationDocType().name())) {
                changes.add(new Change("registrationDoc", "Registration document",
                        docLabel(approved.registrationDocType()), docLabel(shop.getRegistrationDocType())));
            }
        }
        AdminShopDetail.Salon salon = null;
        if (shop.getType() == ShopType.SALON) {
            SalonFacts.Size size = salons.size(shopId);
            SalonFacts.Profile profile = salons.profile(shopId);
            salon = new AdminShopDetail.Salon(size.barbers(), size.services(), profile.services(), profile.hours(),
                    profile.ratings(), profile.ratingAverage(), profile.registration());
        }
        AdminShopDetail.RegistrationDoc doc = shop.getRegistrationDocType() == null ? null
                : new AdminShopDetail.RegistrationDoc(shop.getRegistrationDocType(),
                        shop.getRegistrationDocType().label(), existingLink(shop.getRegistrationDocFileId()),
                        shop.getRegistrationDocCheckedAt(), shop.getLicenceCheckStatus(),
                        shop.getLicenceCheckReason(), shop.getLicenceNumber(), shop.getLicenceValidUntil(),
                        shop.getLicenceExtract() == null ? null : READ_JSON.readTree(shop.getLicenceExtract()),
                        shop.getLicenceCheckSince());
        TimelinePage timeline = timelinePage(shopId, null);
        // The salon video only here (the field team's shop page), never in lists or anything customers see
        String video = shop.getShopVideoFileId() == null ? null : existingLink(shop.getShopVideoFileId());
        AddressRequestView addressRequest = addressRequests.pending(shopId)
                .map(r -> AddressRequestService.view(r, users.language(r.requestedBy())))
                .orElse(null);
        AdminShopDetail.Kirana kirana = null;
        if (shop.getType() == ShopType.KIRANA) {
            in.apnidukan.common.context.KiranaFacts.ProductGaps gaps = shop.isEverApproved() ? null
                    : kiranas.productGaps(shopId);
            Optional<in.apnidukan.common.context.KiranaFacts.UpiId> upi = kiranas.upiId(shopId);
            kirana = new AdminShopDetail.Kirana(upi.map(in.apnidukan.common.context.KiranaFacts.UpiId::upiId)
                    .orElse(null), upi.map(in.apnidukan.common.context.KiranaFacts.UpiId::updatedAt).orElse(null),
                    kiranas.sellsFood(shopId), kiranas.fssai(shopId), gaps);
        }
        return new AdminShopDetail(views(List.of(shop)).get(0), salon, kirana, changes, moved, oldOwnerPhoto,
                oldShopPhoto,
                video, doc, addressRequest, timeline.items(), timeline.next(), photos.views(photos.now(shop)),
                photos.videoFromCamera(shop), shop.getType() != ShopType.SALON ? null
                        : new AdminShopDetail.Level(shop.salonLevel(), shop.salonLevelRequested(), shop.salonBrandName(),
                                shop.salonBranchName(), brands.find(shop.getBrandId()).orElse(null)));
    }

    /**
     * A shop's timeline, 50 entries a page, newest first, after the cursor (null: the newest, the same as the shop
     * page's). 404 if there's no such shop.
     */
    @Transactional(readOnly = true)
    public TimelinePage timeline(UUID adminId, UUID shopId, TimelineCursor after) {
        assignments.requireCanSee(adminId, shopId);
        if (!shops.existsById(shopId)) {
            throw ApiException.notFound("Shop");
        }
        return timelinePage(shopId, after);
    }

    private TimelinePage timelinePage(UUID shopId, TimelineCursor after) {
        int page = ShopReviewStore.TIMELINE_PAGE;
        List<ShopReviewStore.Event> events = review.timeline(shopId, after, page + 1);
        List<ShopReviewStore.Event> shown = events.size() > page ? events.subList(0, page) : events;
        ShopReviewStore.Event last = shown.isEmpty() ? null : shown.get(shown.size() - 1);
        return new TimelinePage(shown.stream()
                .map(e -> new TimelineEntry(e.at(), e.event(), e.byName(), e.byAdmin(), e.reason(), e.note(),
                        e.checklist(), e.reasonCodes(), e.ownerChecked()))
                .toList(), events.size() > page ? new TimelineNext(last.at(), last.seq()) : null);
    }

    /**
     * 400 VALIDATION_FAILED for a search of 1 or 2 letters: it would match most shops by name and read the trigram
     * index for nothing useful. A shop number ("7", "#42") of any length still works; phone digits need 3 anyway.
     */
    static void requireSearchable(String q) {
        String text = q == null ? "" : q.strip();
        if (!text.isEmpty() && text.codePointCount(0, text.length()) < 3 && !text.matches("#?\\d+")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("q", "type at least 3 letters"));
        }
    }

    /** A note on the shop's timeline for admins only (no decision). 404 if there's no such shop. */
    @Transactional
    public TimelineEntry addNote(UUID adminId, UUID shopId, String noteInput) {
        assignments.requireCanSee(adminId, shopId);
        if (!shops.existsById(shopId)) {
            throw ApiException.notFound("Shop");
        }
        requireNotOwnShop(adminId, shopId);
        String note = TextCleaner.clean(NOTE, noteInput);
        Instant now = now();
        review.addEvent(shopId, now, adminId, true, ShopEventType.NOTE, null, note, List.of());
        String by = users.find(Set.of(adminId)).values().stream().map(UserDirectory.Person::name).findFirst()
                .orElse(null);
        return new TimelineEntry(now, ShopEventType.NOTE, by, true, null, note, List.of());
    }

    /**
     * Sends a salon's trade licence for the automatic check again (a field agent for a business assigned to them, or a
     * super admin): the owner's details were fixed by the field team, or the AI got it wrong once. Counts towards the
     * salon's checks a day (past it, read tomorrow). Any status but CLOSED. 409 NO_DOCUMENT without one, 409
     * NOT_TRADE_LICENCE for a document of another kind (it is never sent to the AI), 409 SHOP_CHANGED.
     */
    @Transactional
    public AdminShopResponse recheckLicence(UUID adminId, UUID shopId, long version) {
        Shop shop = checked(adminId, shopId, version, "changed", false, ShopStatus.DRAFT, ShopStatus.PENDING_VISIT,
                ShopStatus.APPROVED, ShopStatus.SUSPENDED);
        if (shop.getRegistrationDocFileId() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_DOCUMENT", "This salon has no registration document.");
        }
        if (shop.getType() == ShopType.SALON) {
            throw new ApiException(HttpStatus.CONFLICT, "LICENCE_NOT_NEEDED",
                    "Salons don't need a trade licence any more, so it isn't checked.");
        }
        if (!shop.restartLicenceCheck(now())) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_TRADE_LICENCE", "Only a trade licence is checked; this is "
                    + "a " + shop.getRegistrationDocType().label().toLowerCase(java.util.Locale.ROOT) + ".");
        }
        save(shop);
        shopService.startCheck(shopId);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null, "Trade licence sent for checking again",
                List.of());
        return view(shop);
    }

    /**
     * Super admins: what the licence-reading AI has cost this credit period, against its budget, and whether
     * Anthropic is refusing our account now (out of credit, a wrong key or model). 403 for other admins.
     */
    @Transactional(readOnly = true)
    public LicenceAiWatch.Usage licenceAiUsage(UUID adminId) {
        assignments.requireSuperAdmin(adminId);
        return licenceAi.usage();
    }

    /**
     * Kiranas whose trade licence wasn't accepted, or has waited more than half an hour for its check (no AI key, the
     * AI down), longest first, at most 100 (super admins): to follow up with the owner or look at the AI.
     */
    @Transactional(readOnly = true)
    public List<AdminShopResponse> licencesToFollowUp(UUID adminId) {
        assignments.requireSuperAdmin(adminId);
        List<UUID> ids = licences.followUp(now().minus(java.time.Duration.ofMinutes(30)), 100);
        Map<UUID, Shop> byId = shops.findAllById(ids).stream().collect(Collectors.toMap(Shop::getId,
                Function.identity()));
        return views(ids.stream().map(byId::get).filter(Objects::nonNull).toList());
    }

    /**
     * Takes a wrong, someone else's or expired registration document off the salon, with the reason the owner is told:
     * no "Licensed" badge from now on. Any status but CLOSED (a field agent only for a business assigned to them). 409
     * NO_DOCUMENT without one, 409 SHOP_CHANGED if the owner changed the shop since the page was loaded. The salon's
     * status doesn't change.
     */
    @Transactional
    public AdminShopResponse removeDocument(UUID adminId, UUID shopId, long version, String reasonInput) {
        Shop shop = checked(adminId, shopId, version, "changed", false, ShopStatus.DRAFT, ShopStatus.PENDING_VISIT,
                ShopStatus.APPROVED, ShopStatus.SUSPENDED);
        if (shop.getRegistrationDocFileId() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_DOCUMENT", "This salon has no registration document.");
        }
        String reason = TextCleaner.clean(REASON, reasonInput);
        RegistrationDocType type = shop.getRegistrationDocType();
        String label = type.label();
        shop.setRegistrationDoc(null, null, now());
        save(shop);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null,
                "Registration document removed (" + label + "): " + reason, List.of());
        tellOwner(shop, "SHOP_DOCUMENT_REMOVED", "Trade licence removed",
                "We removed the " + label.toLowerCase(java.util.Locale.ROOT) + " from " + shop.details().name() + ": "
                        + reason + " " + afterRemoval(shop.getStatus()),
                shop.getStatus() == ShopStatus.DRAFT ? "/register/photos" : "/setup/document",
                Text.of("SHOP_DOCUMENT_REMOVED", Map.of("doc", Text.of("doc." + type.name()),
                        "name", shop.details().name(), "reason", reason, "after", afterRemovalText(shop.getStatus()))));
        return view(shop);
    }

    /** afterRemoval as a text, in the owner's language. */
    static Text afterRemovalText(ShopStatus status) {
        return Text.of(switch (status) {
            case APPROVED -> "removed.afterApproved";
            case DRAFT -> "removed.afterDraft";
            default -> "removed.afterOther";
        });
    }

    /** What a removed licence means for the salon now, and where to add the right one. */
    static String afterRemoval(ShopStatus status) {
        return switch (status) {
            case APPROVED -> "Your salon stays open for bookings. Add the right one in Salon → Trade licence.";
            case DRAFT -> "You can add the right one in your registration, under Photos.";
            default -> "Nothing else changes. Add the right one in Salon → Trade licence.";
        };
    }

    /**
     * Approves a shop after the visit: PENDING_VISIT, or a live shop waiting for its re-check (it stays live; its
     * changes count as checked). The owner's waiting address change request is approved with it: the new address and
     * pin are the shop's from now on (as changeAddress; the owner is told).
     * Decline the request first (declineAddressRequest) to approve the rest without it. {@code version} is the one shown in the list the field team checked: if the owner
     * changed anything since (photos, address), 409 SHOP_CHANGED, so nothing unchecked is approved. 409 WRONG_STATUS
     * from any other status (a live shop with nothing to re-check too); 409 PRODUCTS_NOT_READY for a kirana whose
     * owner hasn't finished adding its products; 404 if there's no such shop.
     */
    @Transactional
    public AdminShopResponse approve(UUID adminId, UUID shopId, long version, String noteInput) {
        return approve(adminId, shopId, version, noteInput, null);
    }

    /**
     * @param sameOwner the approver compared the owner's photo with him, on a call or the video: needed (true) for a salon
     *                  whose owner's photo nobody approved yet, else 409 OWNER_NOT_CHECKED. The photo is asked for only for
     *                  this. 409 PHOTOS_NOT_CHECKED while a photo sent back is still there; 409 BRAND_NOT_LINKED when a
     *                  brand level was asked for and nobody linked the brand. Approved, every photo counts as checked and
     *                  the level asked for is the salon's
     */
    @Transactional
    public AdminShopResponse approve(UUID adminId, UUID shopId, long version, String noteInput, Boolean sameOwner) {
        assignments.lockForAssignment();   // first: an approved new address may change the pincode
        Shop shop = checkedWaiting(adminId, shopId, version, "approved");
        if (!shop.visitBookable()) {
            // A kirana's products are checked at the visit: none set up yet, nothing to check
            throw new ApiException(HttpStatus.CONFLICT, "PRODUCTS_NOT_READY", "The owner hasn't finished adding the "
                    + "shop's products yet. The visit is booked when they have.");
        }
        if (shop.getType() == ShopType.KIRANA && !shop.isEverApproved()) {
            // Products added after the owner finished need their count and picture too, before the first approval
            in.apnidukan.common.context.KiranaFacts.ProductGaps gaps = kiranas.productGaps(shopId);
            if (!gaps.none()) {
                long toDo = gaps.noPicture() - gaps.checking();
                String what = gaps.active() == 0 ? "The shop has no products in the app"
                        : String.join(", ", java.util.stream.Stream.of(
                                gaps.uncounted() == 0 ? null : gaps.uncounted() == 1 ? "1 product has no count"
                                        : gaps.uncounted() + " products have no count",
                                toDo <= 0 ? null : toDo == 1 ? "1 product has no photo"
                                        : toDo + " products have no photo",
                                gaps.checking() == 0 ? null : gaps.checking() == 1
                                        ? "1 photo is still being checked (try again in a few minutes)"
                                        : gaps.checking() + " photos are still being checked (try again in a few "
                                        + "minutes)").filter(Objects::nonNull).toList());
                throw new ApiException(HttpStatus.CONFLICT, "PRODUCTS_INCOMPLETE", what + (gaps.active() == 0
                        || gaps.uncounted() + toDo > 0 ? ". Ask the owner to finish in the app first." : "."),
                        Map.of("uncounted", gaps.uncounted(), "noPicture", gaps.noPicture(), "checking",
                                gaps.checking(), "products", gaps.products()));
            }
        }
        boolean wasLive = shop.getStatus() == ShopStatus.APPROVED;
        String note = optionalNote(noteInput);
        Boolean ownerChecked = null;
        if (shop.getType() == ShopType.SALON) {
            if (photos.now(shop).stream().anyMatch(p -> p.kind() == PhotoKind.OWNER && p.state() != PhotoState.OK)) {
                if (!Boolean.TRUE.equals(sameOwner)) {
                    throw new ApiException(HttpStatus.CONFLICT, "OWNER_NOT_CHECKED", "Compare the owner's photo first: is it "
                            + "the same person as on our call or video? Tick it when it is.");
                }
                ownerChecked = true;
            }
            if (shop.salonLevelRequested() != null) {
                requireBrandFor(shop, shop.salonLevelRequested());
                shop.setLevel(shop.salonLevelRequested(), now());
            }
        }
        photos.approve(shop, now());
        shop.approve(now());
        save(shop);   // the row is locked from here: the owner's request can't change under us
        listeners.forEach(l -> l.approved(shopId));
        // A salon's first approval: its free trial starts (later ones keep the trial it had)
        java.util.Optional<java.time.Instant> trialEnds = subscriptions.startTrial(shop);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.APPROVED, null, note, List.of(), List.of(),
                ownerChecked);
        if (shop.getType() == in.apnidukan.shops.domain.ShopType.KIRANA) {
            kiranas.shareCheckedPhotos(shopId);   // its photos checked while registering may now be shared
        }
        // After approving: no longer waiting, so a new pincode doesn't send it to another agent's visit list
        addressRequests.pending(shopId).ifPresent(r -> applyAddressRequest(adminId, shop, r));
        dashboardCounts.clearAfterCommit();
        String name = shop.details().name();
        // The three plans' prices from the catalogue (₹1,999: Indian grouping), for the trial line (Pooja 9fb6545 §5)
        String start = in.apnidukan.common.notify.IndianRupees.format(
                subscriptions.priceOf(in.apnidukan.shops.domain.Plan.START));
        String grow = in.apnidukan.common.notify.IndianRupees.format(
                subscriptions.priceOf(in.apnidukan.shops.domain.Plan.GROW));
        String pro = in.apnidukan.common.notify.IndianRupees.format(
                subscriptions.priceOf(in.apnidukan.shops.domain.Plan.PRO));
        if (wasLive) {
            tellOwner(shop, "SHOP_RECHECKED", "Your changes are checked",
                    "Our field team checked the changes to " + name + ". Nothing more to do.",
                    Text.of("SHOP_RECHECKED", Map.of("name", name)));
        } else if (shop.getType() == in.apnidukan.shops.domain.ShopType.SALON) {
            tellOwner(shop, "SHOP_APPROVED", "Your salon is live",
                    name + " is approved. Customers nearby can find it now."
                            + trialEnds.map(ends -> " Your free trial, with everything in Clozest Pro, runs until "
                                    + SubscriptionService.day(ends) + ". "
                                    + "Before then, pick your plan in Subscription: "
                                    + "Clozest Start ₹" + start + ", Clozest Grow ₹" + grow + " or Clozest Pro ₹" + pro
                                    + " a month. Nothing to pay now.")
                                    .orElse(""),
                    Text.of("SALON_APPROVED", Map.of("name", name, "trial", trialEnds.<Object>map(ends ->
                            Text.of("SHOP_APPROVED.trialPlan", Map.of("day", SubscriptionService.dayValue(ends),
                                    "start", start, "grow", grow, "pro", pro))).orElse(""))));
        } else {
            tellOwner(shop, "SHOP_APPROVED", "Your shop is live",
                    name + " is approved. Customers nearby can find it now.",
                    Text.of("SHOP_APPROVED", Map.of("name", name, "trial", "")));
        }
        return view(shop);
    }

    /**
     * Like checked, for approve and send back: the shop must be waiting for a visit (PENDING_VISIT, or a live shop's
     * re-check). Checked before the version, as the status is in checked: a live shop another admin approved first
     * answers 409 WRONG_STATUS (nothing waits any more), not SHOP_CHANGED.
     */
    private Shop checkedWaiting(UUID adminId, UUID shopId, long version, String what) {
        assignments.requireCanDecide(adminId, shopId);
        // Its row locked and read fresh: the licence check's answer (plain SQL, no new version) written a moment ago
        // is in what this saves, never undone or broken by a stale copy
        Shop shop = shops.lockById(shopId).orElseThrow(() -> ApiException.notFound("Shop"));
        requireNotOwnShop(adminId, shopId);
        if (!shop.waitingForVisit()) {
            throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS",
                    "A shop that is " + shop.getStatus() + (shop.getStatus() == ShopStatus.APPROVED
                            ? " with nothing waiting for a check" : "") + " can't be " + what
                            + ". Someone may have decided already; reload.", Map.of("status", shop.getStatus().name()));
        }
        if (shop.getVersion() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "SHOP_CHANGED",
                    "The shop changed after you loaded it. Reload and check the new details first.");
        }
        return shop;
    }

    /**
     * The visit didn't pass but the shop can fix it: PENDING_VISIT → DRAFT with the reason; the owner fixes it and
     * submits again. Bookings already made (a reinstated salon) stay; suspend instead to cancel them. A live shop's
     * re-check is never sent back (that would strand its team and its bookings): askToFix.
     */
    @Transactional
    public AdminShopResponse reject(UUID adminId, UUID shopId, long version, String reasonInput, String noteInput,
                                    Collection<VisitIssue> checklist) {
        return reject(adminId, shopId, version, reasonInput, noteInput, checklist, null);
    }

    /**
     * @param reasonCodes the fixed reasons (ReviewReason names) the owner is shown in his language; with them the
     *                    reason (the owner's note) is optional (see {@link #reasons})
     */
    @Transactional
    public AdminShopResponse reject(UUID adminId, UUID shopId, long version, String reasonInput, String noteInput,
                                    Collection<VisitIssue> checklist, List<String> reasonCodes) {
        return reject(adminId, shopId, version, reasonInput, noteInput, checklist, reasonCodes, null);
    }

    /**
     * @param marked the photos the owner must take again, each with its reasons (ShopPhotos.marked); with some, the other
     *               reasons and the words are optional. The photos not marked are fine now, except the owner's own. Null (an
     *               admin website from before): nothing is said of any photo
     */
    @Transactional
    public AdminShopResponse reject(UUID adminId, UUID shopId, long version, String reasonInput, String noteInput,
                                    Collection<VisitIssue> checklist, List<String> reasonCodes,
                                    List<ShopPhotos.Marked> marked) {
        Reasons own = reasonsWith(marked, reasonCodes, reasonInput);
        Shop shop = checked(adminId, shopId, version, "sent back", false, ShopStatus.PENDING_VISIT);
        Reasons reasons = own.and(decidePhotos(shop, marked));
        String note = optionalNote(noteInput);
        shop.reject(reasons.words(), reasons.codes(), now());
        save(shop);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.SENT_BACK, reasons.words(), note,
                issues(checklist), reasons.codes());
        dashboardCounts.clearAfterCommit();
        String name = shop.details().name();
        boolean salon = shop.getType() == in.apnidukan.shops.domain.ShopType.SALON;
        tellOwner(shop, "SHOP_NOT_APPROVED", salon ? "Your salon needs a change" : "Your shop needs a change",
                name + " wasn't approved yet: " + reasons.english() + " Fix it in the app and submit again.",
                Text.of(salon ? "SALON_NOT_APPROVED" : "SHOP_NOT_APPROVED", Map.of("name", name, "reason", reasons.value())));
        return view(shop);
    }

    /**
     * A live shop's re-check needs a fix from the owner: it stays as it is (live) and keeps its place in the queue, the owner is told the reason (statusReason, until he changes
     * something or the field team approves). Same rules as approve; 409 WRONG_STATUS for anything but a live shop
     * waiting for its re-check (a first visit is sent back instead).
     */
    @Transactional
    public AdminShopResponse askToFix(UUID adminId, UUID shopId, long version, String reasonInput, String noteInput,
                                      Collection<VisitIssue> checklist) {
        return askToFix(adminId, shopId, version, reasonInput, noteInput, checklist, null);
    }

    /** @param reasonCodes as for reject */
    @Transactional
    public AdminShopResponse askToFix(UUID adminId, UUID shopId, long version, String reasonInput, String noteInput,
                                      Collection<VisitIssue> checklist, List<String> reasonCodes) {
        return askToFix(adminId, shopId, version, reasonInput, noteInput, checklist, reasonCodes, null);
    }

    /** @param marked as for reject: a photo not marked shows to customers from now on */
    @Transactional
    public AdminShopResponse askToFix(UUID adminId, UUID shopId, long version, String reasonInput, String noteInput,
                                      Collection<VisitIssue> checklist, List<String> reasonCodes,
                                      List<ShopPhotos.Marked> marked) {
        Reasons own = reasonsWith(marked, reasonCodes, reasonInput);
        Shop shop = checkedWaiting(adminId, shopId, version, "asked for a fix");
        if (shop.getStatus() != ShopStatus.APPROVED) {
            throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS", "A shop that is " + shop.getStatus()
                    + " is sent back, not asked for a fix.", Map.of("status", shop.getStatus().name()));
        }
        Reasons reasons = own.and(decidePhotos(shop, marked));
        String note = optionalNote(noteInput);
        shop.askToFix(reasons.words(), reasons.codes(), now());
        save(shop);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.FIX_ASKED, reasons.words(), note,
                issues(checklist), reasons.codes());
        tellOwner(shop, "SHOP_FIX_ASKED", "Please fix your change", "Our field team checked the changes to "
                + shop.details().name() + ": " + reasons.english() + " Fix it in the Salon tab → Salon details (or "
                + "Photos and video). Your salon stays live.", "/setup",
                Text.of("SHOP_FIX_ASKED", Map.of("name", shop.details().name(), "reason", reasons.value())));
        return view(shop);
    }

    /**
     * The field team changes a shop's address or pin (the owner can't once it was verified, Shop.addressLocked): any
     * status but CLOSED, a field agent only for a business assigned to them, never their own. No re-check (they
     * checked it); a note on the timeline with the old and new address; the owner is told. 409 SHOP_CHANGED /
     * WRONG_STATUS as for a decision; 400 VALIDATION_FAILED for a field the owner's edit would refuse.
     */
    @Transactional
    public AdminShopResponse changeAddress(UUID adminId, UUID shopId, long version, String addressLine, String area,
                                          String city, String pincode, java.math.BigDecimal latitude,
                                          java.math.BigDecimal longitude) {
        assignments.lockForAssignment();   // first: a new pincode may assign it to another field agent
        Shop shop = checked(adminId, shopId, version, "changed", false, ShopStatus.DRAFT, ShopStatus.PENDING_VISIT,
                ShopStatus.APPROVED, ShopStatus.SUSPENDED);
        ShopDetails old = shopService.moveByFieldTeam(shop, addressLine, area, city, pincode, latitude, longitude);
        // The field team set it themselves (the row is locked by the save above): the owner's waiting request is
        // answered, not applied later over this; a re-check started only by it ends. Nothing changed: it stays.
        if (old != null && addressRequests.decide(shopId, "CANCELLED", null, adminId, now())) {
            shopService.endRecheckIfNothingLeft(shop);
            save(shop);
        }
        if (old != null) {
            ShopDetails now = shop.details();
            review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null, "Address changed by the field "
                    + "team: " + addressText(old) + " → " + addressText(now), List.of());
            dashboardCounts.clearAfterCommit();
            tellOwner(shop, "SHOP_ADDRESS_CHANGED", "Your address is updated", "Our field team changed the address "
                    + "of " + now.name() + " to " + addressText(now) + ". Customers see the new one now.",
                    Text.of("SHOP_ADDRESS_CHANGED", Map.of("name", now.name(), "address", addressText(now))));
        }
        return view(shop);
    }

    /** The owner's request becomes the shop's address (approve); the timeline and the owner say so. */
    private void applyAddressRequest(UUID adminId, Shop shop, AddressRequestStore.Request r) {
        addressRequests.decide(shop.getId(), "APPROVED", null, adminId, now());
        ShopDetails old = shopService.moveByFieldTeam(shop, r.addressLine(), r.area(), r.city(), r.pincode(),
                r.latitude(), r.longitude());
        if (old != null) {
            ShopDetails now = shop.details();
            review.addEvent(shop.getId(), now(), adminId, true, ShopEventType.NOTE, null, "Address change approved: "
                    + addressText(old) + " → " + addressText(now), List.of());
            tellOwner(shop, "SHOP_ADDRESS_CHANGED", "Your new address is approved", "Our field team approved the new "
                    + "address of " + now.name() + ": " + addressText(now) + ". Customers see it now.",
                    Text.of("SHOP_ADDRESS_APPROVED", Map.of("name", now.name(), "address", addressText(now))));
        }
    }

    /**
     * The field team declines the owner's waiting address change request, with the reason he is told: the shop keeps
     * its address. A live shop still waits for its re-check if something else changed too (approve it for those);
     * otherwise it stops waiting. Any status
     * but CLOSED, as changeAddress; 409 NO_ADDRESS_REQUEST when none waits (the owner took it back, or someone decided
     * already).
     */
    @Transactional
    public AdminShopResponse declineAddressRequest(UUID adminId, UUID shopId, long version, String reasonInput) {
        return declineAddressRequest(adminId, shopId, version, reasonInput, null);
    }

    /** @param reasonCodes as for reject */
    @Transactional
    public AdminShopResponse declineAddressRequest(UUID adminId, UUID shopId, long version, String reasonInput,
                                                   List<String> reasonCodes) {
        return declineAddressRequest(adminId, shopId, version, reasonInput, reasonCodes, REASON.name());
    }

    /**
     * @param reasonCodes as for reject
     * @param wordsField  the request's field the words came in ("note", or "reason" from an older admin app): a
     *                    400 about the words names it
     */
    @Transactional
    public AdminShopResponse declineAddressRequest(UUID adminId, UUID shopId, long version, String reasonInput,
                                                   List<String> reasonCodes, String wordsField) {
        Reasons reasons = reasons(reasonCodes, reasonInput, wordsField);
        Shop shop = checked(adminId, shopId, version, "changed", false, ShopStatus.DRAFT, ShopStatus.PENDING_VISIT,
                ShopStatus.APPROVED, ShopStatus.SUSPENDED);
        shop.touch(now());
        save(shop);   // the row is locked from here
        if (!addressRequests.decide(shopId, "DECLINED", reasons.words(), reasons.codes(), adminId, now())) {
            throw new ApiException(HttpStatus.CONFLICT, "NO_ADDRESS_REQUEST",
                    "No address change waits for this shop any more. Reload.");
        }
        shopService.endRecheckIfNothingLeft(shop);   // the address was all there was to check: done
        save(shop);
        dashboardCounts.clearAfterCommit();
        // Only the typed words go in the note (VARCHAR 500): the picked reasons are in reason_codes (many of them
        // in words, with the words, would not fit). Words alone (an older admin app): the same note as before.
        review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null,
                "Address change declined" + (reasons.words() == null ? "" : ": " + reasons.words()), List.of(),
                reasons.codes());
        tellOwner(shop, "SHOP_ADDRESS_DECLINED", "Your new address wasn't approved", "Our field team didn't approve "
                + "the new address of " + shop.details().name() + ": " + reasons.english() + " Your address stays as "
                + "it was; you can ask again in the Salon tab → Salon details.", "/setup/address",
                Text.of("SHOP_ADDRESS_DECLINED", Map.of("name", shop.details().name(), "reason", reasons.value())));
        return view(shop);
    }

    private static String addressText(ShopDetails d) {
        return d.addressLine() + ", " + d.area() + ", " + d.city() + " " + d.pincode();
    }

    /**
     * Off the app (APPROVED, or PENDING_VISIT found shut or fake at its visit): customers can't find it, and a
     * salon's upcoming online bookings are cancelled with a message to each customer (ShopChangeListener.suspended).
     */
    @Transactional
    public AdminShopResponse suspend(UUID adminId, UUID shopId, long version, String reasonInput, String noteInput,
                                     Collection<VisitIssue> checklist) {
        Shop shop = checked(adminId, shopId, version, "suspended", true, ShopStatus.APPROVED,
                ShopStatus.PENDING_VISIT);
        String reason = TextCleaner.clean(REASON, reasonInput);
        String note = optionalNote(noteInput);
        shop.suspend(reason, now());
        save(shop);   // the row is now locked: bookings in progress have finished, new ones see SUSPENDED
        // An address change waiting is dropped: after a suspension the shop is visited again from scratch
        addressRequests.decide(shopId, "CANCELLED", null, adminId, now());
        review.addEvent(shopId, now(), adminId, true, ShopEventType.SUSPENDED, reason, note, issues(checklist));
        dashboardCounts.clearAfterCommit();
        listeners.forEach(l -> l.suspended(shop.getId()));
        tellOwner(shop, "SHOP_SUSPENDED", "Your shop is off the app",
                shop.details().name() + " is hidden from customers: " + reason + " Contact Clozest to fix this.",
                Text.of("SHOP_SUSPENDED", Map.of("name", shop.details().name(), "reason", reason)));
        return view(shop);
    }

    /**
     * SUSPENDED → PENDING_VISIT: back in the visit list; it goes live when the field team approves it after
     * checking it again. Cancelled bookings stay cancelled.
     */
    @Transactional
    public AdminShopResponse reinstate(UUID adminId, UUID shopId, long version, String noteInput) {
        assignments.lockForAssignment();   // first: it is assigned below, after its row is locked
        Shop shop = checked(adminId, shopId, version, "reinstated", true, ShopStatus.SUSPENDED);
        String note = optionalNote(noteInput);
        shop.reinstate(now());
        save(shop);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.REINSTATED, null, note, List.of());
        assignments.startedWaiting(shopId, "REINSTATED");
        dashboardCounts.clearAfterCommit();
        // A kirana still adding its products is told so, in English for now (kirana messages aren't texts yet)
        tellOwner(shop, "SHOP_REINSTATED", "Your shop will be checked again", shop.details().name()
                + (shop.visitBookable() ? " is no longer suspended. Our team will visit; it goes live once approved."
                : " is no longer suspended. Finish adding your products in the app: then our team will visit, and "
                + "it goes live once approved."),
                shop.visitBookable() ? Text.of("SHOP_REINSTATED", Map.of("name", shop.details().name())) : null);
        return view(shop);
    }

    /**
     * The shop, if it is what the field team saw (same version) and in a status this decision applies to, and this
     * admin may decide on it: a field agent only on one assigned to them, a super admin on any;
     * {@code superAdminOnly} for suspending and reinstating. The shop's row is locked first, so a reassignment can't
     * slip in between this check and the decision.
     */
    private Shop checked(UUID adminId, UUID shopId, long version, String what, boolean superAdminOnly,
                         ShopStatus... allowed) {
        if (superAdminOnly) {
            assignments.requireSuperAdmin(adminId);
        }
        assignments.requireCanDecide(adminId, shopId);
        // Its row locked and read fresh: the licence check's answer (plain SQL, no new version) written a moment ago
        // is in what this saves, never undone or broken by a stale copy
        Shop shop = shops.lockById(shopId).orElseThrow(() -> ApiException.notFound("Shop"));
        requireNotOwnShop(adminId, shopId);
        // Status first: when another admin decided meanwhile, say so (not "the owner changed it")
        if (!java.util.Arrays.asList(allowed).contains(shop.getStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS",
                    "A shop that is " + shop.getStatus() + " can't be " + what + ". Someone may have decided "
                            + "already; reload.", Map.of("status", shop.getStatus().name()));
        }
        if (shop.getVersion() != version) {
            throw new ApiException(HttpStatus.CONFLICT, "SHOP_CHANGED",
                    "The shop changed after you loaded it. Reload and check the new details first.");
        }
        return shop;
    }

    private void save(Shop shop) {
        try {
            shops.saveAndFlush(shop);
        } catch (ObjectOptimisticLockingFailureException e) {
            throw new ApiException(HttpStatus.CONFLICT, "SHOP_CHANGED", "The shop changed in between. Try again.");
        }
    }

    /**
     * A message to the shop's owner, in the same transaction as the decision: the English here, and the same as a
     * text of notices/*.properties for an owner who reads another language.
     */
    private void tellOwner(Shop shop, String type, String title, String body, Text text) {
        tellOwner(shop, type, title, body, "/shops/me", text);
    }

    /** @param url the partner app's page the message opens */
    private void tellOwner(Shop shop, String type, String title, String body, String url, Text text) {
        members.findByShopIdOrderByCreatedAtAscIdAsc(shop.getId()).stream()
                .filter(m -> m.getRole() == ShopRole.OWNER)
                .forEach(m -> {
                    Notice notice = new Notice(m.getUserId(), type, null, shop.getUpdatedAt(), title, body, url,
                            Map.of());
                    notifications.queue(text == null ? notice : notice.in(text.key(), text.values()));
                });
    }

    /** What was marked on the shop's photos, done; the general reasons that say the same, for older apps. */
    private List<String> decidePhotos(Shop shop, List<ShopPhotos.Marked> marked) {
        if (marked == null) {
            return List.of();
        }
        List<in.apnidukan.shops.repo.ShopPhotoStore.Photo> now = photos.now(shop);
        Map<UUID, List<String>> byPhoto = ShopPhotos.marked(marked, now);
        photos.decide(shop, now, byPhoto, now());
        return ShopPhotos.general(byPhoto, now);
    }

    /** reasons(), which may be empty when a photo is marked: that says it. */
    private static Reasons reasonsWith(List<ShopPhotos.Marked> marked, List<String> codes, String words) {
        boolean nothingElse = (codes == null || codes.isEmpty()) && (words == null || words.isBlank());
        return marked != null && !marked.isEmpty() && nothingElse ? new Reasons(List.of(), null) : reasons(codes, words);
    }

    /**
     * Our team sets a salon's level (any status but CLOSED; a field agent for a business assigned to them, never their own):
     * also a brand level the owner asked for, or another instead of it. The owner is told when it isn't what he said. 409
     * BRAND_NOT_LINKED for a brand level before its brand is linked; SHOP_CHANGED / WRONG_STATUS as every decision.
     */
    @Transactional
    public AdminShopResponse setLevel(UUID adminId, UUID shopId, long version, SalonLevel level) {
        if (level.isBrand()) {
            assignments.requireSuperAdmin(adminId);   // a brand level only by a super admin (Nikhil's M2)
        }
        Shop shop = salonToSet(adminId, shopId, version);
        requireBrandFor(shop, level);
        SalonLevel before = shop.salonLevelRequested() != null ? shop.salonLevelRequested() : shop.salonLevel();
        if (level == before && shop.salonLevelRequested() == null) {
            return view(shop);
        }
        shop.setLevel(level, now());
        shopService.endRecheckIfNothingLeft(shop);   // a brand he asked for was all that waited
        save(shop);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null, "Level set to " + level.label()
                + (before == null ? "" : " (the owner's: " + before.label() + ")"), List.of());
        if (level != before) {
            String name = shop.details().name();
            String was = before == null ? "" : " (it was " + before.label() + ")";
            tellOwner(shop, "SHOP_LEVEL_CHANGED", "Your salon's level changed", "We set the level of " + name + " to "
                            + level.label() + was + ". Questions? Write to us in the app.", "/setup",
                    Text.of("SHOP_LEVEL_CHANGED", Map.of("name", name, "level", Text.of("level." + level.name()), "was",
                            before == null ? "" : Text.of("SHOP_LEVEL_CHANGED.was", Map.of("level",
                                    Text.of("level." + before.name()))))));
        }
        return view(shop);
    }

    /** Our team links a salon to its brand (null: to none, 409 BRAND_NEEDED while its level is a brand's). 404 no such brand. */
    @Transactional
    public AdminShopResponse linkBrand(UUID adminId, UUID shopId, long version, UUID brandId) {
        assignments.requireSuperAdmin(adminId);   // linking or unlinking a branch: super admins only (Nikhil's M2)
        Shop shop = salonToSet(adminId, shopId, version);
        in.apnidukan.shops.domain.Brand brand = brandId == null ? null
                : brands.find(brandId).orElseThrow(() -> ApiException.notFound("Brand"));
        if (brand == null && shop.salonLevel() != null && shop.salonLevel().isBrand()) {
            throw new ApiException(HttpStatus.CONFLICT, "BRAND_NEEDED", "Set another level first: customers see this salon as "
                    + shop.salonLevel().label() + ".");
        }
        if (!Objects.equals(brandId, shop.getBrandId())) {
            shop.linkBrand(brandId, now());
            save(shop);
            review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null, brand == null ? "Not linked to a brand now"
                    : "Linked to the brand " + brand.name(), List.of());
        }
        return view(shop);
    }

    /**
     * The salon is of no brand: one the owner asked for is refused, a linked one taken off, with the level that carried it; an ordinary level
     * of before price groups stays, for older apps. He is told what customers see, nothing of levels. Nothing of a brand there: nothing happens.
     */
    @Transactional
    public AdminShopResponse noBrand(UUID adminId, UUID shopId, long version) {
        assignments.requireSuperAdmin(adminId);
        Shop shop = salonToSet(adminId, shopId, version);
        if (!shop.salonHasBrandLevel() && shop.getBrandId() == null && shop.salonBrandName() == null && shop.salonBranchName() == null) {
            return view(shop);
        }
        boolean refused = shop.salonLevelRequested() != null;
        String words = shop.salonBrandName();
        shop.noBrand(now());
        shopService.endRecheckIfNothingLeft(shop);   // a brand he asked for was all that waited
        save(shop);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null, (refused ? "Brand refused" : "Brand taken off")
                + (words == null ? "" : " (the owner's words: " + words + ")"), List.of());
        String name = shop.details().name();
        tellOwner(shop, "SHOP_BRAND_CHANGED", "Your salon's brand", "Customers see " + name + " without a brand name. Not right? Write to us in "
                + "the app.", "/setup/kind", Text.of("SHOP_BRAND_CHANGED", Map.of("name", name)));
        return view(shop);
    }

    /** Brands whose name holds these words (2 letters or more), at most 20. For the whole team that checks businesses. */
    @Transactional(readOnly = true)
    public List<in.apnidukan.shops.domain.Brand> brands(UUID adminId, String q) {
        requireAdmin(adminId);
        if (q == null || q.strip().length() < 2) {
            throw invalid("q", "type at least 2 letters");
        }
        return brands.search(q, 20);
    }

    /** A new brand. 409 BRAND_EXISTS (details.id) when there is one with this name, whatever its capitals and spaces. */
    @Transactional
    public in.apnidukan.shops.domain.Brand addBrand(UUID adminId, String nameInput) {
        assignments.requireSuperAdmin(adminId);   // a new brand: super admins only (Nikhil's M2)
        String name = TextCleaner.clean(new TextField("name", 2, 60), nameInput == null ? "" : nameInput);
        UUID id = brands.add(name, adminId, now()).orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "BRAND_EXISTS",
                "This brand is there already.", Map.of("id", brands.byName(name).map(UUID::toString).orElse(""))));
        return brands.find(id).orElseThrow();
    }

    private Shop salonToSet(UUID adminId, UUID shopId, long version) {
        Shop shop = checked(adminId, shopId, version, "changed", false, ShopStatus.DRAFT, ShopStatus.PENDING_VISIT,
                ShopStatus.APPROVED, ShopStatus.SUSPENDED);
        if (shop.getType() != ShopType.SALON) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_A_SALON", "Only a salon has a level and a brand.");
        }
        return shop;
    }

    private static void requireBrandFor(Shop shop, SalonLevel level) {
        if (level.isBrand() && shop.getBrandId() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "BRAND_NOT_LINKED", "Link the salon to its brand first, or set another "
                    + "level.");
        }
    }

    /**
     * What the field team asks the owner to fix: fixed reasons (ReviewReason names, each once, in the order picked)
     * and/or their words (the old "reason" field, now the owner's note: optional with reasons).
     * @param words the words, cleaned; null when there are none
     */
    record Reasons(List<String> codes, String words) {

        /** With these codes first, each once. */
        Reasons and(List<String> more) {
            java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(more);
            all.addAll(codes);
            return new Reasons(List.copyOf(all), words);
        }

        /** The reasons for the message's text: "the licence has expired, the PIN code is wrong." and the words. */
        Object value() {
            List<Text> listed = codes.stream().filter(c -> !ReviewReason.OTHER.name().equals(c))
                    .map(c -> Text.of("reason." + c)).toList();
            if (listed.isEmpty()) {
                return words;   // the words alone, as before reasons existed (an older admin app)
            }
            return Text.of("review.reasons", Map.of("list", listed, "note", words == null ? "" : " " + words));
        }

        /**
         * value() in English: the words alone exactly as before when no fixed reason is picked. A reason without its
         * reason.* text in en.properties (a gap the enum test catches) never fails the decision: its name instead.
         */
        String english() {
            Object v = value();
            if (!(v instanceof Text t)) {
                return words;
            }
            return NoticeTexts.render(Language.EN, t.key(), t.values()).orElseGet(() -> {
                LoggerFactory.getLogger(ShopAdminService.class)
                        .warn("notices/en.properties lacks a text for the reasons {}", codes);
                List<String> listed = codes.stream().filter(c -> !ReviewReason.OTHER.name().equals(c)).toList();
                String list = listed.isEmpty() ? "" : String.join(", ", listed) + ".";
                return list.isEmpty() ? (words == null ? "" : words) : list + (words == null ? "" : " " + words);
            });
        }
    }

    /**
     * 400 VALIDATION_FAILED: reasonCodes with a name not in ReviewReason (details.reasonCodes); no reasonCodes and no
     * reason (details.reason, the old rule); OTHER without a reason (the owner must be told what).
     */
    static Reasons reasons(List<String> codesInput, String wordsInput) {
        return reasons(codesInput, wordsInput, REASON.name());
    }

    /** reasons() with the words checked as the request's field {@code wordsField} (a 400 names it). */
    static Reasons reasons(List<String> codesInput, String wordsInput, String wordsField) {
        TextField field = new TextField(wordsField, REASON.minLength(), REASON.maxLength());
        List<String> codes = new ArrayList<>();
        if (codesInput != null) {
            if (codesInput.size() > ReviewReason.values().length) {
                throw invalid("reasonCodes", "at most " + ReviewReason.values().length + " reasons");
            }
            for (String code : codesInput) {
                ReviewReason r;
                try {
                    r = ReviewReason.valueOf(code == null ? "" : code);
                } catch (IllegalArgumentException unknown) {
                    throw invalid("reasonCodes", "unknown reason: " + code);
                }
                if (!codes.contains(r.name())) {
                    codes.add(r.name());
                }
            }
        }
        if (codes.isEmpty()) {
            // An older admin app (no reasonCodes): the reason is required, as it always was
            return new Reasons(List.of(), TextCleaner.clean(field, wordsInput == null ? "" : wordsInput));
        }
        String words = wordsInput == null || wordsInput.isBlank() ? null : TextCleaner.clean(field, wordsInput);
        if (codes.contains(ReviewReason.OTHER.name()) && words == null) {
            throw invalid(wordsField, "say what else to fix");
        }
        return new Reasons(List.copyOf(codes), words);
    }

    private static ApiException invalid(String field, String problem) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of(field, problem));
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    private AdminShopResponse view(Shop shop) {
        return views(List.of(shop)).get(0);
    }

    /** With each shop's group and owner phone, read for all of them at once. */
    private List<AdminShopResponse> views(List<Shop> list) {
        List<UUID> ids = list.stream().map(Shop::getId).toList();
        Set<UUID> approvedBefore = review.everApproved(ids);
        Map<UUID, ShopReviewStore.Owner> owners = review.owners(ids);
        Map<UUID, Instant> since = review.statusSince(ids);
        Map<UUID, UUID> assignees = assignments.assignees(ids);
        Map<UUID, UserDirectory.Person> agents = users.find(new java.util.HashSet<>(assignees.values()));
        // Every photo link of the page with one read of the files table
        Map<UUID, String> links = files.links(list.stream()
                .flatMap(shop -> java.util.stream.Stream.of(shop.getOwnerPhotoFileId(), shop.getShopPhotoFileId()))
                .filter(Objects::nonNull).toList());
        Set<UUID> addressAsked = addressRequests.withPending(ids);
        return list.stream().map(shop -> {
            ShopReviewStore.Owner owner = owners.get(shop.getId());
            return AdminShopResponse.from(shop, link(links, shop.getOwnerPhotoFileId()),
                    link(links, shop.getShopPhotoFileId()), approvedBefore.contains(shop.getId()),
                    owner == null ? null : owner.phone(), since.get(shop.getId()),
                    assignee(assignees.get(shop.getId()), agents), addressAsked.contains(shop.getId()),
                    owner == null ? null : owner.language());
        }).toList();
    }

    private static AdminShopResponse.Assignee assignee(UUID id, Map<UUID, UserDirectory.Person> agents) {
        if (id == null) {
            return null;
        }
        UserDirectory.Person p = agents.get(id);
        return new AdminShopResponse.Assignee(id, p == null ? null : p.name());
    }

    /** A stored document type ("TRADE_LICENCE") as the field team reads it; null for none or an unknown one. */
    private static String docLabel(String type) {
        if (type == null) {
            return null;
        }
        try {
            return RegistrationDocType.valueOf(type).label();
        } catch (IllegalArgumentException unknown) {
            return type;
        }
    }

    private static String docLabel(RegistrationDocType type) {
        return type == null ? null : type.label();
    }

    private static void change(List<Change> out, String field, String label, String before, String after) {
        if (!Objects.equals(before, after)) {
            out.add(new Change(field, label, before, after));
        }
    }

    /** A link to a photo still stored (an old photo may have been deleted since); null otherwise. */
    private String existingLink(UUID fileId) {
        return fileId == null || files.find(fileId).isEmpty() ? null : files.link(fileId);
    }

    private static String optionalNote(String note) {
        return note == null || note.isBlank() ? null : TextCleaner.clean(NOTE, note);
    }

    private static List<VisitIssue> issues(Collection<VisitIssue> checklist) {
        return checklist == null ? List.of() : checklist.stream().filter(Objects::nonNull).distinct().sorted().toList();
    }

    /** Distance between two points on the earth (haversine), in metres. */
    static double metresBetween(double lat1, double lng1, double lat2, double lng2) {
        double r = 6_371_000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    private static String link(Map<UUID, String> links, UUID fileId) {
        return fileId == null ? null : links.get(fileId);
    }

    /**
     * 403 OWN_SHOP when the admin works in this shop (owner, helper or barber): nobody decides on, or writes the
     * field team's notes about, their own shop. The super admin too: another admin decides.
     */
    private void requireNotOwnShop(UUID adminId, UUID shopId) {
        if (members.findByShopIdAndUserId(shopId, adminId).isPresent()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWN_SHOP",
                    "You can't decide on a shop you belong to. Ask another admin.");
        }
    }

    /**
     * The security config already refused anyone whose token isn't an admin's (403). This catches a token issued
     * before the admin flag was removed: 404, so the pages don't reveal that they exist. Returns their role.
     */
    private TeamRole requireAdmin(UUID userId) {
        TeamRole role = users.teamRole(userId);
        if (!role.onTeam()) {
            throw ApiException.notFound("Page");
        }
        return role;
    }

    /** The salon's subscription, for anyone on the team who can see the salon (a field agent: assigned to them). */
    @Transactional(readOnly = true)
    public SubscriptionService.View subscription(UUID adminId, UUID shopId) {
        assignments.requireCanSee(adminId, shopId);
        return subscriptions.forAdmin(shopId);
    }

    /**
     * Super admins: a test salon's trial ends now, so Razorpay's reviewer (signed in with its test number) lands on the
     * payment screen. Logged on the salon's timeline.
     */
    @Transactional
    public SubscriptionService.View endTrialNow(UUID adminId, UUID shopId) {
        assignments.requireSuperAdmin(adminId);
        SubscriptionService.View view = subscriptions.endTrialNow(shopId);
        review.addEvent(shopId, now(), adminId, true, ShopEventType.NOTE, null,
                "Test salon: free trial ended now (for the payment review)", List.of());
        return view;
    }
}
