package in.apnidukan.salon.domain;

/**
 * The ready lines on a card, by code: the apps have each in every language, so every reader gets it in theirs. Stored by
 * name (salon_cards.line): never rename one, only add. Which salon may have which: {@link CardSalon}.
 */
public enum CardLine {
    /** "Your chair is waiting." */
    CHAIR,
    /** "See you soon." */
    SOON,
    /** "Time for a fresh look?" */
    FRESH,
    /** "Facial, haircut, hair spa. Book your time.": the salon's first services, two or three. */
    SERVICES,
    /** "Please book before you come." */
    APPOINT,
    /** "Bridal and function bookings open.": only for a salon that does bridal. */
    BRIDAL,
    /** "Time to relax?" */
    RELAX,
    /** Birthday: "Warm wishes from all of us." */
    WARM,
    /** Birthday: "Have a wonderful year ahead." */
    YEAR,
    /** To new people: "New here? Come and see us." */
    NEW_HERE,
    /** To new people: "Book your time before you come." */
    BOOK_FIRST;

    /** SERVICES names this many services at most, and needs this many at least. */
    public static final int MOST_SERVICES = 3;
    public static final int FEWEST_SERVICES = 2;

    /**
     * The line that is true of the salon as it is now: a card never names services it doesn't have, nor bridal bookings
     * it no longer takes.
     */
    public CardLine trueFor(int services, boolean bridal) {
        return this == SERVICES && services < FEWEST_SERVICES || this == BRIDAL && !bridal ? FRESH : this;
    }
}
