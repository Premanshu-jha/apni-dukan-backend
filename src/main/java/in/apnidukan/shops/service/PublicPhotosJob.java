package in.apnidukan.shops.service;

import in.apnidukan.common.files.PublicPhotoFiles;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.shops.repo.PublicPhotoStore;
import in.apnidukan.shops.repo.PublicPhotoStore.Check;
import in.apnidukan.shops.repo.PublicPhotoStore.Copy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Every minute: makes the public copies of a salon's photos what customers see of it now. A salon is looked at after any
 * change to its status or photos (the database's triggers write it down, V288): approved photos are copied; replaced ones,
 * and all of a salon suspended or closed, are deleted. Photos are copied one after another, on one server at a time and
 * outside any transaction, so the job never holds up a booking or an approval. A salon that fails is tried again after 1,
 * 2, 4 ... minutes, at most 6 hours, for good. Does nothing until the public store is set up; the salons then wait. Every hour, and soon
 * after a start, it also looks for work photos whose copies an older server took away while it ran.
 */
@Component
public class PublicPhotosJob {

    private static final Logger log = LoggerFactory.getLogger(PublicPhotosJob.class);
    static final String JOB = "public-photos";
    static final Duration MAX_RUN = Duration.ofMinutes(20);
    /** No new salon is started after this long: one takes far less than the rest of MAX_RUN. */
    static final Duration START_UNTIL = Duration.ofMinutes(8);
    static final int SLICE = 10;
    static final int LOUD_AFTER = 5;
    static final long LONGEST_WAIT_MINUTES = 360;

    private final PublicPhotoStore store;
    private final PublicPhotoFiles files;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean enabled;

    public PublicPhotosJob(PublicPhotoStore store, PublicPhotoFiles files, JobLeases leases, Clock clock,
                           @Value("${app.jobs.enabled:true}") boolean enabled) {
        this.store = store;
        this.files = files;
        this.leases = leases;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void scheduled() {
        if (enabled && files.on()) {
            leases.runExclusively(JOB, MAX_RUN, this::runOnce);
        }
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 40_000)
    public void lookForMissing() {
        if (enabled && files.on()) {
            leases.runExclusively(JOB + "-missing", Duration.ofMinutes(10), this::queueMissing);
        }
    }

    /** Called by tests too. */
    public int queueMissing() {
        int salons = store.missingWorkPhotos();
        if (salons > 0) {
            log.info("Public photos: {} salons have work photos without a copy, looked at again", salons);
        }
        return salons;
    }

    /** One round; returns how many salons are as they should be now. Called by tests too. */
    public int runOnce() {
        Instant stopAt = clock.instant().plus(START_UNTIL);
        int right = 0;
        List<Check> due;
        do {
            due = store.claim(SLICE, (int) MAX_RUN.toMinutes());
            for (Check c : due) {
                if (clock.instant().isAfter(stopAt)) {
                    return right;   // the rest of the slice comes back when its claim runs out
                }
                try {
                    bringUpToDate(c.shopId());
                    store.done(c);
                    right++;
                } catch (RuntimeException e) {
                    store.again(c, waitMinutes(c.attempts()));
                    if (c.attempts() >= LOUD_AFTER) {
                        log.error("Public photos of salon {} still fail after {} tries: {}", c.shopId(), c.attempts(),
                                e.getClass().getSimpleName());
                    } else {
                        log.warn("Public photos of salon {} failed (try {}), again later: {}", c.shopId(), c.attempts(),
                                e.getClass().getSimpleName());
                    }
                }
            }
        } while (due.size() == SLICE);
        return right;
    }

    private void bringUpToDate(UUID shopId) {
        Set<UUID> seen = new LinkedHashSet<>(store.seen(shopId));
        Set<UUID> up = new HashSet<>();
        for (Copy c : store.copies(shopId)) {
            if (!seen.contains(c.fileId())) {
                files.delete(c.key());
                store.forget(c.fileId());
            } else if (c.up()) {
                up.add(c.fileId());
            }
        }
        for (UUID fileId : seen) {
            if (up.contains(fileId)) {
                continue;
            }
            String key = store.plan(fileId, shopId, "salons/" + UUID.randomUUID() + ".jpg");
            if (files.put(fileId, key)) {
                store.up(fileId);
            } else {
                store.forget(fileId);
                log.warn("Photo {} of salon {} can't be read: no public copy", fileId, shopId);
            }
        }
    }

    /** 1, 2, 4 ... minutes after this many tries, at most {@value #LONGEST_WAIT_MINUTES}. */
    static long waitMinutes(int attempts) {
        return Math.min(LONGEST_WAIT_MINUTES, 1L << Math.min(Math.max(attempts, 1) - 1, 20));
    }
}
