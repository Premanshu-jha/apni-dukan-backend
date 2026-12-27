package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonMessageStops;
import in.apnidukan.salon.repo.LoyaltyStore;
import in.apnidukan.salon.repo.SalonStopStore;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** {@link SalonMessageStops}: a salon's offers, come-back reminders, birthday wishes and rewards' last days; nothing else. */
@Component
class SalonStopCheck implements SalonMessageStops {

    /** As SalonStopStore.stoppedAmong names them. */
    static final Set<String> TYPES = Set.of(SalonOfferService.TYPE, VisitFollowUpJob.COME_BACK_TYPE,
            BirthdayJob.APP_TYPE, LoyaltyEndsJob.TYPE);

    private final SalonStopStore stops;
    private final LoyaltyStore loyalty;
    private final Clock clock;

    SalonStopCheck(SalonStopStore stops, LoyaltyStore loyalty, Clock clock) {
        this.stops = stops;
        this.loyalty = loyalty;
        this.clock = clock;
    }

    @Override
    public Set<UUID> stopped(Collection<Waiting> messages) {
        Set<UUID> stopped = stops.stoppedAmong(messages.stream()
                .filter(m -> m.refId() != null && TYPES.contains(m.type())).toList());
        List<Waiting> ends = messages.stream().filter(m -> LoyaltyEndsJob.TYPE.equals(m.type()) && m.refId() != null)
                .toList();
        if (ends.isEmpty()) {
            return stopped;
        }
        // "Your reward ends on ...": not when loyalty was switched on again, or the reward used, since it was written
        Set<UUID> over = loyalty.nothingToTell(ends.stream().map(Waiting::refId).toList(), clock.instant());
        Set<UUID> all = new HashSet<>(stopped);
        ends.stream().filter(m -> over.contains(m.refId())).map(Waiting::id).forEach(all::add);
        return all;
    }
}
