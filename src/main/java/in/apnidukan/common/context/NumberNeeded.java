package in.apnidukan.common.context;

import java.time.LocalDate;
import java.util.Optional;

/**
 * No number for customers, no new online bookings: such a salon isn't in the list, its page still opens, walk-ins and all its own
 * tools go on, and bookings already made stay. Which salons this is for today is decided here (the auth module knows the policies);
 * whether a salon has a number is {@link #HAS} for the database, the same as PublicNumberRule's.
 */
public interface NumberNeeded {

    enum Who {
        /** No policy that says customers see the number is in force: nobody could answer. */
        NOBODY,
        /** Those approved since that policy is in force. Salons live before have until {@link #everybodyFrom}. */
        NEW_SALONS,
        EVERYBODY
    }

    Who who();

    /** The first day a salon that was live before needs one too; empty: not decided. */
    Optional<LocalDate> everybodyFrom();

    /** The first version of the partner app's policy that says customers see the number; "" for none. */
    String version();

    /**
     * SQL: the salon has one, "... AND pn.shop_id = " and the salon's id and ")" to follow. Its present owner chose it, it is confirmed,
     * and he agreed to the policy ({@code ?}: {@link #version}). Counted, not EXISTS: that the database may answer by reading every
     * owner's consent first, this it looks up by key for each salon it gets to.
     */
    String HAS = "(SELECT count(*) > 0 FROM salon_public_numbers pn JOIN shop_members pm ON pm.shop_id = pn.shop_id "
            + "AND pm.user_id = pn.owner_id AND pm.role = 'OWNER' JOIN policy_consents pc ON pc.user_id = pn.owner_id "
            + "AND pc.side = 'PARTNER' AND pc.version >= ? WHERE (pn.same OR pn.number IS NOT NULL) AND pn.shop_id = ";

    /** SQL: it was live before; the salon's id and ")" to follow. */
    String LIVE_BEFORE = "(SELECT count(*) > 0 FROM salon_number_grace ng WHERE ng.shop_id = ";
}
