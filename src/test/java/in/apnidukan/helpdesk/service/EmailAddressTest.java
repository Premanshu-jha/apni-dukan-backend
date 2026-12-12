package in.apnidukan.helpdesk.service;

import in.apnidukan.common.error.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The sender's address support types on "New ticket from an email" (TicketService.emailAddress). */
class EmailAddressTest {

    @Test
    void anAddressIsKeptTrimmedInLowerCase() {
        assertThat(TicketService.emailAddress("  Vikram.S@Gmail.com ")).isEqualTo("vikram.s@gmail.com");
        assertThat(TicketService.emailAddress("a+tag@mail.example.co.in")).isEqualTo("a+tag@mail.example.co.in");
    }

    @Test
    void anythingThatIsNotOneAddressIsRefusedNamingTheField() {
        for (String bad : new String[] {null, "", "  ", "vikram", "@gmail.com", "vikram@", "a@b", "a@.com", "a@b.",
                "two@@gmail.com", "a@b@c.com", "Vikram <v@gmail.com>", "v@gmail.com, w@gmail.com", "v @gmail.com",
                "v@gmail.com;", "\"v\"@gmail.com", "विक्रम@gmail.com", "x".repeat(250) + "@g.co"}) {
            assertThatThrownBy(() -> TicketService.emailAddress(bad)).as(String.valueOf(bad))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getCode()).isEqualTo("VALIDATION_FAILED");
                        assertThat(e.getDetails()).containsKey("email");
                    });
        }
    }
}
