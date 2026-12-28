package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.repo.LoyaltyStore;
import in.apnidukan.salon.repo.LoyaltyStore.Counted;
import in.apnidukan.salon.repo.LoyaltyStore.Reward;
import in.apnidukan.salon.repo.LoyaltyStore.Settings;
import in.apnidukan.support.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pro loyalty's rules that need no database: the reward's price, the better of offer and reward, the count over 12
 * months, the salon's state on, after and off Pro, and the owner's rule's limits.
 */
class LoyaltyTest {

    /** Thursday 17 Dec 2026, 12:00 India time. */
    static final Instant NOW = Instant.parse("2026-12-17T06:30:00Z");
    static final UUID SHOP = UUID.randomUUID();
    static final UUID OWNER = UUID.randomUUID();
    static final String WHO = "P9848012345";

    LoyaltyStore store;
    SalonFeatures features;
    SalonAccess access;
    Loyalty loyalty;

    @BeforeEach
    void setUp() {
        store = mock(LoyaltyStore.class);
        features = mock(SalonFeatures.class);
        access = mock(SalonAccess.class);
        when(access.owner(OWNER)).thenReturn(new SalonAccess.Caller(OWNER, SHOP, "OWNER", null, true));
        loyalty = new Loyalty(access, store, mock(in.apnidukan.salon.repo.CustomerStore.class), features,
                new TestClock(NOW));
    }

    @Test
    void theRewardPriceIsToTheNearestRupeeNeverBelowOneAndFreeAt100() {
        assertThat(Loyalty.rewardPrice(15_000, 50)).isEqualTo(7_500);
        assertThat(Loyalty.rewardPrice(9_900, 50)).as("₹49.50 rounds up").isEqualTo(5_000);
        assertThat(Loyalty.rewardPrice(9_900, 10)).as("₹89.10").isEqualTo(8_900);
        assertThat(Loyalty.rewardPrice(100, 90)).as("never below ₹1").isEqualTo(100);
        assertThat(Loyalty.rewardPrice(15_000, 100)).as("that visit is free").isZero();
        assertThat(Loyalty.rewardPrice(0, 50)).as("a free service stays free").isZero();
    }

    @Test
    void eachServiceTakesTheLowerOfOfferAndRewardAndTheRewardIsKeptWhenItLowersNone() {
        onPro(6, 50);
        when(store.openReward(SHOP, WHO, true)).thenReturn(Optional.of(earned(50)));
        // No offer: haircut ₹150 and beard ₹80 at list prices; with the reward ₹75 + ₹40
        Loyalty.Priced p = loyalty.price(SHOP, WHO, List.of(line("Haircut", 15_000, null), line("Beard", 8_000, null)),
                NOW);
        assertThat(p.kept()).isFalse();
        assertThat(p.percent()).isEqualTo(50);
        assertThat(p.total()).isEqualTo(11_500);
        assertThat(p.offPaise()).isEqualTo(11_500);
        assertThat(p.lines()).allSatisfy(l -> {
            assertThat(l.offerId()).isNull();
            assertThat(l.listPricePaise()).isNotNull();
        });
        // A 60% offer on the haircut (₹60) and none on the beard (₹80): the haircut keeps the offer (₹60 < ₹75),
        // the beard takes the reward (₹40): ₹100, ₹40 off
        List<BookedService> offer = List.of(line("Haircut", 6_000, 15_000L), line("Beard", 8_000, null));
        Loyalty.Priced mixed = loyalty.price(SHOP, WHO, offer, NOW);
        assertThat(mixed.kept()).isFalse();
        assertThat(mixed.total()).isEqualTo(10_000);
        assertThat(mixed.offPaise()).isEqualTo(4_000);
        assertThat(mixed.lines().get(0)).isEqualTo(offer.get(0));
        assertThat(mixed.lines().get(1).listPricePaise()).isEqualTo(8_000L);
        // A reward of 10% against offers on both (₹60, ₹32): it lowers neither, so the offers, and the reward stays
        when(store.openReward(SHOP, WHO, true)).thenReturn(Optional.of(earned(10)));
        List<BookedService> both = List.of(line("Haircut", 6_000, 15_000L), line("Beard", 3_200, 8_000L));
        Loyalty.Priced kept = loyalty.price(SHOP, WHO, both, NOW);
        assertThat(kept.kept()).isTrue();
        assertThat(kept.lines()).isEqualTo(both);
        assertThat(kept.percent()).isNull();
        loyalty.hold(kept, UUID.randomUUID(), UUID.randomUUID());
        verify(store, never()).hold(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void theSameTotalKeepsTheRewardAndNoNumberOrNoRewardChangesNothing() {
        onPro(6, 50);
        List<BookedService> free = List.of(line("Head massage", 0, null));
        when(store.openReward(SHOP, WHO, true)).thenReturn(Optional.of(earned(50)));
        assertThat(loyalty.price(SHOP, WHO, free, NOW).kept()).as("nothing to take off").isTrue();
        List<BookedService> cut = List.of(line("Haircut", 15_000, null));
        assertThat(loyalty.price(SHOP, null, cut, NOW).lines()).isEqualTo(cut);
        when(store.openReward(SHOP, WHO, true)).thenReturn(Optional.empty());
        Loyalty.Priced none = loyalty.price(SHOP, WHO, cut, NOW);
        assertThat(none.lines()).isEqualTo(cut);
        assertThat(none.kept()).isFalse();
        assertThat(none.reward()).isNull();
    }

    @Test
    void visitsCountForTwelveMonthsAfterTheLastAndRewardVisitsCountTowardsNothing() {
        when(store.lastEarned(SHOP, WHO)).thenReturn(null);
        when(store.visitsAfter(eq(SHOP), eq(WHO), any(), anyInt())).thenReturn(List.of(
                new Counted(NOW.minus(Duration.ofDays(10)), false),
                new Counted(NOW.minus(Duration.ofDays(40)), true),     // the visit that used a reward
                new Counted(NOW.minus(Duration.ofDays(70)), false),
                new Counted(NOW.minus(Duration.ofDays(70 + 366)), false)));   // more than 12 months before
        assertThat(loyalty.count(SHOP, WHO, NOW)).isEqualTo(2);
        // The last visit more than 12 months ago: none count
        assertThat(loyalty.count(SHOP, WHO, NOW.plus(Duration.ofDays(376)))).isZero();
        // Exactly 365 days is still within
        assertThat(loyalty.count(SHOP, WHO, NOW.minus(Duration.ofDays(10)).plus(Duration.ofDays(365)))).isEqualTo(2);
    }

    @Test
    void onProTheRowSaysSoAfterProEarnedRewardsAreGivenThirtyDaysThenNothing() {
        // On Pro, a first time: its row is written
        when(features.pro(SHOP)).thenReturn(true);
        when(store.settings(SHOP)).thenReturn(Optional.empty());
        when(store.onPro(SHOP, NOW)).thenReturn(new Settings(6, 50, NOW, null));
        assertThat(loyalty.standing(SHOP, NOW).state()).isEqualTo(Loyalty.State.PRO);
        verify(store).onPro(SHOP, NOW);
        // Left Pro: the day its plan changed (Neha's 3a: not when it was noticed), and 30 days of earned rewards from its
        // end
        when(features.pro(SHOP)).thenReturn(false);
        Instant from = NOW.minus(Duration.ofDays(40));
        Instant changed = NOW.minus(Duration.ofMinutes(50));
        when(features.proEndedAt(SHOP, NOW)).thenReturn(changed);
        when(store.settings(SHOP)).thenReturn(Optional.of(new Settings(6, 50, from, null)));
        assertThat(loyalty.standing(SHOP, NOW).state()).isEqualTo(Loyalty.State.HONOUR);
        verify(store).offPro(SHOP, Instant.parse("2026-12-17T18:30:00Z"));
        Instant left = NOW.minus(Duration.ofDays(29));
        when(store.settings(SHOP)).thenReturn(Optional.of(new Settings(6, 50, from, left)));
        assertThat(loyalty.standing(SHOP, NOW).state()).isEqualTo(Loyalty.State.HONOUR);
        when(store.settings(SHOP)).thenReturn(Optional.of(new Settings(6, 50, from, NOW.minus(Duration.ofDays(30)))));
        assertThat(loyalty.standing(SHOP, NOW).state()).as("30 days are over").isEqualTo(Loyalty.State.OFF);
        // Never on Pro
        when(store.settings(SHOP)).thenReturn(Optional.empty());
        assertThat(loyalty.standing(SHOP, NOW).state()).isEqualTo(Loyalty.State.OFF);
        // Within the 30 days a reward is still given, but nothing new is earned
        when(store.settings(SHOP)).thenReturn(Optional.of(new Settings(6, 50, from, left)));
        when(store.openReward(SHOP, WHO, true)).thenReturn(Optional.of(earned(50)));
        assertThat(loyalty.price(SHOP, WHO, List.of(line("Haircut", 15_000, null)), NOW).total()).isEqualTo(7_500);
        verify(store, never()).earn(any(), any(), anyInt(), any());
    }

    @Test
    void theThirtyDaysKeepTheClockTimeAndCloseExactlyThirtyDaysAfterPro() {
        Instant left = Instant.parse("2027-01-10T03:30:00Z");   // 9:00 AM India time
        Settings s = new Settings(6, 50, left.minus(Duration.ofDays(90)), left);
        assertThat(Loyalty.windowClosed(s, left.plus(Duration.ofDays(30)).minusSeconds(1))).isFalse();
        assertThat(Loyalty.windowClosed(s, left.plus(Duration.ofDays(30)))).isTrue();
        assertThat(Loyalty.windowClosed(s, left.plus(Duration.ofDays(30)).plusSeconds(1))).isTrue();
        assertThat(Loyalty.windowClosed(new Settings(6, 50, left, null), left.plus(Duration.ofDays(400)))).isFalse();
    }

    @Test
    void oneRuleSaysWhetherAnEarnedRewardIsStillGiven() {
        // G6 (Loyalty.shown, for the free times and rewardToShow alike), with F1 and F6
        Instant from = NOW.minus(Duration.ofDays(90));
        Instant earned = NOW.minus(Duration.ofDays(50));
        java.util.function.BooleanSupplier never = () -> {
            throw new AssertionError("the plan isn't asked here");
        };
        assertThat(Loyalty.shown(from, null, null, earned, NOW, never)).as("on Pro").isTrue();
        assertThat(Loyalty.shown(from, NOW.minus(Duration.ofDays(30)).plusSeconds(1), null, earned, NOW, never))
                .as("left 30 days less a second ago").isTrue();
        assertThat(Loyalty.shown(from, NOW.minus(Duration.ofDays(30)), null, earned, NOW, never))
                .as("left 30 days ago").isFalse();
        assertThat(Loyalty.shown(from, NOW.minus(Duration.ofDays(40)), null, NOW.minus(Duration.ofDays(39)), NOW,
                never)).as("F6: earned after it left, the 30 days over").isFalse();
        assertThat(Loyalty.shown(from, null, earned.plusSeconds(1), earned, NOW, never))
                .as("F1: earned before expired_before").isFalse();
        assertThat(Loyalty.shown(from, null, earned, earned, NOW, never)).as("earned at the mark").isTrue();
        assertThat(Loyalty.shown(null, null, null, earned, NOW, () -> true)).as("never seen on Pro: the plan")
                .isTrue();
        assertThat(Loyalty.shown(null, null, null, earned, NOW, () -> false)).isFalse();
    }

    @Test
    void theOwnersRuleIsFourToTenVisitsAndTenToHundredPercentOnProOnly() {
        assertThatThrownBy(() -> loyalty.change(OWNER, 3, 50)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getCode()).isEqualTo("VALIDATION_FAILED");
            assertThat(e.getDetails()).containsOnlyKeys("every");
        });
        assertThatThrownBy(() -> loyalty.change(OWNER, 12, 120)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getDetails()).containsOnlyKeys("every", "percent"));
        assertThatThrownBy(() -> loyalty.change(OWNER, 6, 5)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getDetails()).containsOnlyKeys("percent"));
        assertThatThrownBy(() -> loyalty.change(OWNER, null, 50)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getDetails()).containsOnlyKeys("every"));
        when(features.pro(SHOP)).thenReturn(false);
        when(store.settings(SHOP)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> loyalty.change(OWNER, 8, 50)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus().value()).isEqualTo(409);
            assertThat(e.getCode()).isEqualTo("PLAN_FEATURE");
        });
        verify(store, never()).saveRule(any(), anyInt(), anyInt(), any(), any());
    }

    @Test
    void theLastDayIsTheWholeDayBeforeTheEnd() {
        Instant midnight = Instant.parse("2026-12-27T18:30:00Z");   // 28 Dec, 00:00 in India
        assertThat(Loyalty.endOfDay(midnight.minusSeconds(1))).isEqualTo(midnight);
        assertThat(Loyalty.endOfDay(midnight.minus(Duration.ofHours(24)).plusSeconds(1))).isEqualTo(midnight);
        assertThat(Loyalty.endOfDay(midnight)).as("the day is over").isEqualTo(midnight);
        // Switched off on 27 December: until 26 January
        assertThat(Loyalty.lastDay(midnight.plus(Loyalty.HONOUR))).isEqualTo("2027-01-26");
        assertThat(Loyalty.lastDay(null)).isNull();
    }

    @Test
    void switchedOffIsAskedBeforeThePlan() {
        when(features.pro(SHOP)).thenReturn(true);
        Instant from = NOW.minus(Duration.ofDays(90));
        when(store.settings(SHOP)).thenReturn(Optional.of(new Settings(6, 50, from, NOW.plusSeconds(60), NOW, null)));
        assertThat(loyalty.standing(SHOP, NOW).state()).isEqualTo(Loyalty.State.HONOUR);
        assertThat(loyalty.standing(SHOP, NOW.plus(Duration.ofDays(31))).state()).isEqualTo(Loyalty.State.OFF);
        verify(store, never()).onPro(any(), any());
        // On again: the plan decides
        when(store.settings(SHOP)).thenReturn(Optional.of(new Settings(6, 50, NOW, null, from, NOW)));
        assertThat(loyalty.standing(SHOP, NOW).state()).isEqualTo(Loyalty.State.PRO);
    }

    @Test
    void aVisitDoneWhileItWasOffIsKnownAlsoAfterwards() {
        Settings again = new Settings(6, 50, NOW, null, NOW.minusSeconds(100), NOW);
        assertThat(again.doneWhileOff(NOW.minusSeconds(101))).as("done before the tap").isFalse();
        assertThat(again.doneWhileOff(NOW.minusSeconds(100))).isTrue();
        assertThat(again.doneWhileOff(NOW.minusSeconds(1))).isTrue();
        assertThat(again.doneWhileOff(NOW)).isFalse();
        assertThat(new Settings(6, 50, NOW, null).doneWhileOff(NOW)).isFalse();
    }

    @Test
    void countedSinceIsLeftOutWhenOlderVisitsCountOn() {
        Counted old = new Counted(NOW.minus(Duration.ofDays(40)), false);
        Counted fresh = new Counted(NOW.minus(Duration.ofDays(2)), false);
        Instant start = NOW.minus(Duration.ofDays(10));
        assertThat(Loyalty.countedSince(start, null, List.of(fresh), NOW)).isEqualTo("2026-12-07");
        assertThat(Loyalty.countedSince(start, null, List.of(), NOW)).isEqualTo("2026-12-07");
        assertThat(Loyalty.countedSince(start, null, List.of(fresh, old), NOW)).as("it came back").isNull();
        assertThat(Loyalty.countedSince(start, NOW.minus(Duration.ofDays(5)), List.of(fresh), NOW))
                .isEqualTo("2026-12-12");
    }

    // ---------- helpers ----------

    private void onPro(int every, int percent) {
        when(features.pro(SHOP)).thenReturn(true);
        when(store.settings(SHOP)).thenReturn(Optional.of(new Settings(every, percent, NOW.minus(Duration.ofDays(5)),
                null)));
        when(store.visitsAfter(eq(SHOP), eq(WHO), any(), anyInt())).thenReturn(List.of());
    }

    private static Reward earned(int percent) {
        return new Reward(UUID.randomUUID(), SHOP, WHO, percent, "EARNED", NOW.minus(Duration.ofDays(3)), null);
    }

    private static BookedService line(String name, long paise, Long list) {
        return new BookedService(UUID.randomUUID(), name, 30, paise, false, list == null ? null : UUID.randomUUID(),
                list);
    }
}
