package in.apnidukan.salon.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Whose ad a person gets: worked out from who they are, the salon and the day, so every server says the same and there is
 * nothing to count or lock. The salon's size, age, plan and distance play no part, nor how often it changes its ad.
 * <ol>
 *   <li>The one they saw today stays until midnight (India), so the ad doesn't change at every opening.</li>
 *   <li>Then those they haven't seen, in an order drawn anew each day for each person: every salon has the same chance.</li>
 *   <li>Then those they have, the one seen longest ago first. So nobody is second before everybody was first.</li>
 * </ol>
 * On Home the first two salons of the person's list wait until there is no other ad, seen or not: they are on the screen
 * already. So these rules hold among the others, and then among those two. In the whole list they hold for all.
 * @param seenAt when they last saw the salon's ad; null: never, or longer ago than that is kept
 */
public record AdTurn(UUID shopId, Instant seenAt) {

    /** The order for the one ad on Home. Salons in {@code later} come after all others, in the same order. */
    public static List<AdTurn> home(Collection<AdTurn> all, UUID person, LocalDate today, Set<UUID> later) {
        Instant midnight = today.atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
        return all.stream().sorted(Comparator.comparing((AdTurn t) -> later.contains(t.shopId()))
                .thenComparing(t -> t.seenAt() == null ? 1 : t.seenAt().isBefore(midnight) ? 2 : 0)
                .thenComparing(AdTurn::seenAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(t -> draw(person, t.shopId(), today))
                .thenComparing(AdTurn::shopId)).toList();
    }

    /** The order of the whole list: those not seen first, as for Home; then those seen, the latest first. */
    public static Comparator<AdTurn> list(UUID person, LocalDate day) {
        return Comparator.comparing((AdTurn t) -> t.seenAt() != null)
                .thenComparing(AdTurn::seenAt, Comparator.nullsFirst(Comparator.reverseOrder()))
                .thenComparing(t -> draw(person, t.shopId(), day))
                .thenComparing(AdTurn::shopId);
    }

    /** A number that looks random and is always the same for these three. */
    static long draw(UUID person, UUID shopId, LocalDate day) {
        long h = mix(person.getMostSignificantBits() ^ day.toEpochDay());
        h = mix(h ^ person.getLeastSignificantBits());
        h = mix(h ^ shopId.getMostSignificantBits());
        return mix(h ^ shopId.getLeastSignificantBits());
    }

    /** SplitMix64's last step: every bit of the answer depends on every bit of the number. */
    private static long mix(long n) {
        long z = n + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
