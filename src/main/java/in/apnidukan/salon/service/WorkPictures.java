package in.apnidukan.salon.service;

import in.apnidukan.common.files.AttachedFiles;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.domain.PageCheck;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.WorkPhotoStore.State;
import in.apnidukan.salon.repo.WorkPhotoStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Photo;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The files of work photos: one goes the moment its owner takes the photo away or leaves the salon, and a day after an upload that
 * was never sent. As with every file taken out of use, nobody can open it from then on, and its bytes follow a year later; those of one that
 * was refused or taken off 30 days after that decision, wherever it was by then.
 */
@Component
class WorkPictures implements AttachedFiles {

    static final int SLICE = 200;
    /** Until then our team can undo it, and he can write to us. */
    static final Duration KEEP_REFUSED = WorkPhotoDesk.UNDO_FOR;

    private final WorkPhotoStore photos;
    private final PageCheckStore checks;
    private final AppointmentStore appointments;
    private final FileRefs files;

    WorkPictures(WorkPhotoStore photos, PageCheckStore checks, AppointmentStore appointments, FileRefs files) {
        this.appointments = appointments;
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
        letGo(p, now);
        checks.drop(p.checkId());
        photos.remove(p.id(), now);
    }

    private void letGo(Photo p, Instant now) {
        if (p.state() != State.REFUSED) {
            files.release(p.fileId());
            return;
        }
        Instant due = checks.find(p.checkId()).map(PageCheck::decidedAt).orElse(now).plus(KEEP_REFUSED);
        files.releaseUntil(p.fileId(), due.isBefore(now) ? now : due);
    }

    /** The salon closes: refused ones don't stay a year with its other files. Before the checks go. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closing(UUID shopId, Instant now) {
        photos.refused(shopId).forEach(p -> letGo(p, now));
    }

    List<Photo> refusedLongAgo(Instant now) {
        return photos.refusedUntil(now.minus(KEEP_REFUSED), SLICE);
    }

    /** The picture goes, from storage too; that there was one, and its fingerprint, stays a year. False: something is open about it. */
    @Transactional
    public boolean eraseRefused(Photo p, Instant now) {
        appointments.lockSalonCalendar(p.shopId());
        if (photos.lock(p.id()).isEmpty() || !photos.refusedUntil(now.minus(KEEP_REFUSED), p.id())) {
            return false;
        }
        photos.remove(p.id(), now);
        files.releaseUntil(p.fileId(), now);
        return true;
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
