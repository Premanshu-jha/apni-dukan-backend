package in.apnidukan.common.web;

import in.apnidukan.common.logging.JsonLogFormat;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * H3: gives each request a random id, put on every log line written while serving it ({@code requestId}, see
 * {@link JsonLogFormat}) and in the reply's {@value #HEADER} header, so the lines of one failing call can be found
 * together in Railway's logs. Made here, never taken from the caller (who could then pick ids to mix lines up); it
 * says nothing about who called. Registered right after EdgeSecretFilter (RequestIdConfig).
 */
public final class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = newId();
        MDC.put(JsonLogFormat.REQUEST_ID, id);
        response.setHeader(HEADER, id);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(JsonLogFormat.REQUEST_ID);
        }
    }

    /** 16 hex characters from a random UUID (SecureRandom). */
    static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
