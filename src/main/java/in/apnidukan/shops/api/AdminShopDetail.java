package in.apnidukan.shops.api;

import in.apnidukan.shops.service.ShopPhotos;
import in.apnidukan.shops.domain.Brand;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.SalonFacts;
import in.apnidukan.shops.domain.LicenceCheckReason;
import in.apnidukan.shops.domain.LicenceCheckStatus;
import in.apnidukan.shops.domain.RegistrationDocType;
import in.apnidukan.shops.domain.ShopEventType;
import in.apnidukan.shops.domain.VisitIssue;

import java.time.Instant;
import java.util.List;

/**
 * One shop for the field team: the shop, a salon's size, what changed since it was last approved, and its timeline.
 * @param salon                  null for a kirana
 * @param changes                compared with the last approved version; empty if never approved or unchanged
 * @param pinMovedMetres         how far the pin moved, when it did
 * @param previousOwnerPhotoUrl  the approved owner photo, only when it has been replaced since
 * @param previousShopPhotoUrl   the approved shop photo, only when it has been replaced since
 * @param videoUrl               a link to the salon video (valid at least 15 more minutes); null if none
 * @param registrationDoc        a salon's registration document; null if none
 * @param addressRequest         the owner's address change request waiting for the field team (approve applies it,
 *                               POST .../address-request/decline refuses it); null if none waits
 * @param timeline               newest first, the first 50 entries
 * @param photos                 its photos one by one, with what our team said of each and whether the app says it took it
 *                               with its own camera
 * @param videoFromCamera        the same of the video; null: not said
 * @param level                  a salon's level and brand; null for a kirana
 * @param timelineNext           where the next 50 start (GET /admin/shops/{id}/timeline with these); null when the
 *                               timeline has no more
 */
public record AdminShopDetail(AdminShopResponse shop, Salon salon, Kirana kirana, List<Change> changes,
                              Long pinMovedMetres,
                              String previousOwnerPhotoUrl, String previousShopPhotoUrl, String videoUrl,
                              RegistrationDoc registrationDoc, AddressRequestView addressRequest,
                              List<TimelineEntry> timeline,
                              TimelineNext timelineNext, List<ShopPhotos.PhotoView> photos, Boolean videoFromCamera,
                              Level level) {

    /**
     * A salon's level and brand.
     * @param now        what customers see; null for none
     * @param requested  a brand level the owner asked for; null: nothing waits
     * @param brandName  the owner's words, with {@code branchName}
     * @param brand      the brand our team linked; null for none
     */
    public record Level(SalonLevel now, SalonLevel requested, String brandName, String branchName,
                        Brand brand) {
    }

    public AdminShopDetail {
        photos = List.copyOf(photos);
        changes = List.copyOf(changes);
        timeline = List.copyOf(timeline);
    }

    /**
     * A kirana's counter details the field team checks at the visit (null for a salon).
     * @param upiId          the shop's UPI ID (its walk-in QR, later Clozest's payouts); null until set
     * @param upiUpdatedAt   when it was last set (a change after approval shows up here)
     * @param sellsFood      whether it sells any food (Yes: its FSSAI licence was needed); null until answered
     * @param fssai          its FSSAI licence as checked so far (status NONE when not added): Submit takes one still
     *                       being checked, so the field team sees here how it went (number, refusal reason, last day)
     */
    /**
     * A kirana's own facts for the field team.
     * @param productGaps before its first approval: its products still missing a count or a photo (approving is
     *                    refused until there are none); null once it was ever approved
     */
    public record Kirana(String upiId, Instant upiUpdatedAt, Boolean sellsFood,
                         in.apnidukan.common.context.KiranaFacts.Fssai fssai,
                         in.apnidukan.common.context.KiranaFacts.ProductGaps productGaps) {
    }

    /** The next timeline page's query values: afterAt and afterSeq, exactly as given. */
    public record TimelineNext(Instant afterAt, long afterSeq) {
    }

    /** A page of a shop's timeline, newest first; next is null on the last page. */
    public record TimelinePage(List<TimelineEntry> items, TimelineNext next) {

        public TimelinePage {
            items = List.copyOf(items);
        }
    }

    /**
     * A salon's size and setup.
     * @param serviceList   its active services, in its order
     * @param hours         its open days, Monday first; empty until set
     * @param ratings       how many customers rated it
     * @param ratingAverage average stars to one decimal; null with no ratings
     * @param registration  the owner's answer about the business's registration, which customers see; null: none yet
     */
    public record Salon(int barbers, int services, List<SalonFacts.Service> serviceList, List<SalonFacts.Day> hours,
                        int ratings, Double ratingAverage, SalonFacts.Registration registration) {

        public Salon {
            serviceList = List.copyOf(serviceList);
            hours = List.copyOf(hours);
        }
    }

    /**
     * A salon's registration document and its automatic check, for the field team only.
     * @param type  TRADE_LICENCE (SHOPS_ESTABLISHMENT or UDYAM: one added before; it no longer counts)
     * @param label how to name it, e.g. "Trade licence"
     * @param url   a link to the photo or PDF (valid at least 15 more minutes); null if the file is gone
     * @param checkedAt when it passed the automatic check; null: not (yet)
     * @param check PENDING (being checked, or no AI key set yet), PASSED, FAILED
     * @param reason why it FAILED; null otherwise
     * @param licenceNumber the number it passed with; null otherwise
     * @param validUntil its last valid day once PASSED (customers see "Licensed" until then); null otherwise
     * @param read what the AI read from it (LicenceExtract's fields); null if not read
     * @param since when this check started (a PENDING one has waited since then)
     */
    public record RegistrationDoc(RegistrationDocType type, String label, String url, java.time.Instant checkedAt,
                                  LicenceCheckStatus check, LicenceCheckReason reason, String licenceNumber,
                                  java.time.LocalDate validUntil, tools.jackson.databind.JsonNode read,
                                  java.time.Instant since) {
    }

    /**
     * @param field  name, ownerName, addressLine, area, city, pincode, location, gstin, udyamNumber, ownerPhoto,
     *               shopPhoto, shopVideo, registrationDoc
     * @param before the approved value (null for photos and the video: see the links; the document's type for the
     *               registration document)
     * @param after  the value now
     */
    public record Change(String field, String label, String before, String after) {
    }

    /**
     * @param byName who did it; null for the system or a deleted account
     * @param reason what the owner was told in words (null when only reasonCodes were picked)
     * @param note   for admins only
     * @param reasonCodes the fixed reasons the owner was given (ReviewReason names); empty when none
     * @param ownerChecked the approver said the owner's photo is the same person as on our call or video; null: not asked
     */
    public record TimelineEntry(Instant at, ShopEventType event, String byName, boolean byAdmin, String reason,
                                String note, List<VisitIssue> checklist, List<String> reasonCodes,
                                Boolean ownerChecked) {

        public TimelineEntry {
            checklist = List.copyOf(checklist);
            reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
        }

        public TimelineEntry(Instant at, ShopEventType event, String byName, boolean byAdmin, String reason,
                             String note, List<VisitIssue> checklist) {
            this(at, event, byName, byAdmin, reason, note, checklist, List.of(), null);
        }
    }
}
