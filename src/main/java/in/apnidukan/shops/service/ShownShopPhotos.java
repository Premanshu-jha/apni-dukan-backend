package in.apnidukan.shops.service;

import in.apnidukan.common.context.ShownPhotos;
import in.apnidukan.shops.domain.PhotoKind;
import in.apnidukan.shops.domain.PhotoState;
import in.apnidukan.shops.domain.Shop;
import in.apnidukan.shops.domain.ShopEventType;
import in.apnidukan.shops.repo.ShopPhotoStore;
import in.apnidukan.shops.repo.ShopPhotoStore.Photo;
import in.apnidukan.shops.repo.ShopRepository;
import in.apnidukan.shops.repo.ShopReviewStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Takes one of a live salon's own photos away from customers at once ({@link ShownPhotos}), without a re-check and without suspending the
 * salon. The one the owner has now is sent back to him, so his app asks for another; until our team approved that, customers see none in its
 * place. The shop's row is held, as for every change of its photos.
 */
@Service
class ShownShopPhotos implements ShownPhotos {

    private final ShopRepository shops;
    private final ShopPhotoStore photos;
    private final ShopReviewStore review;

    ShownShopPhotos(ShopRepository shops, ShopPhotoStore photos, ShopReviewStore review) {
        this.shops = shops;
        this.photos = photos;
        this.review = review;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Shown> of(UUID shopId) {
        List<Shown> out = new ArrayList<>();
        shops.findById(shopId).map(Shop::customerPhotoFileId).ifPresent(front -> out.add(new Shown(front, true)));
        photos.insideShown(shopId, PhotoKind.INSIDE_MAX).forEach(inside -> out.add(new Shown(inside, false)));
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Shown> notShown(UUID shopId) {
        List<Shown> out = new ArrayList<>();
        Shop shop = shops.findById(shopId).orElse(null);
        if (shop == null) {
            return out;
        }
        if (shop.getShopPhotoFileId() != null && !shop.getShopPhotoFileId().equals(shop.customerPhotoFileId())) {
            out.add(new Shown(shop.getShopPhotoFileId(), true));
        }
        photos.of(shopId).stream().filter(p -> p.kind() == PhotoKind.INSIDE && p.inUse() && !p.shown()).forEach(p -> out.add(new Shown(p.fileId(),
                false)));
        return out;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean takeOff(UUID shopId, UUID fileId, Why why, UUID by, String note, Instant now) {
        return away(shopId, fileId, false, why, by, " photo taken off (" + why + "): " + note, now);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockedAway(UUID shopId, UUID fileId, UUID by, String note, Instant now) {
        return away(shopId, fileId, true, Why.NOT_ALLOWED, by, " photo locked: " + note, now);
    }

    /** @param any also one customers don't see */
    private boolean away(UUID shopId, UUID fileId, boolean any, Why why, UUID by, String note, Instant now) {
        Shop shop = shops.lockById(shopId).orElseThrow();
        List<Photo> rows = photos.of(shopId);
        boolean seen = fileId.equals(shop.customerPhotoFileId());
        boolean his = fileId.equals(shop.getShopPhotoFileId());
        boolean front = seen || any && his;
        List<Photo> inside = rows.stream().filter(p -> p.kind() == PhotoKind.INSIDE && p.fileId().equals(fileId) && (p.shown() || any && p.inUse()))
                .toList();
        if (!front && inside.isEmpty()) {
            return false;
        }
        if (seen) {
            shop.showNoPhoto();
        }
        if (front) {
            if (his) {
                sendBack(shopId, PhotoKind.FRONT, fileId, 0, why, now);
            } else {
                photos.hidden(shopId, PhotoKind.FRONT, fileId);
            }
        }
        for (Photo p : inside) {
            if (p.inUse()) {
                sendBack(shopId, PhotoKind.INSIDE, fileId, p.position(), why, now);
            } else {
                photos.hidden(shopId, PhotoKind.INSIDE, fileId);
            }
        }
        shop.touch(now);   // whoever decides on it now must see this first
        shops.saveAndFlush(shop);
        review.addEvent(shopId, now, by, true, ShopEventType.NOTE, null, (front ? "Outside" : "Inside") + note, List.of());
        return true;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void forget(UUID shopId, UUID fileId, Instant now) {
        shops.lockById(shopId).ifPresent(shop -> {
            if (fileId.equals(shop.customerPhotoFileId())) {
                shop.showNoPhoto();
            }
            if (fileId.equals(shop.getShopPhotoFileId())) {
                shop.setPhotos(shop.getOwnerPhotoFileId(), null, now);
            }
            shops.saveAndFlush(shop);
            photos.forgetFile(shopId, fileId);
        });
    }

    /** A photo of before photos were kept one by one has no row yet. */
    private void sendBack(UUID shopId, PhotoKind kind, UUID fileId, int position, Why why, Instant now) {
        photos.put(shopId, kind, fileId, position, PhotoState.CHECKING, null, now);
        photos.sendBack(shopId, kind, fileId, List.of(why.name()));
    }
}
