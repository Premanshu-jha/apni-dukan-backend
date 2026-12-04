package in.apnidukan.common.web;

import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Only requests carrying Cloudflare's secret header pass, once EDGE_SECRET is set. */
class EdgeSecretFilterTest {

    private static final String SECRET = "k3y-from-cloudflare-transform-rule";
    private static final String OLD = "previous-secret-being-retired";
    private static final String APP = "https://app.clozest.in";
    private static final List<String> ORIGINS = List.of(APP, "https://partner-app.clozest.in");

    @Test
    void offWhenNoSecretIsSet() throws Exception {
        for (String unset : new String[] {null, "", "   ", " , "}) {
            EdgeSecretFilter filter = new EdgeSecretFilter(unset, true, ORIGINS);
            assertThat(filter.enabled()).isFalse();
            assertThat(filter.enforcing()).isFalse();
            assertThat(passed(filter, request("POST", "/api/v1/auth/otp/send", null))).isTrue();
        }
    }

    @Test
    void theRightSecretPasses() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, true, ORIGINS);
        assertThat(filter.enforcing()).isTrue();
        MockHttpServletRequest through = request("PATCH", "/api/v1/auth/me", SECRET);
        assertThat(passed(filter, through)).isTrue();
        // Marked, so ClientAddress may read CF-Connecting-IP for this request
        assertThat(through.getAttribute(EdgeSecretFilter.VERIFIED)).isEqualTo(Boolean.TRUE);
        // Spaces around a pasted value don't matter, on either side
        EdgeSecretFilter pasted = new EdgeSecretFilter("  " + SECRET + "\n", true, ORIGINS);
        assertThat(passed(pasted, request("GET", "/api/v1/salons", " " + SECRET))).isTrue();
    }

    @Test
    void anythingElseIsRefusedAsBusyNeverAsASignInProblem() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, true, ORIGINS);
        for (String sent : new String[] {null, "", "wrong", SECRET.substring(1), SECRET + "x", SECRET.toUpperCase()}) {
            MockHttpServletRequest request = request("POST", "/api/v1/auth/refresh", sent);
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(request, response, chain);
            assertThat(chain.getRequest()).as("sent %s", sent).isNull();
            // 503, not 401/403/400: the apps keep the session on it and try again (a refused refresh would sign out)
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getHeader("Retry-After")).isEqualTo("30");
            assertThat(response.getContentType()).startsWith("application/json");
            assertThat(response.getContentAsString()).contains("\"code\":\"SERVICE_BUSY\"");
            assertThat(response.getHeader("Connection")).isEqualTo("close");
            assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
            assertThat(request.getAttribute(EdgeSecretFilter.VERIFIED)).isNull();
        }
    }

    @Test
    void theRefusalIsReadableByTheAppsButNoOtherPage() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, true, ORIGINS);
        MockHttpServletRequest fromApp = request("POST", "/api/v1/auth/refresh", null);
        fromApp.addHeader("Origin", APP);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(fromApp, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo(APP);
        assertThat(response.getHeader("Access-Control-Expose-Headers")).contains("Retry-After");
        assertThat(response.getHeaders("Vary")).contains("Origin");

        // Compared as Spring's CORS compares (any case, a configured trailing "/" ignored); our own value is written, as a browser sends it
        EdgeSecretFilter slash = new EdgeSecretFilter(SECRET, true, List.of("https://App.clozest.in/"));
        MockHttpServletRequest upper = request("POST", "/api/v1/auth/refresh", null);
        upper.addHeader("Origin", "https://app.clozest.in");
        MockHttpServletResponse viaSlash = new MockHttpServletResponse();
        slash.doFilter(upper, viaSlash, new MockFilterChain());
        assertThat(viaSlash.getHeader("Access-Control-Allow-Origin")).isEqualTo("https://app.clozest.in");

        MockHttpServletRequest fromElsewhere = request("POST", "/api/v1/auth/refresh", null);
        fromElsewhere.addHeader("Origin", "https://evil.example");
        MockHttpServletResponse other = new MockHttpServletResponse();
        filter.doFilter(fromElsewhere, other, new MockFilterChain());
        assertThat(other.getStatus()).isEqualTo(503);
        assertThat(other.getHeader("Access-Control-Allow-Origin")).isNull();
    }

    @Test
    void aBrowsersPreflightPassesSoTheRefusalCanBeRead() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, true, ORIGINS);
        MockHttpServletRequest preflight = request("OPTIONS", "/api/v1/auth/me", null);
        preflight.addHeader("Origin", APP);
        preflight.addHeader("Access-Control-Request-Method", "PATCH");
        assertThat(passed(filter, preflight)).isTrue();
        // An OPTIONS that isn't a preflight is checked like anything else
        assertThat(passed(filter, request("OPTIONS", "/api/v1/auth/me", null))).isFalse();
    }

    @Test
    void twoValuesWhileTheSecretIsChanged() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET + ", " + OLD, true, ORIGINS);
        assertThat(passed(filter, request("GET", "/api/v1/salons", SECRET))).isTrue();
        assertThat(passed(filter, request("GET", "/api/v1/salons", OLD))).isTrue();
        assertThat(passed(filter, request("GET", "/api/v1/salons", SECRET + "," + OLD))).isFalse();
        assertThat(passed(filter, request("GET", "/api/v1/salons", "neither"))).isFalse();
    }

    @Test
    void reportOnlyRefusesNothing() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, false, ORIGINS);
        assertThat(filter.enabled()).isTrue();
        assertThat(filter.enforcing()).isFalse();
        assertThat(passed(filter, request("POST", "/api/v1/auth/otp/send", null))).isTrue();
        assertThat(passed(filter, request("POST", "/api/v1/auth/otp/send", "wrong"))).isTrue();
        assertThat(passed(filter, request("POST", "/api/v1/auth/otp/send", SECRET))).isTrue();
    }

    @Test
    void webhooksAndMadeUpIpsNeedItToo() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, true, ORIGINS);
        assertThat(passed(filter, request("POST", "/api/v1/payments/razorpay/webhook", null))).isFalse();
        assertThat(passed(filter, request("POST", "/api/v1/helpdesk/inbound", null))).isFalse();
        MockHttpServletRequest spoofed = request("POST", "/api/v1/auth/otp/send", null);
        spoofed.addHeader("CF-Connecting-IP", "203.0.113.7");
        assertThat(passed(filter, spoofed)).isFalse();
    }

    @Test
    void errorDispatchesAreCheckedToo() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, true, ORIGINS);
        MockHttpServletRequest error = request("GET", "/error", null);
        error.setDispatcherType(DispatcherType.ERROR);
        assertThat(passed(filter, error)).isFalse();
        MockHttpServletRequest throughCloudflare = request("GET", "/error", SECRET);
        throughCloudflare.setDispatcherType(DispatcherType.ERROR);
        assertThat(passed(filter, throughCloudflare)).isTrue();
    }

    @Test
    void railwaysHealthCheckAlwaysPasses() throws Exception {
        EdgeSecretFilter filter = new EdgeSecretFilter(SECRET, true, ORIGINS);
        assertThat(passed(filter, request("GET", "/actuator/health", null))).isTrue();
        // Only that exact path, and only GET (the one method Spring Security lets through to it)
        assertThat(passed(filter, request("HEAD", "/actuator/health", null))).isFalse();
        assertThat(passed(filter, request("POST", "/actuator/health", null))).isFalse();
        assertThat(passed(filter, request("GET", "/actuator/health/liveness", null))).isFalse();
        assertThat(passed(filter, request("GET", "/actuator/healthz", null))).isFalse();
        assertThat(passed(filter, request("GET", "/api/v1/actuator/health", null))).isFalse();
    }

    private static MockHttpServletRequest request(String method, String uri, String edgeHeader) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        if (edgeHeader != null) {
            request.addHeader(EdgeSecretFilter.HEADER, edgeHeader);
        }
        return request;
    }

    /** Whether the request went on down the chain (the filter let it through). */
    private static boolean passed(EdgeSecretFilter filter, MockHttpServletRequest request) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        return chain.getRequest() != null;
    }
}
