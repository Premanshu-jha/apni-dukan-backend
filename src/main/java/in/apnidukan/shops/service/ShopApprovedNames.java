package in.apnidukan.shops.service;

import in.apnidukan.common.context.ApprovedShopNames;
import in.apnidukan.shops.repo.ShopReviewStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** {@link ApprovedShopNames}: the name in ShopReviewStore.lastApproved. */
@Service
public class ShopApprovedNames implements ApprovedShopNames {

    private final ShopReviewStore review;

    public ShopApprovedNames(ShopReviewStore review) {
        this.review = review;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> approvedName(UUID shopId) {
        return review.lastApproved(shopId).map(ShopReviewStore.Snapshot::name).filter(n -> !n.isBlank());
    }
}
