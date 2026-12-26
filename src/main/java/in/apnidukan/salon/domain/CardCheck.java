package in.apnidukan.salon.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One check of a card's own picture or words (salon_card_checks, V291).
 * @param picture    the picture to check; null: only the words
 * @param words      whether the words are checked
 * @param part       of a refusal; null otherwise. Kept, with its reason, while our team looks at a refusal he asked about: until
 *                   they say yes it stays one
 * @param readyAt    since when the AI may look; null: the salon was never approved yet
 * @param askedAt    when he said the refusal is a mistake; he can once
 * @param decidedAt  when it passed or was refused, the last time
 * @param locked     the picture is locked away: nobody gets a link to it
 */
public record CardCheck(UUID id, UUID cardId, UUID shopId, UUID ownerId, CardKind kind, UUID picture, boolean words,
                        State state, WhyPerson whyPerson, CardPart part, CardRefusal reason, boolean madeWithAi,
                        Instant createdAt, Instant readyAt, Instant askedAt, Instant personSince,
                        Instant decidedAt, boolean locked) {

    public enum State {
        /** For the AI. */
        WAITING,
        /** Our team decides. */
        PERSON,
        PASSED,
        REFUSED,
        /** He chose something else meanwhile. */
        DROPPED
    }

    public enum WhyPerson {
        /** He says the refusal is a mistake. */
        ASKED,
        /** The AI gave no answer we could use. */
        NO_ANSWER,
        /** The picture or the words talk to the checker. */
        SPEAKS,
        /** The AI found nothing, but our team took a picture or words of his off lately: a person looks at the next ones. */
        TAKEN_OFF,
        /** The same while a card of his is hidden and nobody decided on it yet: one cut pixel makes the picture another file. */
        HIDDEN,
        /** Many corner marks of QR codes: more than we read, and the AI saw no code. */
        QR_CODE,
        /** Of a work photo: the AI says somebody in it is clearly a child. It never refuses for that. */
        CHILD_SEEN
    }

    /** What kind of picture is locked away; stored by name (salon_card_locks.kind). */
    public enum LockedKind {
        /** An owner's own picture on a card. */
        CARD,
        /** One of the salon's work, on its page. */
        WORK,
        /** The salon from outside or inside. */
        SHOP,
        /** A file in a support ticket, of whoever sent it. */
        CHAT
    }

    /** Why a picture is locked away; stored by name (salon_card_locks.why). */
    public enum WhyLocked {
        /** Perhaps a sexual picture of a child. */
        CHILD,
        /** The AI refused to look at it. That proves nothing about the owner. */
        NO_LOOK,
        /** Our team did. */
        TEAM
    }

    /** Who decided; stored by name. */
    public enum By {
        CODE, FIRST, SECOND, TEAM
    }

    public boolean canAsk() {
        return state == State.REFUSED && askedAt == null && !locked && part != CardPart.CARD;
    }
}
