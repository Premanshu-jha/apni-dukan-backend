package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.Plan;
import in.apnidukan.shops.repo.SubscriptionStore.Row;

import java.time.Duration;
import java.time.Instant;

/**
 * Premanshu's plan rules, worked out from the salon's subscription row (see "Plans" in the README):
 * <ul>
 *   <li>The 30-day free trial gives Pro ({@link Plan#TRIAL}; Premanshu, 18 Dec 2026), with Grow's WhatsApp cap.</li>
 *   <li>A paid month has the plan it was paid for (salon_subscriptions.paid_plan: the charge's plan, or the higher
 *       one once an upgrade's difference is paid); a row without a plan counts as Grow ({@link Plan#DEFAULT}) (no salon ever paid the
 *       single price of before: nobody stays on it once the plans are on). A downgrade starts with the next month's charge, so the higher plan runs to the
 *       next payment date and nothing is refunded.</li>
 *   <li>AutoPay running (its charge on its way): the plan it charges.</li>
 *   <li>Unpaid: in the 3-day grace after a paid month, the month's plan stays (the money question first); after the
 *       trial, Start's features (data kept), except that a salon paying in the Play Store app (which can pay only once
 *       the trial is over) keeps Grow ({@link Plan#DEFAULT}) through the grace. Hidden: Start.</li>
 * </ul>
 * The plan is never shown to customers and never read by search.
 */
final class PlanRules {

    /**
     * No plan change starts within this long of the next charge: the bank's pre-debit notice for the old amount goes
     * 24 hours before it, and the charge about 25 hours after the notice is sent; changing now could leave two
     * AutoPays charging the same month. It opens again once that charge's result is in (a full new month).
     */
    static final Duration CHANGE_CLOSES_BEFORE = Duration.ofHours(25);
    /** A two-step upgrade (the difference, then the new AutoPay) doesn't start closer than this to that cutoff. */
    static final Duration TWO_STEPS_NEED = Duration.ofHours(1);

    private PlanRules() {
    }

    /** The trial hasn't been followed by any paid month. */
    static boolean inTrial(Row r) {
        return r.paidUntil() == null || !r.paidUntil().isAfter(r.trialEndsAt());
    }

    /** The plan the salon's next Razorpay charge is on (its subscription's plan; none recorded: Grow, the default). */
    static Plan autoPayPlan(Row r) {
        return Plan.of(r.plan()).orElse(Plan.DEFAULT);
    }

    /** The plan the paid month was paid for. */
    static Plan paidPlan(Row r) {
        return Plan.of(r.paidPlan()).orElse(Plan.DEFAULT);
    }

    /** The free trial is the plan in effect now (Pro's features, Grow's WhatsApp cap). */
    static boolean trialInEffect(Row r, Instant now) {
        return r != null && inTrial(r) && now.isBefore(r.accessUntil());
    }

    /** The plan in effect now: what the Dashboard (and every plan feature) follows. */
    static Plan inEffect(Row r, Instant now) {
        if (r == null) {
            return Plan.START;
        }
        boolean trial = inTrial(r);
        if (now.isBefore(r.accessUntil())) {
            return trial ? Plan.TRIAL : paidPlan(r);
        }
        if (r.autoPayOn(now)) {
            return r.playRenewing(now) ? Plan.of(r.playNextPlan()).or(() -> Plan.of(r.playPlan()))
                    .orElse(Plan.DEFAULT) : autoPayPlan(r);
        }
        if (now.isBefore(r.bookableUntil())) {
            if (!trial) {
                return paidPlan(r);
            }
            // ?app=play can be sent by anyone signed in as the owner: accepted as is (Nikhil, security review): at most
            // the 3 days of the grace on Grow instead of Start, and nothing is paid or hidden differently
            return r.playAppSeenAt() != null ? Plan.DEFAULT : Plan.START;
        }
        return Plan.START;
    }

    /**
     * Why no plan change can start now, or null when one can.
     * <ul>
     *   <li>PLAN_CHANGE_IN_GOOGLE_PLAY: Google Play renews it (the change is Google's, in the Play Store).</li>
     *   <li>PLAN_CHANGE_UNPAID: the last AutoPay failed, or the trial or month is over unpaid: pay first.</li>
     *   <li>PLAN_CHANGE_TOO_CLOSE: within 25 hours of the next charge, or that charge not in yet.</li>
     *   <li>PLAN_CHANGE_NEEDS_AUTOPAY: nothing to change yet (in the trial without AutoPay: setting it up picks the
     *       plan).</li>
     * </ul>
     */
    static String blocked(Row r, Instant now) {
        if (r.playRenewing(now)) {
            return "PLAN_CHANGE_IN_GOOGLE_PLAY";
        }
        if ("PENDING".equals(r.razorpayStatus()) || "HALTED".equals(r.razorpayStatus())) {
            return "PLAN_CHANGE_UNPAID";
        }
        boolean autoPay = r.autoPaySetUp();
        if (!now.isBefore(r.accessUntil())) {
            return autoPay && r.autoPayOn(now) ? "PLAN_CHANGE_TOO_CLOSE" : "PLAN_CHANGE_UNPAID";
        }
        if (!now.isBefore(r.accessUntil().minus(CHANGE_CLOSES_BEFORE))) {
            return "PLAN_CHANGE_TOO_CLOSE";
        }
        if (!autoPay && inTrial(r)) {
            return "PLAN_CHANGE_NEEDS_AUTOPAY";
        }
        return null;
    }

    /** From when a change may start again, when it is too close: the day after the next charge. */
    static Instant changesFrom(Row r) {
        return r.accessUntil().plus(Duration.ofDays(1));
    }
}
