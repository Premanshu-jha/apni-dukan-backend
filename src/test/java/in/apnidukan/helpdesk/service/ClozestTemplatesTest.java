package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.WhatsAppTemplates;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Neha's L4: a gateway's 502 or 504 in front of 360dialog may come after the message was passed on, so it counts as
 * "no answer" (UNKNOWN, never sent again), as status 0 and a 200 without an id do; a clear refusal doesn't.
 */
class ClozestTemplatesTest {

    @Test
    void a502Or504IsNoClearAnswerAndAClearRefusalIsNot() {
        for (int status : new int[] {0, 200, 502, 504}) {
            WhatsAppTemplates.Failed f = ClozestTemplates.failed(
                    new WhatsAppProvider.ProviderException(status, null, true));
            assertThat(f.unknown()).as("HTTP " + status).isTrue();
        }
        for (int status : new int[] {400, 401, 429, 500, 503}) {
            WhatsAppTemplates.Failed f = ClozestTemplates.failed(
                    new WhatsAppProvider.ProviderException(status, null, status >= 429));
            assertThat(f.unknown()).as("HTTP " + status).isFalse();
        }
        assertThat(ClozestTemplates.failed(new WhatsAppProvider.ProviderException(504, null, true)).reason())
                .isEqualTo("HTTP_504");
    }
}
