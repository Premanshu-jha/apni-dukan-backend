package in.apnidukan.common.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** H3: each log line is one JSON object on one line, with Railway's level names and the request's id. */
class JsonLogFormatTest {

    private final LoggerContext context = new LoggerContext();

    private LoggingEvent event(Level level, String message, Throwable error, Object... args) {
        return new LoggingEvent("test", context.getLogger("in.apnidukan.auth.service.AuthService"), level, message,
                error, args);
    }

    @Test
    void aLineHasTheLevelLoggerMessageAndRequestIdAsJsonOnOneLine() {
        LoggingEvent e = event(Level.WARN, "Team email \"{}\" not sent:\nnext\tline \\ {}", null, "Hi", "x");
        e.setMDCPropertyMap(Map.of(JsonLogFormat.REQUEST_ID, "3f9c0a7d12e4b6a1"));
        String line = new JsonLogFormat().format(e);

        assertThat(line).startsWith("{\"time\":\"").endsWith("}\n");
        assertThat(line.indexOf('\n')).isEqualTo(line.length() - 1);   // one line: a message's breaks are escaped
        assertThat(line).contains(",\"level\":\"warn\",\"logger\":\"in.apnidukan.auth.service.AuthService\","
                + "\"message\":\"Team email \\\"Hi\\\" not sent:\\nnext\\tline \\\\ x\","
                + "\"requestId\":\"3f9c0a7d12e4b6a1\",\"thread\":\"");
        assertThat(line).doesNotContain("\"error\"");
    }

    @Test
    void levelsAreRailwaysWords() {
        assertThat(JsonLogFormat.level(Level.ERROR)).isEqualTo("error");
        assertThat(JsonLogFormat.level(Level.WARN)).isEqualTo("warn");
        assertThat(JsonLogFormat.level(Level.INFO)).isEqualTo("info");
        assertThat(JsonLogFormat.level(Level.DEBUG)).isEqualTo("debug");
        assertThat(JsonLogFormat.level(Level.TRACE)).isEqualTo("debug");
    }

    @Test
    void outsideARequestThereIsNoRequestIdAndAnErrorKeepsItsStackTraceOnTheSameLine() {
        LoggingEvent e = event(Level.ERROR, "Job failed", new IllegalStateException("boom"));
        e.setMDCPropertyMap(Map.of());   // a job's thread: nothing in the MDC
        String line = new JsonLogFormat().format(e);
        assertThat(line).contains("\"level\":\"error\"").doesNotContain("requestId")
                .contains("\"error\":\"java.lang.IllegalStateException: boom\\n");
        assertThat(line.indexOf('\n')).isEqualTo(line.length() - 1);
    }

    @Test
    void controlCharactersCantBreakTheLine() {
        StringBuilder json = new StringBuilder();
        JsonLogFormat.string(json, "a\u0000b\u001fc\u2028d\re");
        assertThat(json.toString()).isEqualTo("\"a\\u0000b\\u001fc\\u2028d\\re\"");
    }
}
