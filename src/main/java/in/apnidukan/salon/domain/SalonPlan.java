package in.apnidukan.salon.domain;

/**
 * A salon's plan (salon_plans, V120), from the smallest: what its Dashboard is sent (SalonDashboard). START: Visits and
 * Busy hours; GROW adds Your customers, Due this week and Who comes back; PRO adds Recorded income, Best services and
 * Each barber.
 */
public enum SalonPlan {
    START, GROW, PRO;

    /** Whether this plan has everything the other has. */
    public boolean includes(SalonPlan other) {
        return compareTo(other) >= 0;
    }
}
