package in.apnidukan.shops.domain;

/** Which of a shop's pictures (shop_photos.kind). */
public enum PhotoKind {
    /** The owner's own photo: for our team only. */
    OWNER,
    /** The shop from outside; customers see it. */
    FRONT,
    /** A salon from inside, 2 to 6 in order; customers see them. */
    INSIDE,
    /** The short video, for our team only; here only for what the app said of its camera. */
    VIDEO
}
