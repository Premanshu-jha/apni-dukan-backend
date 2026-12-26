package in.apnidukan.files.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.files.repo.SmallPhotoStore;
import in.apnidukan.files.repo.SmallPhotoStore.Photo;
import in.apnidukan.files.storage.FileStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.List;

/**
 * Makes the small copy (SmallPhotos) of the shop photos from before there were any, and of one whose copy failed at upload. One
 * server at a time, one photo at a time, at most {@value #MOST} a minute; each is written down as it is done, so a stop loses
 * nothing. With none left it is one look at an empty index.
 */
@Component
public class SmallPhotoJob {

    private static final Logger log = LoggerFactory.getLogger(SmallPhotoJob.class);

    private static final Duration MAX_ROUND = Duration.ofMinutes(10);
    /** No new photo after this long, inside its lease (one is a download, a small upload and a turn at the pictures). */
    private static final Duration WORK_FOR = Duration.ofMinutes(5);
    static final int MOST = 60;

    private final SmallPhotoStore store;
    private final FileStorage storage;
    private final PhotoCleaning photos;
    private final JobLeases leases;
    private final boolean enabled;

    public SmallPhotoJob(SmallPhotoStore store, FileStorage storage, PhotoCleaning photos, JobLeases leases,
                         @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.storage = storage;
        this.photos = photos;
        this.leases = leases;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void scheduled() {
        if (enabled) {
            leases.runExclusively("small-photos", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; how many it made. Tests call it. */
    public int runOnce() {
        long stopAt = System.nanoTime() + WORK_FOR.toNanos();
        int made = 0;
        List<Photo> due = store.due(MOST);
        for (Photo p : due) {
            if (System.nanoTime() - stopAt >= 0) {
                break;
            }
            store.trying(p.id());
            try {
                if (make(p)) {
                    made++;
                }
            } catch (RuntimeException e) {
                // Storage doesn't answer, or no turn at the pictures: the others would fail too. The next round goes on
                log.warn("No small copy of photo {} for now, stopping this round: {}", p.id(), e.getClass().getSimpleName());
                break;
            }
        }
        if (made > 0) {
            log.info("Made small copies of {} shop photos", made);
        }
        return made;
    }

    private boolean make(Photo p) {
        String key = SmallPhotos.keyOf(p.storageKey());
        byte[] small = null;
        if (key != null) {
            byte[] big = storage.read(p.storageKey(), FileService.MAX_BYTES);
            try {
                small = photos.small(big);
            } catch (ApiException e) {
                if (!"UNREADABLE_PHOTO".equals(e.getCode())) {
                    throw e;   // PHOTOS_BUSY: later
                }
            }
        }
        if (small == null) {
            store.never(p.id());
            log.warn("Photo {} can't have a small copy: the list shows the big one", p.id());
            return false;
        }
        storage.put(key, new ByteArrayInputStream(small), small.length, FileType.JPEG.contentType());
        store.done(p.id());   // deleted meanwhile: no row, and its key in the deletion queue takes this copy along
        return true;
    }
}
