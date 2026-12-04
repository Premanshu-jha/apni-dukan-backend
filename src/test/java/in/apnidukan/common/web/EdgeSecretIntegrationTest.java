package in.apnidukan.common.web;

import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * In the running app, with EDGE_SECRET set (two values, as while it is being changed): calls without it, sign-in and
 * webhooks included, get 503 SERVICE_BUSY that the apps can read (CORS headers for their addresses; a refused token
 * refresh never signs anyone out), browsers' preflights pass, Railway's health check passes, and a request carrying
 * the header works as before.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.edge.secret=edge-test-secret,edge-old-secret",
                "app.cors.allowed-origins=https://app.clozest.in,https://partner-app.clozest.in"})
@Import(CapturingSenders.class)
class EdgeSecretIntegrationTest {

    private static final String SECRET = "edge-test-secret";
    private static final String OLD = "edge-old-secret";
    private static final String CUSTOMER_APP = "https://app.clozest.in";
    private static final String PARTNER_APP = "https://partner-app.clozest.in";

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired Environment environment;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder()
                .requestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory())
                .baseUrl("http://localhost:" + environment.getProperty("local.server.port")).build();
    }

    @Test
    void withoutTheHeaderEveryApiCallIsRefused() {
        assertThat(status(HttpMethod.GET, "/api/v1/salons?lat=17.4&lng=78.5", null, null)).isEqualTo(503);
        assertThat(status(HttpMethod.POST, "/api/v1/auth/otp/send", null, null)).isEqualTo(503);
        assertThat(status(HttpMethod.POST, "/api/v1/auth/refresh", null, "{\"refreshToken\":\"x\"}")).isEqualTo(503);
        assertThat(status(HttpMethod.POST, "/api/v1/payments/razorpay/webhook", null, null)).isEqualTo(503);
        // A browser's preflight passes (Spring answers it, no data), so the app can read the refusal of the call itself
        assertThat(preflight(CUSTOMER_APP, null)).isEqualTo(200);
    }

    @Test
    void railwaysHealthCheckPassesWithoutIt() {
        assertThat(status(HttpMethod.GET, "/actuator/health", null, null)).isEqualTo(200);
    }

    @Test
    void theAppReadsTheRefusalAsBusy() {
        HttpHeaders headers = http.post().uri("/api/v1/auth/refresh").header("Origin", PARTNER_APP)
                .contentType(MediaType.APPLICATION_JSON).body("{\"refreshToken\":\"x\"}")
                .exchange((request, response) -> {
                    assertThat(response.getStatusCode().value()).isEqualTo(503);
                    return response.getHeaders();
                });
        assertThat(headers.getAccessControlAllowOrigin()).isEqualTo(PARTNER_APP);
        assertThat(headers.getFirst("Retry-After")).isEqualTo("30");
    }

    @Test
    void withTheHeaderTheApiAnswersAsBefore() {
        // Not signed in: the usual 401, not the edge's 503; the old value works too while it is being changed
        assertThat(status(HttpMethod.GET, "/api/v1/auth/me", SECRET, null)).isEqualTo(401);
        assertThat(status(HttpMethod.GET, "/api/v1/auth/me", OLD, null)).isEqualTo(401);
        // A bad body gets the API's own validation answer, whatever it is: anything but the edge's 503
        assertThat(status(HttpMethod.POST, "/api/v1/auth/otp/send", SECRET, "{}")).isNotEqualTo(503);
    }

    @Test
    void bothAppsPreflightsAreAllowedWithTheHeader() {
        for (String app : new String[] {CUSTOMER_APP, PARTNER_APP}) {
            HttpHeaders headers = preflightHeaders(app, SECRET);
            assertThat(headers.getAccessControlAllowOrigin()).as(app).isEqualTo(app);
            assertThat(headers.getAccessControlAllowMethods()).as(app)
                    .contains(HttpMethod.PATCH, HttpMethod.PUT, HttpMethod.DELETE);
        }
        // A page that isn't one of ours gets no CORS answer
        assertThat(preflightHeaders("https://clozest.in", SECRET).getAccessControlAllowOrigin()).isNull();
    }

    private int status(HttpMethod method, String path, String edge, String json) {
        RestClient.RequestBodySpec spec = http.method(method).uri(path);
        if (edge != null) {
            spec = spec.header(EdgeSecretFilter.HEADER, edge);
        }
        if (json != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(json);
        }
        return spec.exchange((request, response) -> response.getStatusCode().value());
    }

    private int preflight(String origin, String edge) {
        return preflightSpec(origin, edge).exchange((request, response) -> response.getStatusCode().value());
    }

    private HttpHeaders preflightHeaders(String origin, String edge) {
        return preflightSpec(origin, edge).exchange((request, response) -> response.getHeaders());
    }

    private RestClient.RequestBodySpec preflightSpec(String origin, String edge) {
        RestClient.RequestBodySpec spec = http.method(HttpMethod.OPTIONS).uri("/api/v1/auth/me")
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "PATCH")
                // Every header the apps send (api/client.ts)
                .header("Access-Control-Request-Headers",
                        "authorization,content-type,x-clozest-client,idempotency-key,if-none-match");
        if (edge != null) {
            spec = spec.header(EdgeSecretFilter.HEADER, edge);
        }
        return spec;
    }
}
