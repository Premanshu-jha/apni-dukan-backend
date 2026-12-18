package in.apnidukan.auth.notify;

import in.apnidukan.common.error.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Checks the exact request MSG91 receives, against a fake MSG91 (nothing is really sent). */
class Msg91SmsSenderTest {

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer msg91 = MockRestServiceServer.bindTo(builder).build();

    private Msg91SmsSender sender() {
        return new Msg91SmsSender(builder, "https://control.msg91.com", "test-key", "otp-template", "moved-template", true);
    }

    @Test
    void sendsTheCodeWithTheOtpTemplateLikeOmr() {
        Msg91SmsSender sms = sender();
        msg91.expect(requestTo("https://control.msg91.com/api/v5/flow"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("authkey", "test-key"))
                .andExpect(content().json("""
                        {"template_id":"otp-template","short_url":"0",
                         "recipients":[{"mobiles":"919848012345","OTP":"123456"}]}"""))
                .andRespond(withSuccess("{\"type\":\"success\",\"message\":\"3463\"}", MediaType.APPLICATION_JSON));

        sms.sendOtp("9848012345", "123456");
        msg91.verify();
    }

    @Test
    void refusalFromMsg91TellsTheAppToTryAgain() {
        Msg91SmsSender sms = sender();
        msg91.expect(requestTo("https://control.msg91.com/api/v5/flow"))
                .andRespond(withSuccess("{\"type\":\"error\",\"message\":\"Insufficient balance\"}",
                        MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> sms.sendOtp("9848012345", "123456"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("SMS_FAILED"));
    }

    @Test
    void msg91DownTellsTheAppToTryAgain() {
        Msg91SmsSender sms = sender();
        msg91.expect(requestTo("https://control.msg91.com/api/v5/flow")).andRespond(withServerError());

        assertThatThrownBy(() -> sms.sendOtp("9848012345", "123456"))
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("SMS_FAILED"));
    }

    @Test
    void accountMovedNoticeUsesItsOwnTemplate() {
        msg91.expect(requestTo("https://control.msg91.com/api/v5/flow"))
                .andExpect(header("authkey", "test-key"))
                .andExpect(content().json("""
                        {"template_id":"moved-template","short_url":"0",
                         "recipients":[{"mobiles":"919848012345","ENDING":"0002"}]}"""))
                .andRespond(withSuccess("{\"type\":\"success\"}", MediaType.APPLICATION_JSON));

        sender().sendAccountMoved("9848012345", "0002");
        msg91.verify();
    }

    @Test
    void missingSettingsStopTheAppWithAClearMessage() {
        assertThatThrownBy(() -> new Msg91SmsSender(builder, "https://control.msg91.com", "", "", "", false))
                .hasMessageContaining("MSG91_AUTH_KEY");
        assertThatThrownBy(() -> new Msg91SmsSender(builder, "https://control.msg91.com", "key", "otp", "", true))
                .hasMessageContaining("MSG91_ACCOUNT_MOVED_TEMPLATE_ID");
    }

    @Test
    void accountMovedSmsSwitchedOffSendsNothingAndNeedsNoTemplate() {
        new Msg91SmsSender(builder, "https://control.msg91.com", "key", "otp", "", false)
                .sendAccountMoved("9848012345", "0002");
        msg91.verify(); // no request was made
    }

    private Msg91SmsSender withHashTemplate(String customerHash, String partnerHash) {
        return new Msg91SmsSender(builder, "https://control.msg91.com", "test-key", "otp-template", "moved-template",
                true, "hash-template", customerHash, partnerHash, "");
    }

    private void expectFlow(String json) {
        msg91.expect(requestTo("https://control.msg91.com/api/v5/flow"))
                .andExpect(header("authkey", "test-key"))
                .andExpect(content().json(json, true))
                .andRespond(withSuccess("{\"type\":\"success\"}", MediaType.APPLICATION_JSON));
    }

    @Test
    void eachAppGetsTheHashTemplateWithItsOwnHash() {
        // Real hashes are 11 characters and can hold + or /
        Msg91SmsSender sms = withHashTemplate("Ab+cD/eF12x", "Zz9/yY+8wQp");
        expectFlow("""
                {"template_id":"hash-template","short_url":"0",
                 "recipients":[{"mobiles":"919848012345","OTP":"123456","HASH":"Ab+cD/eF12x"}]}""");
        sms.sendOtp("9848012345", "123456", OtpApp.CUSTOMER);
        msg91.verify();

        msg91.reset();
        expectFlow("""
                {"template_id":"hash-template","short_url":"0",
                 "recipients":[{"mobiles":"919848012345","OTP":"654321","HASH":"Zz9/yY+8wQp"}]}""");
        sms.sendOtp("9848012345", "654321", OtpApp.PARTNER);
        msg91.verify();
    }

    @Test
    void withoutTheTemplateOrTheAppsHashOrTheAppTheCodeGoesOnTodaysTemplate() {
        String plain = """
                {"template_id":"otp-template","short_url":"0",
                 "recipients":[{"mobiles":"919848012345","OTP":"123456"}]}""";
        // the partner's hash isn't set
        Msg91SmsSender noPartnerHash = withHashTemplate("Ab+cD/eF12x", " ");
        expectFlow(plain);
        noPartnerHash.sendOtp("9848012345", "123456", OtpApp.PARTNER);
        msg91.verify();

        // the request didn't say which app
        msg91.reset();
        expectFlow(plain);
        noPartnerHash.sendOtp("9848012345", "123456", null);
        msg91.verify();

        // hashes set but no hash template
        msg91.reset();
        Msg91SmsSender noTemplate = new Msg91SmsSender(builder, "https://control.msg91.com", "test-key",
                "otp-template", "moved-template", true, "", "Ab+cD/eF12x", "Zz9/yY+8wQp", "");
        expectFlow(plain);
        noTemplate.sendOtp("9848012345", "123456", OtpApp.CUSTOMER);
        msg91.verify();
    }

    @Test
    void theAppFieldIsReadLenientlyAndAnUnknownValueIsNoApp() {
        assertThat(OtpApp.of("partner")).isEqualTo(OtpApp.PARTNER);
        assertThat(OtpApp.of(" CUSTOMER ")).isEqualTo(OtpApp.CUSTOMER);
        assertThat(OtpApp.of("watch")).isNull();
        assertThat(OtpApp.of(null)).isNull();
        assertThat(OtpApp.of("")).isNull();
    }

    @Test
    void theSupportCodeGoesOnItsOwnTemplateAndWithoutItIsRefusedNeverOnTheSignInOne() {
        Msg91SmsSender withTemplate = new Msg91SmsSender(builder, "https://control.msg91.com", "test-key",
                "otp-template", "moved-template", true, "", "", "", "support-template");
        assertThat(withTemplate.supportCodeReady()).isTrue();
        expectFlow("""
                {"template_id":"support-template","short_url":"0",
                 "recipients":[{"mobiles":"919848012345","OTP":"123456"}]}""");
        withTemplate.sendSupportCode("9848012345", "123456");
        msg91.verify();

        msg91.reset();
        Msg91SmsSender without = sender();
        assertThat(without.supportCodeReady()).isFalse();
        assertThatThrownBy(() -> without.sendSupportCode("9848012345", "123456"))
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("SUPPORT_CODE_SMS_OFF"));
        msg91.verify();   // nothing was sent
    }
}
