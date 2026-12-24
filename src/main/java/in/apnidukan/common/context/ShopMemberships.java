package in.apnidukan.common.context;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * "Which shop does this person work in, and as what?" Implemented by the shops module; used by sign-in to put the
 * shop and role into the access token, and by the salon module to check the shop is a salon and who is asking,
 * without either depending on the shops module. Always read from the database, so it is never out of date.
 */
public interface ShopMemberships {

    Optional<Membership> find(UUID userId);

    /** find() for several people in one query (those in no shop are left out). */
    default Map<UUID, Membership> findAll(java.util.Collection<UUID> userIds) {
        Map<UUID, Membership> out = new java.util.HashMap<>();
        for (UUID id : userIds) {
            find(id).ifPresent(m -> out.put(id, m));
        }
        return out;
    }

    /** Everyone working in this shop, owner first, then by when they joined. */
    List<Member> members(UUID shopId);

    /**
     * Invites the person with this phone to sign in as this barber profile of the salon (see ShopInvitesService): the
     * same answer whether or not the number has an account; he joins when he accepts. A waiting invitation for the
     * profile with another phone is replaced. The caller holds the profile's lock. Returns the phone as stored.
     * 400 INVALID_PHONE / VALIDATION_FAILED (own number); 409 ALREADY_A_MEMBER (already in this salon),
     * 409 INVITE_PENDING (this phone has another invitation waiting here); 429 after 20 invitations a day.
     * @param walkIns he may add walk-ins once he accepts; null: no, or as the waiting invitation for this phone says
     */
    String inviteBarber(UUID shopId, UUID ownerId, UUID staffId, String phone, Boolean walkIns);

    /** Cancels the barber profile's waiting sign-in invitation, if any (the caller holds the profile's lock). */
    void cancelBarberInvite(UUID shopId, UUID staffId, UUID by);

    /** The salon's waiting barber invitations: profile → the phone invited. */
    Map<UUID, String> waitingBarberInvites(UUID shopId);

    /**
     * Whether this person is still the shop's owner, read with the shop's row (FOR SHARE) and then their membership
     * row (FOR UPDATE) locked until the transaction ends, in that order, as a hand-over or closing takes them: one
     * being accepted at this moment either finished first (false) or waits for us.
     */
    boolean lockOwner(UUID shopId, UUID userId);

    /** Removes a person from a shop (never the owner). Does nothing if they aren't a member of it. */
    void removeMember(UUID shopId, UUID userId);

    /**
     * @param role     OWNER, HELPER or BARBER
     * @param shopType KIRANA or SALON
     */
    record Membership(UUID shopId, String role, String shopType) {
    }

    /** @param role OWNER, HELPER or BARBER */
    record Member(UUID userId, String role) {
    }
}
