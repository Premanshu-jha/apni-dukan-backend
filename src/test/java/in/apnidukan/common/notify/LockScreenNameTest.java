package in.apnidukan.common.notify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** A name someone typed, on a lock screen: short, and never a link or a number to call. */
class LockScreenNameTest {

    @ParameterizedTest
    @ValueSource(strings = {"Royal Cuts", "S.K. Hair Salon", "Dr. Raju's Salon", "Salon 24/7", "Salon since 1998",
            "राजू सैलून", "Cuts & Co", "No. 1 Salon, Shop 12"})
    void anOrdinaryNameStaysAsItIs(String name) {
        assertThat(LockScreenName.of(name, 40, "A new business")).isEqualTo(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"win.example.com", "WWW.prize", "https://x.y", "Prize at example.in now", "bit.ly/abc",
            "x.zone/abc", "mail me@here", "Call 9876543210", "Call 98765 43210", "Call +91-98765-43210", "(040) 234 5678",
            "कॉल ९८७६५४३२१०", "", "   "})
    void aLinkALongNumberOrNothingIsLeftOut(String name) {
        assertThat(LockScreenName.of(name, 40, "A new business")).isEqualTo("A new business");
    }

    @Test
    void aLongNameIsCutAndNoneIsLeftOut() {
        assertThat(LockScreenName.of("A".repeat(40), 40, "-")).isEqualTo("A".repeat(40));
        assertThat(LockScreenName.of("A".repeat(41), 40, "-")).isEqualTo("A".repeat(39) + "…");
        assertThat(LockScreenName.of("✂️😀".repeat(20), 40, "-")).hasSizeLessThanOrEqualTo(80).endsWith("…");
        assertThat(LockScreenName.of(null, 40, "Someone")).isEqualTo("Someone");
    }
}
