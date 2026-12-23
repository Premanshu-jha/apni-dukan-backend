package in.apnidukan.common.context;

import java.util.List;
import java.util.UUID;

/** The lasting links of the photos customers see of a live salon. Implemented by the shops module. */
public interface PublicPhotos {

    /** Nothing of a shop that isn't a live salon, nor while no public store is set up. */
    Links of(UUID shopId);

    /**
     * @param front  its front photo; null: none, or its copy isn't there yet
     * @param inside those from inside, in order
     */
    record Links(String front, List<String> inside) {
        public static final Links NONE = new Links(null, List.of());

        public Links {
            inside = List.copyOf(inside);
        }
    }
}
