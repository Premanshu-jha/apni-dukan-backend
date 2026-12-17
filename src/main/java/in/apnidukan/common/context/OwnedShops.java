package in.apnidukan.common.context;

import java.util.Optional;
import java.util.UUID;

/**
 * Implemented by the shops module, for support deleting an owner's account on a verified request (M13): the shop the
 * person owns, and closing it first, exactly as the owner's own close does (its AutoPay stopped at Razorpay, its
 * Google Play purchase stopped renewing, upcoming bookings cancelled, everyone's membership ended).
 */
public interface OwnedShops {

    /**
     * The shop a person owns, as support sees it before deleting.
     * @param autoPay    a Razorpay AutoPay is on (it is cancelled at Razorpay when the shop closes)
     * @param googlePlay a Google Play subscription renews by itself (it is stopped renewing when the shop closes)
     */
    record OwnedShop(UUID shopId, long shopCode, String name, String type, String status, boolean autoPay,
                     boolean googlePlay) {
    }

    /** The shop this person owns, if any (a helper's or barber's shop isn't theirs). */
    Optional<OwnedShop> ownedBy(UUID userId);

    /**
     * Closes the shop this person owns, by support ({@code by}), in the caller's transaction (taking the shop's row
     * before anything of the person's). Returns the shop as it was just before, or empty when they own none (closed
     * meanwhile).
     */
    Optional<OwnedShop> closeForAccountDeletion(UUID ownerId, UUID by);

    /**
     * Neha's L1: the shop's Razorpay AutoPay cancel was asked for and Razorpay hasn't confirmed it yet (the cancel is
     * tried again until it has): "AutoPay stop pending". Nothing is refunded either way.
     */
    boolean autoPayStopPending(UUID shopId);

    /**
     * Neha's A2: the shop's Google Play renewal was asked to stop and Google hasn't confirmed it yet (tried again until
     * it has): "Google Play stop pending". Nothing is refunded either way.
     */
    boolean googlePlayStopPending(UUID shopId);
}
