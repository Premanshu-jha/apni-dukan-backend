package in.apnidukan.salon.domain;

/** What a salon's own card is for. Stored by name (salon_cards.kind). */
public enum CardKind {
    /** With the come-back reminder. */
    NEXT_VISIT(SalonPlan.GROW),
    /** With the birthday wish: never with a phone number. */
    BIRTHDAY(SalonPlan.GROW);

    private final SalonPlan from;

    CardKind(SalonPlan from) {
        this.from = from;
    }

    /** Whether a salon on this plan has this card; the free trial is Pro. */
    public boolean on(SalonPlan plan) {
        return plan.includes(from);
    }
}
