package in.apnidukan.salon.service;

import in.apnidukan.common.notify.IndianRupees;
import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.NoticeTexts;
import in.apnidukan.common.notify.Notifications.Day;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.SalonOffer;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The message about a new offer: "New offer at Sharma Hair", "Haircut ₹160. Lowest in the 30 days before this offer:
 * ₹180. Offer: 29 Dec, 10 AM to 12 PM. See all prices in the app." Only services that are really lower are named, each with
 * both prices as the law wants them; never a percentage.
 */
final class OfferMessage {

    /** Named with both prices; the rest are counted. Two fit the 500 characters in every language, however long. */
    static final int NAMED = 2;

    private static final String DAY_PATTERN = "d MMM";
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("h a", Locale.ENGLISH);
    private static final DateTimeFormatter HOUR_MINUTE = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    private OfferMessage() {
    }

    /** @param lower the really lower services customers can book, priced, in the salon's order; at least one */
    static Text of(String type, String salon, List<BookedService> lower, SalonOffer offer) {
        Text prices = one(lower.get(0));
        for (BookedService l : lower.subList(1, Math.min(NAMED, lower.size()))) {
            prices = then(prices, one(l));
        }
        int more = lower.size() - NAMED;
        if (more > 0) {
            prices = then(prices, more == 1 ? Text.of("offer.oneMore") : Text.of("offer.more", Map.of("count", more)));
        }
        return Text.of(type, Map.of("salon", salon, "prices", prices, "when", when(offer)));
    }

    static String englishTitle(Text text) {
        return NoticeTexts.title(Language.EN, text).orElseThrow();
    }

    static String englishBody(Text text) {
        return NoticeTexts.body(Language.EN, text).orElseThrow();
    }

    private static Text then(Text first, Text next) {
        return Text.of("offer.then", Map.of("first", first, "next", next));
    }

    private static Text one(BookedService l) {
        return Text.of(l.offerPrice().full30Days() ? "offer.price" : "offer.priceNew", Map.of("service", l.name(),
                "price", money(l.pricePaise(), l.priceIsFrom()),
                "lowest", money(l.lowestBefore(), l.lowestBeforeIsFrom())));
    }

    private static Text money(long paise, boolean from) {
        String amount = IndianRupees.format(paise / 100)
                + (paise % 100 == 0 ? "" : String.format(Locale.ROOT, ".%02d", paise % 100));
        return Text.of(from ? "offer.rupeesFrom" : "offer.rupees", Map.of("amount", amount));
    }

    /** "29 Dec", "29 Dec – 2 Jan", with "10 AM to 12 PM" when it has hours. */
    private static Object when(SalonOffer o) {
        Object days = o.startsOn().equals(o.endsOn()) ? new Day(o.startsOn(), DAY_PATTERN)
                : Text.of("offer.days", Map.of("from", new Day(o.startsOn(), DAY_PATTERN),
                        "to", new Day(o.endsOn(), DAY_PATTERN)));
        return o.fromMin() == null ? days : Text.of("offer.daysAndHours", Map.of("days", days,
                "from", time(o.fromMin()), "to", time(o.toMin())));
    }

    private static String time(int minutes) {
        LocalTime t = LocalTime.ofSecondOfDay(minutes % (24 * 60) * 60L);   // 24:00 is written 12 AM
        return (t.getMinute() == 0 ? HOUR : HOUR_MINUTE).format(t);
    }
}
