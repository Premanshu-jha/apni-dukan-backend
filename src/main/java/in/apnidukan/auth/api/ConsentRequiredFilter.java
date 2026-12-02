package in.apnidukan.auth.api;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import in.apnidukan.auth.service.PolicyConsents;
import in.apnidukan.common.security.AuthPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Nothing about a person is used before they agree (DPDP Act, section 6): a signed-in request from the customer or
 * partner app by someone who hasn't agreed to that app's privacy policy in force is refused with 403 CONSENT_NEEDED,
 * except what the agree screen itself needs (everything under /api/v1/auth: reading and changing the account, agreeing,
 * signing out, deleting the account) and turning notifications off. The apps never get there (they ask first, from
 * consentNeeded); this is for an old app, a script, or a client claiming to be the admin website.
 *
 * The side is the request's (X-Clozest-Client, else the page it came from: PolicyConsents.sideOf); a request with
 * none from someone who isn't on the Clozest team counts as the partner app's when the token is for a shop, else the
 * customer app's. The team's own requests (the admin website) need nothing. A person who agreed is remembered for an
 * hour (per side and version), so most requests cost no database read.
 */
@Component
public class ConsentRequiredFilter extends OncePerRequestFilter {

    /** What the agree screen needs before the person agrees. */
    private static final List<String> OPEN = List.of("/api/v1/auth/", "/api/v1/me/push-");
    static final String BODY = "{\"code\":\"CONSENT_NEEDED\",\"message\":\"Agree to the privacy policy first.\","
            + "\"details\":{}}";

    private final PolicyConsents consents;
    private final boolean required;
    private final Cache<String, Boolean> agreed = Caffeine.newBuilder().maximumSize(200_000)
            .expireAfterWrite(Duration.ofHours(1)).build();

    public ConsentRequiredFilter(PolicyConsents consents,
                                 @Value("${app.privacy.consent-required:true}") boolean required) {
        this.consents = consents;
        this.required = required;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (!required || uri == null || !uri.startsWith("/api/v1/") || uri.startsWith("/api/v1/admin/")) {
            return true;
        }
        if ("OPTIONS".equals(request.getMethod())) {
            return true;
        }
        return OPEN.stream().anyMatch(uri::startsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AuthPrincipal who)) {
            chain.doFilter(request, response);   // nobody signed in: a public page, or refused by the security chain
            return;
        }
        Optional<String> side = PolicyConsents.sideOf(request.getHeader(AuthController.CLIENT_HEADER),
                request.getHeader("Origin"));
        if (side.isEmpty()) {
            if (who.admin()) {
                chain.doFilter(request, response);   // the team, on the admin website
                return;
            }
            side = Optional.of(who.shopId() != null ? PolicyConsents.PARTNER : PolicyConsents.CUSTOMER);
        }
        String key = who.userId() + "/" + side.get() + "/" + consents.version(side);
        if (agreed.getIfPresent(key) == null) {
            if (consents.needed(who.userId(), side)) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType("application/json");
                response.setCharacterEncoding("UTF-8");
                response.getWriter().write(BODY);
                return;
            }
            agreed.put(key, Boolean.TRUE);
        }
        chain.doFilter(request, response);
    }
}
