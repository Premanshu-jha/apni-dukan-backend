package in.apnidukan.salon.service;

import in.apnidukan.common.files.AttachedFiles;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.privacy.Retention;
import in.apnidukan.salon.domain.PageCheck;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.repo.AppointmentStore;
import in.apnidukan.salon.repo.PageCheckStore;
import in.apnidukan.salon.repo.WorkPhotoStore.State;
import in.apnidukan.salon.repo.WorkPhotoStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Photo;
import in.apnidukan.salon.repo.WorkPhotoStore.Report;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The files of work photos: one goes the moment its owner takes the photo away or leaves the salon, and a day after an upload that
 * was never sent. As with every file taken out of use, nobody can open it from then on, and its bytes follow a year later; those of one that
 * was refused before anybody saw it 30 days after that decision, wherever it was by then. One that was up and that we took off, or that he took
 * away while it was hidden, is kept out of everybody's reach for 180 days (Retention.EVIDENCE), whoever leaves or closes meanwhile.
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

    /**
     * Off the page for good. The caller holds the salon and the photo's row. One that is locked away stays for our team, and so does, until
     * we decided, one that was said to be nude, faked or of somebody under 18: nobody makes that disappear by taking it away.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void takeAway(Photo p, Instant now) {
        PhotoReport serious = serious(p);
        if (serious != null) {
            photos.takenAway(p.id(), serious, now);
            return;
        }
        letGo(p, now);
        checks.drop(p.checkId());
        photos.remove(p.id(), now);
    }

    /** Our team found nothing wrong with one its owner took away: now it goes, as any other he takes away. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void fineAfterAll(Photo p, Instant now) {
        photos.fineAndGone(p.id(), now);
        files.useAgain(p.fileId());
        files.release(p.fileId());
    }

    /** Our team takes it off, or keeps it off. One that was up is nobody's to see from now on, and stays for the police or a court. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void takenOff(Photo p, Instant now) {
        if (wasUp(p)) {
            files.keepAway(p.fileId(), now.plus(Retention.EVIDENCE));
        }
    }

    /** Customers saw it once: it is on or hidden now, or was taken off after that. */
    boolean wasUp(Photo p) {
        return p.state() == State.ON || p.state() == State.HIDDEN || files.away(List.of(p.fileId())).containsKey(p.fileId());
    }

    /**
     * Its service is one for children now: its photos leave the page as if he had taken them away. The salon's calendar is held, so one being
     * added at this moment is seen here, or sees the new name. Returns how many.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int serviceForChildren(UUID shopId, UUID serviceId, Instant now) {
        int gone = 0;
        for (UUID id : photos.ofService(shopId, serviceId)) {
            Photo p = photos.lock(id).filter(x -> !x.removed() && !x.taken()).orElse(null);
            if (p != null) {
                takeAway(p, now);
                gone++;
            }
        }
        return gone;
    }

    /** The worst that somebody said of it and we haven't decided on, when it is one of the two that our team must see. */
    private PhotoReport serious(Photo p) {
        return Stream.concat(photos.open(List.of(p.id())).stream().map(Report::reason), Stream.ofNullable(p.hiddenFor()))
                .filter(PhotoReport::staysUntilDecided).min(Comparator.naturalOrder()).orElse(null);
    }

    private void letGo(Photo p, Instant now) {
        if (p.state() == State.HIDDEN) {   // somebody in it may not want it: not a year, but as long as one we took off
            files.releaseUntil(p.fileId(), now.plus(Retention.EVIDENCE));
            return;
        }
        if (p.state() != State.REFUSED) {
            files.release(p.fileId());
            return;
        }
        Instant due = checks.find(p.checkId()).map(PageCheck::decidedAt).orElse(now).plus(KEEP_REFUSED);
        files.releaseUntil(p.fileId(), due.isBefore(now) ? now : due);
    }

    /** The salon closes: refused and hidden ones don't stay a year with its other files, and what we must decide on stays. Before the checks go. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void closing(UUID shopId, Instant now) {
        for (Photo p : photos.ofSalon(shopId)) {
            if (serious(p) != null) {
                takeAway(p, now);
            } else if (p.state() == State.REFUSED || p.state() == State.HIDDEN) {
                letGo(p, now);
            }
        }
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
