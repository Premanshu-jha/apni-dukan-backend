package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.Plan;
import in.apnidukan.shops.repo.SubscriptionStore;
import in.apnidukan.shops.repo.SubscriptionStore.Row;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Which plan is in effect, and when a change can start (Premanshu's rules, PlanRules). */
class PlanRulesTest {

    private static final Instant TRIAL_END = Instant.parse("2026-11-29T04:30:00Z");
    private static final Instant PAID_TO = Instant.parse("2026-12-29T04:30:00Z");

    /** A row: paid up to {@code paidUntil} (null: the trial only), its subscription's status and plans. */
    private static Row row(Instant paidUntil, String status, String plan, String paidPlan, Instant appSeen) {
        Instant access = paidUntil != null && paidUntil.isAfter(TRIAL_END) ? paidUntil : TRIAL_END;
        return new Row(UUID.randomUUID(), TRIAL_END, paidUntil, access, SubscriptionStore.bookableAfter(access),
                status == null ? null : "sub_1", TRIAL_END.minus(Duration.ofDays(10)), status, null, null, 0, null)
                .withPlans(plan, paidPlan, appSeen);
    }

    @Test
    void theTrialGivesProWhicheverPlanItsAutoPayIsFor() {
        // Premanshu, 18 Dec 2026: the free trial is Pro (Grow's WhatsApp cap: trialInEffect)
        Instant inTrial = TRIAL_END.minus(Duration.ofDays(5));
        assertThat(PlanRules.inEffect(row(null, null, null, null, null), inTrial)).isEqualTo(Plan.PRO);
        assertThat(PlanRules.inEffect(row(null, "AUTHENTICATED", "START", null, null), inTrial)).isEqualTo(Plan.PRO);
        assertThat(PlanRules.inEffect(row(null, "AUTHENTICATED", "GROW", null, null), inTrial)).isEqualTo(Plan.PRO);
        assertThat(PlanRules.trialInEffect(row(null, null, null, null, null), inTrial)).isTrue();
        // The trial over: not the trial; a paid month after it: from the trial's end
        assertThat(PlanRules.trialInEffect(row(null, null, null, null, null), TRIAL_END.plusSeconds(1))).isFalse();
        assertThat(PlanRules.trialInEffect(row(PAID_TO, "ACTIVE", "PRO", "PRO", null), TRIAL_END)).isFalse();
    }

    @Test
    void theTrialRunsToItsEndWhateverWasPaidMeanwhile() {
        // Neha's 1a: paid past the trial's end (before the trials were counted again, or an older AutoPay charged on
        // its first start date): Pro, with the trial's cap, until trial_ends_at; then the month paid for
        Instant lastSecond = TRIAL_END.minusSeconds(1);
        Row legacy = row(PAID_TO, null, null, null, null);
        assertThat(PlanRules.inEffect(legacy, lastSecond)).isEqualTo(Plan.PRO);
        assertThat(PlanRules.trialInEffect(legacy, lastSecond)).isTrue();
        assertThat(PlanRules.inEffect(legacy, TRIAL_END)).isEqualTo(Plan.GROW);
        Row charged = row(PAID_TO, "ACTIVE", "GROW", "GROW", null);
        assertThat(PlanRules.inEffect(charged, lastSecond)).isEqualTo(Plan.PRO);
        assertThat(PlanRules.trialInEffect(charged, lastSecond)).isTrue();
        assertThat(PlanRules.inEffect(charged, TRIAL_END)).isEqualTo(Plan.GROW);
        assertThat(PlanRules.trialInEffect(charged, TRIAL_END)).isFalse();
    }

    @Test
    void proAutoPaysChargeOnItsWayAfterTheTrialKeepsTheTrialsCapUntilTheMonthIsPaid() {
        // Neha's 2a: Pro's features from the AutoPay's plan, but 300 messages only with a recorded paid month
        Row onItsWay = row(null, "AUTHENTICATED", "PRO", null, null);
        Instant after = TRIAL_END.plus(Duration.ofHours(2));
        assertThat(PlanRules.inEffect(onItsWay, after)).isEqualTo(Plan.PRO);
        assertThat(PlanRules.trialInEffect(onItsWay, after)).isTrue();
        // A day late without a charge: no longer AutoPay running, nor the trial
        assertThat(PlanRules.trialInEffect(onItsWay, TRIAL_END.plus(SubscriptionStore.AUTOPAY_LATE))).isFalse();
        // The month recorded: Pro's own cap from then (trialInEffect false)
        assertThat(PlanRules.trialInEffect(row(PAID_TO, "ACTIVE", "PRO", "PRO", null), after)).isFalse();
    }

    @Test
    void aProFirstMonthSwitchedToGrowByASecondChargeAndARefundNeverBackdatesToTheTrialsEnd() {
        // Neha's follow-up: the trial ends 16 Jan, the first month is paid on Pro; on 20 Jan a second charge for the
        // month, the other refunded (SubscriptionStore.paidByInstead), leaves paid_plan GROW. Pro ended on 20 Jan,
        // not 16 Jan: the row can't say, so the caller's moment (when it noticed) is used
        Instant trialEnd = Instant.parse("2027-01-16T04:30:00Z");
        Instant paidTo = Instant.parse("2027-02-16T04:30:00Z");
        Instant switched = Instant.parse("2027-01-20T06:00:00Z");
        Row r = new Row(UUID.randomUUID(), trialEnd, paidTo, paidTo, SubscriptionStore.bookableAfter(paidTo), "sub_1",
                trialEnd.minus(Duration.ofDays(10)), "ACTIVE", null, null, 0, null).withPlans("GROW", "GROW", null);
        assertThat(PlanRules.inEffect(r, switched.plus(Duration.ofMinutes(40)))).isEqualTo(Plan.GROW);
        assertThat(PlanRules.proEndedAt(r, switched.plus(Duration.ofMinutes(40)))).isNull();
    }

    @Test
    void theWhatsAppCapIsOneRuleForTheViewAndTheSending() {
        // Sneha's A2: PlanRules.whatsAppCap, which both the plans view and SalonFeatures.cap use
        Instant inTrial = TRIAL_END.minus(Duration.ofDays(5));
        Instant after = TRIAL_END.plus(Duration.ofHours(2));
        assertThat(PlanRules.whatsAppCap(row(null, null, null, null, null), inTrial)).as("the Pro trial").isEqualTo(150);
        assertThat(PlanRules.whatsAppCap(row(null, "AUTHENTICATED", "PRO", null, null), after))
                .as("Pro's AutoPay on its way, nothing paid yet").isEqualTo(150);
        assertThat(PlanRules.whatsAppCap(row(null, "AUTHENTICATED", "START", null, null), after))
                .as("Start's AutoPay on its way: Start has none").isZero();
        assertThat(PlanRules.whatsAppCap(row(PAID_TO, "ACTIVE", "PRO", "PRO", null), after)).as("a paid Pro month")
                .isEqualTo(300);
        assertThat(PlanRules.whatsAppCap(row(PAID_TO, "ACTIVE", "GROW", "GROW", null), after)).isEqualTo(150);
        assertThat(PlanRules.whatsAppCap(row(null, null, null, null, null), after)).as("unpaid after the trial")
                .isZero();
    }

    @Test
    void proEndsWhenThePlanChangedNotWhenItIsNoticed() {
        // Neha's 3a: the trial over without AutoPay: Pro ended at the trial's end
        Row unpaid = row(null, null, null, null, null);
        assertThat(PlanRules.proEndedAt(unpaid, TRIAL_END.plus(Duration.ofHours(5)))).isEqualTo(TRIAL_END);
        // Still in the trial: Pro, no end
        assertThat(PlanRules.proEndedAt(unpaid, TRIAL_END.minusSeconds(1))).isNull();
        // A Grow AutoPay set up in the trial, its charge on its way: from the trial's end
        Row growAutoPay = row(null, "AUTHENTICATED", "GROW", null, null);
        assertThat(PlanRules.proEndedAt(growAutoPay, TRIAL_END.plus(Duration.ofMinutes(5)))).isEqualTo(TRIAL_END);
        // ...but once a paid month is recorded after the trial, the row can't say (its plan may have been rewritten
        // since): null, the caller takes the moment it noticed (later: the customers' side)
        Row growPaid = row(PAID_TO, "ACTIVE", "GROW", "GROW", null);
        assertThat(PlanRules.proEndedAt(growPaid, TRIAL_END.plus(Duration.ofMinutes(10)))).isNull();
        // A paid Pro month over, unpaid: Pro through the grace, so from the grace's end
        Row failed = row(PAID_TO, "HALTED", "PRO", "PRO", null);
        Instant graceEnd = SubscriptionStore.bookableAfter(PAID_TO);
        assertThat(PlanRules.proEndedAt(failed, graceEnd.plus(Duration.ofMinutes(30)))).isEqualTo(graceEnd);
        // A downgrade (AutoPay on Start after a Pro month): from the month's end, while its charge is on its way
        Row down = row(PAID_TO, "AUTHENTICATED", "START", "PRO", null);
        assertThat(PlanRules.proEndedAt(down, PAID_TO.plusSeconds(60))).isEqualTo(PAID_TO);
        // Razorpay's word after that moment may be what changed the plan: never before it
        Row stopped = new Row(UUID.randomUUID(), TRIAL_END, null, TRIAL_END, SubscriptionStore.bookableAfter(TRIAL_END),
                "sub_1", TRIAL_END.minus(Duration.ofDays(10)), "PENDING", TRIAL_END.plus(Duration.ofHours(3)), null, 0,
                null).withPlans("PRO", null, null);
        assertThat(PlanRules.proEndedAt(stopped, TRIAL_END.plus(Duration.ofHours(4))))
                .isEqualTo(TRIAL_END.plus(Duration.ofHours(3)));
        // A later month already recorded (the row no longer shows when): null, the caller takes when it noticed
        Instant months = TRIAL_END.plus(Duration.ofDays(120));
        Row later = new Row(UUID.randomUUID(), TRIAL_END, months, months, SubscriptionStore.bookableAfter(months),
                "sub_1", TRIAL_END.minus(Duration.ofDays(10)), "ACTIVE", null, null, 0, null).withPlans("GROW", "GROW", null);
        assertThat(PlanRules.proEndedAt(later, months.minus(Duration.ofDays(20)))).isNull();
        assertThat(PlanRules.proEndedAt(null, PAID_TO)).isNull();
    }

    @Test
    void anUnpaidTrialDropsToStartButThePlayStoreAppKeepsGrowThroughTheGrace() {
        Instant grace = TRIAL_END.plus(Duration.ofDays(1));
        assertThat(PlanRules.inEffect(row(null, null, null, null, null), grace)).isEqualTo(Plan.START);
        assertThat(PlanRules.inEffect(row(null, null, null, null, TRIAL_END.minus(Duration.ofDays(3))), grace))
                .isEqualTo(Plan.GROW);
        Instant hidden = SubscriptionStore.bookableAfter(TRIAL_END);
        assertThat(PlanRules.inEffect(row(null, null, null, null, TRIAL_END), hidden)).isEqualTo(Plan.START);
    }

    @Test
    void aPaidMonthHasThePlanItWasPaidForAndADowngradeWaitsForTheNextCharge() {
        Instant mid = PAID_TO.minus(Duration.ofDays(13));
        // Downgraded to Start: Grow runs to the next payment date
        Row down = row(PAID_TO, "AUTHENTICATED", "START", "GROW", null);
        assertThat(PlanRules.inEffect(down, mid)).isEqualTo(Plan.GROW);
        // ...then the charge is on its way: Start (the AutoPay's plan)
        assertThat(PlanRules.inEffect(down, PAID_TO.plusSeconds(60))).isEqualTo(Plan.START);
        // Upgraded (the difference paid): Pro now, though the AutoPay still says Grow until the new one is confirmed
        assertThat(PlanRules.inEffect(row(PAID_TO, "ACTIVE", "GROW", "PRO", null), mid)).isEqualTo(Plan.PRO);
        // A row without a plan (none exist: nothing was sold at the single price) counts as Grow (Plan.DEFAULT)
        assertThat(PlanRules.inEffect(row(PAID_TO, "ACTIVE", null, null, null), mid)).isEqualTo(Plan.GROW);
    }

    @Test
    void anUnpaidMonthKeepsItsPlanThroughTheGraceThenStart() {
        Row failed = row(PAID_TO, "HALTED", "PRO", "PRO", null);
        assertThat(PlanRules.inEffect(failed, PAID_TO.plus(Duration.ofDays(2)))).isEqualTo(Plan.PRO);
        assertThat(PlanRules.inEffect(failed, SubscriptionStore.bookableAfter(PAID_TO))).isEqualTo(Plan.START);
        assertThat(PlanRules.inEffect(null, PAID_TO)).isEqualTo(Plan.START);
    }

    @Test
    void noChangeStartsWithin25HoursOfTheNextChargeNorUntilItIsIn() {
        Row r = row(PAID_TO, "ACTIVE", "GROW", "GROW", null);
        assertThat(PlanRules.blocked(r, PAID_TO.minus(Duration.ofHours(26)))).isNull();
        assertThat(PlanRules.blocked(r, PAID_TO.minus(Duration.ofHours(25)))).isEqualTo("PLAN_CHANGE_TOO_CLOSE");
        assertThat(PlanRules.blocked(r, PAID_TO.minus(Duration.ofHours(1)))).isEqualTo("PLAN_CHANGE_TOO_CLOSE");
        // The charge not in yet (AutoPay still counted as on): still too close
        assertThat(PlanRules.blocked(r, PAID_TO.plus(Duration.ofHours(2)))).isEqualTo("PLAN_CHANGE_TOO_CLOSE");
        assertThat(PlanRules.changesFrom(r)).isEqualTo(PAID_TO.plus(Duration.ofDays(1)));
    }

    @Test
    void aFailedAutoPayOrNoAutoPayInTheTrialCantChangeYet() {
        Instant mid = PAID_TO.minus(Duration.ofDays(10));
        assertThat(PlanRules.blocked(row(PAID_TO, "PENDING", "GROW", "GROW", null), mid))
                .isEqualTo("PLAN_CHANGE_UNPAID");
        assertThat(PlanRules.blocked(row(null, null, null, null, null), TRIAL_END.minus(Duration.ofDays(5))))
                .isEqualTo("PLAN_CHANGE_NEEDS_AUTOPAY");
        assertThat(PlanRules.blocked(row(null, "AUTHENTICATED", "GROW", null, null),
                TRIAL_END.minus(Duration.ofDays(5)))).isNull();
        // Paid one month, AutoPay stopped since: a change is still possible (a new AutoPay)
        assertThat(PlanRules.blocked(row(PAID_TO, "CANCELLED", "GROW", "GROW", null), mid)).isNull();
        // Over and unpaid: pay first
        assertThat(PlanRules.blocked(row(PAID_TO, "CANCELLED", "GROW", "GROW", null), PAID_TO.plusSeconds(5)))
                .isEqualTo("PLAN_CHANGE_UNPAID");
    }
}
