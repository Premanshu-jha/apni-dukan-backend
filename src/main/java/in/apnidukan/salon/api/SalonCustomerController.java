package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomerVisitsPage;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomersPage;
import in.apnidukan.salon.domain.CustomerFilter;
import in.apnidukan.salon.service.SalonCustomers;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * The salon's customers for the partner app (owner and helpers; 403 NOT_ALLOWED for a barber, as for History and
 * Ratings): who came, when they last came, and each one's visits. See SalonCustomers.
 */
@RestController
public class SalonCustomerController {

    private final SalonCustomers customers;
    private final CurrentUserProvider currentUser;

    public SalonCustomerController(SalonCustomers customers, CurrentUserProvider currentUser) {
        this.customers = customers;
        this.currentUser = currentUser;
    }

    /**
     * The salon's customers, latest visit first, 30 a page, with the counts per chip. q: part of a name; filter: ALL
     * (default), REGULAR, NEW or AWAY. The next page: afterAt and afterId from `next` (both or neither). 429
     * TOO_MANY_REQUESTS past 60 a minute.
     */
    @GetMapping("/api/v1/salon/customers")
    public CustomersPage customers(@RequestParam(required = false) String q,
                                   @RequestParam(required = false) CustomerFilter filter,
                                   @RequestParam(required = false) Instant afterAt,
                                   @RequestParam(required = false) UUID afterId) {
        return customers.page(currentUser.get().userId(), q, filter, afterAt, afterId);
    }

    /**
     * One customer's visits, newest first, 30 a page; the first page also has the customer. id: the customer's id
     * from the list. 404 CUSTOMER_NOT_FOUND when it isn't a customer of this salon, or no visit of theirs is left.
     */
    @GetMapping("/api/v1/salon/customers/{id}/visits")
    public CustomerVisitsPage visits(@PathVariable UUID id,
                                     @RequestParam(required = false) Instant afterAt,
                                     @RequestParam(required = false) UUID afterId) {
        return customers.visits(currentUser.get().userId(), id, afterAt, afterId);
    }
}
