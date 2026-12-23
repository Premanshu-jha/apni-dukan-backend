package in.apnidukan.salon.service;

import in.apnidukan.common.files.AttachedFiles;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The files of owners' own card pictures: gone by themselves once no card has them (never sent with "Use this", replaced,
 * refused 30 days ago, or the last message with it is 90 days old). As with every file taken out of use, nobody can open it
 * from then on, and its bytes follow a year later (Retention.KEEP).
 */
@Component
class OwnPictures implements AttachedFiles {

    static final int SLICE = 200;

    private final SalonOwnCardStore cards;
    private final FileRefs files;

    OwnPictures(SalonOwnCardStore cards, FileRefs files) {
        this.cards = cards;
        this.files = files;
    }

    /** Never deleted by hand (409 FILE_IN_USE): a card may be taking it at this very moment. */
    @Override
    public boolean isAttached(UUID fileId) {
        return cards.isPicture(fileId);
    }

    List<UUID> unused(Instant before) {
        return cards.unusedPictures(before, SLICE);
    }

    /** False: a card has it after all. */
    @Transactional
    public boolean releaseUnused(UUID picture) {
        if (!cards.holdUnused(picture)) {
            return false;
        }
        files.release(picture);
        return true;
    }

    /** This owner left the salon, and his cards ended: his pictures go too. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void forgetOwner(UUID shopId, UUID ownerId) {
        cards.picturesOf(shopId, ownerId).forEach(files::release);
    }
}
