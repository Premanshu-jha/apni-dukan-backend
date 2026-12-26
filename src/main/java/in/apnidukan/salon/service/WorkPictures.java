package in.apnidukan.salon.service;

import in.apnidukan.common.files.AttachedFiles;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.WorkPhotoStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Photo;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The files of work photos: one goes the moment its owner takes the photo away or leaves the salon, and a day after an upload that
 * was never sent. As with every file taken out of use, nobody can open it from then on, and its bytes follow a year later.
 */
@Component
class WorkPictures implements AttachedFiles {

    static final int SLICE = 200;

    private final WorkPhotoStore photos;
    private final PageCheckStore checks;
    private final FileRefs files;

    WorkPictures(WorkPhotoStore photos, PageCheckStore checks, FileRefs files) {
        this.photos = photos;
        this.checks = checks;
        this.files = files;
    }

    /** Never deleted by hand (409 FILE_IN_USE): he may be sending it at this very moment. */
    @Override
    public boolean isAttached(UUID fileId) {
        return photos.isPhoto(fileId);
    }

    /** Off the page for good. The caller holds the salon. One that is locked away stays for our team. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void takeAway(Photo p, Instant now) {
        checks.drop(p.checkId());
        photos.remove(p.id(), now);
        files.release(p.fileId());
    }

    /** This owner left the salon: the tick was his, so his photos go with him. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void forgetOwner(UUID shopId, UUID ownerId, Instant now) {
        photos.ofOwner(shopId, ownerId).forEach(p -> takeAway(p, now));
    }

    List<UUID> unused(Instant before) {
        return photos.unused(before, SLICE);
    }

    /** False: he sent it after all. */
    @Transactional
    public boolean releaseUnused(UUID fileId) {
        if (!photos.holdUnused(fileId)) {
            return false;
        }
        files.release(fileId);
        return true;
    }
}
