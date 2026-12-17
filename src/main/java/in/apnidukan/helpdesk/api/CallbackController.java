package in.apnidukan.helpdesk.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.helpdesk.service.CallbackService;
import in.apnidukan.helpdesk.service.TicketService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Priority support's "Call me back" (Pro, api.md §6): the owner asks from Help (body {}), sees the waiting one, and
 * support marks it called on the admin website. See CallbackService.
 */
@RestController
public class CallbackController {

    /** The body is {}: nothing to send (the number is their sign-in number). */
    public record Ask() {
    }

    private final CallbackService callbacks;
    private final CurrentUserProvider currentUser;

    public CallbackController(CallbackService callbacks, CurrentUserProvider currentUser) {
        this.callbacks = callbacks;
        this.currentUser = currentUser;
    }

    /** 201; 403 OWNER_ONLY, 409 PLAN_FEATURE, 409 CALLBACK_WAITING (details: the waiting one). */
    @PostMapping("/api/v1/help/callback")
    @ResponseStatus(HttpStatus.CREATED)
    public CallbackService.Callback ask(@RequestBody(required = false) Ask body) {
        return callbacks.ask(currentUser.get().userId());
    }

    /** The waiting call-back, or null. */
    @GetMapping("/api/v1/help/callback")
    public CallbackService.Callback waiting() {
        return callbacks.waiting(currentUser.get().userId()).orElse(null);
    }

    /** Support called them back: the ticket. 404 for a ticket the person can't open; 409 WRONG_STATUS. */
    @PostMapping("/api/v1/admin/tickets/{id}/called")
    public TicketService.Detail called(@PathVariable UUID id) {
        return callbacks.called(currentUser.get().userId(), id);
    }
}
