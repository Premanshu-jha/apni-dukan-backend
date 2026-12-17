package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.BarbersWeek;
import in.apnidukan.salon.service.LeaveRequests;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Barbers' week and leave requests (Grow and Pro; docs/grow-pro/api.md §3). See BarbersWeek and LeaveRequests.
 */
@RestController
public class BarbersWeekController {

    /** The days asked for, first and last (whole days, India time). */
    public record AskLeave(LocalDate from, LocalDate to) {
    }

    private static final String JSON_NULL = "null";

    private final BarbersWeek week;
    private final LeaveRequests requests;
    private final CurrentUserProvider currentUser;

    public BarbersWeekController(BarbersWeek week, LeaveRequests requests, CurrentUserProvider currentUser) {
        this.week = week;
        this.requests = requests;
        this.currentUser = currentUser;
    }

    /** Owner and helpers: the week from this Monday (YYYY-MM-DD; left out: this week). */
    @GetMapping("/api/v1/salon/week")
    public BarbersWeek.WeekView week(@RequestParam(required = false) String monday) {
        return week.week(currentUser.get().userId(), monday);
    }

    /** The barber asks for leave. 201 with the request. */
    @PostMapping("/api/v1/salon/leave-requests")
    @ResponseStatus(HttpStatus.CREATED)
    public LeaveRequests.View ask(@RequestBody AskLeave body) {
        return requests.ask(currentUser.get().userId(), body.from(), body.to());
    }

    /**
     * The barber's latest request, or the JSON {@code null} before his first (a null return would send an empty body,
     * which an app's JSON parsing refuses).
     */
    @GetMapping("/api/v1/salon/leave-requests/mine")
    public ResponseEntity<?> mine() {
        LeaveRequests.View mine = requests.mine(currentUser.get().userId());
        return mine == null ? ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(JSON_NULL)
                : ResponseEntity.ok(mine);
    }

    /** The barber takes his waiting request back. */
    @DeleteMapping("/api/v1/salon/leave-requests/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void takeBack(@PathVariable UUID id) {
        requests.takeBack(currentUser.get().userId(), id);
    }

    /** The owner approves: today's leave for those days. */
    @PostMapping("/api/v1/salon/leave-requests/{id}/approve")
    public LeaveRequests.View approve(@PathVariable UUID id) {
        return requests.approve(currentUser.get().userId(), id);
    }

    /** The owner says no. */
    @PostMapping("/api/v1/salon/leave-requests/{id}/decline")
    public LeaveRequests.View decline(@PathVariable UUID id) {
        return requests.decline(currentUser.get().userId(), id);
    }
}
