package in.apnidukan.salon.service;

import in.apnidukan.common.context.PictureLocks;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.privacy.Retention;
import in.apnidukan.salon.domain.CardCheck.LockedKind;
import in.apnidukan.salon.domain.CardCheck.WhyLocked;
import in.apnidukan.salon.repo.CardCheckStore;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/** {@link PictureLocks}: the same lock as for a salon's pictures. */
@Component
class TicketFileLocks implements PictureLocks {

    private final CardVerdicts locks;
    private final CardCheckStore store;
    private final CardCheckBudget emails;
    private final FileRefs files;
    private final Clock clock;

    TicketFileLocks(CardVerdicts locks, CardCheckStore store, CardCheckBudget emails, FileRefs files, Clock clock) {
        this.locks = locks;
        this.store = store;
        this.emails = emails;
        this.files = files;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockTicketFile(UUID fileId, long ticketNumber, UUID by) {
        if (files.storageKey(fileId).isEmpty()) {
            return false;
        }
        if (locks.lockChat(fileId, ticketNumber, by, clock.instant().plus(Retention.EVIDENCE))) {
            emails.lockedEmail(LockedKind.CHAT, WhyLocked.TEAM, fileId);
        }
        return true;
    }

    @Override
    public Set<UUID> locked(Collection<UUID> fileIds) {
        return store.lockedOf(fileIds);
    }
}
