package in.apnidukan.privacy.api;

import in.apnidukan.common.privacy.SecurityLog;
import in.apnidukan.common.security.AuthPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Writes every change made on the admin website (any /api/v1/admin request that isn't a read) to the security log:
 * who, the method and path, and the answer's status, after the request was answered. Reads (GET, HEAD, OPTIONS) aren't
 * logged. Runs after the security chain, so the person is known; a request nobody signed in to isn't logged (it was
 * refused). Writing the line never stands in the request's way: a failure is only logged.
 */
@Component
public class AdminRequestLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminRequestLogFilter.class);
    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    private final SecurityLog securityLog;

    public AdminRequestLogFilter(SecurityLog securityLog) {
        this.securityLog = securityLog;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith("/api/v1/admin/") || READS.contains(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } finally {
            try {
                Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                if (auth != null && auth.getPrincipal() instanceof AuthPrincipal who) {
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("method", request.getMethod());
                    String path = request.getRequestURI();
                    detail.put("path", path.length() <= 300 ? path : path.substring(0, 300));
                    detail.put("status", response.getStatus());
                    securityLog.record(SecurityLog.Kind.ADMIN_REQUEST, who.userId(), detail);
                }
            } catch (RuntimeException e) {
                log.error("Could not write an admin change to the security log", e);
            }
        }
    }
}
