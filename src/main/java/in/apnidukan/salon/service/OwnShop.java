package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.error.ApiException;
import org.springframework.http.HttpStatus;

import java.util.UUID;

/** Nobody of our team decides about the salon they own or work in: not on a photo, a report, a check, a number, or a lock. */
final class OwnShop {

    private OwnShop() {
    }

    /** 403 OWN_SHOP. */
    static void refuse(ShopMemberships memberships, UUID adminId, UUID shopId) {
        if (memberships.find(adminId).filter(m -> m.shopId().equals(shopId)).isPresent()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "OWN_SHOP", "You belong to this salon. Ask another person of our team.");
        }
    }
}
