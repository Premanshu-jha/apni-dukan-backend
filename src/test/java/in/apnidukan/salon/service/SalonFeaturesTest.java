package in.apnidukan.salon.service;

import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.repo.SalonPlanStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A job's batch of salons reads their plans in one go (LoyaltyJob's hourly check and its count, D6), not one read a
 * salon; a salon with no plan anywhere is on Start, as one at a time.
 */
class SalonFeaturesTest {

    @Test
    void aBatchsPlansAreOneReadAndASalonWithoutOneIsOnStart() {
        SalonPlanStore store = mock(SalonPlanStore.class);
        UUID pro = UUID.randomUUID();
        UUID grow = UUID.randomUUID();
        UUID none = UUID.randomUUID();
        when(store.plansOf(any())).thenReturn(Map.of(pro, SalonPlan.PRO, grow, SalonPlan.GROW));
        SalonFeatures.Cache plans = new SalonFeatures(store).cache();

        plans.load(List.of(pro, grow, none, pro));

        assertThat(plans.pro(pro)).isTrue();
        assertThat(plans.pro(grow)).isFalse();
        assertThat(plans.grow(grow)).isTrue();
        assertThat(plans.plan(none)).isEqualTo(SalonPlan.START);
        verify(store, times(1)).plansOf(List.of(pro, grow, none));
        verify(store, never()).planOf(any());
        // Loaded again with the same salons: nothing read
        plans.load(List.of(grow, none));
        verify(store, times(1)).plansOf(any());
    }

    @Test
    void theCapIsTheSameOneAtATimeAndForAJobsRound() {
        // Neha's 5a, Sneha's A2: SalonFeatures.cap(UUID) and Cache.cap take the one rule, the subscription's own
        SalonPlanStore store = mock(SalonPlanStore.class);
        UUID trial = UUID.randomUUID();
        UUID paidPro = UUID.randomUUID();
        UUID grow = UUID.randomUUID();
        UUID start = UUID.randomUUID();
        when(store.planOf(trial)).thenReturn(java.util.Optional.of(SalonPlan.PRO));
        when(store.planOf(paidPro)).thenReturn(java.util.Optional.of(SalonPlan.PRO));
        when(store.planOf(grow)).thenReturn(java.util.Optional.of(SalonPlan.GROW));
        when(store.planOf(start)).thenReturn(java.util.Optional.of(SalonPlan.START));
        // The subscription's own cap (PlanRules.whatsAppCap): the trial's 150; a salon before approval: its plan's
        when(store.whatsAppCap(trial)).thenReturn(java.util.Optional.of(150));
        when(store.whatsAppCap(paidPro)).thenReturn(java.util.Optional.of(300));
        SalonFeatures features = new SalonFeatures(store);
        SalonFeatures.Cache round = features.cache();
        Map<UUID, Integer> expected = Map.of(trial, 150, paidPro, 300, grow, 150, start, 0);
        expected.forEach((shop, cap) -> {
            assertThat(features.cap(shop)).as("one at a time").isEqualTo(cap);
            assertThat(round.cap(shop)).as("a job's round").isEqualTo(cap);
        });
    }
}
