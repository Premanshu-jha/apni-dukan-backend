package in.apnidukan.shops.domain;

import java.util.Optional;

/**
 * The salon plans, from the smallest, with Premanshu's prices (a month, the full price: no GST is added). No barber
 * limit on any plan; the plan is never shown to customers and never changes search order. The salon module has its
 * own copy of the names (salon.domain.SalonPlan, for the Dashboard's sections): modules don't share classes.
 */
public enum Plan {
    START(499),
    GROW(999),
    PRO(1999);

    /**
     * The free trial's plan (30 days from approval): everything in Pro (Premanshu, 18 Dec 2026). WhatsApp has no monthly
     * count on any plan since 21 Dec 2026 (one thank-you to each new walk-in, on every plan).
     */
    public static final Plan TRIAL = PRO;

    /**
     * The plan taken when none is picked or recorded: a checkout without a choice, a subscription row without a plan
     * (the single price of before was Grow's ₹999), the plan the trial's messages say follows it, and the 3-day
     * Play Store grace after a trial. Grow, as before the Pro trial.
     */
    public static final Plan DEFAULT = GROW;

    private final int priceRupees;

    Plan(int priceRupees) {
        this.priceRupees = priceRupees;
    }

    public int priceRupees() {
        return priceRupees;
    }

    /** Whether this plan has everything the other has. */
    public boolean includes(Plan other) {
        return compareTo(other) >= 0;
    }

    /** The plan of a stored name (salon_subscriptions.plan and the like); empty for null or an unknown name. */
    public static Optional<Plan> of(String name) {
        if (name == null) {
            return Optional.empty();
        }
        for (Plan p : values()) {
            if (p.name().equals(name)) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    /** The higher of two plans. */
    public static Plan higher(Plan a, Plan b) {
        return a.includes(b) ? a : b;
    }
}
