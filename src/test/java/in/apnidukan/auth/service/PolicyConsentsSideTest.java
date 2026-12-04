package in.apnidukan.auth.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Which side's policy a request is judged by: the app's own header first, else the page it came from. */
class PolicyConsentsSideTest {

    @Test
    void theAppsHeaderDecides() {
        assertThat(PolicyConsents.sideOf("partner-app", "https://app.clozest.in")).contains(PolicyConsents.PARTNER);
        assertThat(PolicyConsents.sideOf("customer-app", null)).contains(PolicyConsents.CUSTOMER);
        assertThat(PolicyConsents.sideOf("admin-web", "https://partner.clozest.in")).isEmpty();
    }

    @Test
    void withoutItThePageDecidesIncludingTheAppsOwnAddresses() {
        assertThat(PolicyConsents.sideOf(null, "https://partner-app.clozest.in")).contains(PolicyConsents.PARTNER);
        assertThat(PolicyConsents.sideOf(null, "https://partner.clozest.in")).contains(PolicyConsents.PARTNER);
        assertThat(PolicyConsents.sideOf(null, "https://app.clozest.in")).contains(PolicyConsents.CUSTOMER);
        assertThat(PolicyConsents.sideOf(null, "https://clozest.in")).contains(PolicyConsents.CUSTOMER);
        assertThat(PolicyConsents.sideOf(null, "https://admin.clozest.in")).isEmpty();
        assertThat(PolicyConsents.sideOf(null, " ")).isEmpty();
    }
}
