package in.apnidukan.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Only requests that came through Cloudflare reach the API. Cloudflare's proxy sits in front of api.clozest.in, but
 * Railway's own address (…up.railway.app) still answers anyone who calls it directly, skipping Cloudflare's flood
 * protection and rules. Worse, such a caller could write CF-Connecting-IP itself and pick the IP the sign-in limits
 * count (ClientAddress trusts that header behind Cloudflare).
 *
 * So Cloudflare adds a secret header to every request it passes on (a Transform Rule on api.clozest.in, see the
 * README, "Cloudflare in front of the API"), and this filter refuses anything without it. The support-email Worker
 * sends the header itself.
 *
 * <ul>
 *   <li>EDGE_SECRET not set: off, everything passes (your laptop, tests, and Railway until Cloudflare is set up).</li>
 *   <li>EDGE_SECRET may hold two values, comma-separated (new,old), so the secret can be changed without a gap: put
 *       both on Railway, change Cloudflare's rule, then drop the old one.</li>
 *   <li>EDGE_ENFORCE=false (report only): nothing is refused. Used to check Cloudflare's rule really adds the header
 *       before turning it on. In both modes a missing or wrong header is logged at most once a minute, with counts
 *       (never the value), so a rule deleted or mistyped later shows in the log.</li>
 *   <li>Railway's health check (GET /actuator/health) always passes: Railway calls the container directly (its
 *       answer is cached for 10 s, so a flood of it at Railway's address costs no database work).</li>
 *   <li>A browser's CORS preflight (OPTIONS with Origin and Access-Control-Request-Method) passes: it carries no data,
 *       Spring answers it without the database, and only then can the app read the refusal of the real call.</li>
 *   <li>The refusal is 503 SERVICE_BUSY with Retry-After, never 401/403: the apps end the session on a refused token
 *       refresh (401/403/400), so a mistyped rule or a secret change must not sign everyone out. It carries the CORS
 *       headers for an allowed app address, so the app reads SERVICE_BUSY and waits as Retry-After says, instead of
 *       seeing a network error. It asks to close the connection afterwards (Tomcat still reads a refused body up to
 *       server.tomcat.max-swallow-size before closing, as for any refused upload).</li>
 *   <li>A request that passed with the right value is marked ({@link #VERIFIED}): ClientAddress then takes the
 *       caller's IP from CF-Connecting-IP for that request only. Every other request keeps CLIENT_IP_HEADER
 *       (X-Forwarded-For), so a caller can't choose their IP by writing CF-Connecting-IP, whatever the step.</li>
 *   <li>Compared in constant time, so the answer's timing gives nothing away.</li>
 *   <li>Also runs on error dispatches, so Tomcat's own error pages for a direct caller's malformed request end here
 *       too (a request that came through Cloudflare still carries the header there).</li>
 * </ul>
 *
 * Registered with the highest precedence (EdgeSecretConfig), ahead of CORS and Spring Security, so a refused request
 * costs no database or Redis work.
 */
public final class EdgeSecretFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(EdgeSecretFilter.class);

    /** The header Cloudflare's Transform Rule sets. */
    public static final String HEADER = "X-Clozest-Edge";

    /** Request attribute: Boolean.TRUE when this request carried the right secret (it came through Cloudflare). */
    public static final String VERIFIED = EdgeSecretFilter.class.getName() + ".verified";

    static final String HEALTH_PATH = "/actuator/health";
    static final String RETRY_AFTER_SECONDS = "30";
    private static final long REPORT_EVERY_MILLIS = 60_000;

    private static final String BODY = "{\"code\":\"SERVICE_BUSY\",\"message\":\"We're having a short problem. Try "
            + "again in a few seconds.\",\"details\":{}}";

    private final List<byte[]> secrets;
    private final boolean enforce;
    /** The allowed app addresses, normalised as a browser sends Origin (lower case, no trailing slash). */
    private final Map<String, String> allowedOrigins;
    private final AtomicLong missing = new AtomicLong();
    private final AtomicLong wrong = new AtomicLong();
    private final AtomicLong lastReport = new AtomicLong();

    public EdgeSecretFilter(String secret, boolean enforce, Collection<String> allowedOrigins) {
        String value = secret == null ? "" : secret;
        this.secrets = Arrays.stream(value.split(","))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .map(s -> s.getBytes(StandardCharsets.UTF_8))
                .toList();
        this.enforce = enforce;
        this.allowedOrigins = allowedOrigins.stream()
                .filter(o -> !o.isBlank())
                .map(EdgeSecretFilter::normalised)
                .collect(Collectors.toUnmodifiableMap(o -> o, o -> o, (a, b) -> a));
    }

    /** Whether a secret is set (EDGE_SECRET). */
    public boolean enabled() {
        return !secrets.isEmpty();
    }

    /** Whether requests without the secret are refused (set, and not report-only). */
    public boolean enforcing() {
        return enabled() && enforce;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !enabled() || healthCheck(request) || preflight(request);
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String sent = request.getHeader(HEADER);
        if (matches(sent)) {
            request.setAttribute(VERIFIED, Boolean.TRUE);
            chain.doFilter(request, response);
            return;
        }
        report(sent == null);
        if (!enforce) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader("Retry-After", RETRY_AFTER_SECONDS);
        response.setHeader("Connection", "close");
        // Our own configured address (never the caller's header), compared as Spring's CORS does: any case, no "/"
        String origin = request.getHeader("Origin");
        String allowed = origin == null ? null : allowedOrigins.get(normalised(origin));
        if (allowed != null) {
            response.setHeader("Access-Control-Allow-Origin", allowed);
            response.setHeader("Access-Control-Expose-Headers", "Retry-After");
        }
        response.addHeader("Vary", "Origin");
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(BODY);
    }

    boolean matches(String sent) {
        if (sent == null) {
            return false;
        }
        byte[] given = sent.strip().getBytes(StandardCharsets.UTF_8);
        boolean ok = false;
        for (byte[] secret : secrets) {
            ok |= MessageDigest.isEqual(secret, given);   // every value compared: the time doesn't tell which
        }
        return ok;
    }

    /** Counts, logged at most once a minute (never the value sent). */
    private void report(boolean headerMissing) {
        (headerMissing ? missing : wrong).incrementAndGet();
        long now = System.currentTimeMillis();
        long last = lastReport.get();
        if (now - last >= REPORT_EVERY_MILLIS && lastReport.compareAndSet(last, now)) {
            log.warn("Requests without {} so far: {}, with a wrong value: {} ({}).", HEADER, missing.get(), wrong.get(),
                    enforce ? "refused with 503" : "EDGE_ENFORCE=false: let through, would be refused");
        }
    }

    private static String normalised(String origin) {
        return origin.strip().replaceAll("/+$", "").toLowerCase(Locale.ROOT);
    }

    /** A browser's CORS preflight: OPTIONS with Origin and Access-Control-Request-Method. */
    static boolean preflight(HttpServletRequest request) {
        return "OPTIONS".equals(request.getMethod()) && request.getHeader("Origin") != null
                && request.getHeader("Access-Control-Request-Method") != null;
    }

    static boolean healthCheck(HttpServletRequest request) {
        if (!"GET".equals(request.getMethod())) {
            return false;
        }
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (uri != null && context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        return HEALTH_PATH.equals(uri);
    }
}
