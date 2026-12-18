package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.repo.SalonSummaryStore;
import in.apnidukan.salon.domain.SummarySettings;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

/**
 * Whether someone of a salon (owner, helper or barber) gets the morning and evening day summaries
 * ({@link SalonDaySummaryJob}): both on until they switch one off. The owner of a Pro salon also has the Monday
 * summary (last week's numbers), on until switched off; for anyone else it isn't a choice (null).
 */
@Service
public class SalonSummaries {

    /**
     * What the screen shows: the two day summaries, and the Monday one for a Pro salon's owner (null otherwise).
     */
    public record Choices(boolean morning, boolean evening, Boolean weekly) {
    }

    private final SalonAccess access;
    private final SalonSummaryStore store;
    private final SalonFeatures features;
    private final Clock clock;

    public SalonSummaries(SalonAccess access, SalonSummaryStore store, SalonFeatures features, Clock clock) {
        this.access = access;
        this.store = store;
        this.features = features;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Choices get(UUID userId) {
        Caller c = access.caller(userId);
        return choices(c, store.settings(userId));
    }

    /**
     * Switches a summary on or off (null keeps it as it is). The Monday one: the owner only (403 OWNER_ONLY), on Pro
     * (409 PLAN_FEATURE).
     */
    @Transactional
    public Choices set(UUID userId, Boolean morning, Boolean evening, Boolean weekly) {
        Caller c = access.caller(userId);
        if (weekly != null) {
            if (!c.isOwner()) {
                throw new ApiException(HttpStatus.FORBIDDEN, "OWNER_ONLY", "Only the salon owner can do this.");
            }
            if (!features.pro(c.shopId())) {
                throw Loyalty.planFeature();
            }
        }
        SummarySettings now = store.settings(userId);
        SummarySettings next = new SummarySettings(morning == null ? now.morning() : morning,
                evening == null ? now.evening() : evening, weekly == null ? now.weekly() : weekly);
        if (!next.equals(now)) {
            store.save(userId, next, clock.instant());
        }
        return choices(c, next);
    }

    private Choices choices(Caller c, SummarySettings s) {
        boolean weekly = c.isOwner() && features.pro(c.shopId());
        return new Choices(s.morning(), s.evening(), weekly ? s.weekly() : null);
    }
}
