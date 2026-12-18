package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.SalonSummaries;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The morning and evening day summaries ("Today: 6 bookings…", "Tomorrow: 4 bookings…"): whether this person gets
 * each. For the owner, helpers and barbers of a salon; the owner of a Pro salon also has the Monday summary.
 */
@RestController
@RequestMapping("/api/v1/salon/summaries")
public class SalonSummaryController {

    /** Every field optional: one left out stays as it is. weekly: the Monday summary (a Pro salon's owner). */
    public record Change(Boolean morning, Boolean evening, Boolean weekly) {
    }

    /** weekly: the Monday summary, for a Pro salon's owner; null for anyone else. */
    public record View(boolean morning, boolean evening, Boolean weekly) {
        static View of(SalonSummaries.Choices s) {
            return new View(s.morning(), s.evening(), s.weekly());
        }
    }

    private final SalonSummaries summaries;
    private final CurrentUserProvider currentUser;

    public SalonSummaryController(SalonSummaries summaries, CurrentUserProvider currentUser) {
        this.summaries = summaries;
        this.currentUser = currentUser;
    }

    @GetMapping
    public View get() {
        return View.of(summaries.get(currentUser.get().userId()));
    }

    @PutMapping
    public View set(@Valid @RequestBody Change in) {
        return View.of(summaries.set(currentUser.get().userId(), in.morning(), in.evening(), in.weekly()));
    }
}
