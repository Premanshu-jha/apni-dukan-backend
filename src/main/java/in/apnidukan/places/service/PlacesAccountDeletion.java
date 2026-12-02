package in.apnidukan.places.service;

import in.apnidukan.common.privacy.PrivacyVault;
import in.apnidukan.places.domain.Place;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import in.apnidukan.common.context.AccountDeletionListener;
import in.apnidukan.places.repo.PlaceStore;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Someone deleted their account: their saved places (home and work addresses) go with it. The person's lock first, as
 * an add takes it: a place being saved at this moment commits first and is deleted here, and one after this finds
 * the account gone (PlaceService checks it under the same lock).
 */
@Component
@Order(20)
class PlacesAccountDeletion implements AccountDeletionListener {

    private final PlaceStore places;
    private final PrivacyVault vault;

    PlacesAccountDeletion(PlaceStore places, PrivacyVault vault) {
        this.places = places;
        this.vault = vault;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void accountDeleted(UUID userId, Instant now) {
        places.lockPerson(userId);
        // The locked copy first (a year, then erased: DPDP rule 8(3)); at most 10 places
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Place p : places.list(userId)) {
            Map<String, Object> place = new LinkedHashMap<>();
            place.put("kind", p.kind().name());
            place.put("name", p.name());
            place.put("addressLine", p.addressLine());
            place.put("area", p.area());
            place.put("city", p.city());
            place.put("pincode", p.pincode());
            place.put("latitude", p.latitude().toPlainString());
            place.put("longitude", p.longitude().toPlainString());
            kept.add(place);
        }
        if (!kept.isEmpty()) {
            vault.keep(PrivacyVault.Subject.USER, userId.toString(), "ACCOUNT_DELETED_PLACES",
                    Map.of("places", kept), now);
        }
        places.deleteAll(userId);
    }
}
