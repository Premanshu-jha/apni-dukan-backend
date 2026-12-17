package in.apnidukan.shops.domain;

import java.util.Optional;

/**
 * The salon plans, from the smallest, with Premanshu's prices (a month, the full price: no GST is added). No barber
 * limit on any plan; the plan is never shown to customers and never changes search order. The salon module has its
 * own copy of the names (salon.domain.SalonPlan, for the Dashboard's sections): modules don't share classes.
 */
public enum Plan {
    START(499, 0),
    GROW(999, 150),
    PRO(1999, 300);

    /** The free trial's plan (30 days from approval). */
    public static final Plan TRIAL = GROW;

    private final int priceRupees;
    private final int whatsAppCap;

    Plan(int priceRupees, int whatsAppCap) {
        this.priceRupees = priceRupees;
        this.whatsAppCap = whatsAppCap;
    }

    public int priceRupees() {
        return priceRupees;
    }

    /**
     * WhatsApp messages to walk-ins a month (India time) on this plan (decided 17 Dec 2026; the trial has Grow's).
     * The salon module counts against its own copy (salon.service.SalonFeatures.cap); PlanCapsTest keeps them equal.
     */
    public int whatsAppCap() {
        return whatsAppCap;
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
