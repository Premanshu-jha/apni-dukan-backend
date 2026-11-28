package in.apnidukan.salon.service;

import in.apnidukan.salon.repo.SalonSummaryStore;
import in.apnidukan.salon.domain.SummarySettings;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/**
 * Whether someone of a salon (owner, helper or barber) gets the morning and evening day summaries
 * ({@link SalonDaySummaryJob}): both on until they switch one off.
 */
@Service
public class SalonSummaries {

    private final SalonAccess access;
    private final SalonSummaryStore store;
    private final Clock clock;

    public SalonSummaries(SalonAccess access, SalonSummaryStore store, Clock clock) {
        this.access = access;
        this.store = store;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public SummarySettings get(UUID userId) {
        access.caller(userId);
        return store.settings(userId);
    }

    /** Switches either summary on or off (null keeps it as it is). */
    @Transactional
    public SummarySettings set(UUID userId, Boolean morning, Boolean evening) {
        access.caller(userId);
        SummarySettings now = store.settings(userId);
        SummarySettings next = new SummarySettings(morning == null ? now.morning() : morning,
                evening == null ? now.evening() : evening);
        if (!next.equals(now)) {
            store.save(userId, next, clock.instant());
        }
        return next;
    }
}
