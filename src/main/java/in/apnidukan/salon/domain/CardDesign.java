package in.apnidukan.salon.domain;

import java.util.Arrays;
import java.util.Optional;

/**
 * The cards the apps can draw, each by a number that is the same in both apps (their src/cards/types.ts). Stored by number
 * (salon_cards.design): never give one to another drawing, only add; 22 and up are kept free. A number read that isn't here
 * (written by a newer server) is passed on as it is: the app then draws a safe card.
 */
public enum CardDesign {
    /** The owner's own picture, on any kind of card; checked before anyone sees it. Words are his choice. */
    OWN(0, null, true, true),
    /** Barber pole, with the salon's photo. */
    POSTER(1, CardKind.NEXT_VISIT, false, true),
    CHAIR(2, CardKind.NEXT_VISIT, false, true),
    /** Garland arch, with the salon's photo. */
    ARCH(3, CardKind.NEXT_VISIT, true, true),
    /** Only the salon's photo and name. */
    QUIET(4, CardKind.NEXT_VISIT, true, false),
    /** Mirror and flowers. */
    MIRROR(5, CardKind.NEXT_VISIT, true, true),
    MARIGOLD(6, CardKind.BIRTHDAY, true, true),
    /** Lit mirror, with the salon's photo. */
    VANITY(7, CardKind.BIRTHDAY, true, true),
    /** Barber pole candles. */
    POLES(8, CardKind.BIRTHDAY, false, true),
    GOLD(9, CardKind.BIRTHDAY, true, true),
    /** The salon's photo, in the look of its kind (CardSalon). */
    SALON(20, CardKind.NEW_PEOPLE, true, true),
    /** Up to three of its services with their prices of the moment, in the look of its kind. */
    PRICES(21, CardKind.NEW_PEOPLE, true, false);

    private final int number;
    private final CardKind kind;
    private final boolean forSpa;
    private final boolean words;

    CardDesign(int number, CardKind kind, boolean forSpa, boolean words) {
        this.number = number;
        this.kind = kind;
        this.forSpa = forSpa;
        this.words = words;
    }

    /** The design with this number that an owner may choose for this kind of card. */
    public static Optional<CardDesign> choice(int number, CardKind kind, boolean spa) {
        return Arrays.stream(values()).filter(d -> d.number == number && (d.kind == null || d.kind == kind) && (!spa || d.forSpa)).findFirst();
    }

    public int number() {
        return number;
    }

    /** Whether it carries any words besides the salon's name and area. */
    public boolean words() {
        return words;
    }
}
