package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.Plan;
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.repo.SubscriptionStore.Row;

import java.time.Duration;
import java.time.Instant;

/**
 * Premanshu's plan rules, worked out from the salon's subscription row (see "Plans" in the README):
 * <ul>
 *   <li>The 30-day free trial gives Pro ({@link Plan#TRIAL}; Premanshu, 18 Dec 2026), with Grow's WhatsApp cap, until
 *       trial_ends_at whatever was paid meanwhile (a salon that paid before the trials were counted again, or whose
 *       older AutoPay charged on its first start date, keeps Pro until then, as the plans notice promises: Neha's
 *       1a). The WhatsApp cap stays the trial's until a paid month is recorded (an AutoPay charge on its way after
 *       the trial isn't one yet: Neha's 2a).</li>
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

    /**
     * The free trial is the plan in effect now (Pro's features, Grow's WhatsApp cap): before trial_ends_at, whatever
     * was paid (Neha's 1a); and after it while nothing was ever paid and AutoPay's first charge is on its way (Neha's
     * 2a: Pro's 300 messages come only with a recorded paid month).
     */
    static boolean trialInEffect(Row r, Instant now) {
        return r != null && (now.isBefore(r.trialEndsAt()) || inTrial(r) && r.autoPayOn(now));
    }

    /**
     * The salon's WhatsApp messages to walk-ins a month now: the one rule for the plans view and for sending (Sneha's
     * A2): Pro in the free trial ({@link #trialInEffect}) has the trial's {@link Plan#TRIAL_WHATSAPP_CAP}; otherwise
     * the plan in effect's own cap.
     */
    static int whatsAppCap(Row r, Instant now) {
        Plan plan = inEffect(r, now);
        return plan == Plan.PRO && trialInEffect(r, now) ? Plan.TRIAL_WHATSAPP_CAP : plan.whatsAppCap();
    }

    /** The plan in effect now: what the Dashboard (and every plan feature) follows. */
    static Plan inEffect(Row r, Instant now) {
        if (r == null) {
            return Plan.START;
        }
        if (now.isBefore(r.trialEndsAt())) {
            return Plan.TRIAL;   // the trial runs to its end whatever was paid meanwhile (Neha's 1a)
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
        // Google Play is retrying a failed renewal (grace or hold): the salon pays this month another way first (the
        // checkout, which drops the Play purchase); a Razorpay plan change now would leave Google's retry running
        if (r.playToken() != null && r.playRetrying()) {
            return "PLAN_CHANGE_NEEDS_PAYMENT";
        }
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

    /**
     * When the plan in effect stopped being Pro, as the row shows it, for loyalty's 30 days (Neha's 3a): the latest of
     * the row's own moments (the trial's end only while no paid month is recorded after it, the end of the time paid
     * for, the
     * day AutoPay's charge was due by, Google Play's renewal due by, the grace's end) at or before {@code now} with Pro
     * just before it; or the time of Razorpay's latest status if that came between it and now (a charge that failed,
     * an AutoPay stopped: it may be what changed the plan, so the 30 days never start before it). Null when Pro is in
     * effect now, when the row can't say (a paid month recorded after the trial: its plan may have been rewritten
     * since, by a second charge and a refund (SubscriptionStore.paidByInstead), so the trial's end could backdate
     * the 30 days, Neha's follow-up; a downgrade's charge in, say) or when the
     * salon pays through Google Play (Google's changes carry no time here): the caller then takes the moment it
     * noticed.
     */
    static Instant proEndedAt(Row r, Instant now) {
        if (r == null || inEffect(r, now) == Plan.PRO || r.playToken() != null) {
            return null;
        }
        java.util.List<Instant> moments = new java.util.ArrayList<>();
        moments.add(r.accessUntil());
        moments.add(r.bookableUntil());
        Instant autoPayFrom = r.subscriptionMadeAt() != null && r.subscriptionMadeAt().isAfter(r.accessUntil())
                ? r.subscriptionMadeAt() : r.accessUntil();
        moments.add(autoPayFrom.plus(SubscriptionStore.AUTOPAY_LATE));
        if (r.paidUntil() == null || !r.paidUntil().isAfter(r.trialEndsAt())) {
            moments.add(r.trialEndsAt());   // no paid month after the trial: its end is the row's own word
        }
        Instant ended = null;
        for (Instant m : moments) {
            if (!m.isAfter(now) && (ended == null || m.isAfter(ended))
                    && inEffect(r, m.minus(1, java.time.temporal.ChronoUnit.MICROS)) == Plan.PRO) {
                ended = m;
            }
        }
        if (ended != null && r.razorpayStatusAt() != null && r.razorpayStatusAt().isAfter(ended)
                && !r.razorpayStatusAt().isAfter(now)) {
            ended = r.razorpayStatusAt();
        }
        return ended;
    }

    /** From when a change may start again, when it is too close: the day after the next charge. */
    static Instant changesFrom(Row r) {
        return r.accessUntil().plus(Duration.ofDays(1));
    }
}
