package in.apnidukan.salon.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * A salon on one of a customer's own lists (saved, stopped) and since when. The last one of a page is where the next
 * page starts.
 */
public record ListedSalon(UUID shopId, Instant at) {
}
