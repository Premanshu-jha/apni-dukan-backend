package in.apnidukan.salon.domain;

/**
 * The Customers list's filter chips (SalonCustomers). The rules (defaults Premanshu didn't object to, Dec 2026):
 * <ul>
 *   <li>REGULAR: 3 or more completed visits at this salon ({@link #REGULAR_VISITS});</li>
 *   <li>NEW: the first completed visit was within the last 30 days ({@link #NEW_DAYS});</li>
 *   <li>AWAY ("Haven't come lately"): longer since the last visit than the shortest come-back interval
 *       (salon_services.return_after_days, 0 = none) of their usual services, or {@link #AWAY_DEFAULT_DAYS} days when
 *       none has one. Usual services: their 2 most frequent, the latest first on a tie.</li>
 * </ul>
 * A customer can be in more than one (a regular who hasn't come lately).
 */
public enum CustomerFilter {
    ALL, REGULAR, NEW, AWAY;

    public static final int REGULAR_VISITS = 3;
    public static final int NEW_DAYS = 30;
    public static final int AWAY_DEFAULT_DAYS = 60;
    /** How many of a customer's most frequent services are their usual ones. */
    public static final int USUAL_SERVICES = 2;
}
