package in.apnidukan.shops.domain;

import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.ShopDirectory;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.envers.Audited;
import org.hibernate.envers.NotAudited;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A shop: a kirana or a salon. Every version is kept in shops_aud (Envers). Saved with @DynamicUpdate (only the
 * columns that changed): the licence check's answer is written by LicenceCheckStore meanwhile, and an owner saving
 * something else must not write the old answer back.
 */
@Entity
@Table(name = "shops")
@Audited
@DynamicUpdate
public class Shop {

    /** Filled in by Hibernate when the row is first saved (a random UUID). */
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "shop_code", nullable = false, unique = true, updatable = false)
    private long shopCode;

    /** Its short public link's code (clozest.in/s/...), the same for ever. */
    @NotAudited
    @Column(name = "link_code", nullable = false, unique = true, updatable = false, length = LinkCode.LENGTH)
    private String linkCode;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "owner_name", nullable = false, length = 100)
    private String ownerName;

    @Column(name = "address_line", nullable = false, length = 200)
    private String addressLine;

    @Column(nullable = false, length = 100)
    private String area;

    @Column(nullable = false, length = 60)
    private String city;

    @Column(nullable = false, length = 6)
    private String pincode;

    @Column(nullable = false, precision = 9, scale = 6)
    private BigDecimal latitude;

    @Column(nullable = false, precision = 9, scale = 6)
    private BigDecimal longitude;

    @Column(length = 15)
    private String gstin;

    @Column(name = "udyam_number", length = 19)
    private String udyamNumber;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ShopStatus status;

    /** Kirana or salon; chosen at registration, changeable by the owner only while a draft never approved. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private ShopType type;

    /** What kind of salon it is, as the owner said; null until he picks one (salonCategory() for the apps). */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private SalonCategory category;

    /** How many people work in the salon, as the owner said; null until he picks one. */
    @Enumerated(EnumType.STRING)
    @Column(name = "staff_count", length = 20)
    private StaffCount staffCount;

    /** The level customers see; null until he picks one, or while a new salon's brand waits (salonLevel() for the apps). */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    @NotAudited
    private SalonLevel level;

    /** A brand level the owner asked for, until our team approves or corrects it; null: nothing waits. */
    @Enumerated(EnumType.STRING)
    @Column(name = "level_requested", length = 20)
    @NotAudited
    private SalonLevel levelRequested;

    /** The owner's words for his brand and branch, with a brand level only. */
    @Column(name = "brand_name", length = 60)
    @NotAudited
    private String brandName;

    @Column(name = "branch_name", length = 60)
    @NotAudited
    private String branchName;

    /** The brand our team linked it to; customers see that one's name. */
    @Column(name = "brand_id")
    @NotAudited
    private UUID brandId;

    /** A salon's front photo customers see while a newer one waits for our team; null: shopPhotoFileId. */
    @Column(name = "shown_photo_file_id")
    @NotAudited
    private UUID shownPhotoFileId;

    /** The owner's photo (an OWNER_PHOTO upload of this shop); required before Submit for visit. */
    @Column(name = "owner_photo_file_id")
    private UUID ownerPhotoFileId;

    /** The shop from outside (a SHOP_PHOTO upload); required before Submit for visit; customers see it. */
    @Column(name = "shop_photo_file_id")
    private UUID shopPhotoFileId;

    /** A short video of the salon (a SHOP_VIDEO upload) for the field team; required before Submit for visit. */
    @Column(name = "shop_video_file_id")
    private UUID shopVideoFileId;

    /** Which registration document the salon added (optional); null if none (kiranas never have one). */
    @Enumerated(EnumType.STRING)
    @Column(name = "registration_doc_type", length = 20)
    private RegistrationDocType registrationDocType;

    /** The registration document (a REG_DOC upload: a photo or a PDF), for the field team only; null if none. */
    @Column(name = "registration_doc_file_id")
    private UUID registrationDocFileId;

    /** When the document passed the automatic licence check (LicenceCheckStore); null until then or if it failed. */
    @Column(name = "registration_doc_checked_at")
    private Instant registrationDocCheckedAt;

    /** The automatic check of the document (V55): null without one, PENDING until LicenceCheckJob answers. */
    @Enumerated(EnumType.STRING)
    @Column(name = "licence_check_status", length = 10)
    @NotAudited
    private LicenceCheckStatus licenceCheckStatus;

    /** Why it FAILED; null otherwise. */
    @Enumerated(EnumType.STRING)
    @Column(name = "licence_check_reason", length = 30)
    @NotAudited
    private LicenceCheckReason licenceCheckReason;

    /** The licence number read from it, once PASSED (one salon each). */
    @Column(name = "licence_number", length = 40)
    @NotAudited
    private String licenceNumber;

    /** Its last valid day, once PASSED: customers see "Licensed" until then. */
    @Column(name = "licence_valid_until")
    @NotAudited
    private LocalDate licenceValidUntil;

    /** What the AI read from it (JSON, for the admin page); null until read. */
    @Column(name = "licence_extract")
    @JdbcTypeCode(SqlTypes.JSON)
    @NotAudited
    private String licenceExtract;

    @Column(name = "licence_check_attempts", nullable = false)
    @NotAudited
    private int licenceCheckAttempts;

    @Column(name = "licence_check_unusable", nullable = false)
    @NotAudited
    private int licenceCheckUnusable;

    /** When this check started (how long it has been waiting). */
    @Column(name = "licence_check_since")
    @NotAudited
    private Instant licenceCheckSince;

    /** Messages sent about its last day: 1 (a month before), 2 (expired). */
    @Column(name = "licence_expiry_notice", nullable = false)
    @NotAudited
    private short licenceExpiryNotice;

    /** When the job reads it next (PENDING only). */
    @Column(name = "licence_check_due_at")
    @NotAudited
    private Instant licenceCheckDueAt;

    /**
     * A kirana: when its owner said all its products are added (V76; null until then, and always for a salon). Its
     * field visit is booked only then, and it can't be approved before. Written in SQL only (ShopRepository
     * .markProductsReady), never by saving the entity, so a save can't undo it.
     */
    @Column(name = "products_ready_at", insertable = false, updatable = false)
    @NotAudited
    private Instant productsReadyAt;

    /**
     * When a live shop started waiting for the field team's re-check (its owner changed what they checked); null when
     * nothing waits. Only ever set while APPROVED: the shop stays live meanwhile (see {@link #requestRecheck}).
     */
    @Column(name = "recheck_since")
    private Instant recheckSince;

    /** How many times the field team checked it (approve); its history row marks the version checked (lastApproved). */
    @Column(name = "checks", nullable = false)
    private int checks;

    /**
     * Ever approved by the field team (kept by a trigger from the timeline, V16; read only here, and not in the
     * history). Once it is, the owner can't change the address or pin any more: the field team does (addressLocked).
     */
    @Column(name = "ever_approved", insertable = false, updatable = false)
    @NotAudited
    private boolean everApproved;

    /**
     * Why the field team sent it back to DRAFT or suspended it (shown to the owner); null otherwise. Since V84 a send
     * back or a fix asked for may come with reasons from a fixed list (statusReasonCodes) and no words: then it is ""
     * (never null, so "sent back" stays "a draft with a reason", as the lists and ix_shops_review_sent_back read it).
     */
    @Column(name = "status_reason", length = 200)
    private String statusReason;

    /** The fixed reasons (ReviewReason names) of a send back or a fix asked for; null when none (V84). */
    @Column(name = "status_reason_codes", columnDefinition = "text[]")
    @JdbcTypeCode(SqlTypes.ARRAY)
    private String[] statusReasonCodes;

    /**
     * When a closed shop's personal data went into the locked copy and out of this row (ShopRetirement, V103); null
     * until then. Not in the history: the history's copies are wiped then too.
     */
    @Column(name = "personal_data_retired_at")
    @NotAudited
    private Instant personalDataRetiredAt;

    @Version
    @Column(nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Shop() {
        // for JPA
    }

    public Shop(long shopCode, ShopType type, ShopDetails details, Instant now) {
        this.shopCode = shopCode;
        this.linkCode = LinkCode.random();
        this.type = type;
        this.status = ShopStatus.DRAFT;
        this.createdAt = now;
        apply(details, now);
    }

    /** Replaces the editable details (name, owner, address, pin, GSTIN/Udyam). */
    public void apply(ShopDetails details, Instant now) {
        this.name = details.name();
        this.ownerName = details.ownerName();
        this.addressLine = details.addressLine();
        this.area = details.area();
        this.city = details.city();
        this.pincode = details.pincode();
        this.latitude = details.latitude();
        this.longitude = details.longitude();
        this.gstin = details.gstin();
        this.udyamNumber = details.udyamNumber();
        this.updatedAt = now;
    }

    /** Sets what the owner said of his salon (pass the current value to keep it). */
    public void describeSalon(SalonCategory category, StaffCount staffCount, Instant now) {
        this.category = category;
        this.staffCount = staffCount;
        this.updatedAt = now;
    }

    /** The salon's category; null for none, and for a kirana (one picked before changing the kind stays stored). */
    public SalonCategory salonCategory() { return type == ShopType.SALON ? category : null; }

    /** As salonCategory(), how many people work there. */
    public StaffCount salonStaffCount() { return type == ShopType.SALON ? staffCount : null; }

    /** The level customers see; null for none, and for a kirana. */
    public SalonLevel salonLevel() { return type == ShopType.SALON ? level : null; }

    public SalonLevel salonLevelRequested() { return type == ShopType.SALON ? levelRequested : null; }

    public String salonBrandName() { return type == ShopType.SALON ? brandName : null; }

    public String salonBranchName() { return type == ShopType.SALON ? branchName : null; }

    /** The brand customers see it under; null unless its level is a brand's. */
    public UUID salonBrandId() { return salonLevel() != null && level.isBrand() ? brandId : null; }

    /** The brand our team linked, also while its level still waits. */
    public UUID getBrandId() { return brandId; }

    /**
     * The owner picks a level. An ordinary one is his at once (a waiting brand goes, and its names). A brand's waits for our
     * team, with his words for the brand and the branch; the level customers see stays as it was. One approved already: only
     * the words change. True when a new ask waits now.
     */
    public boolean pickLevel(SalonLevel wanted, String brandName, String branchName, Instant now) {
        this.updatedAt = now;
        if (!wanted.isBrand()) {
            setLevel(wanted, now);
            return false;
        }
        this.brandName = brandName;
        this.branchName = branchName;
        if (wanted == level) {
            this.levelRequested = null;
            return false;
        }
        boolean asked = wanted != levelRequested;
        this.levelRequested = wanted;
        return asked;
    }

    /** Its level from now on, and nothing waits (our team's correction, an approval, or an ordinary one the owner picked). */
    public void setLevel(SalonLevel level, Instant now) {
        this.level = level;
        this.levelRequested = null;
        if (!level.isBrand()) {
            this.brandName = null;
            this.branchName = null;
            this.brandId = null;
        }
        this.updatedAt = now;
    }

    /** Its level, or the one the owner asked for, is a brand's. */
    public boolean salonHasBrandLevel() {
        return salonLevel() != null && level.isBrand() || salonLevelRequested() != null;
    }

    /** The owner says it is of no brand (any more). A level of before price groups that is no brand's stays, for older apps. */
    public void noBrand(Instant now) {
        if (level != null && level.isBrand()) {
            this.level = null;
        }
        this.levelRequested = null;
        this.brandName = null;
        this.branchName = null;
        this.brandId = null;
        this.updatedAt = now;
    }

    /** Our team links it to a brand (null: to none). */
    public void linkBrand(UUID brandId, Instant now) {
        this.brandId = brandId;
        this.updatedAt = now;
    }

    /** The front photo customers see: the newest one a person approved; a kirana's is its photo, as before. */
    public UUID customerPhotoFileId() {
        UUID photo = type == ShopType.SALON && shownPhotoFileId != null ? shownPhotoFileId : shopPhotoFileId;
        return ShopDirectory.NO_PHOTO.equals(photo) ? null : photo;
    }

    /** Our team took the one customers saw off: none, until a person approves the next. */
    public void showNoPhoto() {
        this.shownPhotoFileId = ShopDirectory.NO_PHOTO;
    }

    /** Customers see this front photo from now on, whatever the owner adds. */
    public void showPhoto(UUID approvedFrontPhoto) {
        this.shownPhotoFileId = approvedFrontPhoto;
    }

    /** Sets the owner's and the shop's photo (either may stay as it is: pass the current one). */
    public void setPhotos(UUID ownerPhotoFileId, UUID shopPhotoFileId, Instant now) {
        this.ownerPhotoFileId = ownerPhotoFileId;
        this.shopPhotoFileId = shopPhotoFileId;
        this.updatedAt = now;
    }

    public boolean hasBothPhotos() {
        return ownerPhotoFileId != null && shopPhotoFileId != null;
    }

    /** Sets the salon video (null: none). */
    public void setVideo(UUID shopVideoFileId, Instant now) {
        this.shopVideoFileId = shopVideoFileId;
        this.updatedAt = now;
    }

    /**
     * Sets the registration document (both set, or both null to remove it). A new one waits for the automatic licence
     * check (PENDING, due now, any earlier answer gone); removing it ends the check. A change of its kind alone counts
     * as new too.
     */
    public void setRegistrationDoc(RegistrationDocType type, UUID fileId, Instant now) {
        if ((type == null) != (fileId == null)) {
            throw new IllegalArgumentException("A registration document needs both its type and its file");
        }
        this.registrationDocType = type;
        this.registrationDocFileId = fileId;
        this.registrationDocCheckedAt = null;
        this.licenceCheckStatus = fileId == null ? null : LicenceCheckStatus.PENDING;
        this.licenceCheckReason = null;
        this.licenceNumber = null;
        this.licenceValidUntil = null;
        this.licenceExtract = null;
        this.licenceCheckAttempts = 0;
        this.licenceCheckUnusable = 0;
        this.licenceCheckDueAt = fileId == null ? null : now;
        this.licenceCheckSince = fileId == null ? null : now;
        this.licenceExpiryNotice = 0;
        this.updatedAt = now;
    }

    /**
     * Checks a kirana's document there again (PENDING, due now, the earlier answer gone): its name, owner or
     * address changed (the answer was about the old ones), or the field team asked. False (nothing changed) without
     * one, for a document of another kind, or for a salon's (not needed since December 2026, never read again).
     */
    public boolean restartLicenceCheck(Instant now) {
        if (registrationDocFileId == null || !checkable(registrationDocType)) {
            return false;
        }
        setRegistrationDoc(registrationDocType, registrationDocFileId, now);
        return true;
    }

    /** The file a change of kind left nothing pointing at (for the caller to release); null when none. */
    public record Dropped(UUID document) {
    }

    /**
     * The owner picked the wrong kind at registration: a draft never approved changes kirana ↔ salon. The name, owner,
     * address, photos and video stay. The document stays when the new kind takes
     * it, and is checked again for the new kind (a kirana's must be a grocery or general store's); one the new kind
     * doesn't take (a Shops and Establishments certificate on a salon) goes. A kirana's GSTIN stays stored when it
     * becomes a salon (a salon never shows or uses one), for if it changes back.
     */
    public Dropped changeType(ShopType to, Instant now) {
        if (status != ShopStatus.DRAFT || everApproved) {
            throw new IllegalStateException("Only a draft never approved changes its type, not " + status);
        }
        this.type = to;
        UUID oldDocument = null;
        if (registrationDocFileId != null && registrationDocType != RegistrationDocType.UDYAM) {
            if (checkable(registrationDocType)) {
                setRegistrationDoc(registrationDocType, registrationDocFileId, now);   // checked again for this kind
            } else {
                oldDocument = registrationDocFileId;
                setRegistrationDoc(null, null, now);
            }
        }
        this.updatedAt = now;
        return new Dropped(oldDocument);
    }

    /**
     * Whether this kind of document is checked for this shop: a kirana's trade licence or Shops and Establishments
     * certificate. A salon needs none since December 2026: one added before stays as it was, and is never read again.
     */
    public boolean checkable(RegistrationDocType doc) {
        return type == ShopType.KIRANA && (doc == RegistrationDocType.TRADE_LICENCE
                || doc == RegistrationDocType.SHOPS_ESTABLISHMENT);
    }

    /** What the field team needs before a visit: both photos and the shop's video (a salon's and a kirana's). */
    public boolean readyForVisit() {
        return hasBothPhotos() && shopVideoFileId != null;
    }

    /** Registration done: DRAFT → PENDING_VISIT, waiting for the field team. Needs both photos and the video. */
    public void submitForVisit(Instant now) {
        if (status != ShopStatus.DRAFT || !readyForVisit()) {
            throw new IllegalStateException("Only a DRAFT shop with both photos (and a salon's video) can be submitted, not "
                    + status);
        }
        this.status = ShopStatus.PENDING_VISIT;
        this.statusReason = null;
        this.statusReasonCodes = null;
        this.updatedAt = now;
    }

    /**
     * An approved shop changed what the field team checked (a photo, the video, the GSTIN or Udyam number; the address
     * can't change, addressLocked): it stays APPROVED (bookable, its team works as usual) and waits for the field
     * team's re-check. A change the owner makes after the field team asked for a fix answers that ask (the reason
     * goes). Returns true when it starts waiting now; false when it already waits (the first change keeps its place in
     * the queue) or isn't approved (a draft or a shop waiting for its visit is checked at that visit anyway).
     */
    public boolean requestRecheck(Instant now) {
        if (status != ShopStatus.APPROVED) {
            return false;
        }
        this.updatedAt = now;
        this.statusReason = null;   // a fix asked for: this change answers it
        this.statusReasonCodes = null;
        if (recheckSince != null) {
            return false;
        }
        this.recheckSince = now;
        return true;
    }

    /**
     * Something about the shop the field team decides on changed without changing the shop's own columns (its owner's
     * address change request was made, cancelled or declined): a new version, so a decision made on what was shown
     * before answers 409 SHOP_CHANGED.
     */
    public void touch(Instant now) {
        this.updatedAt = now;
    }

    /**
     * A live shop's re-check has nothing left to check (the address request that started it was taken back, declined
     * or answered by the field team, and nothing else changed): it stops waiting, and a fix asked for goes with it.
     * True when it was waiting.
     */
    public boolean endRecheck(Instant now) {
        if (status != ShopStatus.APPROVED || recheckSince == null) {
            return false;
        }
        this.recheckSince = null;
        this.statusReason = null;
        this.statusReasonCodes = null;
        this.updatedAt = now;
        return true;
    }

    /**
     * The field team asked the owner to fix something on a live shop's re-check: it stays as it is (live, waiting) and
     * the owner sees the reason until he changes something or it is approved.
     */
    public void askToFix(String reason, Instant now) {
        askToFix(reason, java.util.List.of(), now);
    }

    /**
     * @param reason the words for the owner; null or blank with codes only
     * @param codes  the fixed reasons (ReviewReason names), in the order picked
     */
    public void askToFix(String reason, java.util.List<String> codes, Instant now) {
        if (status != ShopStatus.APPROVED || recheckSince == null) {
            throw new IllegalStateException("Only a live shop waiting for its re-check can be asked for a fix");
        }
        setReasons(reason, codes);
        this.updatedAt = now;
    }

    private void setReasons(String reason, java.util.List<String> codes) {
        this.statusReason = reason == null ? "" : reason;
        this.statusReasonCodes = codes.isEmpty() ? null : codes.toArray(String[]::new);
    }

    /**
     * The address and pin were verified by the field team: from the first approval on the owner can't change them (a
     * request to the field team does), whatever the status now. A draft (also one sent back) and a first visit can.
     */
    public boolean addressLocked() {
        return everApproved || status == ShopStatus.APPROVED;
    }

    /** Waiting for the field team: its first visit, a reinstated shop's visit, or a live shop's re-check. */
    public boolean waitingForVisit() {
        return status == ShopStatus.PENDING_VISIT || recheckSince != null;
    }

    /** When a kirana's products were set up (null until then; always null for a salon). */
    public Instant getProductsReadyAt() {
        return productsReadyAt;
    }

    /**
     * Ready for its field visit to be booked: a salon once submitted; a kirana once submitted and its products set up
     * too (a live shop's re-check never waits for that).
     */
    public boolean visitBookable() {
        return type != ShopType.KIRANA || productsReadyAt != null || everApproved;
    }

    /**
     * The field team visited and approves the shop: customers can find it from now on. From PENDING_VISIT, or a live
     * shop waiting for its re-check (it stays live; its changes count as checked).
     */
    public void approve(Instant now) {
        if (!waitingForVisit()) {
            throw new IllegalStateException("Only a shop waiting for a visit or a re-check can be approved, not "
                    + status);
        }
        this.recheckSince = null;   // a live shop's re-check: its changes are checked now
        this.checks++;
        this.status = ShopStatus.APPROVED;
        this.statusReason = null;
        this.statusReasonCodes = null;
        this.updatedAt = now;
        // The registration document isn't part of the visit: the automatic licence check decides on it
    }

    /**
     * The visit didn't pass: PENDING_VISIT → DRAFT with the reason, so the owner can fix it and submit again. A live
     * shop's re-check is never sent back (askToFix).
     */
    public void reject(String reason, Instant now) {
        reject(reason, java.util.List.of(), now);
    }

    /** As askToFix: the words (null or blank with codes only) and the fixed reasons. */
    public void reject(String reason, java.util.List<String> codes, Instant now) {
        if (status != ShopStatus.PENDING_VISIT) {
            throw new IllegalStateException("Only a PENDING_VISIT shop can be sent back, not " + status);
        }
        this.status = ShopStatus.DRAFT;
        setReasons(reason, codes);
        this.updatedAt = now;
    }

    /**
     * Taken off the app by Apni Dukan (APPROVED, or PENDING_VISIT: e.g. a shop found shut at its re-check visit).
     * Customers can't find it; only the field team brings it back, through a new visit (reinstate).
     */
    public void suspend(String reason, Instant now) {
        if (status != ShopStatus.APPROVED && status != ShopStatus.PENDING_VISIT) {
            throw new IllegalStateException("Only an APPROVED or PENDING_VISIT shop can be suspended, not " + status);
        }
        this.recheckSince = null;
        this.status = ShopStatus.SUSPENDED;
        this.statusReason = reason;
        this.statusReasonCodes = null;
        this.updatedAt = now;
    }

    /**
     * SUSPENDED → PENDING_VISIT: back in the field team's visit list, live again only after they approve it. So a
     * shop that was never visited, or changed its address or photos while suspended, never goes live unchecked.
     */
    public void reinstate(Instant now) {
        if (status != ShopStatus.SUSPENDED) {
            throw new IllegalStateException("Only a SUSPENDED shop can be reinstated, not " + status);
        }
        this.status = ShopStatus.PENDING_VISIT;
        this.statusReason = null;
        this.statusReasonCodes = null;
        this.updatedAt = now;
    }

    /**
     * Its owner closes it for good, from any status: customers can't find it, nobody works in it any more, and it is
     * never opened again (the owner registers a new shop). The reason, if they gave one, is kept for the field team.
     */
    public void close(String reason, Instant now) {
        if (status == ShopStatus.CLOSED) {
            throw new IllegalStateException("The shop is closed already");
        }
        this.recheckSince = null;
        this.status = ShopStatus.CLOSED;
        this.statusReason = reason;
        this.statusReasonCodes = null;
        // Never opened again: its licence goes, so its number never blocks a new registration of the same business
        setRegistrationDoc(null, null, now);
        this.updatedAt = now;
    }

    /** What a retired shop's owner name and address line read: the columns can't be empty. */
    public static final String REMOVED = in.apnidukan.common.privacy.Retention.REMOVED;

    /**
     * A closed shop's personal data goes (ShopRetirement, which kept it in the locked copy first): the owner's name
     * and the address line read {@link #REMOVED}, the pin is rounded to about a kilometre (the area stays, for the
     * customers' past bookings), GSTIN and Udyam numbers go, and so do the photos, the video and the registration
     * document with what was read from it. The name, area, city and pincode stay.
     */
    public void retirePersonalData(Instant now) {
        if (status != ShopStatus.CLOSED) {
            throw new IllegalStateException("Only a closed shop's personal data is retired");
        }
        this.ownerName = REMOVED;
        this.addressLine = REMOVED;
        this.latitude = latitude.setScale(2, java.math.RoundingMode.HALF_UP).setScale(6);
        this.longitude = longitude.setScale(2, java.math.RoundingMode.HALF_UP).setScale(6);
        this.gstin = null;
        this.udyamNumber = null;
        this.statusReason = null;   // the owner's words on why they closed
        this.ownerPhotoFileId = null;
        this.shopPhotoFileId = null;
        this.shownPhotoFileId = null;
        this.shopVideoFileId = null;
        setRegistrationDoc(null, null, now);
        this.personalDataRetiredAt = now;
        this.updatedAt = now;
    }

    public Instant getPersonalDataRetiredAt() { return personalDataRetiredAt; }

    public ShopDetails details() {
        return new ShopDetails(name, ownerName, addressLine, area, city, pincode, latitude, longitude, gstin, udyamNumber);
    }

    public UUID getId() { return id; }
    public long getShopCode() { return shopCode; }
    public String getLinkCode() { return linkCode; }
    public ShopStatus getStatus() { return status; }
    public String getStatusReason() { return statusReason; }

    /** The words the owner is told with a send back, fix or suspension; null for none ("" with codes only). */
    public String statusNote() { return statusReason == null || statusReason.isEmpty() ? null : statusReason; }

    /** The fixed reasons (ReviewReason names) of a send back or a fix asked for; empty when none. */
    public java.util.List<String> statusReasonCodes() {
        return statusReasonCodes == null ? java.util.List.of() : java.util.List.of(statusReasonCodes);
    }
    public ShopType getType() { return type; }
    public UUID getOwnerPhotoFileId() { return ownerPhotoFileId; }
    public UUID getShopPhotoFileId() { return shopPhotoFileId; }
    public UUID getShopVideoFileId() { return shopVideoFileId; }
    public RegistrationDocType getRegistrationDocType() { return registrationDocType; }
    public UUID getRegistrationDocFileId() { return registrationDocFileId; }
    public Instant getRegistrationDocCheckedAt() { return registrationDocCheckedAt; }
    public Instant getRecheckSince() { return recheckSince; }
    public LicenceCheckStatus getLicenceCheckStatus() { return licenceCheckStatus; }
    public LicenceCheckReason getLicenceCheckReason() { return licenceCheckReason; }
    public String getLicenceNumber() { return licenceNumber; }
    public LocalDate getLicenceValidUntil() { return licenceValidUntil; }
    public String getLicenceExtract() { return licenceExtract; }
    public Instant getLicenceCheckSince() { return licenceCheckSince; }
    public boolean isEverApproved() { return everApproved; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
