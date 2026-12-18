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
        // A paid month after it, or the trial over: not the trial
        assertThat(PlanRules.trialInEffect(row(PAID_TO, "ACTIVE", "PRO", "PRO", null), inTrial)).isFalse();
        assertThat(PlanRules.trialInEffect(row(null, null, null, null, null), TRIAL_END.plusSeconds(1))).isFalse();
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
        // A row without a plan (none exist: nothing was sold at the single price) counts as the trial's plan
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
