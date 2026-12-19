package in.apnidukan.shops.domain;

/** Where a photo stands with our team (shop_photos.state). */
public enum PhotoState {
    CHECKING,
    OK,
    /** To take again; its PhotoReasons say why. */
    SENT_BACK
}
