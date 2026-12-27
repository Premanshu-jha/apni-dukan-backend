package in.apnidukan.salon.service;

import in.apnidukan.common.context.ShownPhotos;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.KeptPictureStore;
import in.apnidukan.salon.repo.KeptPictureStore.Kept;
import in.apnidukan.salon.repo.WorkPhotoStore;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The end of a picture that was up and that we took off: 180 days later (Retention.EVIDENCE) it goes, from storage too, whether or not its
 * salon, owner or account is still there. Until then nothing deletes it, whoever leaves or closes, and nobody gets a link to it. One that is
 * locked away has no end but a super admin's.
 */
@Component
class KeptPictures {

    static final int SLICE = 200;

    private final KeptPictureStore store;
    private final WorkPhotoStore photos;
    private final AppointmentStore appointments;
    private final ShownPhotos shopPhotos;
    private final FileRefs files;

    KeptPictures(KeptPictureStore store, WorkPhotoStore photos, AppointmentStore appointments, ShownPhotos shopPhotos, FileRefs files) {
        this.store = store;
        this.photos = photos;
        this.appointments = appointments;
        this.shopPhotos = shopPhotos;
        this.files = files;
    }

    List<Kept> over(Instant now) {
        return store.over(now, SLICE);
    }

    /** False: something is open about it after all, or another server was first. The salon is held first, as for every change of its photos. */
    @Transactional
    public boolean erase(Kept k, Instant now) {
        UUID photo = null;
        if (k.shopId() != null) {
            appointments.lockSalonCalendar(k.shopId());
            photo = photos.withFile(k.fileId()).orElse(null);
            if (photo != null) {
                photos.lock(photo);
            }
        }
        if (!store.over(k.fileId(), now)) {
            return false;
        }
        if (photo != null) {
            photos.remove(photo, now);   // that there was one, and its fingerprint, stays a year
        }
        if ("SHOP_PHOTO".equals(k.purpose())) {
            shopPhotos.forget(k.shopId(), k.fileId(), now);
        }
        return files.erase(k.fileId(), now);
    }
}
