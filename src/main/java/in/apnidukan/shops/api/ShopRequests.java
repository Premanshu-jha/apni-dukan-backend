package in.apnidukan.shops.api;

import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.shops.domain.RegistrationDocType;
import in.apnidukan.shops.domain.ShopType;
import in.apnidukan.shops.domain.StaffCount;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Request bodies for shop registration and My shop. Unknown fields are refused (400 UNKNOWN_FIELD).
 * Text is trimmed and GSTIN/Udyam are checked and upper-cased in ShopService.
 */
public final class ShopRequests {

    private ShopRequests() {
    }

    /**
     * Step 1 of registration.
     * @param latitude  the shop's GPS pin ("Use my location" in the app), inside India
     * @param gstin     optional, 15 characters, e.g. 27AAPFU0939F1ZV
     * @param udyamNumber no longer asked for: ignored (kept so older apps sending it aren't refused)
     * @param type      KIRANA or SALON; optional, KIRANA if left out. Can't be changed later.
     * @param category   what kind of salon it is; optional, ignored for a kirana
     * @param staffCount how many people work there; optional, ignored for a kirana
     */
    public record CreateShop(
            @NotBlank @Size(min = 2, max = 100) String name,
            @NotBlank @Size(min = 2, max = 100) String ownerName,
            @NotBlank @Size(min = 5, max = 200) String addressLine,
            @NotBlank @Size(min = 2, max = 100) String area,
            @NotBlank @Size(min = 2, max = 60) String city,
            @NotNull @Pattern(regexp = "[1-9][0-9]{5}", message = "must be a 6-digit pincode") String pincode,
            @NotNull @DecimalMin("6.0") @DecimalMax("37.6") BigDecimal latitude,
            @NotNull @DecimalMin("68.0") @DecimalMax("97.5") BigDecimal longitude,
            @Size(max = 20) String gstin,
            @Size(max = 25) String udyamNumber,
            ShopType type,
            SalonCategory category,
            StaffCount staffCount) {
    }

    /**
     * Ask the field team to change your verified address (POST /shops/me/address-request): the new address and pin,
     * with the same limits as POST /shops.
     * @param version the version you last read (GET /shops/me); 409 SHOP_CHANGED if someone saved in between
     */
    public record AddressRequest(
            @NotNull Long version,
            @NotBlank @Size(min = 5, max = 200) String addressLine,
            @NotBlank @Size(min = 2, max = 100) String area,
            @NotBlank @Size(min = 2, max = 60) String city,
            @NotNull @Pattern(regexp = "[1-9][0-9]{5}", message = "must be a 6-digit pincode") String pincode,
            @NotNull @DecimalMin("6.0") @DecimalMax("37.6") BigDecimal latitude,
            @NotNull @DecimalMin("68.0") @DecimalMax("97.5") BigDecimal longitude) {
    }

    /**
     * Find a typed address on the map (registration, before the shop exists): the same fields and limits as POST /shops.
     */
    public record Geocode(
            @NotBlank @Size(min = 5, max = 200) String addressLine,
            @NotBlank @Size(min = 2, max = 100) String area,
            @NotBlank @Size(min = 2, max = 60) String city,
            @NotNull @Pattern(regexp = "[1-9][0-9]{5}", message = "must be a 6-digit pincode") String pincode) {
    }

    /** The phone's GPS point, to fill the registration form's address (inside India, as for POST /shops). */
    public record ReverseGeocode(
            @NotNull @DecimalMin("6.0") @DecimalMax("37.6") BigDecimal latitude,
            @NotNull @DecimalMin("68.0") @DecimalMax("97.5") BigDecimal longitude) {
    }

    /**
     * My shop edits. Leave a field out (or null) to keep it; send "" for gstin to remove it
     * (a salon's gstin and anyone's udyamNumber are ignored; a kirana's category and staffCount too).
     * @param version the version you last read (GET /shops/me); if someone saved in between you get 409 SHOP_CHANGED
     */
    public record UpdateShop(
            @NotNull Long version,
            @Size(min = 2, max = 100) String name,
            @Size(min = 2, max = 100) String ownerName,
            @Size(min = 5, max = 200) String addressLine,
            @Size(min = 2, max = 100) String area,
            @Size(min = 2, max = 60) String city,
            @Pattern(regexp = "[1-9][0-9]{5}", message = "must be a 6-digit pincode") String pincode,
            @DecimalMin("6.0") @DecimalMax("37.6") BigDecimal latitude,
            @DecimalMin("68.0") @DecimalMax("97.5") BigDecimal longitude,
            @Size(max = 20) String gstin,
            @Size(max = 25) String udyamNumber,
            SalonCategory category,
            StaffCount staffCount) {
    }

    /**
     * Set the owner's photo and/or the shop's photo: ids of earlier uploads to POST /files (purpose OWNER_PHOTO and
     * SHOP_PHOTO). Leave one out to keep it.
     * @param version the version you last read (GET /shops/me); if someone saved in between you get 409 SHOP_CHANGED
     */
    public record SetPhotos(@NotNull Long version, UUID ownerPhotoFileId, UUID shopPhotoFileId) {
    }

    /**
     * Set the salon video: the file from POST /files/video-uploads/{id}/complete.
     * @param version the version you last read (GET /shops/me); 409 SHOP_CHANGED if someone saved in between
     */
    public record SetVideo(@NotNull Long version, @NotNull UUID fileId) {
    }

    /**
     * Set a salon's registration document: its type and a file uploaded with POST /files, purpose REG_DOC (a photo or
     * a PDF).
     * @param version the version you last read (GET /shops/me); 409 SHOP_CHANGED if someone saved in between
     */
    public record SetRegistrationDoc(@NotNull Long version, @NotNull RegistrationDocType type, @NotNull UUID fileId) {
    }

    /** Registration done: ask for the field team's visit. Needs both photos and the salon video. */
    public record Submit(@NotNull Long version) {
    }

    /** The kind of shop, changed during registration (PUT /shops/me/type). */
    public record ChangeType(@NotNull Long version, @NotNull(message = "Choose kirana or salon") ShopType type) {
    }

    /**
     * Close the shop for good.
     * @param version the version you last read (GET /shops/me)
     * @param reason  optional, for the field team (2-200 characters)
     */
    public record Close(@NotNull Long version, @Size(max = 200) String reason) {
    }

    /**
     * Ask someone to take the shop over.
     * @param phone   their 10-digit mobile number
     * @param version the version you last read (GET /shops/me)
     */
    public record Handover(@NotBlank @Size(max = 20) String phone, @NotNull Long version) {
    }
}
