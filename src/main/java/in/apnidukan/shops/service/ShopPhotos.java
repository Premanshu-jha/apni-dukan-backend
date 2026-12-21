package in.apnidukan.shops.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.shops.domain.PhotoKind;
import in.apnidukan.shops.domain.PhotoReason;
import in.apnidukan.shops.domain.PhotoState;
import in.apnidukan.shops.domain.Shop;
import in.apnidukan.shops.domain.ShopStatus;
import in.apnidukan.shops.repo.ShopPhotoStore;
import in.apnidukan.shops.repo.ShopPhotoStore.Photo;
import in.apnidukan.shops.repo.ShopReviewStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * A shop's photos one by one: which the owner has now, and what our team said of each. The owner's and the front photo are in
 * the shop's own row too (older apps set and read them there); a shop from before this has no rows here, and what our team
 * thinks of its photos is read from the version they last approved. Called with the shop's row locked.
 */
@Service
public class ShopPhotos {

    public static final int INSIDE_MAX = 6;
    public static final int INSIDE_MIN = 2;
    static final int REASONS_MAX = 3;

    private final ShopPhotoStore store;
    private final ShopReviewStore review;
    private final FileRefs files;

    public ShopPhotos(ShopPhotoStore store, ShopReviewStore review, FileRefs files) {
        this.store = store;
        this.review = review;
        this.files = files;
    }

    /**
     * One photo.
     * @param id         the uploaded file's id
     * @param url        valid for at least 15 minutes
     * @param reasons    PhotoReason names, only when SENT_BACK
     * @param fromCamera for our team only: the app said it took it with its own camera (nobody can prove it); null: not said
     */
    public record PhotoView(UUID id, PhotoKind kind, String url, PhotoState state, List<String> reasons,
                            Boolean fromCamera) {
        public PhotoView {
            reasons = List.copyOf(reasons);
        }
    }

    /** A photo our team sends back, and why. */
    public record Marked(UUID photoId, List<String> reasons) {
        public Marked {
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    /** The photos the shop has now, the owner's, the front, then the inside ones in order; without the video. */
    public List<Photo> now(Shop shop) {
        Map<PhotoKind, Map<UUID, Photo>> rows = new HashMap<>();
        List<Photo> inside = new ArrayList<>();
        for (Photo p : store.of(shop.getId())) {
            rows.computeIfAbsent(p.kind(), k -> new HashMap<>()).put(p.fileId(), p);
            if (p.kind() == PhotoKind.INSIDE && p.inUse()) {
                inside.add(p);
            }
        }
        List<Photo> out = new ArrayList<>();
        ShopReviewStore.Snapshot approved = null;
        for (PhotoKind kind : List.of(PhotoKind.OWNER, PhotoKind.FRONT)) {
            UUID file = kind == PhotoKind.OWNER ? shop.getOwnerPhotoFileId() : shop.getShopPhotoFileId();
            if (file == null) {
                continue;
            }
            Photo row = rows.getOrDefault(kind, Map.of()).get(file);
            if (row == null) {
                if (approved == null) {
                    approved = review.lastApproved(shop.getId()).orElse(null);
                }
                boolean ok = approved != null && file.equals(kind == PhotoKind.OWNER ? approved.ownerPhotoFileId()
                        : approved.shopPhotoFileId())
                        || approved == null && shop.getStatus() == ShopStatus.APPROVED && shop.getRecheckSince() == null;
                row = new Photo(kind, file, 0, ok ? PhotoState.OK : PhotoState.CHECKING, List.of(), null, true, ok);
            }
            out.add(row);
        }
        if (shop.getType() == in.apnidukan.shops.domain.ShopType.SALON) {
            out.addAll(inside);
        }
        return out;
    }

    /** With links, as the owner's app and our team's page show them. */
    public List<PhotoView> views(List<Photo> photos) {
        Map<UUID, String> links = photos.isEmpty() ? Map.of()
                : files.links(photos.stream().map(Photo::fileId).toList());
        return photos.stream().map(p -> new PhotoView(p.fileId(), p.kind(), links.get(p.fileId()), p.state(), p.reasons(),
                p.fromCamera())).toList();
    }

    /** What the app said of the video's camera; null: nothing. */
    public Boolean videoFromCamera(Shop shop) {
        return shop.getShopVideoFileId() == null ? null : store.of(shop.getId()).stream()
                .filter(p -> p.kind() == PhotoKind.VIDEO && p.fileId().equals(shop.getShopVideoFileId()))
                .map(Photo::fromCamera).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** The owner's, the front photo or the video is this one from now on (saved in the shop's row by the caller). */
    void changed(Shop shop, PhotoKind kind, UUID fileId, Boolean fromCamera, Instant now) {
        boolean approved = kind != PhotoKind.VIDEO && review.lastApproved(shop.getId())
                .filter(a -> fileId.equals(kind == PhotoKind.OWNER ? a.ownerPhotoFileId() : a.shopPhotoFileId())).isPresent();
        // Back to the one our team approved last: nothing new to look at
        store.put(shop.getId(), kind, fileId, 0, approved ? PhotoState.OK : PhotoState.CHECKING, fromCamera, now);
        store.notInUse(shop.getId(), kind, List.of(fileId));
        store.dropReplaced(shop.getId(), kind);
    }

    /** The shop changed its kind while signing up: its inside photos go. */
    void forgetInside(Shop shop) {
        store.forget(shop.getId(), PhotoKind.INSIDE);
    }

    /** It closed for good: its photos go with its other files (ShopRetirement). */
    void forgetAll(UUID shopId) {
        store.forget(shopId, null);
    }

    boolean uses(UUID fileId) {
        return store.uses(fileId);
    }

    /** The inside photos customers see now, in order. */
    List<UUID> insideShown(UUID shopId) {
        return store.insideShown(shopId, INSIDE_MAX);
    }

    /** The inside photos now, in order. */
    List<UUID> inside(UUID shopId) {
        return store.of(shopId).stream().filter(p -> p.kind() == PhotoKind.INSIDE && p.inUse()).map(Photo::fileId).toList();
    }

    /** These are the inside photos from now on, in this order; one our team saw already keeps its state. */
    void setInside(Shop shop, List<UUID> fileIds, Set<UUID> fromCamera, Instant now) {
        int position = 1;
        for (UUID id : fileIds) {
            store.put(shop.getId(), PhotoKind.INSIDE, id, position++, PhotoState.CHECKING,
                    fromCamera.contains(id) ? Boolean.TRUE : null, now);
        }
        store.notInUse(shop.getId(), PhotoKind.INSIDE, fileIds);
        store.dropReplaced(shop.getId(), PhotoKind.INSIDE);
    }

    /** Our team approved the business: every photo it has now is fine. 409 PHOTOS_NOT_CHECKED while one is sent back. */
    void approve(Shop shop, Instant now) {
        List<Photo> photos = now(shop);
        if (photos.stream().anyMatch(p -> p.state() == PhotoState.SENT_BACK)) {
            throw new ApiException(HttpStatus.CONFLICT, "PHOTOS_NOT_CHECKED",
                    "A photo was sent back and the owner hasn't taken it again yet.");
        }
        photos.forEach(p -> good(shop, p, now));
        replacedGo(shop);
    }

    /**
     * Our team sent the business back, or asked for a fix: the photos marked are to be taken again; the others of this check
     * are fine, except the owner's own (that one is approved with the business, by whoever compared him with it).
     */
    void decide(Shop shop, List<Photo> photos, Map<UUID, List<String>> marked, Instant now) {
        for (Photo p : photos) {
            List<String> reasons = marked.get(p.fileId());
            if (reasons != null) {
                store.put(shop.getId(), p.kind(), p.fileId(), p.position(), PhotoState.CHECKING, null, now);
                store.sendBack(shop.getId(), p.kind(), p.fileId(), reasons);
            } else if (p.kind() != PhotoKind.OWNER && p.state() != PhotoState.SENT_BACK) {
                good(shop, p, now);
            }
        }
        replacedGo(shop);
    }

    private void good(Shop shop, Photo p, Instant now) {
        store.put(shop.getId(), p.kind(), p.fileId(), p.position(), PhotoState.CHECKING, null, now);
        store.ok(shop.getId(), p.kind(), p.fileId());
        if (p.kind() == PhotoKind.FRONT && shop.getType() == in.apnidukan.shops.domain.ShopType.SALON) {
            shop.showPhoto(p.fileId());
        }
    }

    private void replacedGo(Shop shop) {
        for (PhotoKind kind : List.of(PhotoKind.OWNER, PhotoKind.FRONT, PhotoKind.INSIDE)) {
            store.dropReplaced(shop.getId(), kind);
        }
    }

    /**
     * What our team marked, by photo. 400 VALIDATION_FAILED on "photos": one that isn't this shop's now, twice, without a
     * reason or with more than {@value #REASONS_MAX}, or a reason that doesn't fit it.
     */
    static Map<UUID, List<String>> marked(List<Marked> in, List<Photo> photos) {
        Map<UUID, Photo> byId = new HashMap<>();
        photos.forEach(p -> byId.put(p.fileId(), p));
        Map<UUID, List<String>> out = new HashMap<>();
        for (Marked m : in) {
            Photo p = m.photoId() == null ? null : byId.get(m.photoId());
            if (p == null) {
                throw invalid("one of them isn't a photo of this business now");
            }
            Set<String> reasons = new LinkedHashSet<>(m.reasons());
            if (reasons.isEmpty() || reasons.size() > REASONS_MAX) {
                throw invalid("1 to " + REASONS_MAX + " reasons for each photo");
            }
            for (String r : reasons) {
                if (!fits(r, p.kind())) {
                    throw invalid(r + " isn't a reason for this photo");
                }
            }
            if (out.put(p.fileId(), List.copyOf(reasons)) != null) {
                throw invalid("each photo once");
            }
        }
        return out;
    }

    private static boolean fits(String reason, PhotoKind kind) {
        for (PhotoReason r : PhotoReason.values()) {
            if (r.name().equals(reason)) {
                return r.fits(kind);
            }
        }
        return false;
    }

    /** The general reasons that say the same, for apps that don't show photos one by one; in the photos' order. */
    static List<String> general(Map<UUID, List<String>> marked, List<Photo> photos) {
        Set<String> out = new LinkedHashSet<>();
        for (Photo p : photos) {
            for (String r : marked.getOrDefault(p.fileId(), List.of())) {
                out.add(PhotoReason.valueOf(r).general(p.kind()).name());
            }
        }
        return List.copyOf(out);
    }

    private static ApiException invalid(String problem) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                Map.of("photos", problem));
    }

    /** Whether some of these files are new to the shop's inside photos. */
    boolean newInside(UUID shopId, Collection<UUID> fileIds) {
        return !new HashSet<>(inside(shopId)).containsAll(fileIds);
    }
}
