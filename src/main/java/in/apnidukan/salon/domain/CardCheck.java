package in.apnidukan.salon.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One check of a card's own picture or words (salon_card_checks, V291).
 * @param picture    the picture to check; null: only the words
 * @param words      whether the words are checked
 * @param part       of a refusal; null otherwise (kept while our team looks at a refusal he asked about)
 * @param askedAt    when he said the refusal is a mistake; he can once
 * @param locked     no link to the picture is given to anyone
 */
public record CardCheck(UUID id, UUID cardId, UUID shopId, UUID ownerId, CardKind kind, UUID picture, boolean words,
                        State state, WhyPerson whyPerson, CardPart part, CardRefusal reason, boolean madeWithAi,
                        Instant createdAt, Instant askedAt, Instant personSince, boolean locked) {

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
        SPEAKS
    }

    /** Who decided; stored by name. */
    public enum By {
        CODE, FIRST, SECOND, TEAM
    }

    public boolean canAsk() {
        return state == State.REFUSED && askedAt == null && !locked;
    }
}
