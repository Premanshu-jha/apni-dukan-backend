package in.apnidukan.shops.service;

import in.apnidukan.common.notify.TeamWork.Item;
import in.apnidukan.common.notify.TeamWork.Team;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The super admins' payment notifications: one for refunds and cancels, one for the By hand list. */
class PaymentTeamWorkTest {

    private static final Instant NOW = Instant.parse("2026-12-19T06:30:00Z");

    private final SubscriptionAdmin payments = mock(SubscriptionAdmin.class);
    private final PaymentTeamWork work = new PaymentTeamWork(payments);
    private final UUID boss = UUID.randomUUID();
    private final UUID neha = UUID.randomUUID();

    @Test
    void superAdminsAreToldHowManyAndAgainOnlyWhenThereAreMore() {
        when(payments.waitingNow()).thenReturn(new SubscriptionAdmin.Waiting(2, 1, 1));
        List<Item> items = work.waiting(new Team(Set.of(boss, neha), Set.of(boss)), NOW);
        assertThat(items).extracting(Item::userId).containsOnly(boss);
        assertThat(items).extracting(Item::kind).containsExactly("TEAM_REFUNDS", "TEAM_BY_HAND");
        assertThat(items).extracting(Item::body).containsExactly("3 refunds or cancels aren't going through.",
                "1 payment needs a person.");
        // The same thing with a higher mark when there are more: told again whatever was told before
        assertThat(items).extracting(Item::mark).containsExactly(3L, 1L);
        assertThat(items).allMatch(i -> i.item().equals("all") && i.readUpTo() == Long.MAX_VALUE && !i.known());
    }

    @Test
    void nothingWaitingOrNoSuperAdminIsNothing() {
        assertThat(work.waiting(new Team(Set.of(neha), Set.of()), NOW)).isEmpty();
        verifyNoInteractions(payments);
        when(payments.waitingNow()).thenReturn(new SubscriptionAdmin.Waiting(0, 0, 0));
        assertThat(work.waiting(new Team(Set.of(boss), Set.of(boss)), NOW)).isEmpty();
    }
}
