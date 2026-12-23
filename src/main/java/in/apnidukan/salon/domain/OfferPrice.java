package in.apnidukan.salon.domain;

import java.util.UUID;

/**
 * One service's prices in an offer, fixed in rupees when the offer was published (salon_offer_prices, V282), with the
 * lowest price it was offered at in the 30 days before ({@link LowestPrice}): from 1 January 2027 the law wants that
 * one shown beside any price cut. Whether something is really lower, and by how much, is never read from here:
 * that depends on what a line costs now ({@link BookedService}).
 * @param listPaise   its list price when the offer was published
 * @param offerPaise  its price in the offer
 * @param from        a "from" price then
 * @param lowestPaise the lowest price before the offer; null when it had none (nobody was offered it before)
 * @param lowestFrom  that lowest was a "from" price
 * @param full30Days  it was on offer at some time before the 30 days began; false: never before them, so the lowest is
 *                    of all its time before the offer ("Lowest price before this offer")
 */
public record OfferPrice(UUID serviceId, long listPaise, long offerPaise, boolean from, Long lowestPaise,
                         boolean lowestFrom, boolean full30Days) {
}
