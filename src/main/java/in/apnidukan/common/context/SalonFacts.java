package in.apnidukan.common.context;

import java.util.List;
import java.util.UUID;

/** A salon's size and setup, for registration and the field team's shop page. Implemented by the salon module. */
public interface SalonFacts {

    /** Active barbers and services of this salon (zeros for a shop that has none). */
    Size size(UUID shopId);

    /** Whether the salon has set its opening hours (at least one open day). */
    boolean hasOpeningHours(UUID shopId);

    /** What the field team checks on a visit: the salon's services, its week and its ratings so far. */
    Profile profile(UUID shopId);

    /**
     * How many people booked this salon through Clozest for the first time and came, ever: the number on the owner's Dashboard. Those who
     * work there and deleted accounts aren't counted.
     */
    int firstOnlineCustomers(UUID shopId);

    /** What became of all online bookings of this salon so far, those of the people who work there left out. */
    Booked booked(UUID shopId);

    /**
     * {@code made} is the sum of the others without {@code neverStarted}, which is part of {@code missed}.
     * @param came         done, or in the chair now
     * @param neverStarted missed by itself: nobody at the salon tapped anything (nobody came, or they don't use the app)
     */
    record Booked(int made, int came, int missed, int neverStarted, int cancelledBySalon, int cancelledByCustomer, int toCome) {
    }

    record Size(int barbers, int services) {
    }

    /**
     * A salon's setup as the field team checks it.
     * @param services       active services in the salon's order
     * @param hours          open days, Monday first; empty until set
     * @param ratings        how many customers rated it
     * @param ratingAverage  average stars to one decimal; null with no ratings
     * @param registration   what the owner said about the business's registration; null: not answered
     */
    record Profile(List<Service> services, List<Day> hours, int ratings, Double ratingAverage,
                   Registration registration) {

        public Profile {
            services = List.copyOf(services);
            hours = List.copyOf(hours);
        }
    }

    /**
     * The owner's answer about the business's registration: only its form was checked.
     * @param kind   GST, UDYAM, COMPANY, TRADE_LICENCE, SHOP_REGISTRATION, NONE or NOT_SURE
     * @param number with the first three; null otherwise
     */
    record Registration(String kind, String number, java.time.Instant answeredAt) {

        /** Without the number: it never goes into a log. */
        @Override
        public String toString() {
            return "Registration[" + kind + "]";
        }
    }

    /** One service: minutes, price in paise ("from" when it can vary), come-back reminder after days (0: none). */
    record Service(String name, int durationMinutes, long pricePaise, boolean priceIsFrom, int returnAfterDays) {
    }

    /** An open day: weekday 1 = Monday ... 7 = Sunday, "HH:mm" times in salon time. */
    record Day(int weekday, String open, String close) {
    }
}
