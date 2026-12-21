package in.apnidukan.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * JSON bodies are small (a phone number, a code, an order). Anything over 64 KB is refused before it is read, so
 * nobody can tie up the server's memory with a huge body. Only the file uploads (POST /api/v1/files and a support
 * ticket's photo or PDF, POST /api/v1/files/ticket; a distributor's product master, POST
 * /api/v1/admin/kirana/catalogue/import, 2 MB) may be larger; they have their own 10 MB limit. A support email from the Email Worker (POST /api/v1/helpdesk/inbound, the raw email)
 * may be up to 1 MB (the worker sends only the headers of a bigger one), and so may the support number's WhatsApp
 * webhook (POST /api/v1/helpdesk/whatsapp/webhook: Meta batches several messages and statuses in one), and the Leads
 * page's refresh of a
 * searched area (POST /api/v1/admin/leads/refresh/{pincode}: up to 3,000 businesses of about 250 bytes each).
 */
@Component
// Right after EdgeSecretFilter (HIGHEST_PRECEDENCE): a request that skipped Cloudflare is refused before its size
// is looked at
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    static final long MAX_JSON_BYTES = 64 * 1024;
    /** A raw support email (see the class comment). */
    static final long MAX_EMAIL_BYTES = 1024 * 1024;
    static final String INBOUND_EMAIL = "/api/v1/helpdesk/inbound";
    static final String WHATSAPP_WEBHOOK = "/api/v1/helpdesk/whatsapp/webhook";
    /** A searched area's businesses sent back to bring it up to date (see the class comment). */
    static final String LEADS_REFRESH = "/api/v1/admin/leads/refresh/";
    /** The multipart uploads (see the class comment). */
    static final java.util.Set<String> UPLOADS = java.util.Set.of("/api/v1/files", "/api/v1/files/ticket",
            "/api/v1/files/ticket/voice",
            "/api/v1/admin/kirana/catalogue/import");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String type = request.getContentType();
        // Only the file uploads may send a big multipart body (they have their own 10 MB limit)
        if (type != null && type.toLowerCase(java.util.Locale.ROOT).startsWith("multipart/")
                && "POST".equals(request.getMethod()) && UPLOADS.contains(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        String uri = request.getRequestURI();
        boolean post = "POST".equals(request.getMethod());
        long limit = post && (INBOUND_EMAIL.equals(uri) || WHATSAPP_WEBHOOK.equals(uri)
                || (uri.startsWith(LEADS_REFRESH) && uri.indexOf('/', LEADS_REFRESH.length()) < 0))
                ? MAX_EMAIL_BYTES : MAX_JSON_BYTES;
        if (request.getContentLengthLong() > limit) {
            response.setStatus(413);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(
                    "{\"code\":\"REQUEST_TOO_LARGE\",\"message\":\"This request is too large\",\"details\":{}}");
            return;
        }
        // No length given (chunked): count while reading and stop at the limit.
        chain.doFilter(new LimitedRequest(request, limit), response);
    }

    /** Thrown while reading a body that turns out to be too large; answered as 413 by GlobalExceptionHandler. */
    public static final class RequestTooLargeException extends IOException {
        RequestTooLargeException(long limit) {
            super("Request body over " + limit + " bytes");
        }
    }

    private static final class LimitedRequest extends HttpServletRequestWrapper {

        private ServletInputStream limited;
        private final long limit;

        LimitedRequest(HttpServletRequest request, long limit) {
            super(request);
            this.limit = limit;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (limited == null) {
                limited = new LimitedStream(super.getInputStream(), limit);
            }
            return limited;
        }
    }

    private static final class LimitedStream extends ServletInputStream {

        private final ServletInputStream in;
        private final long limit;
        private long read;

        LimitedStream(ServletInputStream in, long limit) {
            this.in = in;
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b != -1) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            int n = in.read(buffer, off, len);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        private void count(int n) throws IOException {
            read += n;
            if (read > limit) {
                throw new RequestTooLargeException(limit);
            }
        }

        @Override
        public boolean isFinished() { return in.isFinished(); }

        @Override
        public boolean isReady() { return in.isReady(); }

        @Override
        public void setReadListener(ReadListener listener) { in.setReadListener(listener); }
    }
}
