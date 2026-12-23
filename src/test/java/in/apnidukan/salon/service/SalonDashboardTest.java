package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.api.SalonDashboardResponses.DashboardView;
import in.apnidukan.salon.domain.SalonPlan;
import in.apnidukan.salon.repo.DashboardStore;
import in.apnidukan.salon.repo.SalonPlanStore;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The Dashboard's rules that need no database: off by default, the owner only, the plan's sections, the week and
 * month asked for, what is cached and for how long, the bulkhead and last month's "by this day".
 */
class SalonDashboardTest {

    /** Wednesday 16 Dec 2026, 12:00 India time. */
    static final Instant NOW = Instant.parse("2026-12-16T06:30:00Z");
    static final UUID OWNER = UUID.randomUUID();
    static final UUID HELPER = UUID.randomUUID();
    static final UUID SHOP = UUID.randomUUID();

    SalonAccess access;
    DashboardStore store;
    SalonPlanStore plans;
    RateLimiter limits;
    QuietTime quiet;
    SalonRegistrations registrations;
    TestClock clock;

    @BeforeEach
    void setUp() {
        access = mock(SalonAccess.class);
        when(access.caller(OWNER)).thenReturn(new SalonAccess.Caller(OWNER, SHOP, "OWNER", null, true));
        when(access.caller(HELPER)).thenReturn(new SalonAccess.Caller(HELPER, SHOP, "HELPER", null, true));
        store = mock(DashboardStore.class);
        when(store.firstApproved(SHOP)).thenReturn(Optional.of(Instant.parse("2026-05-01T04:30:00Z")));
        when(store.ring(eq(SHOP), any())).thenReturn(new DashboardStore.Ring(3, 2, 4, 1));
        when(store.due(eq(SHOP), any(), any(), any(), anyInt()))
                .thenReturn(new DashboardStore.DueList(0, 0, List.of()));
        when(store.firstOnline(any(), any(), any())).thenReturn(new int[] {3, 4});
        when(store.onClozest(any())).thenReturn(new int[] {80, 12});
        quiet = mock(QuietTime.class);
        registrations = mock(SalonRegistrations.class);
        plans = mock(SalonPlanStore.class);
        when(plans.planOf(SHOP)).thenReturn(Optional.empty());
        limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(true);
        clock = new TestClock(NOW);
    }

    private SalonDashboard dashboard(int atOnce) {
        return new SalonDashboard(access, store, plans, () -> true, quiet, registrations, limits, clock, 60, atOnce, 5, 100);
    }

    private SalonDashboard on() {
        return dashboard(3);
    }

    @Test
    void onlyTheOwnerSeesItAndHasTheTab() {
        SalonDashboard d = on();
        assertThat(d.status(OWNER).enabled()).isTrue();
        assertThat(d.status(OWNER).plan()).isEqualTo("START");
        assertThat(d.status(HELPER).enabled()).isFalse();
        assertThatThrownBy(() -> d.dashboard(HELPER, null, null)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus().value()).isEqualTo(403);
            assertThat(e.getCode()).isEqualTo("NOT_ALLOWED");
        });
        verifyNoInteractions(store);
    }

    @Test
    void withoutAPlanStartSendsOnlyItsSectionsAndASalonsOwnPlanWins() {
        DashboardView start = on().dashboard(OWNER, null, null);
        assertThat(start.plan()).isEqualTo("START");
        assertThat(start.visits()).isNotNull();
        assertThat(start.busy()).isNotNull();
        assertThat(start.customers()).isNull();
        assertThat(start.due()).isNull();
        assertThat(start.back()).isNull();
        assertThat(start.income()).isNull();
        assertThat(start.month()).isNull();
        assertThat(start.default14()).as("only Grow and Pro show the 14-day line").isFalse();
        verify(store, never()).ring(any(), any());
        verify(store, never()).incomeByMonth(any(), any(), any());
        verify(store, never()).services(any(), any(), any());

        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.GROW));
        DashboardView grow = on().dashboard(OWNER, null, null);
        assertThat(grow.plan()).isEqualTo("GROW");
        assertThat(grow.customers().total()).isEqualTo(10);
        assertThat(grow.customers().ready()).isTrue();
        assertThat(grow.due()).isNotNull();
        assertThat(grow.back()).isNotNull();
        assertThat(grow.income()).isNull();
        assertThat(grow.month()).isNull();

        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        DashboardView pro = on().dashboard(OWNER, null, null);
        assertThat(pro.income().months()).hasSize(6);
        assertThat(pro.month().month()).isEqualTo("2026-12");
        assertThat(pro.month().earliestMonth()).isEqualTo("2026-07");
    }

    @Test
    void theWeekIsAMondayFromTwelveWeeksBackOrTheWeekOfApprovalToThisWeek() {
        SalonDashboard d = on();
        DashboardView now = d.dashboard(OWNER, null, null);
        assertThat(now.visits().week()).isEqualTo(LocalDate.of(2026, 12, 14));
        assertThat(now.visits().thisWeek()).isEqualTo(LocalDate.of(2026, 12, 14));
        assertThat(now.visits().earliestWeek()).isEqualTo(LocalDate.of(2026, 9, 21));
        assertThat(now.visits().days()).hasSize(7);
        assertThat(d.dashboard(OWNER, "2026-09-21", null).visits().week()).isEqualTo(LocalDate.of(2026, 9, 21));
        for (String wrong : new String[] {"2026-12-15", "2026-12-21", "2026-09-14", "monday", "2026-13-01"}) {
            assertThatThrownBy(() -> d.dashboard(OWNER, wrong, null)).as(wrong)
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus().value()).isEqualTo(400);
                        assertThat(e.getCode()).isEqualTo("VALIDATION_FAILED");
                    });
        }
        // Approved on a Wednesday 6 weeks ago: that week is the furthest back
        assertThat(SalonDashboard.earliestWeek(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 11, 4)))
                .isEqualTo(LocalDate.of(2026, 11, 2));
        assertThat(SalonDashboard.earliestWeek(LocalDate.of(2026, 12, 14), null)).isEqualTo(LocalDate.of(2026, 12, 14));
    }

    @Test
    void aWeekOrMonthOutOfRangeReadsAndCachesNothing() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        SalonDashboard d = on();
        String[][] wrong = {{"2026-12-21", null}, {"2026-09-14", null}, {null, "2027-01"}, {null, "2026-06"}};
        for (String[] w : wrong) {
            assertThatThrownBy(() -> d.dashboard(OWNER, w[0], w[1])).as(w[0] + " " + w[1])
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode())
                            .isEqualTo("VALIDATION_FAILED"));
        }
        verifyNoInteractions(store);
        // Before the week of approval needs the approval day: read once, and that read is the one kept
        when(store.firstApproved(SHOP)).thenReturn(Optional.of(Instant.parse("2026-11-04T04:30:00Z")));
        assertThatThrownBy(() -> d.dashboard(OWNER, "2026-10-26", null)).isInstanceOf(ApiException.class);
        d.dashboard(OWNER, null, null);
        verify(store, times(1)).firstApproved(SHOP);
    }

    @Test
    void theLightPoolHoldsFiveReadsAtOnce() throws Exception {
        SalonDashboard d = dashboard(10);
        d.dashboard(OWNER, null, null);   // the core is now kept: what follows are light reads (this week)
        AtomicBoolean hold = new AtomicBoolean(true);
        CountDownLatch inside = new CountDownLatch(5);
        CountDownLatch finish = new CountDownLatch(1);
        when(store.visitsPerDay(eq(SHOP), any(), any())).thenAnswer(i -> {
            if (hold.get()) {
                inside.countDown();
                finish.await(10, TimeUnit.SECONDS);
            }
            return Map.of();
        });
        ExecutorService five = Executors.newFixedThreadPool(5);
        try {
            List<Future<DashboardView>> held = new java.util.ArrayList<>();
            for (int n = 0; n < 5; n++) {
                held.add(five.submit(() -> d.dashboard(OWNER, null, null)));
            }
            assertThat(inside.await(10, TimeUnit.SECONDS)).as("five light reads at once").isTrue();
            assertThatThrownBy(() -> d.dashboard(OWNER, null, null)).as("the sixth")
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus().value()).isEqualTo(503);
                        assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                    });
            hold.set(false);
            finish.countDown();
            for (Future<DashboardView> f : held) {
                assertThat(f.get(10, TimeUnit.SECONDS).visits()).isNotNull();
            }
            assertThat(d.dashboard(OWNER, null, null).visits()).as("free again").isNotNull();
        } finally {
            finish.countDown();
            five.shutdownNow();
        }
    }

    @Test
    void aLowerPlanOnAWarmCacheDropsTheHigherSectionsAtOnce() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        SalonDashboard d = on();
        DashboardView pro = d.dashboard(OWNER, null, null);
        assertThat(pro.income()).isNotNull();
        assertThat(pro.month()).isNotNull();
        // Inside the 5 minutes: the plan is part of the kept core's key, so nothing of Pro's is sent
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.GROW));
        DashboardView grow = d.dashboard(OWNER, null, null);
        assertThat(grow.plan()).isEqualTo("GROW");
        assertThat(grow.income()).isNull();
        assertThat(grow.month()).isNull();
        assertThat(grow.customers()).isNotNull();
        when(plans.planOf(SHOP)).thenReturn(Optional.empty());
        DashboardView start = d.dashboard(OWNER, null, null);
        assertThat(start.customers()).isNull();
        assertThat(start.due()).isNull();
    }

    @Test
    void crossingMidnightInIndiaReadsDueFromTheNewDay() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.GROW));
        clock.set(Instant.parse("2026-12-16T18:29:00Z"));   // 11:59 PM, Wednesday 16 Dec, in India
        SalonDashboard d = on();
        d.dashboard(OWNER, null, null);
        verify(store).due(eq(SHOP), any(), eq(LocalDate.of(2026, 12, 16)), eq(LocalDate.of(2026, 12, 22)), anyInt());
        clock.set(Instant.parse("2026-12-16T18:31:00Z"));   // 12:01 AM, Thursday 17 Dec: 2 minutes on, inside the 5
        d.dashboard(OWNER, null, null);
        verify(store).due(eq(SHOP), any(), eq(LocalDate.of(2026, 12, 17)), eq(LocalDate.of(2026, 12, 23)), anyInt());
    }

    @Test
    void mondayMorningIsThisWeeksFirstDay() {
        clock.set(Instant.parse("2026-12-14T03:30:00Z"));   // Monday 14 Dec, 9:00 AM in India
        DashboardView v = on().dashboard(OWNER, null, null);
        assertThat(v.visits().week()).isEqualTo(LocalDate.of(2026, 12, 14));
        assertThat(v.visits().thisWeek()).isEqualTo(LocalDate.of(2026, 12, 14));
        assertThat(v.visits().days()).hasSize(7);
        verify(store).bookedPerDay(eq(SHOP), eq(Instant.parse("2026-12-14T03:30:00Z")),
                eq(Instant.parse("2026-12-20T18:30:00Z")));
    }

    @Test
    void theFirstOfAMonthComparesWithLastMonthsFirstAtTheSameTime() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        clock.set(Instant.parse("2026-12-01T03:30:00Z"));   // 1 Dec, 9:00 AM in India
        DashboardView v = on().dashboard(OWNER, null, null);
        verify(store).incomeBetween(SHOP, Instant.parse("2026-10-31T18:30:00Z"), Instant.parse("2026-11-01T03:30:00Z"));
        assertThat(v.month().month()).isEqualTo("2026-12");
        assertThat(v.month().ready()).as("under 10 visits this month: the wait text").isFalse();
    }

    @Test
    void theMonthIsThisMonthOrUpToFiveBack() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        SalonDashboard d = on();
        assertThat(d.dashboard(OWNER, null, "2026-07").month().month()).isEqualTo("2026-07");
        for (String wrong : new String[] {"2026-06", "2027-01", "2026-7", "december"}) {
            assertThatThrownBy(() -> d.dashboard(OWNER, null, wrong)).as(wrong)
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode())
                            .isEqualTo("VALIDATION_FAILED"));
        }
    }

    @Test
    void thisWeeksVisitsAreReadEveryTimeAndTheRestIsKeptFiveMinutes() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        SalonDashboard d = on();
        d.dashboard(OWNER, null, null);
        d.dashboard(OWNER, null, null);
        clock.advance(Duration.ofMinutes(4));
        d.dashboard(OWNER, null, null);
        verify(store, times(3)).visitsPerDay(eq(SHOP), any(), any());
        verify(store, times(3)).bookedPerDay(eq(SHOP), any(), any());
        verify(store, times(1)).ring(eq(SHOP), any());
        verify(store, times(1)).visitsPerDayHour(eq(SHOP), any(), any());
        verify(store, times(1)).services(eq(SHOP), any(), any());
        // A past week and another month are read once, then kept; the rest isn't read again for them
        d.dashboard(OWNER, "2026-12-07", "2026-11");
        d.dashboard(OWNER, "2026-12-07", "2026-11");
        verify(store, times(4)).visitsPerDay(eq(SHOP), any(), any());
        verify(store, times(3)).bookedPerDay(eq(SHOP), any(), any());
        verify(store, times(2)).services(eq(SHOP), any(), any());
        verify(store, times(1)).ring(eq(SHOP), any());
        // After 5 minutes everything is read again
        clock.advance(Duration.ofMinutes(1).plusSeconds(1));
        d.dashboard(OWNER, null, null);
        verify(store, times(2)).ring(eq(SHOP), any());
        verify(store, times(3)).services(eq(SHOP), any(), any());
    }

    @Test
    void aFirstVisitThisWeekEndsTheEmptyStateAtOnce() {
        SalonDashboard d = on();
        when(store.hasAny(eq(SHOP), any())).thenReturn(false);
        assertThat(d.dashboard(OWNER, null, null).hasAny()).isFalse();
        when(store.visitsPerDay(eq(SHOP), any(), any())).thenReturn(Map.of(LocalDate.of(2026, 12, 16), 1));
        assertThat(d.dashboard(OWNER, null, null).hasAny()).as("the cached part still says none").isTrue();
    }

    @Test
    void lastMonthByThisDayIsCappedAtItsEnd() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        // 31 March, 3 PM: all of February
        clock.set(Instant.parse("2027-03-31T09:30:00Z"));
        on().dashboard(OWNER, null, null);
        verify(store).incomeBetween(SHOP, Instant.parse("2027-01-31T18:30:00Z"), Instant.parse("2027-02-28T18:30:00Z"));
        // 16 December, 12:00: 1 to 16 November, 12:00
        clock.set(NOW);
        on().dashboard(OWNER, null, null);
        verify(store).incomeBetween(SHOP, Instant.parse("2026-10-31T18:30:00Z"), Instant.parse("2026-11-16T06:30:00Z"));
    }

    @Test
    void noComparisonUntilAllOfLastMonthWasAfterApproval() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(SalonPlan.PRO));
        when(store.firstApproved(SHOP)).thenReturn(Optional.of(Instant.parse("2026-11-02T04:30:00Z")));
        DashboardView v = on().dashboard(OWNER, null, null);
        assertThat(v.income().lastMonthByNowPaise()).isNull();
        verify(store, never()).incomeBetween(any(), any(), any());
        assertThat(v.income().months().get(0).beforeApproval()).as("July").isTrue();
        assertThat(v.income().months().get(4).beforeApproval()).as("November, approved on the 2nd").isFalse();
        assertThat(v.income().months().get(5).soFar()).isTrue();
    }

    @Test
    void thisWeekIsReadWhileEveryHeavyPermitIsHeld() throws Exception {
        UUID otherOwner = UUID.randomUUID();
        UUID otherShop = UUID.randomUUID();
        when(access.caller(otherOwner)).thenReturn(new SalonAccess.Caller(otherOwner, otherShop, "OWNER", null, true));
        when(plans.planOf(otherShop)).thenReturn(Optional.empty());
        when(store.firstApproved(otherShop)).thenReturn(Optional.of(Instant.parse("2026-05-01T04:30:00Z")));
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(store.hasAny(eq(otherShop), any())).thenAnswer(i -> {
            running.countDown();
            finish.await(10, TimeUnit.SECONDS);
            return true;
        });
        SalonDashboard d = dashboard(1);
        d.dashboard(OWNER, null, null);   // this salon's core is now kept
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            // Another salon's core read holds the only heavy permit
            Future<DashboardView> slow = one.submit(() -> d.dashboard(otherOwner, null, null));
            assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
            // This week (and a past week) are light reads: they go ahead
            assertThat(d.dashboard(OWNER, null, null).visits().week()).isEqualTo(LocalDate.of(2026, 12, 14));
            assertThat(d.dashboard(OWNER, "2026-12-07", null).visits().week()).isEqualTo(LocalDate.of(2026, 12, 7));
            finish.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS).hasAny()).isTrue();
        } finally {
            finish.countDown();
            one.shutdownNow();
        }
    }

    @Test
    void aBurstOnOneServerIsHeldAtTheBulkheadWith503AndRetryAfter() throws Exception {
        // Another salon's owner: two calls for the same salon wait for one read instead (the cache loads it once)
        UUID otherOwner = UUID.randomUUID();
        UUID otherShop = UUID.randomUUID();
        when(access.caller(otherOwner)).thenReturn(new SalonAccess.Caller(otherOwner, otherShop, "OWNER", null, true));
        when(plans.planOf(otherShop)).thenReturn(Optional.empty());
        when(store.firstApproved(otherShop)).thenReturn(Optional.of(Instant.parse("2026-05-01T04:30:00Z")));
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(store.hasAny(eq(SHOP), any())).thenAnswer(i -> {
            running.countDown();
            finish.await(10, TimeUnit.SECONDS);
            return true;
        });
        SalonDashboard d = dashboard(1);
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            Future<DashboardView> slow = one.submit(() -> d.dashboard(OWNER, null, null));
            assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> d.dashboard(otherOwner, null, null))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus().value()).isEqualTo(503);
                        assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                        assertThat(e.getRetryAfterSeconds()).isEqualTo(2L);
                    });
            finish.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS).hasAny()).isTrue();
            // Its place is free again
            assertThat(d.dashboard(otherOwner, null, null).visits()).isNotNull();
        } finally {
            finish.countDown();
            one.shutdownNow();
        }
    }

    @Test
    void aBurstOfReadsIsHeldAtSixtyAMinute() {
        when(limits.tryHit(anyString(), anyInt(), any())).thenReturn(false);
        when(limits.secondsLeft(anyString())).thenReturn(12L);
        assertThatThrownBy(() -> on().dashboard(OWNER, null, null)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus().value()).isEqualTo(429);
            assertThat(e.getRetryAfterSeconds()).isEqualTo(12L);
        });
        verifyNoInteractions(store);
    }

    @Test
    void dueSaysClozestRemindsTheWalkInsOnWhatsAppTheSendingRuleSaysWouldGetOne() {
        when(plans.planOf(SHOP)).thenReturn(Optional.of(in.apnidukan.salon.domain.SalonPlan.GROW));
        List<String> phones = List.of("9848012345", "9848012346", "9848012347");
        when(store.due(eq(SHOP), any(), any(), any(), anyInt())).thenReturn(new DashboardStore.DueList(5, 1,
                List.of(), phones));
        // The sending's own rule says two of the three would get one (the third replied STOP, say)
        List<java.util.Collection<String>> asked = new java.util.ArrayList<>();
        SalonDashboard d = new SalonDashboard(access, store, plans, live((shop, p) -> {
            asked.add(p);
            return 2;
        }), quiet, registrations, limits, clock, 60, 3, 5, 100);
        assertThat(d.dashboard(OWNER, null, null).due().auto()).as("1 online + 2 walk-ins").isEqualTo(3);
        assertThat(asked).containsExactly(phones);
        // Deepak 3: before WhatsApp is set up no walk-in is counted as reminded (the default: none)
        SalonDashboard notLive = new SalonDashboard(access, store, plans, () -> false, quiet, registrations, limits, clock, 60, 3, 5, 100);
        assertThat(notLive.dashboard(OWNER, null, null).due().auto()).as("the online one only").isEqualTo(1);
    }

    @Test
    void dueAutoLeavesOutWalkInsWhenTheMonthIsUsedUp() {
        // Sneha's A5: the count is the sending rule's (WalkInWhatsApp.wouldGo, tested end to end in WWIT
        // theDashboardsRemindCountLeavesOutWalkInsWhenTheMonthIsUsedUp): this month's messages used up, none would go
        when(plans.planOf(SHOP)).thenReturn(Optional.of(in.apnidukan.salon.domain.SalonPlan.GROW));
        when(store.due(eq(SHOP), any(), any(), any(), anyInt())).thenReturn(new DashboardStore.DueList(4, 1,
                List.of(), List.of("9848012345", "9848012346")));
        SalonDashboard d = new SalonDashboard(access, store, plans, live((shop, p) -> 0), quiet, registrations, limits, clock, 60, 3, 5,
                100);
        assertThat(d.dashboard(OWNER, null, null).due().auto()).as("the online one only").isEqualTo(1);
    }

    /** WhatsApp set up, and the sending rule's answer for the Dashboard's walk-ins. */
    private static in.apnidukan.common.context.WalkInWhatsAppLive live(
            java.util.function.BiFunction<UUID, java.util.Collection<String>, Integer> rule) {
        return new in.apnidukan.common.context.WalkInWhatsAppLive() {
            @Override
            public boolean live() {
                return true;
            }

            @Override
            public int wouldMessage(UUID shopId, java.util.Collection<String> phones) {
                return rule.apply(shopId, phones);
            }
        };
    }
}
