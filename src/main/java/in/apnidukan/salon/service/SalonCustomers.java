package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomerCounts;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomerView;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomerVisitsPage;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomersNext;
import in.apnidukan.salon.api.SalonCustomerResponses.CustomersPage;
import in.apnidukan.salon.api.SalonCustomerResponses.VisitView;
import in.apnidukan.salon.api.SalonCustomerResponses.VisitsNext;
import in.apnidukan.salon.domain.CustomerFilter;
import in.apnidukan.salon.repo.CustomerStore;
import in.apnidukan.salon.repo.CustomerStore.Customer;
import in.apnidukan.salon.repo.CustomerStore.Key;
import in.apnidukan.salon.service.SalonAccess.Caller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * Customers (the owner and helpers; a barber gets 403 NOT_ALLOWED, as for Bookings → History and Ratings): who came
 * to the salon and when, from its completed visits (CustomerStore says who counts as one customer), with the chips'
 * rules in CustomerFilter.
 *
 * <p>Phone numbers: a walk-in's number, typed at the counter by the salon, is shown to the owner and helpers; an online
 * customer's number to the owner only (Premanshu's decision, 17 Dec 2026: customers' numbers go to the salons they
 * book, no switch; the security review kept them from helpers). Barbers see no Customers at all.
 *
 * <p>Load: each call is one or two statements on the read copy (see CustomerStore for the measured times), and at most
 * {@code app.salon.customer-reads-per-minute} calls a minute per person (search as you type is debounced by the app).
 * Each server runs at most {@code app.salon.customer-lists-at-once} (2) lists at the same moment (a bulkhead): a list
 * of a very big salon takes up to a second, and a burst of them must never take every database connection that
 * bookings need. One more is refused at once with 503 SERVICE_BUSY and Retry-After, which the apps wait out and try
 * again (never a sign-out).
 */
@Service
public class SalonCustomers {

    private static final Logger log = LoggerFactory.getLogger(SalonCustomers.class);

    /** Customers per page, and visits per page. */
    static final int PAGE = 30;
    /** The longest search, as the longest name (users.name, appointments.guest_name). */
    static final int MAX_SEARCH = 60;

    private final SalonAccess access;
    private final CustomerStore customers;
    /** The salon's plan: on Grow and Pro the Due chip uses the customers' own usual gap (CustomerStore.DUE_ON). */
    private final SalonFeatures features;
    private final RateLimiter limits;
    private final Clock clock;
    private final int readsPerMinute;
    /** Lists running on this server now (the bulkhead). */
    private final Semaphore lists;

    public SalonCustomers(SalonAccess access, CustomerStore customers, SalonFeatures features, RateLimiter limits,
                          Clock clock,
                          @Value("${app.salon.customer-reads-per-minute:60}") int readsPerMinute,
                          @Value("${app.salon.customer-lists-at-once:2}") int listsAtOnce) {
        this.access = access;
        this.customers = customers;
        this.features = features;
        this.limits = limits;
        this.clock = clock;
        this.readsPerMinute = readsPerMinute;
        // At least one (0 would refuse every list); never thrown from here (SpotBugs CT_CONSTRUCTOR_THROW)
        this.lists = new Semaphore(Math.max(1, listsAtOnce));
    }

    /**
     * A page of the salon's customers, latest visit first, with the counts per chip.
     *
     * @param q part of a name (any case; blank = everyone; at most 60 characters, else 400 VALIDATION_FAILED)
     */
    public CustomersPage page(UUID userId, String q, CustomerFilter filter, Instant afterAt, UUID afterId) {
        requireBoth(afterAt, afterId);
        String search = q == null || q.isBlank() ? null : q.strip();
        if (search != null && search.length() > MAX_SEARCH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("q", "at most " + MAX_SEARCH + " characters"));
        }
        Caller c = access.ownerOrHelper(userId);
        requireReadsLeft(userId);
        CustomerFilter f = filter == null ? CustomerFilter.ALL : filter;
        boolean ownGap = f == CustomerFilter.DUE && features.grow(c.shopId());   // read before taking a place
        if (!lists.tryAcquire()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(2);
        }
        CustomerStore.Page page;
        try {
            page = customers.page(c.shopId(), clock.instant(), search, f, afterAt, afterId, PAGE + 1, ownGap);
        } finally {
            lists.release();
        }
        boolean more = page.items().size() > PAGE;
        List<Customer> shown = more ? page.items().subList(0, PAGE) : page.items();
        Customer last = shown.isEmpty() ? null : shown.get(shown.size() - 1);
        CustomerStore.Counts n = page.counts();
        return new CustomersPage(new CustomerCounts(n.all(), n.regular(), n.fresh(), n.away(), n.due()),
                n.unnamedWalkInVisits(),
                shown.stream().map(x -> view(x, c)).toList(),
                more && last != null ? new CustomersNext(last.lastVisitAt(), last.id()) : null);
    }

    /**
     * A page of one customer's visits, newest first; the first page also has the customer. 404 CUSTOMER_NOT_FOUND
     * when the id isn't a customer of this salon, or none of their visits is left.
     */
    public CustomerVisitsPage visits(UUID userId, UUID id, Instant afterAt, UUID afterId) {
        requireBoth(afterAt, afterId);
        Caller c = access.ownerOrHelper(userId);
        requireReadsLeft(userId);
        Key key = customers.key(c.shopId(), id).orElseThrow(SalonCustomers::notFound);
        CustomerView customer = null;
        if (afterAt == null) {
            customer = customers.one(c.shopId(), key, clock.instant()).map(x -> view(x, c))
                    .orElseThrow(SalonCustomers::notFound);
        }
        List<CustomerStore.Visit> rows = customers.visits(c.shopId(), key, afterAt, afterId, PAGE + 1);
        boolean more = rows.size() > PAGE;
        List<CustomerStore.Visit> shown = more ? rows.subList(0, PAGE) : rows;
        CustomerStore.Visit last = shown.isEmpty() ? null : shown.get(shown.size() - 1);
        return new CustomerVisitsPage(customer,
                shown.stream().map(v -> new VisitView(v.id(), v.at(), v.services(), v.barber())).toList(),
                more && last != null ? new VisitsNext(last.at(), last.id()) : null);
    }

    /** As {@code caller} sees it: an online customer's number only for the owner (see the class's notes). */
    private static CustomerView view(Customer c, Caller caller) {
        String phone = c.walkIn() ? c.walkInPhone() : (caller.isOwner() ? c.userPhone() : null);
        return new CustomerView(c.id(), c.walkIn() ? "WALK_IN" : "ONLINE", c.name(), phone, c.visits(),
                c.firstVisitAt(), c.lastVisitAt(), c.usual(), c.regular(), c.fresh(), c.away());
    }

    private static void requireBoth(Instant afterAt, UUID afterId) {
        if ((afterAt == null) != (afterId == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("afterId", "send afterAt and afterId together"));
        }
    }

    /** 429 TOO_MANY_REQUESTS past the per-minute reads (Redis down: let through, as the salon list does). */
    private void requireReadsLeft(UUID userId) {
        String key = "salon-customers:" + userId;
        try {
            if (!limits.tryHit(key, readsPerMinute, Duration.ofMinutes(1))) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                        "Too many customer pages at once. Wait a few seconds and try again.")
                        .retryAfter(limits.secondsLeft(key));
            }
        } catch (DataAccessException redisDown) {
            log.warn("Redis didn't answer the customer-read count ({}); letting it through",
                    redisDown.getClass().getSimpleName());
        }
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "No visits to show for this customer.");
    }
}
