package in.apnidukan.salon.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One version of a salon's card (salon_cards, V290). Its content never changes; a change is another version.
 * @param ownerId  who chose it
 * @param check    whether its own words and picture may go out; the salon's card now is always OK (V291)
 * @param current  the salon's card of this kind now (an earlier one lives on in the messages it went with)
 * @param onSince  since when it goes with the messages, or is shown; null: he stopped it
 * @param takenOff our team took it off; null: it didn't
 * @param hiddenAt since when nobody sees it, until our team has looked at what customers told us; null: it isn't hidden
 */
public record SalonCard(UUID id, UUID shopId, CardKind kind, UUID ownerId, CardContent content, Check check,
                        boolean current, Instant onSince, Instant createdAt, TakenOff takenOff, Instant hiddenAt) {

    public enum Check {
        OK, CHECKING, REFUSED
    }

    /** @param reason what the owner is told */
    public record TakenOff(Instant at, CardOffReason reason) {
    }

    public boolean on() {
        return onSince != null;
    }

    /** Whether the owner's side lets it go with a message, or be shown; the salon's plan and status are the messages' own rules. */
    public boolean goesOut() {
        return current && on() && check == Check.OK && takenOff == null && hiddenAt == null;
    }
}
