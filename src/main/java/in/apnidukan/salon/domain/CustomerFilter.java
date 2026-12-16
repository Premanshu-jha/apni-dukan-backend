package in.apnidukan.salon.domain;

/**
 * The Customers list's filter chips (SalonCustomers). The rules (defaults Premanshu didn't object to, Dec 2026):
 * <ul>
 *   <li>REGULAR: 3 or more completed visits at this salon ({@link #REGULAR_VISITS});</li>
 *   <li>NEW: the first completed visit was within the last 30 days ({@link #NEW_DAYS});</li>
 *   <li>AWAY ("Haven't come lately"): longer since the last visit than the shortest come-back interval
 *       (salon_services.return_after_days, 0 = none) of their usual services, or {@link #AWAY_DEFAULT_DAYS} days when
 *       none has one. Usual services: their 2 most frequent, the latest first on a tie.</li>
 *   <li>DUE (no chip of its own: opened from the Dashboard's Due this week): due for a visit today or in the
 *       {@link #DUE_DAYS} days from today by the come-back reminder's own rule (the last visit's India end date plus
 *       the shortest non-zero come-back interval of its services), with no booking or walk-in kept for later still to
 *       come. The same people as the Dashboard's Due card.</li>
 * </ul>
 * A customer can be in more than one (a regular who hasn't come lately).
 */
public enum CustomerFilter {
    ALL, REGULAR, NEW, AWAY, DUE;

    public static final int REGULAR_VISITS = 3;
    public static final int NEW_DAYS = 30;
    public static final int AWAY_DEFAULT_DAYS = 60;
    /** Due: today and the days after it, this many in all. */
    public static final int DUE_DAYS = 7;
    /** How many of a customer's most frequent services are their usual ones. */
    public static final int USUAL_SERVICES = 2;
}
