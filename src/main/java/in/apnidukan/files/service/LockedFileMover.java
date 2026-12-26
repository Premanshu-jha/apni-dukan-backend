package in.apnidukan.files.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.files.repo.FileDeletionStore;
import in.apnidukan.files.repo.FileDeletionStore.ToMove;
import in.apnidukan.files.storage.FileStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * A link once given can't be taken back: storage honours it until it runs out, up to two hours for a salon's own photo. So the bytes of a
 * file that is locked, or kept out of use, move to a new key, and every link of before opens nothing. Every 20 seconds, one server at a
 * time.
 *
 * <p>First the new key goes into the deletion queue, due in {@link #UNUSED_AFTER}; then the copy, then the row, which takes it off the
 * queue again, then the old object goes. So a server that stops anywhere loses nothing, the picture is always there under the key its row
 * says, and leaves nothing: a copy no row names is deleted.
 */
@Component
public class LockedFileMover {

    private static final Logger log = LoggerFactory.getLogger(LockedFileMover.class);
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);
    /** No new one after this long, inside the lease: one is a few calls to storage, at most two minutes each. */
    private static final Duration WORK_FOR = Duration.ofMinutes(2);
    static final int SLICE = 50;
    /** A copy that got no row by then is deleted: far longer than one move takes. */
    private static final Duration UNUSED_AFTER = Duration.ofHours(1);

    private final FileDeletionStore store;
    private final FileStorage storage;
    private final TransactionOperations transactions;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean enabled;

    public LockedFileMover(FileDeletionStore store, FileStorage storage, TransactionOperations transactions, JobLeases leases, Clock clock,
                           @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.storage = storage;
        this.transactions = transactions;
        this.leases = leases;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 20_000, initialDelay = 30_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("locked-files", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; how many moved. Called by tests too. */
    public int runOnce() {
        long stopAt = System.nanoTime() + WORK_FOR.toNanos();
        int moved = 0;
        for (ToMove f : store.toMove(SLICE)) {
            if (System.nanoTime() - stopAt >= 0) {
                break;
            }
            try {
                if (move(f)) {
                    moved++;
                }
            } catch (RuntimeException e) {   // the next round tries it again; the others go on
                log.warn("Locked file {} not moved yet, links of before still open it: {}", f.id(), e.getClass().getSimpleName());
            }
        }
        if (moved > 0) {
            log.info("Moved {} locked files: links of before are dead", moved);
        }
        return moved;
    }

    private boolean move(ToMove f) {
        OptionalLong size = storage.size(f.storageKey());
        if (size.isEmpty()) {
            log.error("Locked file {} has no bytes in storage", f.id());
            store.moved(f, f.storageKey(), f.small());   // nothing to move, now or later
            return false;
        }
        String key = beside(f.storageKey());
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant due = now.plus(UNUSED_AFTER);
        store.queueFrom(key, now, due);
        storage.copy(f.storageKey(), key);
        OptionalLong copied = storage.size(key);
        if (copied.isEmpty() || copied.getAsLong() != size.getAsLong()) {
            throw new IllegalStateException("The copy isn't whole");
        }
        boolean small = f.small() && copySmall(f.storageKey(), key);
        String over = transactions.execute(s -> {
            if (!store.moved(f, key, small)) {
                return key;   // still queued
            }
            if (!store.takeBack(key, due)) {
                s.setRollbackOnly();   // the deletion job has the copy already: the row stays as it was
                return null;
            }
            store.queue(f.storageKey(), clock.instant());
            return f.storageKey();
        });
        if (over == null) {
            store.queue(key, clock.instant());   // a small copy made after the job was here
            throw new IllegalStateException("The copy waited too long and was deleted");
        }
        delete(over);
        return f.storageKey().equals(over);
    }

    private boolean copySmall(String from, String to) {
        String small = SmallPhotos.keyOf(from);
        String there = SmallPhotos.keyOf(to);
        if (small == null || there == null || storage.size(small).isEmpty()) {
            return false;
        }
        storage.copy(small, there);
        return true;
    }

    /** Now, not in five minutes; when it fails, FileDeletionJob does it. */
    private void delete(String key) {
        try {
            storage.delete(key);
            String small = SmallPhotos.keyOf(key);
            if (small != null) {
                storage.delete(small);
            }
            store.done(key);
        } catch (RuntimeException e) {
            log.warn("Bytes of a locked file that nothing uses are deleted later: {}", e.getClass().getSimpleName());
        }
    }

    /** The same folder and ending, another name. */
    private static String beside(String key) {
        int name = key.lastIndexOf('/') + 1;
        int dot = key.indexOf('.', name);
        return key.substring(0, name) + UUID.randomUUID() + (dot < 0 ? "" : key.substring(dot));
    }
}
