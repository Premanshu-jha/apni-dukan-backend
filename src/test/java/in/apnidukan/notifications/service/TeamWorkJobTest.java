package in.apnidukan.notifications.service;

import in.apnidukan.common.notify.Notifications.Notice;
import in.apnidukan.common.notify.TeamWork;
import in.apnidukan.notifications.repo.TeamDeviceStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** One round of the team's notifications without a database: grouping, and one module in trouble. */
class TeamWorkJobTest {

    private static final UUID NEHA = new UUID(0, 1);
    private final TeamDeviceStore store = mock(TeamDeviceStore.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final List<String> told = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(store.people(any())).thenReturn(Map.of(NEHA, false));
        when(store.told(any())).thenAnswer(call -> new HashMap<>());
        doAnswer(call -> {
            List<Notice> notices = call.getArgument(0);
            notices.forEach(n -> told.add(n.title()));
            return null;
        }).when(notifications).queueAll(anyList());
    }

    @Test
    void threeAtOnceAreThreeAndFourAreOne() {
        assertThat(round(new Work("TEAM_A", 3))).isEqualTo(3);
        assertThat(told).containsExactly("Thing 1", "Thing 2", "Thing 3");
        told.clear();
        assertThat(round(new Work("TEAM_A", 4))).isEqualTo(1);
        assertThat(told).containsExactly("4 things");
    }

    @Test
    void oneModuleInTroubleNeverSilencesTheOthers() {
        Work broken = new Work("TEAM_B", 1) {
            @Override
            public List<Item> waiting(Team team, Instant now) {
                throw new IllegalStateException("down");
            }
        };
        assertThat(round(new Work("TEAM_A", 1), broken, new Work("TEAM_C", 2))).isEqualTo(3);
        assertThat(told).containsExactly("Thing 1", "Thing 1", "Thing 2");
    }

    @Test
    void whatIsToldLaterIsntRememberedAsTold() {
        Work later = new Work("TEAM_A", 2) {
            @Override
            public List<Item> waiting(Team team, Instant now) {
                return super.waiting(team, now).stream().map(i -> new Item(i.userId(), i.kind(), i.item(), i.mark(), i.readUpTo(), i.known(),
                        i.title(), i.body(), i.url(), true)).toList();
            }
        };
        assertThat(round(later)).isZero();
        org.mockito.Mockito.verify(store).remember(org.mockito.ArgumentMatchers.eq(Map.of()), any());
        assertThat(round(new Work("TEAM_A", 2))).as("once it may be told").isEqualTo(2);
    }

    private int round(TeamWork... work) {
        return new TeamWorkJob(List.of(work), store, notifications, null, TransactionOperations.withoutTransaction(),
                Clock.fixed(Instant.parse("2026-12-19T06:30:00Z"), ZoneOffset.UTC), true).runOnce();
    }

    private static class Work implements TeamWork {
        private final String kind;
        private final int many;

        Work(String kind, int many) {
            this.kind = kind;
            this.many = many;
        }

        @Override
        public Set<String> kinds() {
            return Set.of(kind);
        }

        @Override
        public List<Item> waiting(Team team, Instant now) {
            return IntStream.rangeClosed(1, many).mapToObj(i -> new Item(NEHA, kind, "i" + i, 1, 0, false, "Thing " + i,
                    "Body", "/x")).toList();
        }

        @Override
        public Summary summary(String of, int count) {
            return new Summary(count + " things", "Body", "/x");
        }
    }
}
