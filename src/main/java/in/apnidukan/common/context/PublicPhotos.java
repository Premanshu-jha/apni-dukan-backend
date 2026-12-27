package in.apnidukan.common.context;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The lasting links of the photos customers see of a live salon. Implemented by the shops module. */
public interface PublicPhotos {

    /** Nothing of a shop that isn't a live salon, nor while no public store is set up. */
    Links of(UUID shopId);

    /**
     * @param front  its front photo; null: none, or its copy isn't there yet
     * @param inside those from inside, in order
     * @param byFile all of them, by the photo's file: for its card, which shows one of them
     *               or the owner's own picture, and the photos of its work (both only here, never among the salon's photos)
     */
    record Links(String front, List<String> inside, Map<UUID, String> byFile) {
        public static final Links NONE = new Links(null, List.of(), Map.of());

        public Links {
            inside = List.copyOf(inside);
            byFile = Map.copyOf(byFile);
        }
    }
}
