package in.apnidukan.salon.service;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.notify.IndianRupees;
import in.apnidukan.common.notify.Notifications;
import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.SalonOwnCardStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * What a salon's owner is told about prices, in the app and by push only (no SMS template has these types): our team asks about one,
 * something about them is settled, or his price group moved. Written with the change it tells of, so it goes once, whichever server made
 * the change. Its helpers and barbers are told nothing: it is the owner's to answer.
 */
@Component
class PriceNotices {

    private static final LocalTime FROM = LocalTime.of(9, 0);
    private static final LocalTime UNTIL = LocalTime.of(21, 0);
    private static final String PRICES = "/setup/services";
    private static final String SETTLED = "SALON_PRICE_SETTLED";

    private final SalonOwnCardStore owners;
    private final Notifications notifications;

    PriceNotices(SalonOwnCardStore owners, Notifications notifications) {
        this.owners = owners;
        this.notifications = notifications;
    }

    void asked(UUID shopId, String service, long oldPaise, long newPaise, Instant now) {
        String old = rupees(oldPaise);
        String wanted = rupees(newPaise);
        tell(shopId, "SALON_PRICE_ASKED", now, "Is this price right?", "We think " + service + " ₹" + old + " is typed wrong. Change it to ₹"
                + wanted + "? Open the app to answer. It changes only with your yes.", "/salon/day", Text.of("SALON_PRICE_ASKED",
                Map.of("service", service, "old", old, "new", wanted)));
    }

    /** Our team answered "Is this wrong? Tell us", or set the group itself. The reason is in the app, as our team wrote it. */
    void groupSettled(UUID shopId, boolean changed, Instant now) {
        tell(shopId, SETTLED, now, "We looked at your price group", changed ? "Our team changed it. See it in the app."
                : "It stays as it is. See why in the app.", PRICES, Text.of(changed ? "SALON_PRICE_SETTLED_CHANGED" : "SALON_PRICE_SETTLED_RIGHT"));
    }

    /** What customers paid was explained, after our team had asked about it. */
    void paidMoreSettled(UUID shopId, Instant now) {
        tell(shopId, SETTLED, now, "Your prices: this is settled", "Thank you for your answer about what customers paid. There's nothing more to "
                + "do.", PRICES, Text.of("SALON_PRICE_SETTLED_PAID"));
    }

    /**
     * The group moved after its 30 days, whenever the job's round was: from 9 AM to 9 PM, or at the next 9 AM.
     * @param to       null: none any more
     * @param from     a common service with a "from" price, which doesn't count; null: none
     * @param byPrices his new prices moved it; else the salon's kind or our ranges
     */
    void moved(UUID shopId, String salon, PriceGroup to, String from, boolean byPrices, Instant now) {
        String title;
        String body;
        Text text;
        if (to == null && from != null) {
            title = "Your salon has no price group now";
            body = "Prices with “from” don't count for it. Give " + from + " one fixed price, and customers can find you by price too. They "
                    + "still find you under All.";
            text = Text.of("SALON_GROUP_MOVED_FROM", Map.of("service", from));
        } else if (to == null) {
            title = "Your salon has no price group now";
            body = salon + " has too few of the common services for one. Customers still find it under All. Add one more with its price, and it "
                    + "has a group again.";
            text = Text.of("SALON_GROUP_MOVED_NONE", Map.of("name", salon));
        } else {
            title = "Your price group changed";
            body = "Customers now see " + salon + " as " + english(to) + (byPrices ? ", because your new prices have stood for 30 days."
                    : ". 30 days ago your kind of salon changed, or the price ranges we compare with.");
            text = Text.of(byPrices ? "SALON_GROUP_MOVED_PRICES" : "SALON_GROUP_MOVED_OTHER", Map.of("name", salon, "group",
                    Text.of("priceGroup." + to.name())));
        }
        tell(shopId, "SALON_PRICE_GROUP_MOVED", byDay(now), title, body, PRICES, text);
    }

    static Instant byDay(Instant now) {
        ZonedDateTime t = now.atZone(SalonTime.ZONE);
        LocalTime time = t.toLocalTime();
        return time.isBefore(FROM) ? t.with(FROM).toInstant() : time.isBefore(UNTIL) ? now : t.plusDays(1).with(FROM).toInstant();
    }

    private static String english(PriceGroup g) {
        return switch (g) {
            case POCKET -> "₹ Pocket-friendly";
            case MID -> "₹₹ Mid-range";
            case HIGHER -> "₹₹₹ Higher-priced";
        };
    }

    private static String rupees(long paise) {
        String whole = IndianRupees.format(paise / 100);
        return paise % 100 == 0 ? whole : whole + ".%02d".formatted(paise % 100);
    }

    private void tell(UUID shopId, String type, Instant at, String title, String body, String url, Text text) {
        owners.ownerOf(shopId).ifPresent(owner -> notifications.queue(new Notice(owner, type, shopId, at, title, body, url, Map.of())
                .in(text.key(), text.values())));
    }
}
