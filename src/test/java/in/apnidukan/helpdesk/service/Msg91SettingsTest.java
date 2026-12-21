package in.apnidukan.helpdesk.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What WHATSAPP_PROVIDER=msg91 needs to start, and how the webhook's secrets are compared. */
class Msg91SettingsTest {

    private static final String URL = Msg91Settings.DEFAULT_URL;
    private static final String SECRET = "a".repeat(32);
    private static final String OLD = "b".repeat(40);

    @Test
    void msg91RefusesToStartWithoutWhatItNeedsOrBesideTheSupportNumbersWebhook() {
        assertThatThrownBy(() -> new Msg91Settings("msg91", true, "919000000001", "key", URL, SECRET, ""))
                .hasMessageContaining("WHATSAPP_ENABLED");
        assertThatThrownBy(() -> new Msg91Settings("msg91", false, "", "key", URL, SECRET, ""))
                .hasMessageContaining("WHATSAPP_INTEGRATED_NUMBER");
        assertThatThrownBy(() -> new Msg91Settings("msg91", false, "919000000001", " ", URL, SECRET, ""))
                .hasMessageContaining("WHATSAPP_AUTH_VALUE");
        assertThatThrownBy(() -> new Msg91Settings("msg91", false, "919000000001", "key", "http://api.msg91.com/x",
                SECRET, "")).hasMessageContaining("https");
        assertThatThrownBy(() -> new Msg91Settings("msg91", false, "919000000001", "key", URL, "short", ""))
                .hasMessageContaining("32");
        assertThatThrownBy(() -> new Msg91Settings("other", false, "", "", URL, "", ""))
                .hasMessageContaining("cloud or msg91");
        // Today's provider needs none of it
        assertThat(new Msg91Settings("cloud", true, "", "", URL, "", "").on()).isFalse();
        assertThat(new Msg91Settings("MSG91", false, "919000000001", "key", URL, "", "").on()).isTrue();
    }

    @Test
    void theCurrentAndThePreviousSecretAreAcceptedAndNoSecretAcceptsNothing() {
        Msg91Settings s = new Msg91Settings("msg91", false, "919000000001", "key", URL, SECRET, OLD);
        assertThat(s.secretMatches(SECRET)).isTrue();
        assertThat(s.secretMatches(" " + OLD + " ")).isTrue();
        assertThat(s.secretMatches(SECRET + "x")).isFalse();
        assertThat(s.secretMatches("")).isFalse();
        assertThat(s.secretMatches(null)).isFalse();
        Msg91Settings none = new Msg91Settings("msg91", false, "919000000001", "key", URL, "", "");
        assertThat(none.secretMatches("")).as("with no secret set, everything is refused").isFalse();
        assertThat(none.secretMatches(SECRET)).isFalse();
    }

    @Test
    void ourNumberIsKnownWithOrWithoutIndiasCode() {
        Msg91Settings s = new Msg91Settings("msg91", false, "+91 90000 00001", "key", URL, SECRET, "");
        assertThat(s.integratedNumber()).isEqualTo("919000000001");
        assertThat(s.ours("919000000001")).isTrue();
        assertThat(s.ours("9000000001")).isTrue();
        assertThat(s.ours("919000000002")).isFalse();
        assertThat(s.ours(null)).isFalse();
    }
}
