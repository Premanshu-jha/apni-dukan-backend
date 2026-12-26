package in.apnidukan.salon.service;

import in.apnidukan.common.context.ReviewAccounts;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.WorkPhotoViews.Reported;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import in.apnidukan.salon.repo.WorkPhotoStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Photo;
import in.apnidukan.salon.repo.WorkPhotoStore.Report;
import in.apnidukan.salon.repo.WorkPhotoStore.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

/**
 * "Something wrong with this photo". Nudity or a faked picture always hides it at once. "This is me" and "under 18" do too, unless our
 * team put this photo back after the same was said of it, or found an earlier report of this person false: then our team looks first.
 * The other two never do. One report a person and photo; a worse one takes its place. The owner is told what was said, never by whom.
 */
@Service
public class WorkPhotoReports {

    /** For one person: more than anybody who means it needs, and too few to empty salons' pages. */
    static final int A_DAY = 10;
    private static final Logger log = LoggerFactory.getLogger(WorkPhotoReports.class);

    private final WorkPhotoStore photos;
    private final SalonOwnCardStore owners;
    private final ShopDirectory shops;
    private final ReviewAccounts reviewAccounts;
    private final RateLimiter limits;
    private final Notifications notifications;
    private final Clock clock;

    WorkPhotoReports(WorkPhotoStore photos, SalonOwnCardStore owners, ShopDirectory shops, ReviewAccounts reviewAccounts,
                     RateLimiter limits, Notifications notifications, Clock clock) {
        this.photos = photos;
        this.owners = owners;
        this.shops = shops;
        this.reviewAccounts = reviewAccounts;
        this.limits = limits;
        this.notifications = notifications;
        this.clock = clock;
    }

    /** 404 SALON_NOT_FOUND, PHOTO_NOT_FOUND (also one that isn't shown and they never told us of); 429 TOO_MANY_REQUESTS. */
    @Transactional
    public Reported report(UUID userId, UUID salonId, UUID photoId, PhotoReport why) {
        if (shops.find(salonId).filter(s -> "SALON".equals(s.type()) && "APPROVED".equals(s.status())
                && !reviewAccounts.hiddenFrom(userId, salonId)).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "No such salon.");
        }
        requireLeft(userId);
        Photo p = photos.lock(photoId).filter(x -> x.shopId().equals(salonId) && !x.removed()).orElseThrow(WorkPhotos::noPhoto);
        Report before = photos.report(photoId, userId).orElse(null);
        // Worse than what they said before: counts anew. PhotoReport's order is the most urgent first
        boolean already = before != null && before.reason().compareTo(why) <= 0;
        if (already) {
            return new Reported(p.state() == State.HIDDEN, true);
        }
        if (p.state() != State.ON && p.state() != State.HIDDEN) {
            throw WorkPhotos.noPhoto();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        boolean hides = why == PhotoReport.NUDITY_OR_FAKE || why.hides() && !p.fine(why) && !photos.falseBefore(userId);
        boolean hid = hides && p.state() == State.ON;
        photos.tell(photoId, userId, salonId, why, hid, now);
        if (hid) {
            photos.hide(photoId, why, now);
            owners.ownerOf(salonId).ifPresent(owner -> notifications.queue(new Notice(owner, HIDDEN, photoId, now, "A photo is hidden",
                    WorkPhotos.told(why), PageVerdicts.PAGE, Map.of()).in(HIDDEN, Map.of("why", Text.of("workPhoto." + why.name())))));
        } else if (hides && p.hiddenFor().compareTo(why) > 0) {
            photos.hide(photoId, why, p.hiddenAt());   // hidden for something less urgent before
        }
        return new Reported(hides || p.state() == State.HIDDEN, before != null);
    }

    static final String HIDDEN = "SALON_WORK_PHOTO_HIDDEN";

    private void requireLeft(UUID userId) {
        String key = "photo-reports:" + userId;
        try {
            if (!limits.tryHit(key, A_DAY, Duration.ofDays(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "You told us about many photos today. Tell us more in a chat.").retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the photo-report count ({}); letting it through", redisDown.getClass().getSimpleName());
        }
    }
}
