package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.UnreachedBookingViews.Called;
import in.apnidukan.salon.api.UnreachedBookingViews.CustomerNumber;
import in.apnidukan.salon.api.UnreachedBookingViews.UnreachedBookings;
import in.apnidukan.salon.service.BookingAlerts;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** The admin website's first page: bookings that reached no phone of the salon (support people and super admins; 403 SUPPORT_ONLY). */
@RestController
@RequestMapping("/api/v1/admin/unreached-bookings")
public class AdminUnreachedBookingController {

    private final BookingAlerts alerts;
    private final CurrentUserProvider currentUser;

    public AdminUnreachedBookingController(BookingAlerts alerts, CurrentUserProvider currentUser) {
        this.alerts = alerts;
        this.currentUser = currentUser;
    }

    @GetMapping
    public UnreachedBookings list() {
        return alerts.list(currentUser.get().userId());
    }

    /** Nobody at the salon answers: whom to tell. Logged. 409 NOT_WAITING, 409 TOO_EARLY ({@code from}), 429 TOO_MANY_REQUESTS. */
    @PostMapping("/{bookingId}/customer-number")
    public CustomerNumber customerNumber(@PathVariable UUID bookingId) {
        return alerts.customerNumber(currentUser.get().userId(), bookingId);
    }

    @PostMapping("/called")
    public UnreachedBookings called(@Valid @RequestBody Called body) {
        return alerts.called(currentUser.get().userId(), body.bookingIds());
    }
}
