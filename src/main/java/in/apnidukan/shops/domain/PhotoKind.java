package in.apnidukan.shops.domain;

/** Which of a shop's pictures (shop_photos.kind). */
public enum PhotoKind {
    /** The owner's own photo: for our team only. */
    OWNER,
    /** The shop from outside; customers see it. */
    FRONT,
    /** A salon from inside, {@value #INSIDE_MIN} to {@value #INSIDE_MAX} in order; customers see them. */
    INSIDE,
    /** The short video, for our team only; here only for what the app said of its camera. */
    VIDEO;

    /**
     * As many inside photos a salon has at most, and customers see: the first ones that are approved, in the owner's order. One from before
     * this limit (it was 6) keeps those it has, but gets no more. The only place that says so.
     */
    public static final int INSIDE_MAX = 3;
    /** A salon needs so many to be sent to our team, and keeps them once it is live. */
    public static final int INSIDE_MIN = 1;
}
