package in.apnidukan.salon.domain;

import java.util.List;
import java.util.UUID;

/**
 * What an owner chose for a card.
 * @param design      the drawing's number (CardDesign)
 * @param line        a ready line; null with his own words, or for a design without words
 * @param words       his own words as typed; null with a ready line
 * @param photoFileId one of the salon's photos our team approved, or for CardDesign.OWN his own picture; null: none
 * @param madeWithAi  the photo, or part of it, was made with AI: he says so, or we found it; false without a photo
 * @param link        null: none
 * @param services    of CardDesign.PRICES: whose prices it shows, in his order; never a price. Empty for every other
 */
public record CardContent(int design, CardLine line, String words, UUID photoFileId, boolean madeWithAi,
                          boolean showPhone, SocialLink link, List<UUID> services) {

    /** So many prices at most on a card. */
    public static final int MOST_PRICES = 3;

    public CardContent {
        services = List.copyOf(services);
    }

    /** The card is his own picture, not one of the drawings. */
    public boolean own() {
        return design == CardDesign.OWN.number();
    }
}
