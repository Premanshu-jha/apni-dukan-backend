package in.apnidukan.salon.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The lowest price a service was offered at in the 30 days before an offer was published. The one place that works it
 * out, from the services' history (salon_services_aud) and the salon's offers. Six rules:
 * <ol>
 *   <li>the price already in force when the 30 days began counts, however old it is;</li>
 *   <li>times the service was switched off don't;</li>
 *   <li>the service is found by its id and by its name in the salon: switched off and added again, it is the same
 *       one;</li>
 *   <li>earlier offers count, at their price then, from when they were published until they ended (also those for a few
 *       hours, and those still running);</li>
 *   <li>"from" prices count by their starting price;</li>
 *   <li>only from the moment the salon went live: nobody was offered a draft.</li>
 * </ol>
 * The 30 days are whole India days: from midnight 30 days before the day it is published, until that moment.
 */
public final class LowestPrice {

    public static final int DAYS = 30;

    private LowestPrice() {
    }

    /**
     * A price of a service from one saved change to the next.
     * @param until when it was changed; null while it still stands
     */
    public record Span(UUID serviceId, String name, long paise, boolean from, boolean active, Instant start,
                       Instant until) {

        /** Two servers' clocks may stamp a change before the price it replaces: that price still was in force. */
        public Span {
            if (until != null && !until.isAfter(start)) {
                until = start.plusMillis(1);
            }
        }

        /** In force at this moment. */
        public boolean at(Instant t) {
            return active && !start.isAfter(t) && (until == null || until.isAfter(t));
        }
    }

    /** A salon's price history, found by a service's id and by its name (read once for all of an offer's services). */
    public static final class History {

        private final Map<UUID, List<Span>> byId;
        private final Map<String, List<Span>> byName;

        public History(Collection<Span> spans) {
            byId = spans.stream().filter(Span::active).collect(Collectors.groupingBy(Span::serviceId));
            byName = spans.stream().filter(Span::active).collect(Collectors.groupingBy(s -> key(s.name())));
        }

        /** The times it was on, under this id or this name. */
        private Set<Span> of(UUID serviceId, String name) {
            Set<Span> its = new LinkedHashSet<>(byId.getOrDefault(serviceId, List.of()));
            its.addAll(byName.getOrDefault(key(name), List.of()));
            return its;
        }

        /** The highest price a service of this name had in the 30 days before now; null when there was none. */
        public Long highest(String name, Instant now) {
            Instant window = windowStart(now);
            return byName.getOrDefault(key(name), List.of()).stream()
                    .filter(s -> s.start().isBefore(now) && (s.until() == null || s.until().isAfter(window)))
                    .map(Span::paise).max(Long::compare).orElse(null);
        }
    }

    /**
     * @param paise      the lowest price; {@code from} when it was a "from" price
     * @param full30Days the service was on offer at some time before the 30 days began (perhaps switched off since)
     * @param lastOn     the last India day that price was in force before the offer
     */
    public record Found(long paise, boolean from, boolean full30Days, LocalDate lastOn) {
    }

    /** The first moment that counts for an offer published at {@code published}. */
    public static Instant windowStart(Instant published) {
        return Availability.dayStart(LocalDate.ofInstant(published, SalonTime.ZONE).minusDays(DAYS));
    }

    /**
     * The lowest price of this service before {@code published}; null when it wasn't offered at any time before.
     * @param listPaise its price now (never below what we say was the lowest)
     * @param history   the salon's price history
     * @param offers    the salon's other offers that ran in the 30 days, or run now
     * @param liveSince when the salon first went live; null when not known (then its whole history counts)
     */
    public static Found of(UUID serviceId, String name, long listPaise, History history,
                           Collection<SalonOffer> offers, Instant liveSince, Instant published) {
        Instant window = windowStart(published);
        Instant first = liveSince != null && liveSince.isAfter(window) ? liveSince : window;
        Lowest low = new Lowest();
        boolean before = false;
        for (Span s : history.of(serviceId, name)) {
            Instant start = later(s.start(), first);
            Instant until = s.until() == null ? published : earlier(s.until(), published);
            // Ever on offer before they began, and seen by customers (not only in the salon's draft)
            before |= !s.start().isAfter(window)
                    && (liveSince == null || s.until() == null || s.until().isAfter(liveSince));
            low.add(s.paise(), s.from(), start, until);
            for (SalonOffer o : offers) {
                Instant opened = later(start, o.createdAt());
                Instant closed = earlier(until, o.closedAt());
                // Until its prices were fixed (an offer from before V282), it was the percentage off the list price of
                // the moment; since then, its own price, or the list price where that is lower
                Instant fixed = o.pricesFixedAt() == null ? closed : o.pricesFixedAt();
                if (o.allServices() || o.serviceIds().contains(s.serviceId())) {
                    low.add(SalonOffer.nearestPriceOf(s.paise(), o.percentOff()), s.from(), opened,
                            earlier(closed, fixed));
                }
                OfferPrice p = o.prices().get(s.serviceId());
                if (p != null) {
                    low.add(Math.min(s.paise(), p.offerPaise()), s.from(), later(opened, fixed), closed);
                }
            }
        }
        if (low.lastOn == null) {
            return null;
        }
        boolean full = before && !first.isAfter(window);
        // A server whose clock runs ahead may have stamped today's lower price after this moment
        return listPaise < low.paise
                ? new Found(listPaise, low.from, full, LocalDate.ofInstant(published, SalonTime.ZONE))
                : new Found(low.paise, low.from, full, low.lastOn);
    }

    /** Two services of a salon are the same one when their names are, capitals aside (ux_salon_services_name). */
    private static String key(String name) {
        return name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
    }

    private static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static Instant earlier(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    /** The lowest seen so far, and the last day it was in force. */
    private static final class Lowest {
        private long paise;
        private boolean from;
        private LocalDate lastOn;

        /** A price in force from {@code start} until just before {@code until} (nothing when that is no time at all). */
        void add(long price, boolean isFrom, Instant start, Instant until) {
            if (!start.isBefore(until) || (lastOn != null && price > paise)) {
                return;
            }
            LocalDate last = LocalDate.ofInstant(until.minusNanos(1), SalonTime.ZONE);
            if (lastOn == null || price < paise || last.isAfter(lastOn)) {
                paise = price;
                from = isFrom;
                lastOn = last;
            }
        }
    }
}
