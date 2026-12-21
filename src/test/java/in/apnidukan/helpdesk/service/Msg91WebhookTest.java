package in.apnidukan.helpdesk.service;

import in.apnidukan.helpdesk.repo.Msg91EventStore.Event;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What is kept from MSG91's webhook bodies, and what is matched on (number, our id, Meta's user id). */
class Msg91WebhookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-21T08:00:00Z");
    private static final UUID OURS = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final Msg91Settings SETTINGS = new Msg91Settings("msg91", false, "919000000001", "key",
            Msg91Settings.DEFAULT_URL, "s".repeat(32), "");

    private static List<Event> parse(String json) {
        return Msg91Webhook.parse(JSON.readTree(json), SETTINGS, NOW);
    }

    private static String report(String event, String extra) {
        return "{\"crqid\":\"" + OURS + "\",\"customerNumber\":\"919848012345\",\"uuid\":\"wamid.A1\","
                + "\"eventName\":\"" + event + "\",\"direction\":\"1\",\"integratedNumber\":\"919000000001\","
                + "\"ts\":\"2026-12-21T13:20:00+05:30\",\"content\":\"Thank you for visiting\"" + extra + "}";
    }

    @Test
    void aReportIsKeptByOurIdAndNumberWithNothingOfTheMessage() {
        List<Event> events = parse(report("delivered", ""));
        assertThat(events).containsExactly(new Event("out:wamid.A1:DELIVERED", "STATUS", OURS, "9848012345", null,
                "DELIVERED", null, Instant.parse("2026-12-21T07:50:00Z")));
        // The same event twice has the same key (kept once); another status of it a key of its own
        assertThat(parse(report("delivered", ""))).extracting(Event::key).containsExactly("out:wamid.A1:DELIVERED");
        assertThat(parse(report("read", ""))).extracting(Event::key).containsExactly("out:wamid.A1:READ");
        // A failure keeps Meta's code, never a longer run of digits
        assertThat(parse(report("failed", ",\"reason\":\"131049: not delivered\""))).extracting(Event::code)
                .containsExactly("131049");
        assertThat(parse(report("failed", ",\"reason\":\"9848012345 is not on WhatsApp\""))).extracting(Event::code)
                .containsExactly((String) null);
    }

    @Test
    void notOursIsNotKept() {
        assertThat(parse(report("delivered", "").replace("919000000001", "919000000002")))
                .as("another integrated number").isEmpty();
        assertThat(parse(report("delivered", "").replace(OURS.toString(), "campaign-7"))).as("not our id").isEmpty();
        assertThat(parse(report("clicked", ""))).as("an unknown event").isEmpty();
        assertThat(parse(report("delivered", "").replace("\"customerNumber\":\"919848012345\",", "")))
                .as("no number and no user id").isEmpty();
        assertThat(parse(report("delivered", "").replace("2026-12-21T13:20:00+05:30", "2026-12-10T13:20:00+05:30")))
                .as("older than 7 days").isEmpty();
        assertThat(parse("[1, \"x\", null]")).isEmpty();
    }

    @Test
    void metasUserIdIsKeptBesideTheNumberOrAlone() {
        Event both = parse(report("delivered", ",\"bsuid\":\"IN.1234567890abcdef\"")).get(0);
        assertThat(both.phone()).isEqualTo("9848012345");
        assertThat(both.bsuid()).isEqualTo("IN.1234567890abcdef");
        Event alone = parse(report("read", ",\"user_id\":\"IN.99\"").replace("\"customerNumber\":\"919848012345\",",
                "")).get(0);
        assertThat(alone.phone()).isNull();
        assertThat(alone.bsuid()).isEqualTo("IN.99");
        assertThat(alone.ourId()).isEqualTo(OURS);
    }

    @Test
    void anIncomingMessageIsKeptOnlyAsStopOrStart() {
        String in = "{\"customerNumber\":\"919848012345\",\"uuid\":\"wamid.IN1\",\"eventName\":\"inbound\","
                + "\"direction\":\"0\",\"integratedNumber\":\"919000000001\",\"ts\":\"1797839400\",\"text\":\"%s\","
                + "\"customerName\":\"Ravi\"}";
        assertThat(parse(String.format(in, "Stop."))).containsExactly(new Event("in:wamid.IN1:STOP", "WORD", null,
                "9848012345", null, "STOP", null, Instant.ofEpochSecond(1797839400)));
        assertThat(parse(String.format(in, "రోకెను")).isEmpty()).isTrue();
        assertThat(parse(String.format(in, "ఆపు"))).extracting(Event::state).containsExactly("STOP");
        assertThat(parse(String.format(in, "start"))).extracting(Event::state).containsExactly("START");
        assertThat(parse(String.format(in, "Can I book for 5 pm?"))).as("anything else is not kept").isEmpty();
        // A list of events; one without MSG91's message id still gets the same key each time
        String noId = String.format(in, "STOP").replace("\"uuid\":\"wamid.IN1\",", "");
        List<Event> twice = parse("[" + noId + "," + noId + "]");
        assertThat(twice).hasSize(2);
        assertThat(twice.get(0).key()).isEqualTo(twice.get(1).key());
    }

    @Test
    void theEventsOwnTimeIsReadInEveryFormAndNeverLaterThanNow() {
        assertThat(Msg91Webhook.time(JSON.readTree("{\"ts\":\"2026-12-21 13:20:00\"}"), NOW))
                .as("India time without a zone").isEqualTo(Instant.parse("2026-12-21T07:50:00Z"));
        assertThat(Msg91Webhook.time(JSON.readTree("{\"ts\":1797839400000}"), NOW))
                .isEqualTo(Instant.ofEpochMilli(1797839400000L));
        assertThat(Msg91Webhook.time(JSON.readTree("{\"requestedAt\":\"2026-12-21T07:00:00Z\"}"), NOW))
                .isEqualTo(Instant.parse("2026-12-21T07:00:00Z"));
        assertThat(Msg91Webhook.time(JSON.readTree("{\"ts\":\"2026-12-22T07:00:00Z\"}"), NOW)).isEqualTo(NOW);
        assertThat(Msg91Webhook.time(JSON.readTree("{\"ts\":\"soon\"}"), NOW)).isEqualTo(NOW);
        assertThat(Duration.between(Instant.ofEpochSecond(1797839400), NOW).isNegative()).isFalse();
    }

    @Test
    void aStartWithoutATimeCountsAsTheOldestSoItNeverUndoesAStopWhileAStopTakesNow() {
        String in = "{\"customerNumber\":\"919848012345\",\"uuid\":\"wamid.%s\",\"eventName\":\"inbound\","
                + "\"integratedNumber\":\"919000000001\",\"text\":\"%s\"}";
        assertThat(parse(String.format(in, "S", "START"))).extracting(Event::at).containsExactly(Instant.EPOCH);
        assertThat(parse(String.format(in, "T", "STOP"))).extracting(Event::at).containsExactly(NOW);
    }
}
