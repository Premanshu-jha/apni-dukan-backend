package in.apnidukan.common.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import org.springframework.boot.logging.structured.StructuredLogFormatter;

import java.util.Locale;
import java.util.Map;

/**
 * H3 (pre-launch audit): every log line as one JSON object on one line, the shape Railway reads as structured logs
 * (docs.railway.com/observability/logs#structured-logs), so its log search and monitors can filter on the level
 * ({@code @level:error}) instead of every line being "info":
 * <pre>{"time":"2026-12-17T08:02:11.123Z","level":"warn","logger":"in.apnidukan.auth.service.AuthService",
 * "message":"...","requestId":"3f9c0a7d12e4b6a1","thread":"http-nio-8080-exec-3"}</pre>
 * <ul>
 *   <li>{@code level} in Railway's words: debug (also for trace), info, warn, error.</li>
 *   <li>{@code requestId} on lines written while serving a request ({@code RequestIdFilter}; the same id is in the
 *       reply's X-Request-Id header); left out for jobs and background tasks.</li>
 *   <li>{@code error}: the exception and its stack trace, when one was logged.</li>
 *   <li>The message is exactly what the code logged (nothing added or taken away): what may be logged is decided at
 *       each log line, which never writes numbers, tokens, secrets or request bodies. Line breaks and quotes in it
 *       are escaped, so a value inside a message can never start a forged line.</li>
 * </ul>
 * Set by {@code logging.structured.format.console} in application.properties (Spring Boot structured logging).
 */
public final class JsonLogFormat implements StructuredLogFormatter<ILoggingEvent> {

    /** The MDC key RequestIdFilter sets for the request being served. */
    public static final String REQUEST_ID = "requestId";

    @Override
    public String format(ILoggingEvent event) {
        StringBuilder json = new StringBuilder(256);
        json.append('{');
        field(json, "time", String.valueOf(event.getInstant()));
        json.append(',');
        field(json, "level", level(event.getLevel()));
        json.append(',');
        field(json, "logger", event.getLoggerName());
        json.append(',');
        field(json, "message", event.getFormattedMessage());
        Map<String, String> mdc = event.getMDCPropertyMap();
        String requestId = mdc == null ? null : mdc.get(REQUEST_ID);
        if (requestId != null) {
            json.append(',');
            field(json, REQUEST_ID, requestId);
        }
        json.append(',');
        field(json, "thread", event.getThreadName());
        IThrowableProxy error = event.getThrowableProxy();
        if (error != null) {
            json.append(',');
            field(json, "error", ThrowableProxyUtil.asString(error));
        }
        return json.append("}\n").toString();
    }

    /** Railway's level names: debug, info, warn, error (trace is shown as debug). */
    static String level(Level level) {
        if (level == null) {
            return "info";
        }
        return switch (level.toInt()) {
            case Level.ERROR_INT -> "error";
            case Level.WARN_INT -> "warn";
            case Level.INFO_INT -> "info";
            default -> "debug";
        };
    }

    private static void field(StringBuilder json, String name, String value) {
        string(json, name);
        json.append(':');
        if (value == null) {
            json.append("null");
        } else {
            string(json, value);
        }
    }

    /** A JSON string: quotes, backslashes and every control character escaped (so it stays on one line). */
    static void string(StringBuilder json, String value) {
        json.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                        json.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        json.append(c);
                    }
                }
            }
        }
        json.append('"');
    }
}
