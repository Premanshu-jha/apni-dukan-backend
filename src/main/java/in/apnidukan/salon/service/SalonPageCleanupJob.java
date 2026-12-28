package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.salon.repo.CantFindStore;
import in.apnidukan.salon.repo.KeptPictureStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.PausedNumberStore;
import in.apnidukan.salon.repo.PriceAnswerStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Photo;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.IntSupplier;

/** What of salons' pages is past its time goes, pauses on numbers that are over, and what customers who couldn't find the salon sent, every hour, on one server: slices, each a short statement of its own. */
@Component
public class SalonPageCleanupJob {

    static final int BATCH = 5_000;
    /** The checks, which hold no picture and no words: a little longer than the limits look back, as the cards'. */
    static final Duration KEEP_CHECKS = SalonCardCleanupJob.KEEP_CHECKS;
    /** A photo its owner took away: the row, which has no picture. */
    static final Duration KEEP_REMOVED = Duration.ofDays(40);
    /** The same when it was refused, hidden or taken off: the same picture can't come back for so long. */
    static final Duration KEEP_BAD = Duration.ofDays(365);
    /** What a customer told us of a photo, once we decided: so long an earlier false report counts. */
    static final Duration KEEP_REPORTS = Duration.ofDays(180);
    static final Duration NEVER_SENT = Duration.ofDays(1);
    /** "Did you pay more?": our team looks at 30 days, and may have to ask back for as long again. */
    static final Duration KEEP_PRICE_ANSWERS = Duration.ofDays(90);
    private static final Duration MAX_ROUND = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(SalonPageCleanupJob.class);

    private final PageCheckStore checks;
    private final WorkPhotoStore photos;
    private final WorkPictures pictures;
    private final KeptPictures kept;
    private final PriceAnswerStore prices;
    private final CantFindStore cantFind;
    private final PausedNumberStore paused;
    private final JobLeases leases;
    private final Clock clock;
    private final boolean jobs;

    public SalonPageCleanupJob(PageCheckStore checks, WorkPhotoStore photos, WorkPictures pictures, KeptPictures kept, PriceAnswerStore prices, CantFindStore cantFind,
                               PausedNumberStore paused,
                               JobLeases leases, Clock clock,
                               @Value("${app.jobs.enabled:true}") boolean jobs) {
        this.checks = checks;
        this.photos = photos;
        this.pictures = pictures;
        this.kept = kept;
        this.prices = prices;
        this.cantFind = cantFind;
        this.paused = paused;
        this.leases = leases;
        this.clock = clock;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 1_020_000)
    public void scheduled() {
        if (jobs) {
            leases.runExclusively("salon-pages", MAX_ROUND, this::runOnce);
        }
    }

    /** One round; returns how many rows went. Called by tests too. */
    public int runOnce() {
        Instant now = clock.instant();
        int gone = all(() -> checks.purge(now.minus(KEEP_CHECKS), BATCH));
        gone += all(() -> photos.purge(now.minus(KEEP_REMOVED), now.minus(KEEP_BAD), BATCH));
        gone += all(() -> photos.purgeReports(now.minus(KEEP_REPORTS), BATCH));
        gone += all(() -> prices.purge(now.minus(KEEP_PRICE_ANSWERS), BATCH));
        gone += all(() -> cantFind.purge(now.minus(CantFind.KEEP), BATCH));
        gone += all(() -> cantFind.purgeFree(now.minus(CantFind.KEEP), BATCH));
        gone += all(() -> paused.forgetOver(now, BATCH));
        gone += unusedFiles(now.minus(NEVER_SENT));
        gone += refused(now);
        gone += kept(now);
        if (gone > 0) {
            log.info("Salons' pages: {} rows past their time deleted", gone);
        }
        return gone;
    }

    /** Uploads that were never sent, each in a transaction of its own. */
    private int unusedFiles(Instant before) {
        int gone = 0;
        List<UUID> unused;
        int released;
        do {
            unused = pictures.unused(before);
            released = (int) unused.stream().filter(pictures::releaseUnused).count();
            gone += released;
        } while (unused.size() == WorkPictures.SLICE && released > 0);
        return gone;
    }

    /** Work photos refused or taken off 30 days ago, each in a transaction of its own. */
    private int refused(Instant now) {
        int gone = 0;
        List<Photo> old;
        int erased;
        do {
            old = pictures.refusedLongAgo(now);
            erased = (int) old.stream().filter(p -> pictures.eraseRefused(p, now)).count();
            gone += erased;
        } while (old.size() == WorkPictures.SLICE && erased > 0);
        return gone;
    }

    /** Pictures we took off 180 days ago, each in a transaction of its own; one that can't go stops none of the others. */
    private int kept(Instant now) {
        int gone = 0;
        for (KeptPictureStore.Kept k : kept.over(now)) {
            try {
                gone += kept.erase(k, now) ? 1 : 0;
            } catch (RuntimeException e) {
                log.error("Picture {} is past its time and can't be erased: {}", k.fileId(), e.getClass().getSimpleName());
            }
        }
        return gone;
    }

    private static int all(IntSupplier slice) {
        int gone = 0;
        int n;
        do {
            n = slice.getAsInt();
            gone += n;
        } while (n == BATCH);
        return gone;
    }
}
