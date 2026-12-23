package in.apnidukan.salon.domain;

/** Which of a salon's in-app messages a card goes with. Stored by name (salon_cards.kind). */
public enum CardKind {
    /** The come-back reminder. */
    NEXT_VISIT,
    /** The birthday wish: never with a link or a phone number. */
    BIRTHDAY
}
