package in.apnidukan.common.files;

import java.util.Optional;
import java.util.UUID;

/**
 * Uploaded files as other modules see them: which shop a file belongs to and what it was uploaded for, and a
 * short-lived link to show it. Implemented by the files module. Callers check who may see the file first.
 */
public interface FileRefs {

    Optional<FileRef> find(UUID fileId);

    /** Whether the file, as it was uploaded, said inside that it was made with AI; looked for in a card's own picture only. */
    boolean saysMadeWithAi(UUID fileId);

    /**
     * Locks a picture away, or ends that: while it is locked nobody gets a link to it, whoever asks, and no
     * closing, hand-over or clean-up deletes it. A link given before is dead within about half a minute: its bytes move to another key
     * (LockedFileMover).
     */
    void lockAway(UUID fileId, boolean locked);

    /**
     * The same until then, for a picture that was up and that we took off ({@link in.apnidukan.common.privacy.Retention#EVIDENCE}). Kept
     * already: the later time counts. One that is locked away stays so.
     */
    void keepAway(UUID fileId, java.time.Instant until);

    /** Our team was wrong: a kept one is as any other again. Nothing for one that is locked away. */
    void useAgain(UUID fileId);

    /** @param until it is kept out of use until then; null: locked away */
    record Away(java.time.Instant until) {
        public boolean lockedAway() {
            return until == null;
        }
    }

    /** Those of these files that nobody gets a link to. Read from the database now, not from what this transaction read before. */
    java.util.Map<UUID, Away> away(java.util.Collection<UUID> fileIds);

    /** The time of a kept one is over: its row goes, and its bytes with the next round. False: it isn't, or it is locked away. */
    boolean erase(UUID fileId, java.time.Instant now);

    /** The same for the bytes of one whose file is gone already: never deleted, or (false) a year from now as others are. */
    void holdBytes(String storageKey, boolean held);

    /** Where its bytes lie, for the written procedure about a locked picture. */
    Optional<String> storageKey(UUID fileId);

    /** Several files by id, in one read; unknown ones are left out. */
    java.util.Map<UUID, FileRef> findAll(java.util.Collection<UUID> fileIds);

    /**
     * A link that opens the file for at least 15 more minutes (signed R2 URL; FileRefService); a card's own picture 30 at most. Null for one
     * that is locked or kept out of use.
     */
    String link(UUID fileId);

    /** Links for many files with one database read (lists of shops); files that no longer exist are left out. */
    java.util.Map<UUID, String> links(java.util.Collection<UUID> fileIds);

    /**
     * For pictures our team opens: no browser may keep what comes under these links (Cache-Control: no-store, asked of storage in the link itself),
     * and they work 10 to 15 minutes. The same for 5 minutes, so a page read again doesn't load them anew. Unknown and locked ones are left out.
     * @param download saved under its name, never shown
     */
    java.util.Map<UUID, String> teamLinks(java.util.Collection<UUID> fileIds, boolean download);

    /** As {@link #links}, to the small copies (640 px wide) of those photos that have one; the others are left out. */
    java.util.Map<UUID, String> smallLinks(java.util.Collection<UUID> fileIds);

    /**
     * As {@link #links}, but each downloaded under its file name (Content-Disposition: attachment), never opened in
     * the browser: for a file of a kind we don't show (a Word file, a zip), or to save a PDF.
     */
    java.util.Map<UUID, String> downloadLinks(java.util.Collection<UUID> fileIds);

    /**
     * A link that downloads the file under its name, signed now for exactly {@code validFor} (never shared or reused:
     * for a link sent to someone outside the apps, whose text says how long it works). Empty when there is no such
     * file.
     */
    Optional<String> downloadLinkFor(UUID fileId, java.time.Duration validFor);

    /**
     * The shop now uses this file (the salon video it was set to): it is no longer deleted as unused. Joins the
     * caller's transaction and locks the file's deletion entry first; 409 UPLOAD_GONE if the deletion job already
     * purged it (then nothing must be attached).
     */
    void keep(UUID fileId);

    /**
     * As {@link #keep}, but false (nothing changed, the caller's transaction unharmed) when the file is gone, for a
     * caller that goes on without it (a support email's files).
     */
    boolean tryKeep(UUID fileId);

    /**
     * Whether this id was a salon video that no longer exists (purged unused after a day, or replaced): then 409
     * UPLOAD_GONE rather than "not a video".
     */
    boolean expiredVideo(UUID fileId);

    /**
     * The shop stopped using this file (an old salon video replaced): its row goes now, so nothing can show or link
     * it any more, and its bytes are queued for deletion a year later ({@link
     * in.apnidukan.common.privacy.Retention#KEEP}, as the DPDP Rules keep data taken out of use), in the caller's
     * transaction (nothing happens if that rolls back).
     */
    void release(UUID fileId);

    /**
     * As {@link #release}, but its bytes go from {@code dueAt} on, not a year later: a picture that was refused or taken off, which nobody
     * may keep for long. Nothing for one that is locked away.
     */
    void releaseUntil(UUID fileId, java.time.Instant dueAt);

    /**
     * As {@link #release}, and says where the bytes are kept until then (the storage key), for the locked copy of
     * whoever the file was about; empty if there was no such file.
     */
    Optional<String> retire(UUID fileId);

    /**
     * A closed shop's photos (shop, owner, barbers, its card), video and registration documents, every one it ever uploaded,
     * retired as {@link #retire} does; returns their storage keys. Nothing may still point at them (the shop's and
     * the barbers' columns are cleared first). Other files (a kirana's bills) stay: they are the business's records.
     *
     * @param except files that aren't let go yet: whoever keeps them does it later
     */
    java.util.List<String> retireProfileFiles(UUID shopId, java.util.Set<UUID> except);

    /**
     * The file's bytes (for reading a registration document), if it exists and is at most {@code maxBytes} long;
     * empty if there is no such file. IllegalStateException if it is longer. Call it outside a transaction: it
     * downloads from storage. Empty too for one that is locked or kept out of use.
     */
    Optional<byte[]> read(UUID fileId, long maxBytes);

    /**
     * @param shopId      null for a ticket file (it belongs to a person)
     * @param purpose     SHOP_PHOTO, OWNER_PHOTO, STAFF_PHOTO, CARD_PHOTO, WORK_PHOTO, SHOP_VIDEO, REG_DOC, BILL, RECEIPT, TICKET_FILE or
     *                    PRODUCT_PHOTO
     * @param contentType e.g. image/jpeg
     * @param uploadedBy  who sent it
     * @param name        the name it had on the phone or computer; may be null
     * @param durationSeconds how long a voice message plays; null for every other file
     */
    record FileRef(UUID id, UUID shopId, String purpose, String contentType, UUID uploadedBy, long sizeBytes,
                   String name, Integer durationSeconds) {

        public FileRef(UUID id, UUID shopId, String purpose, String contentType, UUID uploadedBy, long sizeBytes,
                       String name) {
            this(id, shopId, purpose, contentType, uploadedBy, sizeBytes, name, null);
        }

        public boolean isPhoto() {
            return contentType.startsWith("image/");
        }

        public boolean isVideo() {
            return contentType.startsWith("video/");
        }
    }
}
