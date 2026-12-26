package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.salon.api.SalonListResponses.SalonListPage;
import in.apnidukan.salon.domain.MatchedBy;
import in.apnidukan.salon.service.BookingService;
import in.apnidukan.salon.service.CitySalons;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Set;

/** The customer app's home: every salon of the city, nearest first. Sign-in needed. GET /salons stays for older apps. */
@RestController
@RequestMapping("/api/v1/salons/list")
public class SalonListController {

    private final CitySalons salons;
    private final CurrentUserProvider currentUser;

    public SalonListController(CitySalons salons, CurrentUserProvider currentUser) {
        this.salons = salons;
        this.currentUser = currentUser;
    }

    /**
     * 30 at a time; for the next page the same request with {@code cursor}, the page's {@code next}. {@code stayInGroup}: the customer tapped the tab {@code group} during this search, so it is
     * obeyed: only what is found in it, never another tab. 400 VALIDATION_FAILED on
     * "lat", "q" (2 to 60 characters) or "cursor"; 429 TOO_MANY_REQUESTS past 60 pages a minute or 100 a day (and 30 new
     * searches a minute); 503 SERVICE_BUSY; each with Retry-After.
     */
    @GetMapping
    public SalonListPage list(@RequestParam BigDecimal lat, @RequestParam BigDecimal lng,
                              @RequestParam(required = false) String q, @RequestParam(required = false) MatchedBy qKind,
                              @RequestParam(required = false) PriceGroup group,
                              @RequestParam(required = false) Set<SalonCategory> category,
                              @RequestParam(defaultValue = "false") boolean womenStaff,
                              @RequestParam(defaultValue = "false") boolean stayInGroup,
                              @RequestParam(required = false) String cursor) {
        return salons.page(currentUser.get().userId(), new CitySalons.Wanted(lat, lng, q, qKind, group,
                category == null ? Set.of() : category, womenStaff, stayInGroup, cursor));
    }

    /** How many there are for the same request, to 100: {"count": 12, "more": false}. Counts as a salon read (60 a minute). */
    @GetMapping("/count")
    public BookingService.SalonCount count(@RequestParam BigDecimal lat, @RequestParam BigDecimal lng,
                                           @RequestParam(required = false) String q,
                                           @RequestParam(required = false) MatchedBy qKind,
                                           @RequestParam(required = false) PriceGroup group,
                                           @RequestParam(required = false) Set<SalonCategory> category,
                                           @RequestParam(defaultValue = "false") boolean womenStaff,
                                           @RequestParam(defaultValue = "false") boolean stayInGroup) {
        return salons.count(currentUser.get().userId(), new CitySalons.Wanted(lat, lng, q, qKind, group,
                category == null ? Set.of() : category, womenStaff, stayInGroup, null));
    }
}
