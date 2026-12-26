package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.files.EmailedFiles;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.SupportEmails;
import in.apnidukan.helpdesk.repo.TicketStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every row a claim returns is handled, one by one: a database error on one is logged and the others still go; if the
 * loop stops anyway (an Error), the rows it didn't reach are given back at once. For the email job, the WhatsApp send
 * job and the WhatsApp inbox workers.
 */
class ClaimedRowsTest {

    private static final Instant NOW = Instant.parse("2026-12-12T06:30:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final UUID TICKET = UUID.randomUUID();

    // ---------------- ticket emails ----------------

    private static TicketStore.Outgoing email(UUID id) {
        return new TicketStore.Outgoing(id, TICKET, id + "@test.in", "Subject", "Body", 1, false);
    }

    @Test
    void aDatabaseErrorOnTheSecondEmailStillSendsTheThird() {
        TicketStore store = mock(TicketStore.class);
        SupportEmails emails = mock(SupportEmails.class);
        TicketEmailJob job = new TicketEmailJob(store, emails, mock(JobLeases.class), CLOCK, false);
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        UUID three = UUID.randomUUID();
        doThrow(new IllegalStateException("database down")).when(store).markSent(eq(two), any());

        assertThat(job.sendAll(List.of(email(one), email(two), email(three)))).isEqualTo(2);
        verify(store).markSent(eq(one), any());
        verify(store).markSent(eq(three), any());
        verify(emails).send(eq(three.toString()), anyString(), anyString(), anyString(), anyString(), eq(false));
        verify(store, never()).releaseEmails(any());
    }

    @Test
    void anErrorOnTheSecondEmailGivesTheThirdBack() {
        TicketStore store = mock(TicketStore.class);
        SupportEmails emails = mock(SupportEmails.class);
        TicketEmailJob job = new TicketEmailJob(store, emails, mock(JobLeases.class), CLOCK, false);
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        UUID three = UUID.randomUUID();
        doThrow(new AssertionError("stopped")).when(emails)
                .send(eq(two.toString()), anyString(), anyString(), anyString(), anyString(), eq(false));

        assertThatThrownBy(() -> job.sendAll(List.of(email(one), email(two), email(three))))
                .isInstanceOf(AssertionError.class);
        verify(store).markSent(eq(one), any());
        verify(emails, never()).send(eq(three.toString()), anyString(), anyString(), anyString(), anyString(), eq(false));
        verify(store).releaseEmails(List.of(three));
    }

    // ---------------- WhatsApp sends ----------------

    private static WhatsAppStore.Outgoing message(UUID id, UUID ticket) {
        return new WhatsAppStore.Outgoing(id, ticket, "919848012345", "REPLY", "Hello", null, "en", "CLZ-1001", 1,
                NOW);
    }

    private static WhatsAppSendJob sendJob(WhatsAppStore store, TicketStore tickets) {
        return new WhatsAppSendJob(store, tickets, mock(WhatsAppProvider.class), mock(WhatsAppSettings.class),
                mock(FileRefs.class), mock(JobLeases.class), mock(UserDirectory.class),
                TransactionOperations.withoutTransaction(), CLOCK, false);
    }

    @Test
    void aDatabaseErrorOnTheSecondWhatsAppMessageStillHandlesTheThird() {
        WhatsAppStore store = mock(WhatsAppStore.class);
        TicketStore tickets = mock(TicketStore.class);
        UUID secondTicket = UUID.randomUUID();
        // Rows 1 and 3: their ticket is gone, so each is cancelled (handled); row 2: the lookup fails
        when(tickets.find(secondTicket)).thenThrow(new IllegalStateException("database down"));
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        UUID three = UUID.randomUUID();

        sendJob(store, tickets).sendAll(List.of(message(one, TICKET), message(two, secondTicket),
                message(three, TICKET)), 0);
        verify(store).cancel(one, "RECIPIENT_CHANGED");
        verify(store).cancel(three, "RECIPIENT_CHANGED");
        verify(store, never()).cancel(eq(two), anyString());
        verify(store, never()).releaseClaims(any());
    }

    @Test
    void anErrorOnTheSecondWhatsAppMessageGivesTheThirdBack() {
        WhatsAppStore store = mock(WhatsAppStore.class);
        TicketStore tickets = mock(TicketStore.class);
        UUID secondTicket = UUID.randomUUID();
        when(tickets.find(secondTicket)).thenThrow(new AssertionError("stopped"));
        UUID one = UUID.randomUUID();
        UUID three = UUID.randomUUID();

        assertThatThrownBy(() -> sendJob(store, tickets).sendAll(List.of(message(one, TICKET),
                message(UUID.randomUUID(), secondTicket), message(three, TICKET)), 0))
                .isInstanceOf(AssertionError.class);
        verify(store).cancel(one, "RECIPIENT_CHANGED");
        verify(store, never()).cancel(eq(three), anyString());
        verify(store).releaseClaims(List.of(three));
    }

    // ---------------- WhatsApp inbox ----------------

    private static WhatsAppStore.Claimed event(String id) {
        return new WhatsAppStore.Claimed(id, "OTHER", "sender-" + id, NOW, "{}", 1);
    }

    private static WhatsAppInbox inbox(WhatsAppStore store) {
        return new WhatsAppInbox(store, mock(TicketService.class), mock(WhatsAppProvider.class),
                mock(EmailedFiles.class), mock(WhatsAppSettings.class), TransactionOperations.withoutTransaction(),
                CLOCK, false);
    }

    @Test
    void aDatabaseErrorOnTheSecondEventStillHandlesTheThird() {
        WhatsAppStore store = mock(WhatsAppStore.class);
        // Row 2: marking it done fails, and so does recording that it is tried again
        doThrow(new IllegalStateException("database down")).when(store).inboxDone(eq("b"), any());
        doThrow(new IllegalStateException("database down")).when(store).inboxRetryAt(eq("b"), any(), anyBoolean());

        assertThat(inbox(store).handleAll(List.of(event("a"), event("b"), event("c")))).isEqualTo(2);
        verify(store).inboxDone(eq("a"), any());
        verify(store).inboxDone(eq("c"), any());
        verify(store, never()).releaseInbox(any());
    }

    @Test
    void anErrorOnTheSecondEventGivesTheThirdBack() {
        WhatsAppStore store = mock(WhatsAppStore.class);
        doThrow(new AssertionError("stopped")).when(store).inboxDone(eq("b"), any());

        assertThatThrownBy(() -> inbox(store).handleAll(List.of(event("a"), event("b"), event("c"))))
                .isInstanceOf(AssertionError.class);
        verify(store).inboxDone(eq("a"), any());
        verify(store, never()).inboxDone(eq("c"), any());
        verify(store).releaseInbox(List.of("c"));
    }
}
