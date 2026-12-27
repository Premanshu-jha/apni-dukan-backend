package in.apnidukan.salon.domain;

import in.apnidukan.salon.domain.PriceGroupState.Change;
import in.apnidukan.salon.domain.PriceGroupState.Step;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static in.apnidukan.common.context.PriceGroup.HIGHER;
import static in.apnidukan.common.context.PriceGroup.MID;
import static in.apnidukan.common.context.PriceGroup.POCKET;
import static org.assertj.core.api.Assertions.assertThat;

/** How a group moves: at once for 7 days, then after 30. */
class PriceGroupStateTest {

    private static final Instant LIVE = Instant.parse("2026-12-26T04:30:00Z");
    private static final Instant SETTLED = LIVE.plus(Duration.ofDays(7));

    private final PriceGroupState pocket = PriceGroupState.first(POCKET, false, LIVE).state();

    @Test
    void itFollowsAtOnceUntilTheLastMomentOfTheSevenDaysAndNotAfter() {
        Step before = pocket.with(MID, null, SETTLED.minusMillis(1));
        assertThat(before.change()).isEqualTo(Change.FOLLOWED);
        assertThat(before.state().group()).isEqualTo(MID);
        Step after = pocket.with(MID, null, SETTLED);
        assertThat(after.change()).isEqualTo(Change.NONE);
        assertThat(after.state().group()).isEqualTo(POCKET);
        assertThat(after.state().next()).isEqualTo(MID);
        assertThat(after.state().movesAt()).isEqualTo(SETTLED.plus(Duration.ofDays(30)));
    }

    @Test
    void afterThatItMovesWhenTheNewPricesStoodForThirtyDaysToTheMoment() {
        PriceGroupState moving = pocket.with(MID, null, SETTLED).state();
        Instant due = SETTLED.plus(Duration.ofDays(30));
        assertThat(moving.with(MID, SETTLED, due.minusMillis(1)).change()).isEqualTo(Change.NONE);
        Step moved = moving.with(MID, SETTLED, due);
        assertThat(moved.change()).isEqualTo(Change.MOVED);
        assertThat(moved.state().group()).isEqualTo(MID);
        assertThat(moved.state().moving()).isFalse();
    }

    @Test
    void pricesPutBackEndItAndAnotherGroupStartsAgain() {
        PriceGroupState moving = pocket.with(MID, null, SETTLED).state();
        Instant later = SETTLED.plus(Duration.ofDays(20));
        assertThat(moving.with(POCKET, null, later).state().moving()).isFalse();
        PriceGroupState other = moving.with(HIGHER, null, later).state();
        assertThat(other.next()).isEqualTo(HIGHER);
        assertThat(other.nextSince()).isEqualTo(later);
        // The same group again, another price: the days go on
        assertThat(moving.with(MID, null, later).state().nextSince()).isEqualTo(SETTLED);
        // To none, too
        assertThat(pocket.with(null, null, later).state().movesAt()).isEqualTo(later.plus(Duration.ofDays(30)));
    }

    @Test
    void theHistorySaysSinceWhenForAChangeNobodyToldUsOf() {
        PriceGroupState settled = pocket.with(POCKET, null, SETTLED).state();
        Instant changed = SETTLED.plus(Duration.ofDays(1));
        Instant now = changed.plus(Duration.ofDays(3));
        assertThat(settled.with(MID, changed, now).state().nextSince()).isEqualTo(changed);
        assertThat(settled.with(MID, changed, changed.plus(Duration.ofDays(31))).change()).isEqualTo(Change.MOVED);
        // The prices are older than our last look: not they changed, but the salon's kind or our ranges. 30 days from now
        assertThat(settled.with(MID, SETTLED.minus(Duration.ofDays(200)), now).state().nextSince()).isEqualTo(now);
        // Broken off in between, by the history: from then
        PriceGroupState moving = settled.with(MID, null, changed).state();
        assertThat(moving.with(MID, now, now).state().nextSince()).isEqualTo(now);
    }

    @Test
    void aSalonWithoutAGroupGetsOneAsSoonAsItHasTheServices() {
        PriceGroupState none = PriceGroupState.first(null, false, LIVE).state();
        Step step = none.with(MID, null, SETTLED.plus(Duration.ofDays(100)));
        assertThat(step.change()).isEqualTo(Change.FOLLOWED);
        assertThat(step.state().group()).isEqualTo(MID);
    }

    @Test
    void whatOurTeamSetStaysWhileThePricesSayTheSameAndThenGoesTheUsualWay() {
        PriceGroupState held = pocket.corrected(MID, POCKET, LIVE);
        assertThat(held.with(POCKET, null, SETTLED).state().group()).isEqualTo(MID);
        assertThat(held.with(POCKET, null, SETTLED).state().moving()).isFalse();
        PriceGroupState moving = held.with(HIGHER, null, SETTLED).state();
        assertThat(moving.group()).isEqualTo(MID);
        assertThat(moving.with(POCKET, null, SETTLED.plusSeconds(60)).state().moving()).isFalse();   // put back
        PriceGroupState moved = moving.with(HIGHER, null, SETTLED.plus(Duration.ofDays(30))).state();
        assertThat(moved.group()).isEqualTo(HIGHER);
        assertThat(moved.held()).isFalse();
        assertThat(pocket.corrected(POCKET, POCKET, LIVE).held()).isFalse();
        // Set to none: a later change doesn't undo that at once
        assertThat(pocket.corrected(null, POCKET, LIVE).with(MID, null, SETTLED).state().group()).isNull();
    }

    @Test
    void correctedBeforeItWasLiveItsSevenDaysStartWithTheApproval() {
        PriceGroupState early = new PriceGroupState(POCKET, PriceGroupState.NOT_LIVE, null, null, false, null, true, LIVE)
                .corrected(MID, POCKET, LIVE);
        Step approved = early.with(POCKET, null, SETTLED);
        assertThat(approved.change()).isEqualTo(Change.FIRST);
        assertThat(approved.state().group()).isEqualTo(MID);
        assertThat(approved.state().followsUntil()).isEqualTo(SETTLED.plus(Duration.ofDays(7)));
        assertThat(approved.state().levelCard()).isTrue();
        assertThat(early.with(HIGHER, null, SETTLED).state().group()).isEqualTo(HIGHER);   // other prices since
    }
}
