package in.apnidukan.salon.repo;

/**
 * Who a salon's offers, come-back reminders and birthday wishes can go to, in one place: the statements that send
 * them (SalonOfferStore, VisitFollowUpStore, BirthdayStore, WalkInWhatsAppStore) and the one that tells a customer
 * whether this salon can write to them (SalonStopStore.canWrite) are built from the same conditions, so what the customer app
 * shows can't differ from what is sent.
 *
 * Every condition is about the account {@code u} (users) and the salon {@code s} (its {@code id}); the two about a
 * visit also read the appointment {@code a}, and a walk-in's number {@code w} (walk_in_contacts).
 */
final class SalonMessageRules {

    /** A live account that doesn't work in the salon (owner, helper or barber). */
    static final String OUTSIDER = "u.deleted_at IS NULL "
            + "AND NOT EXISTS (SELECT 1 FROM shop_members m WHERE m.user_id = u.id AND m.shop_id = s.id)";

    /** The account booked appointment {@code a} in the app, and came: offers, come-back reminders and wishes. */
    static final String BOOKED_AND_CAME = "a.customer_id = u.id AND a.kind = 'BOOKING' AND a.status = 'COMPLETED'";

    /** Appointment {@code a} is a walk-in with the account's number ({@code w}), who came: come-backs and wishes. */
    static final String WALKED_IN = "w.phone = u.phone AND a.status = 'COMPLETED'";

    /**
     * The account was made before its number's latest walk-in at the salon (so a salon can't write to an account by its
     * number alone: Sneha's H1; ix_walk_in_contacts_shop_phone_created).
     */
    static final String BEFORE_LATEST_WALK_IN = "NOT EXISTS (SELECT 1 FROM walk_in_contacts c WHERE c.shop_id = s.id "
            + "AND c.phone = u.phone AND c.created_at <= u.created_at AND NOT EXISTS (SELECT 1 FROM walk_in_contacts v "
            + "WHERE v.shop_id = s.id AND v.phone = u.phone AND v.created_at > c.created_at))";

    /** The account hasn't stopped the salon's messages (V284). */
    static final String NOT_STOPPED = "NOT EXISTS (SELECT 1 FROM salon_offer_mutes x WHERE x.user_id = u.id "
            + "AND x.shop_id = s.id AND x.stopped_at IS NOT NULL)";

    /**
     * Whether the salon can write to the account, now or later: they came once, by a booking in the app or as a walk-in
     * with their number. Left out on purpose, because each can change without another visit: what they stopped, the
     * general switches, a birthday not typed in yet, the salon's plan. A walk-in counts as long as its number is kept
     * (12 months after the last visit: WalkInRetentionJob), longer than any reminder waits. Two parameters: the salon,
     * the account.
     */
    static final String CAN_WRITE = "SELECT EXISTS (SELECT 1 FROM users u CROSS JOIN (SELECT ?::uuid AS id) s "
            + "WHERE u.id = ? AND " + OUTSIDER + " AND ("
            + "EXISTS (SELECT 1 FROM appointments a WHERE a.shop_id = s.id AND " + BOOKED_AND_CAME + ") "
            + "OR (EXISTS (SELECT 1 FROM walk_in_contacts w JOIN appointments a ON a.id = w.appointment_id "
            + "WHERE w.shop_id = s.id AND " + WALKED_IN + ") AND " + BEFORE_LATEST_WALK_IN + ")))";

    private SalonMessageRules() {
    }
}
