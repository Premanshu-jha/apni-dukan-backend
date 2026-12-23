package in.apnidukan.salon.domain;

/** What of a card is checked before customers see it, or refused. Stored by name (salon_card_checks.part). */
public enum CardPart {
    /** The owner's own picture. */
    PICTURE,
    /** His own words. */
    WORDS,
    /** The card as a whole: our team took one like it off while this one was being checked. Nothing is said of the other two. */
    CARD
}
