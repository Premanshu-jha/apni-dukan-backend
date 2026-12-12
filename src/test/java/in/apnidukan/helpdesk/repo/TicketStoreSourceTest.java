package in.apnidukan.helpdesk.repo;

import in.apnidukan.helpdesk.domain.TicketSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A saved source this version doesn't know (after a rollback) reads as EMAIL instead of failing. */
class TicketStoreSourceTest {

    @Test
    void knownSourcesReadAsThemselvesAndUnknownOnesAsEmail() {
        for (TicketSource s : TicketSource.values()) {
            assertThat(TicketStore.source(s.name())).isEqualTo(s);
        }
        assertThat(TicketStore.source("EMAIL_MANUAL")).isEqualTo(TicketSource.EMAIL_MANUAL);
        assertThat(TicketStore.source("SOMETHING_NEW")).isEqualTo(TicketSource.EMAIL);
        assertThat(TicketStore.source("whatsapp")).isEqualTo(TicketSource.EMAIL);
        assertThat(TicketStore.source(null)).isEqualTo(TicketSource.EMAIL);
    }
}
