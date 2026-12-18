package in.apnidukan.salon.api;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** What the Customers endpoints return (SalonCustomerController). Times are exact moments (ISO-8601, UTC). */
public final class SalonCustomerResponses {

    private SalonCustomerResponses() {
    }

    /**
     * A customer of the salon.
     * @param id           their first completed visit's id (for /salon/customers/{id}/visits)
     * @param kind         ONLINE (booked on Clozest) or WALK_IN
     * @param name         the account's name now, or the walk-in's latest typed name; null when there is none (an
     *                     account deleted or without a name, a walk-in with only a number): the app says "Customer"
     * @param phone        a walk-in's number as typed at the counter, or an online customer's number for the owner
     *                     only (null for a helper); null when there is none (an account deleted, a walk-in without
     *                     a number)
     * @param usual        their usual services, most frequent first (at most 2)
     * @param regular      3 or more visits; newCustomer: the first visit within the last 30 days; away: hasn't come
     *                     for longer than their usual services' come-back interval (60 days without one)
     */
    public record CustomerView(UUID id, String kind, String name, String phone, int visits, Instant firstVisitAt,
                               Instant lastVisitAt, List<String> usual, boolean regular, boolean newCustomer,
                               boolean away) {

        public CustomerView {
            usual = List.copyOf(usual);
        }
    }

    /**
     * How many customers each chip has, with the search applied. due: how many are due (filter DUE, opened from the
     * Dashboard's Due this week), on that list only; left out of every other answer, which stays as it was.
     */
    public record CustomerCounts(int all, int regular, int newCustomer, int away,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) Integer due) {
    }

    /**
     * A page of the list, latest visit first (30 a page). counts and unnamedWalkInVisits (visits of walk-ins with
     * neither a name nor a number, which can't be told apart) are on every page. next: the cursor for the next page,
     * null on the last.
     */
    public record CustomersPage(CustomerCounts counts, int unnamedWalkInVisits, List<CustomerView> items,
                                CustomersNext next) {

        public CustomersPage {
            items = List.copyOf(items);
        }
    }

    /** Send back as afterAt and afterId. */
    public record CustomersNext(Instant afterAt, UUID afterId) {
    }

    /**
     * One visit: when it started, the services as booked, and the barber.
     * @param barber the barber's name (null if unknown)
     */
    public record VisitView(UUID id, Instant at, List<String> services, String barber) {

        public VisitView {
            services = List.copyOf(services);
        }
    }

    /**
     * A page of one customer's visits, newest first (30 a page). customer: on the first page only (null after).
     */
    public record CustomerVisitsPage(CustomerView customer, List<VisitView> items, VisitsNext next) {

        public CustomerVisitsPage {
            items = List.copyOf(items);
        }
    }

    /** Send back as afterAt and afterId. */
    public record VisitsNext(Instant afterAt, UUID afterId) {
    }
}
