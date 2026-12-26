package in.apnidukan.common.context;

import java.util.Collection;
import java.util.UUID;

/**
 * Told by the shops module about changes other modules must react to, inside the same transaction as the change.
 */
public interface ShopChangeListener {

    /**
     * The location changed (address, area, city, pincode or map pin). The salon module rewrites pending booking
     * reminders, which carry the address and the map link.
     */
    void locationChanged(UUID shopId);

    /**
     * The field team approved the shop (its row is saved): for the first time, after a suspension, or a live one's re-check. The
     * salon module works out its price group.
     */
    default void approved(UUID shopId) {
    }

    /** The owner said something else of his salon: which kind it is (saved). The salon module looks at its price group again. */
    default void described(UUID shopId) {
    }

    /**
     * Apni Dukan suspended the shop: customers can't find it any more. The salon module cancels its upcoming online
     * bookings and tells each customer. Called after the shop's row is saved (and locked) as SUSPENDED, so a booking
     * in progress has finished and new ones see the status.
     */
    void suspended(UUID shopId);

    /**
     * Somebody is about to leave the shop, or to hand it over; nothing is written or locked yet. The salon module takes the salon's calendar
     * lock here, which everybody takes before the shop's row and the people's: taken later it could deadlock with them.
     */
    default void memberLeaving(UUID shopId) {
    }

    /**
     * A helper or barber left the shop or was removed (their membership is already gone). The salon module takes
     * away their walk-in access and unlinks a barber's sign-in from his barber profile.
     */
    void memberRemoved(UUID shopId, UUID userId);

    /**
     * The owner closed the shop for good (its row is saved, and locked, as CLOSED; memberships end right after). The
     * salon module cancels its upcoming online bookings and tells each customer, as for a suspension.
     */
    void closed(UUID shopId);

    /**
     * A helper or barber of the shop took it over (hand-over accepted; their membership is now OWNER). The salon
     * module takes away walk-in access they no longer need and unlinks a barber's sign-in from his barber profile
     * (the profile, his hours and bookings stay with the salon), since the owner sees every barber.
     */
    void becameOwner(UUID shopId, UUID userId);

    /**
     * Several people left at once (the shop closed; their memberships are already gone): memberRemoved for each, done
     * together. The salon module answers it in a few statements however many there are.
     */
    default void membersRemoved(UUID shopId, Collection<UUID> userIds) {
        userIds.forEach(userId -> memberRemoved(shopId, userId));
    }

    /**
     * A barber profile's sign-in invitation is about to be cancelled by the owner: the salon module takes the
     * profile's lock first, the order accepting takes them in (see ShopInvitesService).
     */
    default void barberInviteChanging(UUID shopId, UUID staffId) {
    }

    /**
     * Someone is accepting an invitation to sign in as this barber profile (before it is marked accepted): the salon
     * module locks the profile and refuses (409 INVITE_GONE) if it was switched off or got a sign-in meanwhile.
     */
    default void barberJoining(UUID shopId, UUID staffId) {
    }

    /** They joined as this barber (their BARBER membership is saved): the salon module links the profile to them. */
    default void barberJoined(UUID shopId, UUID staffId, UUID userId) {
    }

    /**
     * They joined by an invitation of the owner ({@code by}), which says whether they may add walk-ins; after
     * barberJoined. The salon module gives them that access, or takes away what is left of an earlier one.
     */
    default void walkInsDecided(UUID shopId, UUID userId, boolean allowed, UUID by) {
    }

    /**
     * A closed shop's personal data is being taken out of use (ShopRetirement, in its transaction, the shop's row
     * locked; DPDP). Each module wipes what it holds about the shop's people (the salon module: the barbers' names and
     * photos, also in their history) and returns what it wiped, for the shop's locked copy. Photos only lose their
     * column here: the shops module retires the files themselves afterwards.
     */
    default java.util.Map<String, Object> retiring(UUID shopId, java.time.Instant now) {
        return java.util.Map.of();
    }

    /**
     * Files of a closed shop that must not go with its others yet, asked right after {@link #retiring}: the module lets them go itself
     * (the salon module: photos our team must decide on first).
     */
    default java.util.Set<UUID> keptFiles(UUID shopId) {
        return java.util.Set.of();
    }
}
