package in.apnidukan.salon.domain;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;

/**
 * When offer messages are queued: from 9:00 to 20:35 India time (a message that fails is tried again for 21 minutes).
 * One that comes later waits for the next 9:00. NotificationSendJob sends none before 9:00 or from 21:00 on, whatever
 * waits, and a phone that is off gets none after 21:00.
 */
public final class OfferMessageHours {

    public static final LocalTime FROM = LocalTime.of(9, 0);
    public static final LocalTime UNTIL = LocalTime.of(20, 35);

    private OfferMessageHours() {
    }

    public static boolean open(Instant now) {
        return next(now).equals(now);
    }

    /** This moment if messages go then, else the next 9:00. */
    public static Instant next(Instant now) {
        ZonedDateTime t = now.atZone(SalonTime.ZONE);
        if (t.toLocalTime().isBefore(FROM)) {
            return t.with(FROM).toInstant();
        }
        return t.toLocalTime().isBefore(UNTIL) ? now : t.plusDays(1).with(FROM).toInstant();
    }
}
