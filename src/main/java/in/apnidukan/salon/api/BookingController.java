package in.apnidukan.salon.api;

import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.api.BookingRequests.RateVisit;
import in.apnidukan.salon.api.BookingRequests.SalonPreferences;
import in.apnidukan.salon.api.BookingResponses.OfferMessagesView;
import in.apnidukan.salon.api.BookingResponses.SalonPreferencesView;
import in.apnidukan.salon.api.SalonOfferRequests.OfferMessages;
import in.apnidukan.salon.api.BookingRequests.Book;
import in.apnidukan.salon.api.BookingRequests.EarlierAlert;
import in.apnidukan.salon.api.BookingRequests.Reschedule;
import in.apnidukan.salon.api.BookingResponses.BarberChoice;
import in.apnidukan.salon.api.BookingResponses.BookingView;
import in.apnidukan.salon.api.BookingResponses.CancelResult;
import in.apnidukan.salon.api.BookingResponses.SalonDetails;
import in.apnidukan.salon.api.BookingResponses.SalonService;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.BookingResponses.Slots;
import in.apnidukan.salon.domain.AppointmentCursor;
import in.apnidukan.salon.service.BookingService;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The customer app: find a salon, see free times, book, and manage my bookings. Sign-in needed. */
@RestController
public class BookingController {

    private final BookingService bookings;
    private final CurrentUserProvider currentUser;

    public BookingController(BookingService bookings, CurrentUserProvider currentUser) {
        this.bookings = bookings;
        this.currentUser = currentUser;
    }

    /**
     * Approved salons within 2 km of the point, nearest first, 30 at a time. For the next page send the last
     * salon's `distanceMetres` and `id` as `afterDistance` and `afterId` (both, or neither); a page shorter than 30
     * is the last one. With `q`, only the salons whose name or one of whose services matches it ("facial",
     * "raju"): 2 to 60 characters once trimmed (else 400 VALIDATION_FAILED on "q"), blank for all; send the same q
     * with the next page's cursor. A request with q counts towards the person's searches (429 TOO_MANY_REQUESTS
     * with Retry-After past 30 a minute); without q it never does. A salon whose own name matches is found in the
     * whole city, not only within 2 km; by a service, only within 2 km. With `category` (one or more), only salons
     * of those kinds; with `level` (one or more), only of those levels.
     */
    @GetMapping("/api/v1/salons")
    public List<SalonSummary> salons(@RequestParam BigDecimal lat, @RequestParam BigDecimal lng,
                                     @RequestParam(required = false) Double afterDistance,
                                     @RequestParam(required = false) UUID afterId,
                                     @RequestParam(required = false) String q,
                                     @RequestParam(required = false) Set<SalonCategory> category,
                                     @RequestParam(required = false) Set<SalonLevel> level) {
        if ((afterDistance == null) != (afterId == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("afterId", "send afterDistance and afterId together"));
        }
        if (afterDistance != null && !(afterDistance >= 0 && afterDistance <= 1_000_000)) {   // also NaN, Infinity
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("afterDistance", "must be a distance in metres from the last salon of the page before"));
        }
        ShopDirectory.Cursor after = afterId == null ? null : new ShopDirectory.Cursor(afterDistance, afterId);
        return bookings.salonsNear(me(), lat, lng, after, q, category == null ? Set.of() : category,
                level == null ? Set.of() : level);
    }

    /** How many salons the list above gives for the same point, words and filters: {"count": 12, "more": false}. */
    @GetMapping("/api/v1/salons/count")
    public BookingService.SalonCount count(@RequestParam BigDecimal lat, @RequestParam BigDecimal lng,
                                           @RequestParam(required = false) String q,
                                           @RequestParam(required = false) Set<SalonCategory> category,
                                           @RequestParam(required = false) Set<SalonLevel> level) {
        return bookings.salonCount(me(), lat, lng, q, category == null ? Set.of() : category,
                level == null ? Set.of() : level);
    }

    /** The city a salon's name is searched in from this point: {"name": "Hyderabad"}; null when none is known. */
    @GetMapping("/api/v1/salons/city")
    public SearchCity city(@RequestParam BigDecimal lat, @RequestParam BigDecimal lng) {
        return new SearchCity(bookings.cityAround(lat, lng).orElse(null));
    }

    /** See {@link #city}. */
    public record SearchCity(String name) {
    }

    /** A salon's page. Counts towards the person's salon reads (429 TOO_MANY_REQUESTS past 60 a minute). */
    @GetMapping("/api/v1/salons/{id}")
    public SalonDetails salon(@PathVariable UUID id) {
        return bookings.salon(me(), id);
    }

    /** The salon a link code (clozest.in/?from=87v5vig) or a shop number (?from=1001) names: {"id": "…"}. 400 VALIDATION_FAILED, 404 SALON_NOT_FOUND. */
    @GetMapping("/api/v1/salons/by-code/{code}")
    public SalonByCode salonByCode(@PathVariable String code) {
        return new SalonByCode(bookings.salonIdByCode(me(), code));
    }

    /** The salon's id, to open its page. */
    public record SalonByCode(UUID id) {
    }

    @GetMapping("/api/v1/salons/{id}/services")
    public List<SalonService> services(@PathVariable UUID id) {
        return bookings.salonServices(me(), id);
    }

    /**
     * The barbers to choose from for these services (all of them), with their photos and what each is best at. 409
     * NO_BARBER_FOR_SERVICES; 429 TOO_MANY_REQUESTS (a salon read).
     */
    @GetMapping("/api/v1/salons/{id}/barbers")
    public BarberChoice barbers(@PathVariable UUID id, @RequestParam List<UUID> services,
                                @RequestParam(required = false) LocalDate date) {
        return bookings.barbers(me(), id, services, date);
    }

    /**
     * Free start times for these services on this India date; with {@code staffId}, only that barber's (409
     * BARBER_NOT_AVAILABLE when he can't be booked for them). {@code anyone}: as in Reschedule, for the booking {@code moving}.
     */
    @GetMapping("/api/v1/salons/{id}/availability")
    public Slots availability(@PathVariable UUID id, @RequestParam List<UUID> services,
                              @RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate date,
                              @RequestParam(required = false) UUID moving,
                              @RequestParam(required = false) UUID staffId,
                              @RequestParam(defaultValue = "false") boolean anyone) {
        return bookings.availability(me(), id, services, date, moving, staffId, anyone);
    }

    /** Book (Idempotency-Key header required). 201. */
    @PostMapping("/api/v1/bookings")
    @ResponseStatus(HttpStatus.CREATED)
    public BookingView book(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                            @Valid @RequestBody Book body) {
        return bookings.book(me(), key, body);
    }

    /**
     * My bookings: when=upcoming (default, all of them) or past (30 a page, latest first; the next page with the last
     * one's startsAt and id as afterStart and afterId, both or neither; fewer than 30 is the last page).
     */
    @GetMapping("/api/v1/me/bookings")
    public List<BookingView> mine(@RequestParam(defaultValue = "upcoming") String when,
                                  @RequestParam(required = false) Instant afterStart,
                                  @RequestParam(required = false) UUID afterId) {
        return bookings.myBookings(me(), !"past".equalsIgnoreCase(when), AppointmentCursor.of(afterStart, afterId));
    }

    @GetMapping("/api/v1/bookings/{id}")
    public BookingView booking(@PathVariable UUID id) {
        return bookings.booking(me(), id);
    }

    /** Cancel; countedAsLate says if it was less than 1 hour before (a strike). */
    @PostMapping("/api/v1/bookings/{id}/cancel")
    public CancelResult cancel(@PathVariable UUID id) {
        return bookings.cancel(me(), id);
    }

    /**
     * "Keep it" after the salon gave the booking to another barber than the one asked for: {@code barberId} is the one
     * shown. 409 BARBER_CHANGED when it is with yet another one by now.
     */
    @PostMapping("/api/v1/bookings/{id}/keep-barber")
    public BookingView keepBarber(@PathVariable UUID id, @Valid @RequestBody KeepBarber body) {
        return bookings.keepBarber(me(), id, body.barberId(), body.person());
    }

    /** @param barberId the barber they were shown @param person optional: the number beside that name; another one now is 409 PERSON_CHANGED */
    public record KeepBarber(@jakarta.validation.constraints.NotNull UUID barberId, Integer person) {
    }

    /** "I can't find the salon", from 30 minutes before until the kept time ends. 409 WRONG_STATUS (details.reason). */
    @PostMapping("/api/v1/bookings/{id}/cant-find")
    public BookingView cantFind(@PathVariable UUID id) {
        return bookings.sendCantFind(me(), id);
    }

    /** Move to another free start. */
    @PostMapping("/api/v1/bookings/{id}/reschedule")
    public BookingView reschedule(@PathVariable UUID id, @Valid @RequestBody Reschedule body) {
        return bookings.reschedule(me(), id, body.startAt(), body.staffId(), body.expectedPricePaise(), Boolean.TRUE.equals(body.anyone()),
                Boolean.TRUE.equals(body.byName()), body.person());
    }

    /**
     * "Tell me if an earlier slot opens" on or off. On needs a booking that can still be moved (409 WRONG_STATUS,
     * TOO_LATE_TO_MOVE); off works any time. Returns the booking.
     */
    @PutMapping("/api/v1/bookings/{id}/earlier-alert")
    public BookingView earlierAlert(@PathVariable UUID id, @Valid @RequestBody EarlierAlert body) {
        return bookings.earlierAlert(me(), id, body.on());
    }

    /**
     * Rate my completed visit, or change my rating: {stars 1-5, tags?, comment?}. Until rateUntil on the booking (14
     * days after the visit): then 409 RATING_CLOSED. 409 NOT_RATEABLE if the visit isn't completed. Returns the
     * booking with its rating.
     */
    @PostMapping("/api/v1/bookings/{id}/rating")
    public BookingView rate(@PathVariable UUID id, @Valid @RequestBody RateVisit body) {
        return bookings.rate(me(), id, body);
    }

    /**
     * My salon preferences: {comeBackReminders, salonOffers} ("Time for your next haircut?", and offer messages from
     * salons I visited; each on unless switched off).
     */
    @GetMapping("/api/v1/me/salon-preferences")
    public SalonPreferencesView preferences() {
        return bookings.preferences(me());
    }

    @PutMapping("/api/v1/me/salon-preferences")
    public SalonPreferencesView setPreferences(@Valid @RequestBody SalonPreferences body) {
        return bookings.setPreferences(me(), body.comeBackReminders(), body.salonOffers());
    }

    /**
     * Stops ({on: false}) or allows again one salon's offer messages for me; its offers still show on its card and
     * page. 404 SALON_NOT_FOUND if it isn't live.
     */
    @PutMapping("/api/v1/salons/{id}/offer-messages")
    public OfferMessagesView offerMessages(@PathVariable UUID id, @Valid @RequestBody OfferMessages body) {
        return bookings.setOfferMessages(me(), id, body.on());
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
