package in.apnidukan.common.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientAddressTest {

    private static MockHttpServletRequest request(String header, String value) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("100.64.0.2");   // the proxy
        if (header != null) {
            r.addHeader(header, value);
        }
        return r;
    }

    @Test
    void forwardedForCountsOnlyItsLastEntry() {
        ClientAddress railway = new ClientAddress("X-Forwarded-For");
        assertThat(railway.of(request("X-Forwarded-For", "1.2.3.4, 203.0.113.5"))).isEqualTo("203.0.113.5");
        assertThat(railway.of(request("X-Forwarded-For", "203.0.113.5"))).isEqualTo("203.0.113.5");
        assertThat(railway.of(request("X-Forwarded-For", "2001:db8::1 , "))).isEqualTo("2001:db8::1");
    }

    @Test
    void aHeaderValueThatIsNotAnIpFallsBackToTheConnection() {
        ClientAddress railway = new ClientAddress("X-Forwarded-For");
        assertThat(railway.of(request("X-Forwarded-For", "x1"))).isEqualTo("100.64.0.2");
        assertThat(railway.of(request("X-Forwarded-For", "1.2.3.4, x1"))).isEqualTo("100.64.0.2");
        assertThat(railway.of(request("X-Forwarded-For", "999.1.1.1"))).isEqualTo("100.64.0.2");
        assertThat(railway.of(request("X-Forwarded-For", "dead::beef::1"))).isEqualTo("100.64.0.2");
        assertThat(railway.of(request("X-Forwarded-For", "[2001:db8::7]"))).isEqualTo("[2001:db8::7]");
        assertThat(railway.of(request("X-Forwarded-For", "::ffff:203.0.113.9"))).isEqualTo("::ffff:203.0.113.9");
        assertThat(new ClientAddress("CF-Connecting-IP").of(request("CF-Connecting-IP", "localhost")))
                .isEqualTo("100.64.0.2");
    }

    @Test
    void anotherHeaderIsTakenAsItIs() {
        assertThat(new ClientAddress("CF-Connecting-IP").of(request("CF-Connecting-IP", "198.51.100.1")))
                .isEqualTo("198.51.100.1");
    }

    @Test
    void withoutTheHeaderOrWithoutASettingItIsTheConnectionsAddress() {
        assertThat(new ClientAddress("X-Forwarded-For").of(request(null, null))).isEqualTo("100.64.0.2");
        assertThat(new ClientAddress("").of(request("X-Forwarded-For", "1.2.3.4"))).isEqualTo("100.64.0.2");
        assertThat(new ClientAddress("").configured()).isFalse();
    }

    @Test
    void throughCloudflareTheCallerIsCloudflaresCfConnectingIpForThatRequestOnly() {
        ClientAddress railway = new ClientAddress("X-Forwarded-For");
        MockHttpServletRequest viaCloudflare = request("X-Forwarded-For", "1.2.3.4, 172.70.1.1");
        viaCloudflare.addHeader("CF-Connecting-IP", "203.0.113.50");
        viaCloudflare.setAttribute(EdgeSecretFilter.VERIFIED, Boolean.TRUE);
        assertThat(railway.of(viaCloudflare)).isEqualTo("203.0.113.50");

        // A direct caller writing CF-Connecting-IP (no edge secret, so not marked) gets Railway's last entry
        MockHttpServletRequest direct = request("X-Forwarded-For", "198.51.100.9");
        direct.addHeader("CF-Connecting-IP", "203.0.113.50");
        assertThat(railway.of(direct)).isEqualTo("198.51.100.9");

        // Marked but with no usable CF-Connecting-IP: Railway's header as before
        MockHttpServletRequest junk = request("X-Forwarded-For", "198.51.100.9");
        junk.addHeader("CF-Connecting-IP", "not-an-ip");
        junk.setAttribute(EdgeSecretFilter.VERIFIED, Boolean.TRUE);
        assertThat(railway.of(junk)).isEqualTo("198.51.100.9");
    }
}
