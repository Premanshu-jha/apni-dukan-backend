package in.apnidukan.files.storage;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;

/**
 * Where file bytes live. The rest of the app only talks to this interface,
 * so switching from R2 to Amazon S3 (or anything else) means one new class.
 */
public interface FileStorage {

    /** Saves the bytes under the given key. The stream is read once, never fully held in memory. */
    void put(String key, InputStream content, long sizeBytes, String contentType);

    /**
     * A temporary link that opens the file directly from storage.
     * @param downloadName if not null, the browser saves the file under this name instead of showing it.
     */
    String signedLink(String key, Duration validFor, String downloadName);

    /**
     * A temporary link signed as if at {@code signedAt} (not now): every copy of the backend signing the same key for
     * the same moment gives the very same link, so a phone's browser keeps the photo it already has.
     */
    String signedLinkAt(String key, Instant signedAt, Duration validFor);

    /** As {@link #signedLinkAt(String, Instant, Duration)}, downloaded (never opened in the browser) as this name. */
    String signedLinkAt(String key, Instant signedAt, Duration validFor, String downloadName);

    /**
     * As {@link #signedLinkAt(String, Instant, Duration, String)} ({@code downloadName} may be null: shown), and storage answers it with
     * Cache-Control: no-store: the browser keeps nothing of it, neither in memory nor on disk, whatever the object itself says.
     */
    String unkeptLinkAt(String key, Instant signedAt, Duration validFor, String downloadName);

    void delete(String key);

    /**
     * A one-time link the phone sends a big file to itself (HTTP PUT), so the bytes never pass through the backend.
     * Only a PUT of exactly this type and size, until the link runs out, is accepted by storage.
     */
    String uploadLink(String key, String contentType, long sizeBytes, Duration validFor);

    /** Copies an object to another key inside storage (no bytes pass through the backend). */
    void copy(String fromKey, String toKey);

    /** The stored object's size, or empty if there is no object under this key (yet). */
    OptionalLong size(String key);

    /** The object's first bytes (fewer if it is shorter), to tell what it really is. */
    byte[] firstBytes(String key, int count);

    /**
     * The whole object, if it is at most {@code maxBytes} long (only that much plus one byte is ever downloaded);
     * IllegalStateException if it is longer.
     */
    default byte[] read(String key, long maxBytes) {
        if (maxBytes < 1 || maxBytes >= Integer.MAX_VALUE) {
            throw new IllegalArgumentException("maxBytes must be between 1 and " + (Integer.MAX_VALUE - 1));
        }
        byte[] bytes = firstBytes(key, (int) maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new IllegalStateException("The stored file is larger than " + maxBytes + " bytes");
        }
        return bytes;
    }
}
