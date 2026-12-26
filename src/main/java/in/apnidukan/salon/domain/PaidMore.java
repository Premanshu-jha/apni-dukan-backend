package in.apnidukan.salon.domain;

/** The answer to "Your booking was ₹250. Did you pay more?". Stored by name: never rename one, only add. */
public enum PaidMore {
    NO,
    YES,
    /** They paid more because they had more done: says nothing against the salon. */
    ADDED_SERVICE
}
