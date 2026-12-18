package in.apnidukan.common.context;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * A salon's plan and payments in a few words, for support on a ticket (Deepak's 1): read only, and nothing support
 * doesn't need (no amounts beyond the plan's price, no payment or subscription ids). Implemented by the shops module,
 * so the helpdesk never reads its tables.
 */
public interface ShopPlanSummaries {

    /**
     * @param plan          the plan in effect now (START, GROW, PRO)
     * @param pricePerMonth that plan's price, in rupees; in the free trial (Pro, nothing charged at Pro's price) the
     *                      price its AutoPay will charge when AutoPay is ON, else 0: the free trial
     * @param state         NONE (not approved yet), TRIAL, PAID, AUTOPAY, GRACE or HIDDEN, as the owner's screen
     * @param trialEndsAt   the free trial's end (null before approval)
     * @param paidUntil     the end of the time paid for (null: never paid)
     * @param autoPay       ON (Razorpay or Google Play charges it each month), STOP_PENDING (a stop asked and not yet
     *                      confirmed by Razorpay or Google) or OFF
     * @param paysWith      RAZORPAY or GOOGLE_PLAY: the method in use (ON), or the one whose stop waits (STOP_PENDING);
     *                      null when OFF
     * @param autoPayMethod how that AutoPay is paid, which decides how the owner stops it: CARD, UPI, NETBANKING,
     *                      GOOGLE_PLAY, or null (not known, or no AutoPay), from what is stored (no provider call)
     * @param planChangeWaiting a plan change waiting to start, or null
     * @param lastPayment   the latest charge's date and what became of it, or null when none
     * @param autoPayFailed the salon's AutoPay couldn't take a payment, as the owner's own screen says it (the salon
     *                      view's autoPayFailed: Razorpay retrying a failed charge or gave up, a charge more than a day
     *                      overdue, or Google Play retrying a failed renewal in its grace period or account hold). Such
     *                      an AutoPay isn't running, so {@code autoPay} is then OFF (or STOP_PENDING)
     * @param failedWith    only with autoPayFailed: what failed, GOOGLE_PLAY (Google retrying its renewal),
     *                      RAZORPAY_UPI, RAZORPAY_CARD or RAZORPAY_NETBANKING (the method Razorpay's webhooks reported
     *                      for the subscription); null when autoPayFailed is false or Razorpay's method isn't known
     */
    record PlanSummary(String plan, int pricePerMonth, String state, Instant trialEndsAt, Instant paidUntil,
                       String autoPay, String paysWith, String autoPayMethod, PlanChange planChangeWaiting,
                       LastPayment lastPayment, boolean autoPayFailed, String failedWith) {
    }

    /** @param to the plan it changes to; {@code from}: when it starts (null: not known yet) */
    record PlanChange(String to, Instant from) {
    }

    /** @param status PAID, REFUNDING (going back in full) or REFUNDED; {@code test}: made with Razorpay's test keys */
    record LastPayment(Instant paidAt, String status, boolean test) {
    }

    /** The salon's summary; empty for a shop that isn't a salon or doesn't exist. */
    Optional<PlanSummary> summary(UUID shopId);
}
