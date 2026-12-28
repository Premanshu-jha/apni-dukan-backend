package in.apnidukan.shops.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.shops.service.FreeDays;
import in.apnidukan.shops.service.SubscriptionAdmin;
import in.apnidukan.shops.service.SubscriptionService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Super admins' payment tools (SubscriptionAdmin): stop a salon's AutoPay, check its payment again with Razorpay, and
 * the refunds that don't go through. Other admins: 403 SUPER_ADMIN_ONLY; anyone else: 404.
 */
@RestController
public class SubscriptionAdminController {

    /** Why AutoPay is stopped (3 to 300 characters; on the salon's timeline). */
    public record StopAutoPay(String reason) {
    }

    /** How a failing refund was paid back by hand (3 to 200 characters). */
    public record Settled(String note) {
    }

    private final SubscriptionAdmin admin;
    private final FreeDays freeDays;
    private final CurrentUserProvider currentUser;

    public SubscriptionAdminController(SubscriptionAdmin admin, FreeDays freeDays, CurrentUserProvider currentUser) {
        this.freeDays = freeDays;
        this.admin = admin;
        this.currentUser = currentUser;
    }

    /** 200 the subscription after; 400 VALIDATION_FAILED (reason); 409 SUBSCRIPTION_NOT_STARTED, NO_AUTOPAY. */
    @PostMapping("/api/v1/admin/shops/{id}/subscription/stop-autopay")
    public SubscriptionService.View stopAutoPay(@PathVariable UUID id, @RequestBody StopAutoPay body) {
        return admin.stopAutoPay(me(), id, body.reason());
    }

    /** 200 {paidInvoices, applied: [{paymentId, periodEnd, result}], subscription, notAtRazorpay}; 409 NO_AUTOPAY; 503. */
    @PostMapping("/api/v1/admin/shops/{id}/subscription/check-payment")
    public SubscriptionService.PaymentCheck checkPayment(@PathVariable UUID id) {
        return admin.checkPayment(me(), id);
    }

    /**
     * @param overrideReason needed when Clozest brought the salon new customers
     * @param notAtRazorpay  the subscriptions of a 409 NOT_AT_RAZORPAY, once somebody searched for them in Razorpay's dashboard in vain
     */
    public record GiveFreeDays(String reason, String overrideReason, List<String> notAtRazorpay) {
        public GiveFreeDays {
            notAtRazorpay = notAtRazorpay == null ? List.of() : notAtRazorpay.stream().filter(java.util.Objects::nonNull).toList();
        }
    }

    /** Whether the salon may get 30 more free days, and what Clozest brought it so far. 409 SUBSCRIPTION_NOT_STARTED. */
    @GetMapping("/api/v1/admin/shops/{id}/subscription/free-days")
    public FreeDays.View freeDays(@PathVariable UUID id) {
        return freeDays.look(me(), id);
    }

    /** Once a salon; see FreeDays.give for what is refused. */
    @PostMapping("/api/v1/admin/shops/{id}/subscription/free-days")
    public FreeDays.View giveFreeDays(@PathVariable UUID id, @RequestBody GiveFreeDays body) {
        return freeDays.give(me(), id, body.reason(), body.overrideReason(), body.notAtRazorpay());
    }

    @GetMapping("/api/v1/admin/subscriptions/refunds/failing")
    public List<SubscriptionAdmin.FailingRefund> failingRefunds() {
        return admin.failingRefunds(me());
    }

    /** How a By hand item was finished (3 to 200 characters; on the salon's timeline). */
    public record Done(String note) {
    }

    /**
     * Deepak's 1: the payment items only a person can finish, oldest first: [{kind, refId, shopId, shopName, status,
     * since, detail, todo, actions}] (SubscriptionAdmin.ByHandItem).
     */
    @GetMapping("/api/v1/admin/subscriptions/by-hand")
    public List<SubscriptionAdmin.ByHandItem> byHand() {
        return admin.byHand(me());
    }

    /** 204: marked done; 400 VALIDATION_FAILED (note); 404 NOT_WAITING. */
    @PostMapping("/api/v1/admin/subscriptions/by-hand/{kind}/{refId}/done")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void byHandDone(@PathVariable String kind, @PathVariable String refId, @RequestBody Done body) {
        admin.byHandDone(me(), kind, refId, body.note());
    }

    /** 204: a Play report sent again; 404 NOT_WAITING; 409 NOT_RESENDABLE, PIN_HAS_NO_STATE. */
    @PostMapping("/api/v1/admin/subscriptions/by-hand/{kind}/{refId}/resend")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void byHandResend(@PathVariable String kind, @PathVariable String refId) {
        admin.byHandResend(me(), kind, refId);
    }

    /** The menu's alert: {failingRefunds, cancelsStuck, byHand}. */
    @GetMapping("/api/v1/admin/subscriptions/waiting")
    public SubscriptionAdmin.Waiting waiting() {
        return admin.waiting(me());
    }

    /** 204; 400 VALIDATION_FAILED (note); 409 NOT_FAILING. */
    @PostMapping("/api/v1/admin/subscriptions/refunds/{paymentId}/settled")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void settled(@PathVariable String paymentId, @RequestBody Settled body) {
        admin.settled(me(), paymentId, body.note());
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
