package in.apnidukan.helpdesk.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.helpdesk.repo.WhatsAppStore.InboxEvent;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The webhook's checks, the settings' refusals and Meta's format, without a database (WhatsAppIntegrationTest has the rest). */
class WhatsAppWebhookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SECRET = "meta-app-secret";
    private static final String DIALOG = "dialog-webhook-secret";
    private static final String SHARED = "a-shared-secret-of-at-least-32-characters";
    private static final String KEY = "sender-key-secret-0123456789-abcdefghij";

    static WhatsAppSettings settings(boolean on, String base, String phoneNumberId, String appSecret, String dialog,
                                     String shared, String senderKey) {
        return new WhatsAppSettings(on, base, "Authorization", "Bearer x", phoneNumberId, "verify-token-0123456789",
                appSecret, dialog, "X-Clozest-Webhook-Secret", shared, senderKey, "lookaside.fbsbx.com", false, "",
                "en=en", "SHOW_REPLY", 300, 20);
    }

    private static WhatsAppSettings meta(String appSecret, String dialog, String shared) {
        return settings(true, "https://graph.facebook.com/v23.0", "PNID", appSecret, dialog, shared, KEY);
    }

    private static WhatsAppWebhook webhook(WhatsAppSettings s) {
        return new WhatsAppWebhook(s, null, Clock.systemUTC());
    }

    private static String hex(String secret, byte[] body) {
        return HexFormat.of().formatHex(WhatsAppWebhook.hmac(secret, body));
    }

    @Test
    void offAnswersNotFoundBeforeLookingAtAnything() {
        WhatsAppWebhook off = webhook(settings(false, "", "", "", "", "", ""));
        assertThatThrownBy(() -> off.checkSignature(null, null, null, new byte[0]))
                .satisfies(e -> assertThat(((ApiException) e).getStatus().value()).isEqualTo(404));
        assertThatThrownBy(() -> off.verify("subscribe", "verify-token-0123456789", "1"))
                .satisfies(e -> assertThat(((ApiException) e).getStatus().value()).isEqualTo(404));
    }

    @Test
    void withMetasAppSecretOnlyItsSignatureIsAccepted() {
        byte[] body = "{\"object\":\"whatsapp_business_account\"}".getBytes(StandardCharsets.UTF_8);
        WhatsAppWebhook w = webhook(meta(SECRET, "", ""));
        w.checkSignature("sha256=" + hex(SECRET, body), null, null, body);
        w.checkSignature("SHA256=" + hex(SECRET, body).toUpperCase(Locale.ROOT), null, null, body);
        for (String bad : new String[] {null, "", "sha256=", "sha256=zz", "sha256=" + hex("other", body), "md5=abc",
                hex(SECRET, body)}) {
            assertThatThrownBy(() -> w.checkSignature(bad, null, null, body))
                    .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("BAD_SIGNATURE"));
        }
        // A 360dialog signature or a shared secret is no use when Meta signs
        assertThatThrownBy(() -> w.checkSignature(null, hex(SECRET, body), SHARED, body))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void with360dialogsSecretItsSignatureIsAccepted() {
        byte[] body = "{\"object\":\"whatsapp_business_account\"}".getBytes(StandardCharsets.UTF_8);
        WhatsAppWebhook w = webhook(settings(true, "https://waba-v2.360dialog.io", "", "", DIALOG, "", KEY));
        w.checkSignature(null, hex(DIALOG, body), null, body);
        assertThatThrownBy(() -> w.checkSignature(null, "sha256=" + hex(DIALOG, body), null, body))
                .isInstanceOf(ApiException.class);   // no prefix in 360dialog's header
        assertThatThrownBy(() -> w.checkSignature("sha256=" + hex(DIALOG, body), null, null, body))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> w.checkSignature(null, hex("other", body), null, body))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void aProviderThatDoesntSignSendsTheSharedSecret() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        WhatsAppWebhook w = webhook(settings(true, "https://bsp.example", "", "", "", SHARED, KEY));
        w.checkSignature(null, null, SHARED, body);
        assertThatThrownBy(() -> w.checkSignature(null, null, SHARED + "x", body)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> w.checkSignature(null, null, null, body)).isInstanceOf(ApiException.class);
    }

    @Test
    void theSubscriptionCheckEchoesTheChallengeOnlyForOurToken() {
        WhatsAppWebhook w = webhook(meta(SECRET, "", ""));
        assertThat(w.verify("subscribe", "verify-token-0123456789", "4242")).isEqualTo("4242");
        assertThatThrownBy(() -> w.verify("subscribe", "nope", "4242")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> w.verify("unsubscribe", "verify-token-0123456789", "4242"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void switchedOnWithoutWhatItNeedsTheServerDoesntStart() {
        assertThatThrownBy(() -> meta("", "", "")).hasMessageContaining("exactly one");
        assertThatThrownBy(() -> meta(SECRET, "", SHARED)).hasMessageContaining("exactly one");   // two ways
        assertThatThrownBy(() -> meta(SECRET, DIALOG, "")).hasMessageContaining("exactly one");
        assertThatThrownBy(() -> settings(true, "https://bsp.example", "", "", "", "short", KEY))
                .hasMessageContaining("32");
        assertThatThrownBy(() -> settings(true, "http://graph.facebook.com/v23.0", "PNID", SECRET, "", "", KEY))
                .hasMessageContaining("https");
        assertThatThrownBy(() -> settings(true, "https://graph.facebook.com/v23.0", "", SECRET, "", "", KEY))
                .hasMessageContaining("WHATSAPP_PHONE_NUMBER_ID");
        assertThatThrownBy(() -> settings(true, "https://graph.facebook.com/v23.0", "PNID", SECRET, "", "", "short"))
                .hasMessageContaining("WHATSAPP_SENDER_KEY_SECRET");
        assertThatThrownBy(() -> new WhatsAppSettings(true, "https://graph.facebook.com/v23.0", "Authorization", "",
                "PNID", "verify-token-0123456789", SECRET, "", "X", "", KEY, "", false, "", "", "SHOW_REPLY", 300, 20))
                .hasMessageContaining("WHATSAPP_AUTH_VALUE");
        // A test server on this machine may be plain http; 360dialog needs no phone-number id
        assertThat(settings(true, "http://127.0.0.1:8080", "PNID", SECRET, "", "", KEY).enabled()).isTrue();
        assertThat(settings(true, "https://waba-v2.360dialog.io", "", "", DIALOG, "", KEY).enabled()).isTrue();
        assertThat(settings(false, "", "", "", "", "", "").enabled()).isFalse();   // off: nothing is needed
    }

    @Test
    void theInboxKeyIsKeyedSoItCantBeReversedFromTheNumber() {
        WhatsAppSettings a = meta(SECRET, "", "");
        WhatsAppSettings b = settings(true, "https://graph.facebook.com/v23.0", "PNID", SECRET, "", "",
                KEY.replace('0', '9'));
        assertThat(a.senderKey("919848012345")).hasSize(64).isEqualTo(a.senderKey("919848012345"))
                .isNotEqualTo(b.senderKey("919848012345")).isNotEqualTo(a.senderKey("919848012346"));
        assertThat(a.templateLanguage("te")).isEqualTo("en");   // only approved languages: English by default
    }

    @Test
    void messagesStatusesEchoesAndDisconnectionsAreReadFromMetasFormat() throws Exception {
        String body = """
                {"object":"whatsapp_business_account","entry":[{"id":"W","time":1765348300,"changes":[
                 {"field":"messages","value":{"metadata":{"phone_number_id":"PNID"},
                  "contacts":[{"wa_id":"919848012345","profile":{"name":"Ravi"}}],
                  "messages":[
                   {"from":"919848012345","id":"wamid.A","timestamp":"1765348200","type":"text","text":{"body":"Hi"}},
                   {"from":"919848012345","id":"wamid.B","timestamp":"1765348201","type":"image",
                    "image":{"id":"media1","mime_type":"image/jpeg","caption":"Bill"}},
                   {"from":"919848012345","id":"wamid.C","timestamp":"1765348202","type":"button",
                    "button":{"payload":"SHOW_REPLY","text":"Show reply"}},
                   {"from":"919848012345","id":"wamid.U","timestamp":"1765348203","type":"unsupported",
                    "errors":[{"code":131051}]}],
                  "statuses":[{"id":"wamid.out.1","status":"failed","timestamp":"1765348203",
                   "recipient_id":"919848012345","errors":[{"code":131047}]}]}},
                 {"field":"smb_message_echoes","value":{"metadata":{"phone_number_id":"PNID"},
                  "message_echoes":[{"from":"916301647629","to":"919848012345","id":"wamid.E","timestamp":"1765348204",
                   "type":"text","text":{"body":"Owner here"}}]}},
                 {"field":"account_update","value":{"phone_number":"916301647629","event":"PARTNER_REMOVED"}},
                 {"field":"messages","value":{"metadata":{"phone_number_id":"OTHER"},
                  "messages":[{"from":"919848012345","id":"wamid.X","timestamp":"1765348205","type":"text",
                   "text":{"body":"another number of the account"}}]}}]}]}""";
        WhatsAppSettings s = meta(SECRET, "", "");
        List<InboxEvent> events = WhatsAppWebhook.parse(JSON.readTree(body), "PNID", s::senderKey);
        assertThat(events).extracting(InboxEvent::id).containsExactly("wamid.A", "wamid.B", "wamid.C", "wamid.U",
                "status:wamid.out.1:FAILED", "wamid.E", "account:PARTNER_REMOVED:1765348300");
        assertThat(events).extracting(InboxEvent::kind).containsExactly("MESSAGE", "MESSAGE", "MESSAGE", "MESSAGE",
                "STATUS", "ECHO", "ACCOUNT");
        assertThat(JSON.readTree(events.get(0).payload()).path("name").asString()).isEqualTo("Ravi");
        assertThat(JSON.readTree(events.get(1).payload()).path("mediaId").asString()).isEqualTo("media1");
        assertThat(JSON.readTree(events.get(1).payload()).path("text").asString()).isEqualTo("Bill");
        assertThat(JSON.readTree(events.get(2).payload()).path("button").asString()).isEqualTo("SHOW_REPLY");
        assertThat(JSON.readTree(events.get(3).payload()).path("error").asString()).isEqualTo("131051");
        assertThat(JSON.readTree(events.get(4).payload()).path("code").asString()).isEqualTo("131047");
        assertThat(JSON.readTree(events.get(5).payload()).path("phone").asString()).isEqualTo("919848012345");
        assertThat(JSON.readTree(events.get(6).payload()).path("event").asString()).isEqualTo("PARTNER_REMOVED");
        // One sender's events share a key that isn't their number
        assertThat(events.get(0).senderKey()).isEqualTo(events.get(5).senderKey()).doesNotContain("9848012345");
        assertThat(events.get(0).sentAt().getEpochSecond()).isEqualTo(1765348200L);
    }

    @Test
    void wordsLongerThanWhatsAppAllowsAreCutAndJunkIsSkipped() throws Exception {
        String longText = "x".repeat(10_000);
        String body = "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"changes\":[{\"field\":\"messages\","
                + "\"value\":{\"messages\":[{\"from\":\"919848012345\",\"id\":\"wamid.L\",\"type\":\"text\","
                + "\"text\":{\"body\":\"" + longText + "\"}},{\"from\":\"12\",\"id\":\"wamid.S\",\"type\":\"text\"},"
                + "{\"from\":\"919848012345\",\"type\":\"text\"}]}}]}]}";
        List<InboxEvent> events = WhatsAppWebhook.parse(JSON.readTree(body), "", p -> "k");
        assertThat(events).hasSize(1);
        assertThat(JSON.readTree(events.get(0).payload()).path("text").asString()).hasSize(WhatsAppWebhook.TEXT_MAX);
    }
}
