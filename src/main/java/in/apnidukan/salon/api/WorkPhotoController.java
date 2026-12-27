package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonPageViews.Reply;
import in.apnidukan.salon.api.WorkPhotoViews.AddPhotos;
import in.apnidukan.salon.api.WorkPhotoViews.OwnPhotos;
import in.apnidukan.salon.api.WorkPhotoViews.PhotoService;
import in.apnidukan.salon.api.WorkPhotoViews.ReportPhoto;
import in.apnidukan.salon.api.WorkPhotoViews.Reported;
import in.apnidukan.salon.service.WorkPhotoReports;
import in.apnidukan.salon.service.WorkPhotos;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * "Our work": the partner app's calls for the owner (403 OWNER_ONLY), each answering with all his photos, and the customer app's one
 * to tell us that something is wrong with a photo. No version is asked for: each call is about one photo, and repeating it is safe.
 */
@RestController
public class WorkPhotoController {

    private final WorkPhotos photos;
    private final WorkPhotoReports reports;
    private final CurrentUserProvider currentUser;

    public WorkPhotoController(WorkPhotos photos, WorkPhotoReports reports, CurrentUserProvider currentUser) {
        this.photos = photos;
        this.reports = reports;
        this.currentUser = currentUser;
    }

    @GetMapping("/api/v1/salon/page/photos")
    public OwnPhotos mine() {
        return photos.mine(me());
    }

    /** All or none. 409 TOO_MANY_PHOTOS, CARD_REFUSED, CARD_CHECK_OFF, CARD_OWN_STOPPED; 429 CARD_CHECKS_LIMIT; 400 CARD_PICTURE_GONE. */
    @PostMapping("/api/v1/salon/page/photos")
    public OwnPhotos add(@Valid @RequestBody AddPhotos body) {
        return photos.add(me(), body.photos(), Boolean.TRUE.equals(body.agreed()));
    }

    /** "Change service". 404 PHOTO_NOT_FOUND. */
    @PutMapping("/api/v1/salon/page/photos/{id}/service")
    public OwnPhotos service(@PathVariable UUID id, @Valid @RequestBody PhotoService body) {
        return photos.service(me(), id, body.serviceId());
    }

    /** "Show first". */
    @PostMapping("/api/v1/salon/page/photos/{id}/first")
    public OwnPhotos first(@PathVariable UUID id) {
        return photos.first(me(), id);
    }

    @DeleteMapping("/api/v1/salon/page/photos/{id}")
    public OwnPhotos remove(@PathVariable UUID id) {
        return photos.remove(me(), id);
    }

    /** What he writes about a photo that was refused or is hidden. 409 NOTHING_TO_ANSWER. */
    @PostMapping("/api/v1/salon/page/photos/{id}/reply")
    public OwnPhotos reply(@PathVariable UUID id, @Valid @RequestBody Reply body) {
        return photos.reply(me(), id, body.words());
    }

    /** The customer app. 404 SALON_NOT_FOUND, PHOTO_NOT_FOUND; 429 TOO_MANY_REQUESTS. */
    @PostMapping("/api/v1/salons/{salonId}/work-photos/{photoId}/reports")
    public Reported report(@PathVariable UUID salonId, @PathVariable UUID photoId, @Valid @RequestBody ReportPhoto body) {
        return reports.report(me(), salonId, photoId, body.reason());
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
