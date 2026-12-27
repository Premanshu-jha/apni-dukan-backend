package in.apnidukan.salon.api;

import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.SalonListResponses.ListedSalon;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** What the customer app gets about the salons a person saved or stopped (MySalonsController). Only ever their own. */
public final class MySalonsResponses {

    private MySalonsResponses() {
    }

    /**
     * After a tap on the heart.
     * @param total how many salons they have saved now
     */
    public record SaveView(boolean saved, int total) {
    }

    /** Whether a saved salon can be booked now. */
    public enum SavedState {
        /** As in the salon list. */
        BOOKABLE,
        /** The salon paused online bookings, until pausedUntil. */
        PAUSED,
        /** It isn't taking new online bookings for now (its page says notTakingBookings). */
        NOT_TAKING_BOOKINGS,
        /** Closed, suspended or waiting for a check: "Not on Clozest now". It has no page. */
        NOT_ON_CLOZEST
    }

    /**
     * A saved salon.
     * @param savedAt     the next page's afterAt (with id)
     * @param pausedUntil only when PAUSED
     * @param distanceKm  from the point asked with; null without one, or when NOT_ON_CLOZEST
     * @param salon       the same card as in GET /salons; its load is null unless BOOKABLE, its brandName and farInCity
     *                    always. Null when NOT_ON_CLOZEST
     * @param card        the same card as in GET /salons/list, with its price group, brand, what it is known for and small photo;
     *                    offerFreeToday null unless BOOKABLE. Null when NOT_ON_CLOZEST
     */
    public record SavedSalon(UUID id, String name, Instant savedAt, SavedState state, Instant pausedUntil,
                             Double distanceKm, SalonSummary salon, ListedSalon card) {
    }

    /**
     * @param total all they saved, whatever the page
     * @param more  there is another page: ask with the last one's savedAt and id
     */
    public record SavedSalons(int total, boolean more, List<SavedSalon> salons) {

        public SavedSalons {
            salons = List.copyOf(salons);
        }
    }

    /**
     * A salon's reminders, wishes and offers for me.
     * @param on            false: stopped
     * @param offerMessages as on the salon's page: whether I get its offers; null if I never completed a visit there
     */
    public record MessagesView(boolean on, Boolean offerMessages) {
    }

    /**
     * @param live     it has a page to open; false: it isn't on Clozest now
     * @param photoUrl null when it has none or isn't live
     */
    public record StoppedSalon(UUID id, String name, String photoUrl, Instant stoppedAt, boolean live) {
    }

    /** As SavedSalons. */
    public record StoppedSalons(int total, boolean more, List<StoppedSalon> salons) {

        public StoppedSalons {
            salons = List.copyOf(salons);
        }
    }
}
