package in.apnidukan.shops.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Why our team sent one photo back. The new app has the words for each, with how to fix it; an older app is given the general
 * reason of its kind ({@link #general}). Stored by name (shop_photos.reasons): never rename one, only add.
 */
public enum PhotoReason {
    BOARD_NOT_VISIBLE(PhotoKind.FRONT),
    OWNER_PHOTO_UNCLEAR(PhotoKind.OWNER),
    TOO_DARK(PhotoKind.OWNER, PhotoKind.FRONT, PhotoKind.INSIDE),
    SHAKY(PhotoKind.OWNER, PhotoKind.FRONT, PhotoKind.INSIDE),
    SHOWS_A_FACE(PhotoKind.FRONT, PhotoKind.INSIDE),
    NOT_THIS_SALON(PhotoKind.FRONT, PhotoKind.INSIDE),
    /** Nude, faked, or somebody under 18: our team took it off a live salon. */
    NOT_ALLOWED(PhotoKind.FRONT, PhotoKind.INSIDE);

    private final Set<PhotoKind> kinds;

    PhotoReason(PhotoKind first, PhotoKind... more) {
        this.kinds = EnumSet.of(first, more);
    }

    public boolean fits(PhotoKind kind) {
        return kinds.contains(kind);
    }

    /** The whole business's reason that says the same, for apps that don't show photos one by one. */
    public ReviewReason general(PhotoKind kind) {
        return switch (kind) {
            case OWNER -> ReviewReason.OWNER_PHOTO_UNCLEAR;
            case INSIDE -> ReviewReason.INSIDE_PHOTOS;
            default -> this == BOARD_NOT_VISIBLE ? ReviewReason.BOARD_NOT_VISIBLE : ReviewReason.SHOP_FRONT_PHOTO;
        };
    }
}
