package in.apnidukan.salon.domain;

/** Why our team took a card off; the owner is told in his language. Stored by name (salon_cards.taken_off_reason). */
public enum CardOffReason {
    PICTURE,
    WORDS,
    /** The page behind its link: cards have had none since V308, so only earlier ones say it. */
    LINK,
    /** Against our rules for cards in another way. */
    RULES
}
