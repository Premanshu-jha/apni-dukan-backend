package in.apnidukan.helpdesk.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.helpdesk.service.CallbackService;
import in.apnidukan.helpdesk.service.TicketService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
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

    private final in.apnidukan.helpdesk.service.TicketShopPlan shopPlan;

    public CallbackController(CallbackService callbacks, CurrentUserProvider currentUser,
                              in.apnidukan.helpdesk.service.TicketShopPlan shopPlan) {
        this.shopPlan = shopPlan;
        this.callbacks = callbacks;
        this.currentUser = currentUser;
    }

    /** 201; 403 OWNER_ONLY, 409 PLAN_FEATURE, 409 CALLBACK_WAITING (details: the waiting one). */
    @PostMapping("/api/v1/help/callback")
    @ResponseStatus(HttpStatus.CREATED)
    public CallbackService.Callback ask(@RequestBody(required = false) Ask body) {
        return callbacks.ask(currentUser.get().userId());
    }

    /** The waiting call-back, or JSON null (application/json) when none. */
    @GetMapping("/api/v1/help/callback")
    public ResponseEntity<?> waiting() {
        return callbacks.waiting(currentUser.get().userId()).<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(JSON_NULL));
    }

    /** The JSON for "none": the word null, as GET /salon/leave-requests/mine answers it. */
    private static final String JSON_NULL = "null";

    /**
     * The admin "Call-backs waiting" view: waiting call-backs, oldest due first, at most 200, with the salon and the
     * number to call. Support people (their own) and super admins (all); 404 for anyone else.
     */
    @GetMapping("/api/v1/admin/tickets/callbacks")
    public List<CallbackService.Waiting> waitingList(
            @org.springframework.web.bind.annotation.RequestParam(required = false) java.time.Instant afterDue,
            @org.springframework.web.bind.annotation.RequestParam(required = false) UUID afterId) {
        return callbacks.waitingList(currentUser.get().userId(), afterDue, afterId);
    }

    /**
     * Deepak's 1: the plan and payments of the salon behind the ticket (TicketShopPlan): support on the tickets they
     * hold, super admins on any. 404 otherwise; 404 SALON_NOT_FOUND when the person works in no salon.
     */
    @GetMapping("/api/v1/admin/tickets/{id}/shop-plan")
    public in.apnidukan.helpdesk.service.TicketShopPlan.ShopPlan shopPlan(@PathVariable UUID id) {
        return shopPlan.of(currentUser.get().userId(), id);
    }

    /** Deepak's 6: rang, nobody answered: counted, still waiting. The ticket; 404; 409 WRONG_STATUS. */
    @PostMapping("/api/v1/admin/tickets/{id}/no-answer")
    public TicketService.Detail noAnswer(@PathVariable UUID id) {
        return callbacks.noAnswer(currentUser.get().userId(), id);
    }

    /** Support called them back: the ticket. 404 for a ticket the person can't open; 409 WRONG_STATUS. */
    @PostMapping("/api/v1/admin/tickets/{id}/called")
    public TicketService.Detail called(@PathVariable UUID id) {
        return callbacks.called(currentUser.get().userId(), id);
    }
}
