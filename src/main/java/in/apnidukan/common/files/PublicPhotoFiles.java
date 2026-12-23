package in.apnidukan.common.files;

import java.util.UUID;

/**
 * The public store: copies of photos anyone may see, under links that never run out. Implemented by the files module; it
 * is another bucket than the one all files are in, with its own key. Callers decide which photos are public.
 */
public interface PublicPhotoFiles {

    /** Whether the public store is set up; while it isn't, nothing else here may be called. */
    boolean on();

    /** The lasting link of the copy with this name. */
    String url(String key);

    /**
     * Puts a copy of this photo there, drawn again (nothing the phone hid in the file goes along). Call it outside a
     * transaction: it downloads and uploads. False: there is no such file, or it can't be read as a photo.
     */
    boolean put(UUID fileId, String key);

    /** Deletes the copy; one that isn't there counts as deleted. */
    void delete(String key);
}
