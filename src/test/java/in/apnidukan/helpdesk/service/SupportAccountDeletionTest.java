package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.AccountDeletions;
import in.apnidukan.common.context.OwnedShops;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.domain.TicketStatus;
import in.apnidukan.helpdesk.repo.AccountDeletionLog;
import in.apnidukan.helpdesk.repo.TicketStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** M13.8: while the hourly count can't be checked (Redis down), checks and deletions are refused, never let through. */
class SupportAccountDeletionTest {

    @Test
    void redisDownAnswers503AndDeletesNothing() {
        UUID admin = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-17T06:30:00Z");
        Ticket ticket = new Ticket(UUID.randomUUID(), 1043, TicketSource.CUSTOMER, TicketStatus.OPEN, "Delete me",
                customer, null, null, null, now, now, null, 0, true, null, false, false, null, false, null, null, null);
        TicketStore tickets = mock(TicketStore.class);
        when(tickets.find(ticket.id())).thenReturn(Optional.of(ticket));
        UserDirectory users = mock(UserDirectory.class);
        when(users.teamRole(admin)).thenReturn(TeamRole.SUPER_ADMIN);
        RateLimiter limits = mock(RateLimiter.class);
        when(limits.tryHit(anyString(), anyInt(), any())).thenThrow(new RedisConnectionFailureException("down"));
        AccountDeletions accounts = mock(AccountDeletions.class);
        OwnedShops shops = mock(OwnedShops.class);
        AccountDeletionLog log = mock(AccountDeletionLog.class);
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        SupportAccountDeletion service = new SupportAccountDeletion(tickets, users, accounts, shops, log, limits,
                transactions, Clock.fixed(now, ZoneOffset.UTC));

        for (Runnable call : new Runnable[] {() -> service.check(admin, ticket.id()),
                () -> service.delete(admin, ticket.id(), customer)}) {
            assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.getStatus().value()).isEqualTo(503);
                assertThat(e.getCode()).isEqualTo("SERVICE_BUSY");
                assertThat(e.getRetryAfterSeconds()).isEqualTo(5L);
            });
        }
        // Nothing closed, nothing deleted, nothing logged, no transaction even started
        verifyNoInteractions(accounts, shops, log, transactions);
    }
}
