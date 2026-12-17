package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonDashboardResponses.DashboardStatus;
import in.apnidukan.salon.api.SalonDashboardResponses.DashboardView;
import in.apnidukan.salon.service.SalonDashboard;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The salon owner's Dashboard for the partner app (403 NOT_ALLOWED for helpers and barbers). Off until the plans
 * launch (app.dashboard.enabled): then 404 DASHBOARD_OFF, and status says enabled false. See SalonDashboard.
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
}
