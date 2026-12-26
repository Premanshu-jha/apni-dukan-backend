package in.apnidukan.files.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * file_deletions (V19): storage keys whose objects must still be deleted from R2. Written in the same transaction as
 * the file's row goes, so a key is never lost between the row and the object; cleared once R2 confirms.
 */
@Repository
public class FileDeletionStore {

    /** A key still to delete, and how often deleting it failed so far. */
    public record Pending(String storageKey, int attempts) {
    }

    private final JdbcTemplate jdbc;

    public FileDeletionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Queues the key (once: queuing it again changes nothing). Due at once for the job. */
    public void queue(String storageKey, Instant now) {
        jdbc.update("INSERT INTO file_deletions (storage_key, queued_at, next_try_at) VALUES (?, ?, ?) "
                + "ON CONFLICT (storage_key) DO NOTHING", storageKey, at(now), at(now));
    }

    /**
     * Queues the key to be deleted only from {@code dueAt} on: an upload link's object (VideoUploadService), deleted
     * if the upload is never completed, taken off the queue ({@link #done}) when it is.
     */
    public void queueFrom(String storageKey, Instant now, Instant dueAt) {
        jdbc.update("INSERT INTO file_deletions (storage_key, queued_at, next_try_at) VALUES (?, ?, ?) "
                + "ON CONFLICT (storage_key) DO NOTHING", storageKey, at(now), at(dueAt));
    }

    /**
     * Queues the key of a file taken out of use, to be deleted from {@code dueAt} on (a year later: the DPDP Rules keep
     * it that long, out of everyone's reach, since its files row is gone). Queued already for earlier (an unused
     * upload's purge) or later: the later of the two wins, so a file is never deleted before its year.
     */
    public void queueRetained(String storageKey, Instant now, Instant dueAt) {
        jdbc.update("INSERT INTO file_deletions (storage_key, queued_at, next_try_at) VALUES (?, ?, ?) "
                + "ON CONFLICT (storage_key) DO UPDATE SET next_try_at = GREATEST(file_deletions.next_try_at, "
                + "EXCLUDED.next_try_at)", storageKey, at(now), at(dueAt));
    }

    /**
     * Takes a key queued with {@link #queueFrom} off again because a row uses it from now on, in that row's transaction. False: the job has
     * claimed it meanwhile and deletes it, so nothing may use it.
     */
    public boolean takeBack(String storageKey, Instant dueAt) {
        return jdbc.update("DELETE FROM file_deletions WHERE storage_key = ? AND next_try_at = ?", storageKey, at(dueAt)) == 1;
    }

    /** R2 confirmed the object is gone. */
    public void done(String storageKey) {
        jdbc.update("DELETE FROM file_deletions WHERE storage_key = ?", storageKey);
    }

    /** Up to {@code max} keys due by now, oldest due first (ix_file_deletions_due). */
    public List<Pending> due(Instant now, int max) {
        return jdbc.query("SELECT storage_key, attempts FROM file_deletions WHERE next_try_at <= ? "
                        + "ORDER BY next_try_at, storage_key LIMIT ?",
                (rs, i) -> new Pending(rs.getString(1), rs.getInt(2)), at(now), max);
    }

    /**
     * Claims up to {@code max} keys due by now, oldest due first, in one transaction: the rows are locked (FOR UPDATE
     * SKIP LOCKED: a row another transaction holds, e.g. a shop setting that video right now, is left for later) and
     * pushed to {@code claimedUntil}, so no other server takes them meanwhile. A salon video completed but never set
     * on a shop, or a ticket file never sent, loses its files row here, in the same transaction, so nothing can attach
     * it once its bytes go. A key
     * whose files row still exists otherwise (something uses it) is taken off the queue and never deleted.
     */
    @Transactional
    public List<Pending> claimDue(Instant now, int max, Instant claimedUntil) {
        List<Pending> due = jdbc.query("SELECT storage_key, attempts FROM file_deletions WHERE next_try_at <= ? "
                        + "ORDER BY next_try_at, storage_key LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, i) -> new Pending(rs.getString(1), rs.getInt(2)), at(now), max);
        if (due.isEmpty()) {
            return due;
        }
        String[] keys = due.stream().map(Pending::storageKey).toArray(String[]::new);
        jdbc.update("DELETE FROM files f WHERE f.storage_key = ANY (?) AND f.purpose = 'SHOP_VIDEO' "
                + "AND NOT EXISTS (SELECT 1 FROM shops s WHERE s.shop_video_file_id = f.id)", (Object) keys);
        // A ticket file still queued was never sent (sending it takes it off the queue): it goes, row and bytes
        jdbc.update("DELETE FROM files f WHERE f.storage_key = ANY (?) AND f.purpose = 'TICKET_FILE'", (Object) keys);
        List<String> inUse = jdbc.queryForList("SELECT storage_key FROM files WHERE storage_key = ANY (?)",
                String.class, (Object) keys);
        if (!inUse.isEmpty()) {
            jdbc.update("DELETE FROM file_deletions WHERE storage_key = ANY (?)", (Object) inUse.toArray(String[]::new));
        }
        jdbc.update("UPDATE file_deletions SET next_try_at = ? WHERE storage_key = ANY (?)", at(claimedUntil),
                (Object) keys);
        return due.stream().filter(p -> !inUse.contains(p.storageKey())).toList();
    }

    /**
     * Locks the key's queue row until the transaction ends (waiting for a claim under way); true if it was queued.
     * Then a claim can't take it until this transaction ends.
     */
    public boolean lock(String storageKey) {
        return !jdbc.queryForList("SELECT 1 FROM file_deletions WHERE storage_key = ? FOR UPDATE", Integer.class,
                storageKey).isEmpty();
    }

    /** Whether the files row still exists (read now, not from Hibernate's cache), held against deletion meanwhile. */
    public boolean fileExists(java.util.UUID fileId) {
        return !jdbc.queryForList("SELECT 1 FROM files WHERE id = ? FOR KEY SHARE", Integer.class, fileId).isEmpty();
    }

    /**
     * Locked away, or not any more: nobody gets a link to it, and the database keeps its row (tr_files_keep_locked), which
     * keeps its bytes. Queued for deletion already: taken off the queue. Its bytes have to move ({@link #toMove}), also again.
     */
    public void lockAway(java.util.UUID fileId, boolean locked) {
        jdbc.update("UPDATE files SET locked = ?, kept_until = NULL, key_moved = false WHERE id = ?", locked, fileId);
        if (locked) {
            unqueue(fileId);
        }
    }

    /** The same until then; one that is locked away without an end stays so. */
    public void keepAway(java.util.UUID fileId, Instant until) {
        if (jdbc.update("UPDATE files SET locked = true, kept_until = GREATEST(kept_until, ?), key_moved = false WHERE id = ? AND (NOT locked "
                + "OR kept_until IS NOT NULL)", at(until), fileId) == 1) {
            unqueue(fileId);
        }
    }

    public void useAgain(java.util.UUID fileId) {
        jdbc.update("UPDATE files SET locked = false, kept_until = NULL, key_moved = false WHERE id = ? AND kept_until IS NOT NULL", fileId);
    }

    private void unqueue(java.util.UUID fileId) {
        jdbc.update("DELETE FROM file_deletions d USING files f WHERE f.id = ? AND d.storage_key = f.storage_key", fileId);
    }

    /** The locked ones of these; with when their time ends, or null. */
    public java.util.Map<java.util.UUID, Instant> locked(java.util.Collection<java.util.UUID> fileIds) {
        java.util.Map<java.util.UUID, Instant> out = new java.util.HashMap<>();
        jdbc.query("SELECT id, kept_until FROM files WHERE locked AND id = ANY (?)", ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid",
                fileIds.toArray())), rs -> {
                    OffsetDateTime until = rs.getObject(2, OffsetDateTime.class);
                    out.put(rs.getObject(1, java.util.UUID.class), until == null ? null : until.toInstant());
                });
        return out;
    }

    public java.util.Optional<String> storageKey(java.util.UUID fileId) {
        return jdbc.queryForList("SELECT storage_key FROM files WHERE id = ?", String.class, fileId).stream().findFirst();
    }

    /** The row of a kept one whose time is over goes; where its bytes lie. Empty: its time isn't over, or it is locked away. */
    public java.util.Optional<String> endKept(java.util.UUID fileId, Instant now) {
        java.util.Optional<String> key = jdbc.queryForList("UPDATE files SET locked = false WHERE id = ? AND locked AND kept_until <= ? RETURNING "
                + "storage_key", String.class, fileId, at(now)).stream().findFirst();
        if (key.isPresent()) {
            jdbc.update("DELETE FROM files WHERE id = ?", fileId);
        }
        return key;
    }

    /** A locked file whose bytes still lie where links of before point. */
    public record ToMove(java.util.UUID id, String storageKey, boolean small) {
    }

    public List<ToMove> toMove(int most) {
        return jdbc.query("SELECT id, storage_key, has_small FROM files WHERE locked AND NOT key_moved ORDER BY id LIMIT ?", (rs, i) -> new ToMove(
                rs.getObject(1, java.util.UUID.class), rs.getString(2), rs.getBoolean(3)), most);
    }

    /** Its bytes lie there now. False: it isn't locked any more, or another server moved it. */
    public boolean moved(ToMove from, String key, boolean small) {
        return jdbc.update("UPDATE files SET storage_key = ?, has_small = ?, key_moved = true WHERE id = ? AND storage_key = ? AND locked AND NOT "
                + "key_moved", key, small, from.id(), from.storageKey()) == 1;
    }

    /** One more failed try; the next one not before {@code nextTry}. */
    public void failed(String storageKey, Instant nextTry) {
        jdbc.update("UPDATE file_deletions SET attempts = attempts + 1, next_try_at = ? WHERE storage_key = ?",
                at(nextTry), storageKey);
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
