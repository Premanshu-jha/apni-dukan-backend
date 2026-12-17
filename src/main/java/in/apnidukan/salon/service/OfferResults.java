package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.OfferResultStore;
import in.apnidukan.salon.repo.OfferResultStore.Ran;
import in.apnidukan.salon.repo.OfferResultStore.Window;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * "Did my offer work?" (Pro, O01/O02): on an ended offer, the completed visits in its hours, and "usually": the visits
 * in the same hours on the same number of days just before it.
 * <ul>
 *   <li>Its hours are the hours it actually ran: each day from its first to its last (or the day the owner ended it),
 *       within its hours that day (all day when it has none), from when it was published and until it was ended.</li>
 *   <li>"Usually" is each of those windows moved back by the number of days it ran (an offer of 3 days: the 3 days
 *       before it, the same hours), so the two are always the same length.</li>
 *   <li>"Usually" is null when the salon wasn't on Clozest (approved) for the whole of that earlier period (O02): a
 *       made-up number is never shown.</li>
 * </ul>
 * A visit is a completed visit placed by its start (as the Dashboard's Visits), every visit in those hours, with or
 * without the offer.
 */
@Service
public class OfferResults {

    /** The result: visits in its hours, and usually (null: not on Clozest for the whole period before). */
    public record Result(int visits, Integer usual) {
    }

    /** One offer's result in a batch. */
    public record Item(UUID offerId, int visits, Integer usual) {
    }

    /** The results of the ended offers asked for, in the order asked (running or unknown ones are left out). */
    public record Batch(List<Item> results) {

        public Batch {
            results = List.copyOf(results);
        }
    }

    /** At most this many offers in one batch (the offers list's page). */
    static final int BATCH_MAX = 30;

    private final SalonAccess access;
    private final OfferResultStore store;
    private final SalonFeatures features;
    private final Clock clock;

    public OfferResults(SalonAccess access, OfferResultStore store, SalonFeatures features, Clock clock) {
        this.access = access;
        this.store = store;
        this.features = features;
        this.clock = clock;
    }

    /**
     * Owner and helpers (barbers: 403 NOT_ALLOWED), on Pro (409 PLAN_FEATURE); 404 OFFER_NOT_FOUND for an offer not
     * this salon's; 409 WRONG_STATUS while it still runs (not ended, its last day not over).
     */
    public Result result(UUID userId, UUID offerId) {
        Caller c = access.ownerOrHelper(userId);
        if (!features.pro(c.shopId())) {
            throw Loyalty.planFeature();
        }
        Ran offer = store.offer(c.shopId(), offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "No such offer."));
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        if (offer.endedAt() == null && !offer.endsOn().isBefore(today)) {
            throw new ApiException(HttpStatus.CONFLICT, "WRONG_STATUS", "This offer is still running.");
        }
        return result(c.shopId(), offer, store.firstApproved(c.shopId()));
    }

    /**
     * The results of several offers at once (the offers list asks once for its ended offers, never once per offer):
     * owner and helpers, on Pro (409 PLAN_FEATURE); 1 to 30 ids (400 VALIDATION_FAILED, details.ids). An offer still
     * running, or not this salon's, is left out (never an error for the whole list).
     */
    public Batch results(UUID userId, List<UUID> offerIds) {
        if (offerIds == null || offerIds.isEmpty() || offerIds.size() > BATCH_MAX) {
            throw SalonCalendar.invalid("ids", "1 to " + BATCH_MAX + " offer ids");
        }
        Caller c = access.ownerOrHelper(userId);
        if (!features.pro(c.shopId())) {
            throw Loyalty.planFeature();
        }
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        List<UUID> ids = List.copyOf(new java.util.LinkedHashSet<>(offerIds));
        java.util.Map<UUID, Ran> found = new java.util.HashMap<>();
        for (Ran r : store.offers(c.shopId(), ids)) {
            found.put(r.id(), r);
        }
        List<Ran> ended = new ArrayList<>();
        for (UUID id : ids) {
            Ran offer = found.get(id);
            if (offer != null && (offer.endedAt() != null || offer.endsOn().isBefore(today))) {
                ended.add(offer);
            }
        }
        List<Result> results = results(c.shopId(), ended, ended.isEmpty() ? Optional.empty()
                : store.firstApproved(c.shopId()));
        List<Item> out = new ArrayList<>();
        for (int i = 0; i < ended.size(); i++) {
            out.add(new Item(ended.get(i).id(), results.get(i).visits(), results.get(i).usual()));
        }
        return new Batch(out);
    }

    private Result result(UUID shopId, Ran offer, Optional<Instant> approved) {
        return results(shopId, List.of(offer), approved).get(0);
    }

    /**
     * The offers' results in one read of the visits (OfferResultStore.visitsInEach): set 2k is offer k's hours, set
     * 2k + 1 its "usually" (empty when not on Clozest for the whole period before: null, never counted).
     */
    private List<Result> results(UUID shopId, List<Ran> offers, Optional<Instant> approved) {
        List<List<Window>> sets = new ArrayList<>();
        boolean[] onClozest = new boolean[offers.size()];
        for (int k = 0; k < offers.size(); k++) {
            Ran offer = offers.get(k);
            List<Window> ran = windows(offer);
            long days = ran.isEmpty() ? 0 : ChronoUnit.DAYS.between(offer.startsOn(), lastDay(offer)) + 1;
            List<Window> before = ran.stream().map(w -> new Window(w.from().minus(days, ChronoUnit.DAYS),
                    w.to().minus(days, ChronoUnit.DAYS))).toList();
            onClozest[k] = !before.isEmpty() && approved.isPresent()
                    && !approved.get().isAfter(before.get(0).from());
            sets.add(ran);
            sets.add(onClozest[k] ? before : List.of());
        }
        int[] counts = store.visitsInEach(shopId, sets);
        List<Result> out = new ArrayList<>();
        for (int k = 0; k < offers.size(); k++) {
            out.add(new Result(counts[2 * k], onClozest[k] ? counts[2 * k + 1] : null));
        }
        return out;
    }

    /** The windows the offer ran in, one a day at most, in order. India days, so a day is always 24 hours. */
    static List<Window> windows(Ran offer) {
        List<Window> out = new ArrayList<>();
        LocalDate last = lastDay(offer);
        for (LocalDate d = offer.startsOn(); !d.isAfter(last); d = d.plusDays(1)) {
            Instant from = minute(d, offer.fromMin() == null ? 0 : offer.fromMin());
            Instant to = minute(d, offer.toMin() == null ? SalonTime.END_OF_DAY : offer.toMin());
            if (offer.createdAt() != null && from.isBefore(offer.createdAt())) {
                from = offer.createdAt();   // published during the day: from then
            }
            if (offer.endedAt() != null && to.isAfter(offer.endedAt())) {
                to = offer.endedAt();   // ended early: until then
            }
            if (from.isBefore(to)) {
                out.add(new Window(from, to));
            }
        }
        return out;
    }

    /** Its last day: the day it was ended early, or its last day. */
    private static LocalDate lastDay(Ran offer) {
        if (offer.endedAt() == null) {
            return offer.endsOn();
        }
        LocalDate ended = LocalDate.ofInstant(offer.endedAt(), SalonTime.ZONE);
        return ended.isBefore(offer.endsOn()) ? ended : offer.endsOn();
    }

    private static Instant minute(LocalDate day, int minute) {
        return day.atStartOfDay(SalonTime.ZONE).toInstant().plus(minute, ChronoUnit.MINUTES);
    }
}
