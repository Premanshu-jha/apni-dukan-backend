package in.apnidukan.salon.service;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.salon.domain.CommonService;
import in.apnidukan.salon.domain.PriceGroupRule;
import in.apnidukan.salon.domain.PriceGroupRule.Priced;
import in.apnidukan.salon.domain.PriceGroupRule.Range;
import in.apnidukan.salon.domain.PriceGroupRule.Result;
import in.apnidukan.salon.domain.PriceGroupState;
import in.apnidukan.salon.domain.PriceGroupState.Change;
import in.apnidukan.salon.domain.PriceGroupState.Step;
import in.apnidukan.salon.repo.PriceGroupStore;
import in.apnidukan.salon.repo.PriceGroupStore.Event;
import in.apnidukan.salon.repo.PriceGroupStore.Salon;
import in.apnidukan.salon.repo.PriceHistoryStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

/**
 * Salons' price groups: worked out by PriceGroupRule, moved by PriceGroupState, kept in salon_price_groups, from where the salon
 * list takes them. Each change of a price, of the salon's kind or place, and each approval looks at it again in its own
 * transaction; PriceGroupJob does what only time brings. A move after the 30 days is told to the owner, with its reason, in the same
 * transaction: once. What the owner reads and our team decides is PriceGroupDesk's.
 */
@Service
public class SalonPriceGroups {

    private final PriceGroupStore store;
    private final PriceHistoryStore history;
    private final PriceNotices notices;
    private final Clock clock;

    public SalonPriceGroups(PriceGroupStore store, PriceHistoryStore history, PriceNotices notices, Clock clock) {
        this.store = store;
        this.history = history;
        this.notices = notices;
        this.clock = clock;
    }

    /** Something the group is worked out from just changed (saved already), or the salon was just approved. Nothing before that. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void changed(UUID shopId) {
        look(shopId, false);
    }

    /** For the job: whether time, or a change nobody told us of, moves this salon's group. */
    @Transactional
    public Change check(UUID shopId) {
        return look(shopId, true);
    }

    private Change look(UUID shopId, boolean later) {
        store.lock(shopId);
        Salon salon = store.salon(shopId).filter(Salon::live).orElse(null);
        if (salon == null) {
            return Change.NONE;
        }
        Instant now = moment(clock);
        Map<CommonService, Range> ranges = store.ranges(salon.cityId());
        Result result = PriceGroupRule.of(salon.kind(), store.prices(shopId), ranges);
        PriceGroup says = result.group();
        PriceGroupState had = store.state(shopId).orElse(null);
        Step step;
        if (had == null) {
            step = PriceGroupState.first(says, salon.choseALevel(), now);
        } else {
            // The history has a price only once its transaction is over: of a change being saved it doesn't know yet
            Instant stood = later && !had.agrees(says)
                    ? PriceGroupRule.stoodSince(says, salon.kind(), history.stood(shopId), ranges, now) : null;
            step = had.with(says, stood, now);
        }
        if (had == null || !later || !step.state().sameAs(had)) {
            store.save(shopId, step.state());
        }
        if (step.change() != Change.NONE) {
            store.add(shopId, new Event(step.change().name(), had == null ? null : had.group(), step.state().group(), null, null,
                    now));
        }
        if (step.change() == Change.MOVED && had != null) {
            notices.moved(shopId, salon.name(), step.state().group(), result.from().stream().findFirst().map(Priced::name).orElse(null), byPrices(shopId, salon, says, ranges, had, now), now);
        }
        return step.change();
    }

    /**
     * Whether his new prices moved it: what they say by today's ranges, they say since it started to move. Longer than that, the salon's
     * kind changed or our ranges did; also when the history has nothing of it, as every change of a price is there. An hour's room: the
     * history has a time of its own.
     */
    private boolean byPrices(UUID shopId, Salon salon, PriceGroup says, Map<CommonService, Range> ranges, PriceGroupState had, Instant now) {
        Instant stood = PriceGroupRule.stoodSince(says, salon.kind(), history.stood(shopId), ranges, now);
        return stood != null && had.nextSince() != null && !stood.isBefore(had.nextSince().minus(1, ChronoUnit.HOURS));
    }

    /** Now as the database keeps it, so that a moment read back is the one written. */
    static Instant moment(Clock clock) {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
