package in.apnidukan.salon.domain;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

/**
 * A salon's price group from its own list prices, the one place that works it out:
 * <ol>
 *   <li>each common service, by its exact name in our list (CommonService), that counts for its kind is compared only with that service's own range;</li>
 *   <li>the salon gets the middle one of those groups; between two, the lower;</li>
 *   <li>it needs two such services, or a men's haircut or a massage alone; with fewer it has none;</li>
 *   <li>list prices only, never an offer's; a price of ₹0 isn't one, and neither is a "from" price: "Haircut from ₹99" that costs ₹600 would
 *       buy the lowest group, and what customers paid is never asked for it.</li>
 * </ol>
 */
public final class PriceGroupRule {

    private PriceGroupRule() {
    }

    /** An active service of the salon. */
    public record Priced(UUID serviceId, String name, long paise, boolean from, int minutes) {
    }

    /** Where the second and the third group start for a service. */
    public record Range(long midFromPaise, long higherFromPaise) {

        PriceGroup of(long paise) {
            return paise < midFromPaise ? PriceGroup.POCKET : paise < higherFromPaise ? PriceGroup.MID : PriceGroup.HIGHER;
        }
    }

    /** A service that counted, and how. */
    public record Counted(CommonService service, Priced priced, Range range, PriceGroup group) {
    }

    /**
     * @param group   null: too few common services
     * @param counted in the order of the services that count for its kind
     * @param missing those of them it doesn't have
     * @param from    those it has only with a "from" price: one fixed price, and it counts
     */
    public record Result(PriceGroup group, List<Counted> counted, List<CommonService> missing, List<Priced> from) {
        public Result {
            counted = List.copyOf(counted);
            missing = List.copyOf(missing);
            from = List.copyOf(from);
        }
    }

    /** @param ranges a service without one doesn't count */
    public static Result of(SalonCategory kind, Collection<Priced> services, Map<CommonService, Range> ranges) {
        Map<CommonService, List<Priced>> its = new EnumMap<>(CommonService.class);
        for (Priced p : services) {
            if (p.paise() > 0) {
                CommonService.recognise(p.name(), p.minutes(), kind).ifPresent(s ->
                        its.computeIfAbsent(s, x -> new ArrayList<>()).add(p));
            }
        }
        List<Counted> counted = new ArrayList<>();
        List<CommonService> missing = new ArrayList<>();
        List<Priced> from = new ArrayList<>();
        for (CommonService s : CommonService.of(kind)) {
            List<Priced> all = its.getOrDefault(s, List.of()).stream().sorted(ourNameFirst(s)).toList();
            List<Priced> prices = all.stream().filter(p -> !p.from()).toList();
            Range range = ranges.get(s);
            if (all.isEmpty()) {
                missing.add(s);
            } else if (range != null && prices.isEmpty()) {
                from.add(all.get(0));
            } else if (range != null) {
                // "Haircut" and "Women's haircut" of a parlour both count; "Threading" and "Eyebrow threading" are one
                (s == CommonService.THREADING ? prices.subList(0, 1) : prices).forEach(p ->
                        counted.add(new Counted(s, p, range, range.of(p.paise()))));
            }
        }
        boolean enough = counted.size() >= 2 || counted.stream().anyMatch(c -> c.service().enoughAlone());
        List<PriceGroup> groups = counted.stream().map(Counted::group).sorted().toList();
        return new Result(enough ? groups.get((groups.size() - 1) / 2) : null, counted, missing, from);
    }

    /** The one called as in our list now, then the cheaper. */
    private static Comparator<Priced> ourNameFirst(CommonService s) {
        return Comparator.comparing((Priced p) -> !s.calledAsInOurList(p.name())).thenComparing(Priced::paise)
                .thenComparing(Priced::serviceId);
    }

    /**
     * A price as it stood from one saved change to the next (the services' history).
     *
     * @param active the service was on offer
     * @param until  null while it still stands
     */
    public record Stood(Priced priced, boolean active, Instant start, Instant until) {

        boolean at(Instant t) {
            return active && !start.isAfter(t) && (until == null || until.isAfter(t));
        }
    }

    /**
     * Since when the salon's prices have given this group without a break, from their history; null when they don't give it by that
     * history now.
     */
    public static Instant stoodSince(PriceGroup wanted, SalonCategory kind, List<Stood> history,
                                     Map<CommonService, Range> ranges, Instant now) {
        TreeSet<Instant> changes = new TreeSet<>();
        for (Stood s : history) {
            changes.add(s.start());
            if (s.until() != null) {
                changes.add(s.until());
            }
        }
        Instant since = null;
        for (Instant t : changes.headSet(now, true).descendingSet()) {
            List<Priced> then = history.stream().filter(s -> s.at(t)).map(Stood::priced).toList();
            if (!Objects.equals(of(kind, then, ranges).group(), wanted)) {
                break;
            }
            since = t;
        }
        return since;
    }
}
