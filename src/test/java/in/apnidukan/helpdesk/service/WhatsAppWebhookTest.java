package in.apnidukan.helpdesk.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.helpdesk.repo.WhatsAppStore.InboxEvent;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The webhook's checks and Meta's format, without a database (WhatsAppIntegrationTest has the rest). */
class WhatsAppWebhookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SECRET = "meta-app-secret";
    private static final String SHARED = "a-shared-secret-of-at-least-32-characters";

    private static WhatsAppSettings settings(boolean on, String appSecret, String shared) {
        return new WhatsAppSettings(on, "https://graph.facebook.com/v23.0", "Authorization", "Bearer x", "PNID",
                "verify-token-0123456789", appSecret, "X-Clozest-Webhook-Secret", shared, "lookaside.fbsbx.com",
                false, "", "en=en", "SHOW_REPLY", 300, 20);
    }

    private static WhatsAppWebhook webhook(WhatsAppSettings s) {
        return new WhatsAppWebhook(s, null, Clock.systemUTC());
    }

    private static String sign(String secret, byte[] body) {
        return "sha256=" + HexFormat.of().formatHex(WhatsAppWebhook.hmac(secret, body));
    }

    @Test
    void offAnswersNotFoundBeforeLookingAtAnything() {
        WhatsAppWebhook off = webhook(settings(false, SECRET, ""));
        assertThatThrownBy(() -> off.checkSignature(null, null, new byte[0]))
                .satisfies(e -> assertThat(((ApiException) e).getStatus().value()).isEqualTo(404));
        assertThatThrownBy(() -> off.verify("subscribe", "verify-token-0123456789", "1"))
                .satisfies(e -> assertThat(((ApiException) e).getStatus().value()).isEqualTo(404));
    }

    @Test
    void onlyMetasSignatureOrTheSharedSecretIsAccepted() {
        byte[] body = "{\"object\":\"whatsapp_business_account\"}".getBytes(StandardCharsets.UTF_8);
        WhatsAppWebhook w = webhook(settings(true, SECRET, SHARED));
        w.checkSignature(sign(SECRET, body), null, body);
        w.checkSignature("SHA256=" + sign(SECRET, body).substring(7).toUpperCase(java.util.Locale.ROOT), null, body);
        w.checkSignature(null, SHARED, body);
        for (String bad : new String[] {null, "", "sha256=", "sha256=zz", sign("other", body), "md5=abc"}) {
            assertThatThrownBy(() -> w.checkSignature(bad, null, body))
                    .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("BAD_SIGNATURE"));
        }
        assertThatThrownBy(() -> w.checkSignature(null, SHARED + "x", body)).isInstanceOf(ApiException.class);
        // No shared secret set: a header claiming one is refused, even empty
        WhatsAppWebhook signedOnly = webhook(settings(true, SECRET, ""));
        assertThatThrownBy(() -> signedOnly.checkSignature(null, "", body)).isInstanceOf(ApiException.class);
    }

    @Test
    void theSubscriptionCheckEchoesTheChallengeOnlyForOurToken() {
        WhatsAppWebhook w = webhook(settings(true, SECRET, ""));
        assertThat(w.verify("subscribe", "verify-token-0123456789", "4242")).isEqualTo("4242");
        assertThatThrownBy(() -> w.verify("subscribe", "nope", "4242")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> w.verify("unsubscribe", "verify-token-0123456789", "4242"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void switchedOnWithoutWhatItNeedsTheServerDoesntStart() {
        assertThatThrownBy(() -> settings(true, "", "")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WHATSAPP_APP_SECRET");
        assertThatThrownBy(() -> settings(true, "", "short")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new WhatsAppSettings(true, "https://graph.facebook.com/v23.0", "Authorization", "",
                "PNID", "verify-token-0123456789", SECRET, "X", "", "", false, "", "", "SHOW_REPLY", 300, 20))
                .hasMessageContaining("WHATSAPP_AUTH_VALUE");
        assertThat(settings(false, "", "").enabled()).isFalse();   // off: nothing is needed
    }

    @Test
    void messagesStatusesAndEchoesAreReadFromMetasFormat() throws Exception {
        String body = """
                {"object":"whatsapp_business_account","entry":[{"id":"W","changes":[
                 {"field":"messages","value":{"metadata":{"phone_number_id":"PNID"},
                  "contacts":[{"wa_id":"919848012345","profile":{"name":"Ravi"}}],
                  "messages":[
                   {"from":"919848012345","id":"wamid.A","timestamp":"1765348200","type":"text","text":{"body":"Hi"}},
                   {"from":"919848012345","id":"wamid.B","timestamp":"1765348201","type":"image",
                    "image":{"id":"media1","mime_type":"image/jpeg","caption":"Bill"}},
                   {"from":"919848012345","id":"wamid.C","timestamp":"1765348202","type":"button",
                    "button":{"payload":"SHOW_REPLY","text":"Show reply"}}],
                  "statuses":[{"id":"wamid.out.1","status":"failed","timestamp":"1765348203",
                   "recipient_id":"919848012345","errors":[{"code":131047}]}]}},
                 {"field":"smb_message_echoes","value":{"metadata":{"phone_number_id":"PNID"},
                  "message_echoes":[{"from":"916301647629","to":"919848012345","id":"wamid.E","timestamp":"1765348204",
                   "type":"text","text":{"body":"Owner here"}}]}},
                 {"field":"messages","value":{"metadata":{"phone_number_id":"OTHER"},
                  "messages":[{"from":"919848012345","id":"wamid.X","timestamp":"1765348205","type":"text",
                   "text":{"body":"another number of the account"}}]}}]}]}""";
        List<InboxEvent> events = WhatsAppWebhook.parse(JSON.readTree(body), "PNID");
        assertThat(events).extracting(InboxEvent::id).containsExactly("wamid.A", "wamid.B", "wamid.C",
                "status:wamid.out.1:FAILED", "wamid.E");
        assertThat(events).extracting(InboxEvent::kind).containsExactly("MESSAGE", "MESSAGE", "MESSAGE", "STATUS",
                "ECHO");
        assertThat(JSON.readTree(events.get(0).payload()).path("name").asString()).isEqualTo("Ravi");
        assertThat(JSON.readTree(events.get(1).payload()).path("mediaId").asString()).isEqualTo("media1");
        assertThat(JSON.readTree(events.get(1).payload()).path("text").asString()).isEqualTo("Bill");
        assertThat(JSON.readTree(events.get(2).payload()).path("button").asString()).isEqualTo("SHOW_REPLY");
        assertThat(JSON.readTree(events.get(3).payload()).path("code").asString()).isEqualTo("131047");
        assertThat(JSON.readTree(events.get(4).payload()).path("phone").asString()).isEqualTo("919848012345");
        // One sender's events share a key that isn't their number
        assertThat(events.get(0).senderKey()).isEqualTo(events.get(4).senderKey()).doesNotContain("9848012345");
        assertThat(events.get(0).sentAt().getEpochSecond()).isEqualTo(1765348200L);
    }

    @Test
    void wordsLongerThanWhatsAppAllowsAreCutAndJunkIsSkipped() throws Exception {
        String longText = "x".repeat(10_000);
        String body = "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"changes\":[{\"field\":\"messages\","
                + "\"value\":{\"messages\":[{\"from\":\"919848012345\",\"id\":\"wamid.L\",\"type\":\"text\","
                + "\"text\":{\"body\":\"" + longText + "\"}},{\"from\":\"12\",\"id\":\"wamid.S\",\"type\":\"text\"},"
                + "{\"from\":\"919848012345\",\"type\":\"text\"}]}}]}]}";
        List<InboxEvent> events = WhatsAppWebhook.parse(JSON.readTree(body), "");
        assertThat(events).hasSize(1);
        assertThat(JSON.readTree(events.get(0).payload()).path("text").asString()).hasSize(WhatsAppWebhook.TEXT_MAX);
    }
}
