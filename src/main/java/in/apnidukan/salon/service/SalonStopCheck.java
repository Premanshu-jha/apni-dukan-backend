package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonMessageStops;
import in.apnidukan.salon.repo.SalonStopStore;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/** {@link SalonMessageStops}: a salon's offers, come-back reminders and birthday wishes; nothing else can be stopped. */
@Component
class SalonStopCheck implements SalonMessageStops {

    /** As SalonStopStore.stoppedAmong names them. */
    static final Set<String> TYPES = Set.of(SalonOfferService.TYPE, VisitFollowUpJob.COME_BACK_TYPE,
            BirthdayJob.APP_TYPE);

    private final SalonStopStore stops;

    SalonStopCheck(SalonStopStore stops) {
        this.stops = stops;
    }

    @Override
    public Set<UUID> stopped(Collection<Waiting> messages) {
        return stops.stoppedAmong(messages.stream().filter(m -> m.refId() != null && TYPES.contains(m.type()))
                .toList());
    }
}
