package in.apnidukan.salon.domain;

import in.apnidukan.common.context.PriceGroup;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What a salon tells customers of itself, as they may see it now: nothing that waits for a check, was refused or is hidden.
 *
 * @param readyLine a ready line's code (the apps have the words); null: none, or his own words
 * @param ownWords  what the owner wrote himself; null: none, or a ready line
 * @param knownFor  the services he chose, in his order; one that can't be booked any more is left out by who shows it
 * @param ticks     "good to know", without "women staff"
 * @param women     who of the staff customers may be told is a woman; empty while that is hidden
 * @param landmark  what is near its door; null: none
 * @param photos    of its work, in the order to show them
 */
public record PublicPage(String readyLine, String ownWords, List<UUID> knownFor, Set<GoodToKnow> ticks, Set<UUID> women,
                         String landmark, PriceGroup priceGroup, List<Photo> photos) {

    public record Photo(UUID id, UUID fileId, UUID serviceId) {
    }


    public static final PublicPage EMPTY = new PublicPage(null, null, List.of(), Set.of(), Set.of(), null, null, List.of());
    /** Services under "Known for". */
    public static final int KNOWN_FOR = 3;

    public PublicPage {
        knownFor = List.copyOf(knownFor);
        ticks = Set.copyOf(ticks);
        women = Set.copyOf(women);
        photos = List.copyOf(photos);
    }

    public PublicPage withOwnWords(String words) {
        return new PublicPage(null, words, knownFor, ticks, women, landmark, priceGroup, photos);
    }

    public PublicPage withPhotos(List<Photo> others) {
        return new PublicPage(readyLine, ownWords, knownFor, ticks, women, landmark, priceGroup, others);
    }
}
