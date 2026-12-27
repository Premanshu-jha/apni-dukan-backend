package in.apnidukan.files.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** Which photos have a small copy (files.has_small, V301); for SmallPhotoJob. */
@Repository
public class SmallPhotoStore {

    /** Tried so often without one, a photo is left as it is (ix_files_small_due says the same number). */
    public static final int MOST_TRIES = 10;

    public record Photo(UUID id, String storageKey) {
    }

    private final JdbcTemplate jdbc;

    public SmallPhotoStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Shop photos still without one, those tried least first (ix_files_small_due). */
    public List<Photo> due(int most) {
        return jdbc.query("SELECT id, storage_key FROM files WHERE purpose = 'SHOP_PHOTO' AND NOT has_small AND NOT locked "
                + "AND small_tries < " + MOST_TRIES + " ORDER BY small_tries, id LIMIT ?", (rs, i) ->
                new Photo(rs.getObject(1, UUID.class), rs.getString(2)), most);
    }

    /** Counted before the try, so one that stops the server isn't tried for ever. */
    public void trying(UUID id) {
        jdbc.update("UPDATE files SET small_tries = small_tries + 1 WHERE id = ?", id);
    }

    /** It can't be read as a picture: never tried again. */
    public void never(UUID id) {
        jdbc.update("UPDATE files SET small_tries = " + MOST_TRIES + " WHERE id = ?", id);
    }

    public void done(UUID id) {
        jdbc.update("UPDATE files SET has_small = true WHERE id = ?", id);
    }
}
