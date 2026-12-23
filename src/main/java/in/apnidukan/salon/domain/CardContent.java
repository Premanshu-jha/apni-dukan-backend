package in.apnidukan.salon.domain;

import java.util.UUID;

/**
 * What an owner chose for a card.
 * @param design      the drawing's number (CardDesign)
 * @param line        a ready line; null with his own words, or for a design without words
 * @param words       his own words as typed; null with a ready line
 * @param photoFileId one of the salon's photos our team approved; null: none
 * @param madeWithAi  he says the photo, or part of it, was made with AI; false without a photo
 * @param link        null: none
 */
public record CardContent(int design, CardLine line, String words, UUID photoFileId, boolean madeWithAi,
                          boolean showPhone, SocialLink link) {
}
