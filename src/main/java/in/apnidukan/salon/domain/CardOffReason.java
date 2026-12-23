package in.apnidukan.salon.domain;

/** Why our team took a card off; the owner is told in his language. Stored by name (salon_cards.taken_off_reason). */
public enum CardOffReason {
    PICTURE,
    WORDS,
    /** The page behind the link. */
    LINK,
    /** Against our rules for cards in another way. */
    RULES
}
