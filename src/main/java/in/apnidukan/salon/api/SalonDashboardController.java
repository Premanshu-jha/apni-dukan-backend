package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonDashboardResponses.DashboardStatus;
import in.apnidukan.salon.api.SalonDashboardResponses.DashboardView;
import in.apnidukan.salon.api.SalonDashboardResponses.FreeDays;
import in.apnidukan.salon.api.SalonDashboardResponses.IncomeYearView;
import in.apnidukan.salon.api.SalonDashboardResponses.NewCustomers;
import in.apnidukan.salon.domain.AppointmentCursor;
import in.apnidukan.salon.service.SalonDashboard;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

/**
 * The salon owner's Dashboard for the partner app (403 NOT_ALLOWED for helpers and barbers; status says enabled
 * false for them). See SalonDashboard.
 */
@RestController
public class SalonDashboardController {

    private final SalonDashboard dashboard;
    private final CurrentUserProvider currentUser;

    public SalonDashboardController(SalonDashboard dashboard, CurrentUserProvider currentUser) {
        this.dashboard = dashboard;
        this.currentUser = currentUser;
    }

    /** Whether the app shows the Dashboard tab (true only for the owner, while the setting is on), and the plan. */
    @GetMapping("/api/v1/salon/dashboard/status")
    public DashboardStatus status() {
        return dashboard.status(currentUser.get().userId());
    }

    /**
     * The Dashboard. week: the Monday of the week on Visits (YYYY-MM-DD, 0 to 12 weeks back, not before the week of
     * approval; default this week). month: the month of Best services and Each barber (YYYY-MM, 0 to 5 months back;
     * default this month). Else 400 VALIDATION_FAILED. 429 TOO_MANY_REQUESTS past 60 a minute; 503 SERVICE_BUSY
     * with Retry-After when the server is busy.
     */
    @GetMapping("/api/v1/salon/dashboard")
    public DashboardView dashboard(@RequestParam(required = false) String week,
                                   @RequestParam(required = false) String month) {
        return dashboard.dashboard(currentUser.get().userId(), week, month);
    }

    /**
     * A year's recorded income, month by month (Pro). year: this year (the default) or up to 5 back, not before the
     * year of approval; else 400 VALIDATION_FAILED. 403 NOT_ALLOWED for anyone but the owner; 409 PLAN_FEATURE without
     * Pro; 429 and 503 as the Dashboard.
     */
    @GetMapping("/api/v1/salon/dashboard/income-year")
    public IncomeYearView incomeYear(@RequestParam(required = false) Integer year) {
        return dashboard.incomeYear(currentUser.get().userId(), year);
    }

    /**
     * New on Clozest: who booked the salon in the app for the first time, and came. month: this month (the default) or the
     * one before. 30 a page, the latest first; while {@code more}, the next with the last one's at and id as afterStart
     * and afterId. 403 NOT_ALLOWED for anyone but the owner; every plan; 400, 429 and 503 as the Dashboard.
     */
    @GetMapping("/api/v1/salon/dashboard/new-customers")
    public NewCustomers newCustomers(@RequestParam(required = false) String month,
                                     @RequestParam(required = false) Instant afterStart,
                                     @RequestParam(required = false) UUID afterId) {
        return dashboard.newCustomers(currentUser.get().userId(), month, AppointmentCursor.of(afterStart, afterId));
    }

    /** "Share free times": today, tomorrow and the next emptiest time, whether each has one free, and its link. */
    @GetMapping("/api/v1/salon/dashboard/free-days")
    public FreeDays freeDays() {
        return dashboard.freeDays(currentUser.get().userId());
    }
}
