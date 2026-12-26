package in.apnidukan.shops.service;

import in.apnidukan.common.context.ShopChangeListener;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.privacy.PrivacyVault;
import in.apnidukan.shops.domain.Shop;
import in.apnidukan.shops.repo.ShopRepository;
import in.apnidukan.shops.repo.ShopRetirementStore;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A closed shop's personal data, taken out of use (DPDP: erased once its purpose is over, kept a year first): the
 * owner's name and photo, the address line and exact pin, GSTIN and Udyam numbers, the owner's reason for closing, the
 * registration document and what was read from it, the photos and video, the addresses asked to move to and the phone
 * numbers it was handed over or invited to, and (salon module) the barbers' names and photos and the owner's
 * answer about the registration. All of it goes into the locked copy (PrivacyVault, a year, then erased), out of the
 * shop's row and its history, and the files' rows go
 * (their bytes are kept a year out of reach, then deleted). The shop's name, area, city and pincode stay, so customers'
 * past bookings still say where they were.
 *
 * Done when the owner closes the shop (ShopOwnershipService, same transaction), and by ClosedShopRetirementJob for
 * shops closed before this existed.
 */
@Component
public class ShopRetirement {

    static final String REASON = "SHOP_CLOSED";

    private final ShopRepository shops;
    private final ShopRetirementStore store;
    private final List<ShopChangeListener> listeners;
    private final FileRefs files;
    private final PrivacyVault vault;
    private final ShopPhotos photos;

    public ShopRetirement(ShopRepository shops, ShopRetirementStore store, List<ShopChangeListener> listeners,
                          FileRefs files, PrivacyVault vault, ShopPhotos photos) {
        this.photos = photos;
        this.shops = shops;
        this.store = store;
        this.listeners = listeners;
        this.files = files;
        this.vault = vault;
    }

    /** What retiring takes out of the row; read before closing too, since closing already drops the licence. */
    public static Map<String, Object> snapshot(Shop shop) {
        Map<String, Object> data = new LinkedHashMap<>();
        var d = shop.details();
        data.put("name", d.name());
        data.put("ownerName", d.ownerName());
        data.put("addressLine", d.addressLine());
        data.put("area", d.area());
        data.put("city", d.city());
        data.put("pincode", d.pincode());
        data.put("latitude", d.latitude() == null ? null : d.latitude().toPlainString());
        data.put("longitude", d.longitude() == null ? null : d.longitude().toPlainString());
        data.put("gstin", d.gstin());
        data.put("udyamNumber", d.udyamNumber());
        data.put("registrationDocType", shop.getRegistrationDocType() == null ? null
                : shop.getRegistrationDocType().name());
        data.put("licenceNumber", shop.getLicenceNumber());
        data.put("licenceValidUntil", shop.getLicenceValidUntil() == null ? null
                : shop.getLicenceValidUntil().toString());
        data.put("licenceExtract", shop.getLicenceExtract());
        data.put("statusReason", shop.getStatusReason());
        return data;
    }

    /**
     * Retires a closed shop, its row locked by the caller. {@code before}: the shop's details as they were before it
     * closed (snapshot), or null to read them now.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void retire(Shop shop, Map<String, Object> before, Instant now) {
        if (shop.getPersonalDataRetiredAt() != null) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>(before != null ? before : snapshot(shop));
        java.util.Set<java.util.UUID> kept = new java.util.HashSet<>();
        for (ShopChangeListener l : listeners) {
            data.putAll(l.retiring(shop.getId(), now));
            kept.addAll(l.keptFiles(shop.getId()));
        }
        shop.retirePersonalData(now);
        shops.saveAndFlush(shop);   // its file columns cleared before the files go
        photos.forgetAll(shop.getId());
        data.put("files", files.retireProfileFiles(shop.getId(), kept));
        data.putAll(store.others(shop.getId()));
        vault.keep(PrivacyVault.Subject.SHOP, shop.getId().toString(), REASON, data, now);
        store.wipeHistory(shop.getId(), Shop.REMOVED);
        store.wipeOthers(shop.getId(), Shop.REMOVED);
    }
}
