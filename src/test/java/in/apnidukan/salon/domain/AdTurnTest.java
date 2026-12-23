package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Whose ad a person gets: fair to every salon, the same on every server. */
class AdTurnTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);
    private static final Instant NOW = Instant.parse("2026-12-24T06:30:00Z");
    private static final Random RANDOM = new Random(7);
    private static final UUID ASHA = id();

    @Test
    void everySalonHasTheSameChance() {
        List<AdTurn> salons = IntStream.range(0, 10).mapToObj(i -> new AdTurn(id(), null)).toList();
        Map<UUID, Integer> first = new HashMap<>();
        for (int i = 0; i < 20_000; i++) {
            first.merge(home(salons, id(), TODAY).get(0), 1, Integer::sum);
        }
        // 2,000 each; five times the usual spread (42) either way
        assertThat(first).hasSize(10);
        assertThat(first.values()).allSatisfy(n -> assertThat(n).isBetween(1_790, 2_210));
        // The same for one person over many days
        Map<UUID, Integer> days = new HashMap<>();
        for (int i = 0; i < 20_000; i++) {
            days.merge(home(salons, ASHA, TODAY.plusDays(i)).get(0), 1, Integer::sum);
        }
        assertThat(days.values()).allSatisfy(n -> assertThat(n).isBetween(1_790, 2_210));
    }

    @Test
    void everyServerSaysTheSameAllDay() {
        List<AdTurn> salons = new ArrayList<>(IntStream.range(0, 30).mapToObj(i -> new AdTurn(id(), null)).toList());
        List<UUID> one = home(salons, ASHA, TODAY);
        Collections.shuffle(salons, RANDOM);
        assertThat(home(salons, ASHA, TODAY)).isEqualTo(one);
        assertThat(home(salons, ASHA, TODAY.plusDays(1))).as("another order tomorrow").isNotEqualTo(one);
    }

    @Test
    void everybodyIsSeenOnceBeforeAnybodyIsSeenTwice() {
        List<UUID> salons = IntStream.range(0, 7).mapToObj(i -> id()).toList();
        Map<UUID, Instant> seen = new HashMap<>();
        List<UUID> shown = new ArrayList<>();
        for (int day = 0; day < 21; day++) {
            List<AdTurn> turns = salons.stream().map(s -> new AdTurn(s, seen.get(s))).toList();
            UUID ad = home(turns, ASHA, TODAY.plusDays(day)).get(0);
            shown.add(ad);
            seen.put(ad, NOW.plus(Duration.ofDays(day)));
        }
        assertThat(shown.subList(0, 7)).containsExactlyInAnyOrderElementsOf(salons);
        assertThat(shown.subList(7, 14)).as("then the one seen longest ago").isEqualTo(shown.subList(0, 7));
        assertThat(shown.subList(14, 21)).isEqualTo(shown.subList(0, 7));
    }

    @Test
    void todaysStaysTillMidnightAndTheFirstTwoOfTheListComeLast() {
        AdTurn yesterday = new AdTurn(id(), NOW.minus(Duration.ofDays(1)));
        AdTurn today = new AdTurn(id(), NOW);
        AdTurn never = new AdTurn(id(), null);
        List<AdTurn> all = List.of(yesterday, never, today);
        assertThat(home(all, ASHA, TODAY)).containsExactly(today.shopId(), never.shopId(), yesterday.shopId());
        assertThat(home(all, ASHA, TODAY.plusDays(1))).containsExactly(never.shopId(), yesterday.shopId(), today.shopId());
        assertThat(AdTurn.home(all, ASHA, TODAY, Set.of(today.shopId(), never.shopId())).stream().map(AdTurn::shopId))
                .containsExactly(yesterday.shopId(), today.shopId(), never.shopId());
        assertThat(AdTurn.home(List.of(today), ASHA, TODAY, Set.of(today.shopId()))).as("the only one").hasSize(1);
    }

    @Test
    void theListHasTheUnseenFirstThenTheLastSeen() {
        AdTurn older = new AdTurn(id(), NOW.minus(Duration.ofDays(9)));
        AdTurn newer = new AdTurn(id(), NOW);
        List<AdTurn> never = List.of(new AdTurn(id(), null), new AdTurn(id(), null), new AdTurn(id(), null));
        List<AdTurn> all = new ArrayList<>(List.of(older, newer));
        all.addAll(never);
        List<UUID> list = all.stream().sorted(AdTurn.list(ASHA, TODAY)).map(AdTurn::shopId).toList();
        assertThat(list.subList(0, 3)).as("in Home's order").isEqualTo(home(never, ASHA, TODAY));
        assertThat(list.subList(3, 5)).containsExactly(newer.shopId(), older.shopId());
    }

    /** Midnight in India: 18:30 UTC. */
    @Test
    void theDayEndsAtMidnightInIndia() {
        UUID shown = id();
        UUID other = id();
        List<AdTurn> turns = List.of(new AdTurn(shown, Instant.parse("2026-12-24T18:20:00Z")), new AdTurn(other, null));
        assertThat(home(turns, ASHA, TODAY).get(0)).as("23:55, seen at 23:50").isEqualTo(shown);
        assertThat(home(turns, ASHA, TODAY.plusDays(1)).get(0)).as("0:10").isEqualTo(other);
        List<AdTurn> early = List.of(new AdTurn(shown, Instant.parse("2026-12-23T18:40:00Z")), new AdTurn(other, null));
        assertThat(home(early, ASHA, TODAY).get(0)).as("seen at 0:10 today").isEqualTo(shown);
    }

    private static List<UUID> home(List<AdTurn> all, UUID person, LocalDate day) {
        return AdTurn.home(all, person, day, Set.of()).stream().map(AdTurn::shopId).toList();
    }

    private static UUID id() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return UUID.nameUUIDFromBytes(bytes);
    }
}
