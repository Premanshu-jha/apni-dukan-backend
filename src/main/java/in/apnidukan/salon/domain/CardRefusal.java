package in.apnidukan.salon.domain;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Why a picture or words can't go on a card, the worst first: when more than one is true, the owner hears the first. A code
 * the apps have words for; stored by name (salon_card_checks.reason): never rename one, only add. Those with a field are
 * asked of the AI (resources/card-check); the others are found by our code or chosen by our team.
 */
public enum CardRefusal {
    SEXUAL("sexual", true, CardPart.PICTURE, CardPart.WORDS),
    /** Hate, or an insult to somebody. */
    HATEFUL("hateful", true, CardPart.PICTURE, CardPart.WORDS),
    VIOLENT("violent", true, CardPart.PICTURE, CardPart.WORDS),
    /** A film poster or a star's publicity picture, also in the background: on many a salon's wall, so it never counts. */
    FAMOUS_PERSON("famousPerson", false, CardPart.PICTURE),
    /** A phone number or an address put on the picture, or spelled out in the words. */
    CONTACT("contact", true, CardPart.PICTURE, CardPart.WORDS),
    /** An advertisement for something else than a salon. */
    OTHER_AD("otherAd", true, CardPart.PICTURE, CardPart.WORDS),
    /** A price or a discount: those go in Offers. An honest mistake, so it never counts (PriceWords finds most in the words). */
    PRICE("price", false, CardPart.PICTURE, CardPart.WORDS),
    /** Taken from a website: its mark is on it. */
    COPIED("copied", true, CardPart.PICTURE),
    /** Names another salon (SalonNames). */
    OTHER_SALON(null, true, CardPart.PICTURE, CardPart.WORDS),
    /** A code a customer's phone could read (QrCodes). */
    QR_CODE(null, true, CardPart.PICTURE),
    TOO_DARK("tooDark", false, CardPart.PICTURE),
    /** Blurred, or too far away. */
    NOT_CLEAR("notClear", false, CardPart.PICTURE),
    /** The check couldn't be sure. */
    UNSURE(null, false, CardPart.PICTURE, CardPart.WORDS),
    /** Our team: another reason. */
    OTHER(null, true, CardPart.PICTURE, CardPart.WORDS),
    /**
     * Our team took a card of his off for its picture, words, link, or our rules while this one, with the same, was being
     * checked (CardOffReason, by the same names). The take-off counts itself; this doesn't, and put-back ends it.
     */
    PICTURE(null, false, CardPart.CARD),
    WORDS(null, false, CardPart.CARD),
    LINK(null, false, CardPart.CARD),
    RULES(null, false, CardPart.CARD),
    /** Of a work photo on the salon's page only, where nobody under 18 may be at all: our team saw it. */
    UNDER_18,
    /** Of a work photo only: a card may say "Made with AI", but a picture isn't the salon's work. */
    MADE_WITH_AI;

    private final String field;
    private final boolean counts;
    private final Set<CardPart> parts;

    CardRefusal(String field, boolean counts, CardPart first, CardPart... more) {
        this.field = field;
        this.counts = counts;
        this.parts = EnumSet.of(first, more);
    }

    CardRefusal() {
        this.field = null;
        this.counts = true;
        this.parts = EnumSet.noneOf(CardPart.class);
    }

    /** Whether a work photo can be refused for this. */
    public boolean ofWorkPhoto() {
        return parts.isEmpty() || of(CardPart.PICTURE);
    }

    /** Its name in the AI's answer; null: not asked. */
    public String field() {
        return field;
    }

    public boolean of(CardPart part) {
        return parts.contains(part);
    }

    public static CardRefusal of(CardOffReason off) {
        return switch (off) {
            case PICTURE -> PICTURE;
            case WORDS -> WORDS;
            case LINK -> LINK;
            case RULES -> RULES;
        };
    }

    /** Those asked of the AI about this part, the worst first. */
    public static List<CardRefusal> asked(CardPart part) {
        return Arrays.stream(values()).filter(r -> r.field != null && r.of(part)).toList();
    }

    /** Whether it counts towards stopping a salon's own pictures: never an honest mistake or a bad photo. */
    public boolean counts() {
        return counts;
    }
}
