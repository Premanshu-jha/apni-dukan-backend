package in.apnidukan.config;

import in.apnidukan.auth.notify.EmailSender;
import in.apnidukan.auth.notify.LoggingEmailSender;
import in.apnidukan.auth.notify.LoggingSmsSender;
import in.apnidukan.auth.notify.SmsSender;
import in.apnidukan.notifications.service.LoggingPushSender;
import in.apnidukan.notifications.service.PushSender;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductionSafetyCheckTest {

    private final SmsSender realSms = new SmsSender() {
        @Override
        public void sendOtp(String phone, String code) { }

        @Override
        public void sendAccountMoved(String phone, String newPhoneEnding) { }

        @Override
        public void sendSupportCode(String phone, String code) { }
    };
    private final EmailSender realEmail = (to, subject, body) -> { };
    private final PushSender realPush = (device, payload) -> PushSender.Result.SENT;

    @Test
    void productionNeedsTheRealCallerIpAndTheRobotCheck() {
        assertThatThrownBy(() -> ProductionSafetyCheck.checkSignInAbuse(true, false, true))
                .hasMessageContaining("CLIENT_IP_HEADER");
        assertThatThrownBy(() -> ProductionSafetyCheck.checkSignInAbuse(true, true, false))
                .hasMessageContaining("TURNSTILE_SECRET_KEY");
        assertThatCode(() -> ProductionSafetyCheck.checkSignInAbuse(true, true, true)).doesNotThrowAnyException();
        assertThatCode(() -> ProductionSafetyCheck.checkSignInAbuse(false, false, false)).doesNotThrowAnyException();
    }

    @Test
    void productionReadsTheCallersIpOnlyFromRailwaysHeader() {
        // A header a direct caller can write, or one naming a shared proxy, is refused
        for (String header : new String[] {"CF-Connecting-IP", " cf-connecting-ip ", "True-Client-IP", "X-Real-IP"}) {
            assertThatThrownBy(() -> ProductionSafetyCheck.checkEdge(true, header))
                    .as(header).hasMessageContaining("X-Forwarded-For");
        }
        assertThatCode(() -> ProductionSafetyCheck.checkEdge(true, "X-Forwarded-For")).doesNotThrowAnyException();
        assertThatCode(() -> ProductionSafetyCheck.checkEdge(true, " x-forwarded-for ")).doesNotThrowAnyException();
        // Unset is checkSignInAbuse's to refuse; development takes anything
        assertThatCode(() -> ProductionSafetyCheck.checkEdge(true, "")).doesNotThrowAnyException();
        assertThatCode(() -> ProductionSafetyCheck.checkEdge(false, "CF-Connecting-IP")).doesNotThrowAnyException();
    }

    @Test
    void developmentAllowsConsoleCodesAndLocalhost() {
        assertThatCode(() -> ProductionSafetyCheck.check(false, new LoggingSmsSender(), new LoggingEmailSender(),
                "http://localhost:5173", new LoggingPushSender())).doesNotThrowAnyException();
    }

    @Test
    void productionRefusesOtpsInTheLog() {
        assertThatThrownBy(() -> ProductionSafetyCheck.check(true, new LoggingSmsSender(), realEmail,
                "https://shop.example.in", realPush)).hasMessageContaining("SMS_PROVIDER=log");
    }

    @Test
    void productionRefusesEmailCodesInTheLog() {
        assertThatThrownBy(() -> ProductionSafetyCheck.check(true, realSms, new LoggingEmailSender(),
                "https://shop.example.in", realPush)).hasMessageContaining("MAIL_ENABLED=false");
    }

    @Test
    void productionWithGmailOnlyWarns() {
        assertThatCode(() -> ProductionSafetyCheck.check(true, realSms,
                new in.apnidukan.auth.notify.SmtpEmailSender(
                        org.mockito.Mockito.mock(org.springframework.mail.javamail.JavaMailSender.class),
                        "shop@gmail.com", "app-password", ""),
                "https://shop.example.in", realPush)).doesNotThrowAnyException();
    }

    @Test
    void productionRefusesResendsTestSender() {
        assertThatThrownBy(() -> ProductionSafetyCheck.check(true, realSms,
                new in.apnidukan.auth.notify.ResendEmailSender("re_key", "Apni Dukan <onboarding@resend.dev>",
                        in.apnidukan.auth.notify.ResendEmailSender.RESEND),
                "https://shop.example.in", realPush)).hasMessageContaining("EMAIL_FROM");
        assertThatCode(() -> ProductionSafetyCheck.check(true, realSms,
                new in.apnidukan.auth.notify.ResendEmailSender("re_key", "Clozest <no-reply@clozest.in>",
                        in.apnidukan.auth.notify.ResendEmailSender.RESEND),
                "https://shop.example.in", realPush)).doesNotThrowAnyException();
    }

    @Test
    void productionRefusesLocalhostOrAnyOriginInCors() {
        assertThatThrownBy(() -> ProductionSafetyCheck.check(true, realSms, realEmail, "http://localhost:5173", realPush))
                .hasMessageContaining("CORS_ALLOWED_ORIGINS");
        assertThatThrownBy(() -> ProductionSafetyCheck.check(true, realSms, realEmail, "*", realPush))
                .hasMessageContaining("CORS_ALLOWED_ORIGINS");
    }

    @Test
    void productionStartsWithTheAccountMovedSmsOffAndSaysTheNoticeIsEmailOnly() {
        // Imran's re-check F4 (decision b): a WARN, not a refusal, until the DLT template is approved
        assertThat(ProductionSafetyCheck.noteAccountMovedSms(true, false)).isTrue();
        assertThat(ProductionSafetyCheck.noteAccountMovedSms(true, true)).isFalse();
        assertThat(ProductionSafetyCheck.noteAccountMovedSms(false, false)).isFalse();
    }

    @Test
    void productionRefusesNotificationsInTheLog() {
        assertThatThrownBy(() -> ProductionSafetyCheck.check(true, realSms, realEmail, "https://shop.example.in",
                new LoggingPushSender())).hasMessageContaining("VAPID");
    }

    @Test
    void productionWithRealSettingsStarts() {
        assertThatCode(() -> ProductionSafetyCheck.check(true, realSms, realEmail, "https://shop.example.in", realPush))
                .doesNotThrowAnyException();
    }

    @Test
    void productionMigratesOnlyThroughNeonsDirectUrl() {
        String pooled = "jdbc:postgresql://ep-x-pooler.ap-southeast-1.aws.neon.tech/db";
        String direct = "jdbc:postgresql://ep-x.ap-southeast-1.aws.neon.tech/db";
        for (String bad : new String[] {"", pooled}) {
            assertThatThrownBy(() -> ProductionSafetyCheck.checkMigrationUrl(true, true, bad, pooled))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("DB_URL_DIRECT");
        }
        assertThatThrownBy(() -> ProductionSafetyCheck.checkMigrationUrl(true, true, direct, direct))
                .isInstanceOf(IllegalStateException.class);   // DB_URL_DIRECT not set: Flyway fell back to DB_URL
        assertThatCode(() -> ProductionSafetyCheck.checkMigrationUrl(true, true, direct, pooled)).doesNotThrowAnyException();
        assertThatCode(() -> ProductionSafetyCheck.checkMigrationUrl(false, true, "", pooled)).doesNotThrowAnyException();
        // Migrations run by GitHub's job instead (MIGRATE_ON_START=false): the server needs no direct URL at all
        assertThatCode(() -> ProductionSafetyCheck.checkMigrationUrl(true, false, "", pooled)).doesNotThrowAnyException();
    }

    @Test
    void aServerThatStillMigratesItselfIsNotedNotRefused() {
        assertThat(ProductionSafetyCheck.noteMigrationUser(true, true)).isTrue();
        assertThat(ProductionSafetyCheck.noteMigrationUser(true, false)).isFalse();
        assertThat(ProductionSafetyCheck.noteMigrationUser(false, true)).isFalse();
    }

    @Test
    void theRealServerNeedsTheAccountMovedSmsTemplateSetAndNotBlankOnlyWhileTheSmsIsOn() {
        assertThatThrownBy(() -> ProductionSafetyCheck.checkAccountMovedTemplate(true, true, null))
                .hasMessageContaining("MSG91_ACCOUNT_MOVED_TEMPLATE_ID");
        assertThatThrownBy(() -> ProductionSafetyCheck.checkAccountMovedTemplate(true, true, ""))
                .hasMessageContaining("MSG91_ACCOUNT_MOVED_TEMPLATE_ID");
        assertThatThrownBy(() -> ProductionSafetyCheck.checkAccountMovedTemplate(true, true, "   "))
                .hasMessageContaining("MSG91_ACCOUNT_MOVED_TEMPLATE_ID");
        assertThatCode(() -> ProductionSafetyCheck.checkAccountMovedTemplate(true, true, "64f0a1b2c3d4e5f6a7b8c9d0"))
                .doesNotThrowAnyException();
        assertThatCode(() -> ProductionSafetyCheck.checkAccountMovedTemplate(true, false, ""))
                .as("the SMS off: email and in-app notice only").doesNotThrowAnyException();
        assertThatCode(() -> ProductionSafetyCheck.checkAccountMovedTemplate(false, true, ""))
                .as("not the real server").doesNotThrowAnyException();
    }

    @Test
    void theRealServerRefusesToRunPaymentFollowUpsInline() {
        // Imran's F7: inline follow-ups are for tests; on the real server the webhook would wait for its calls
        assertThatThrownBy(() -> ProductionSafetyCheck.checkFollowUpsInline(true, true))
                .hasMessageContaining("APP_PAYMENTS_FOLLOWUPS_INLINE");
        assertThatCode(() -> ProductionSafetyCheck.checkFollowUpsInline(true, false)).doesNotThrowAnyException();
        assertThatCode(() -> ProductionSafetyCheck.checkFollowUpsInline(false, true)).as("tests")
                .doesNotThrowAnyException();
    }

    @Test
    void msg91WithoutItsWebhookSecretIsRefusedOnTheRealServerOnly() {
        assertThatThrownBy(() -> ProductionSafetyCheck.checkWhatsAppWebhookSecret(true, true, false))
                .hasMessageContaining("WHATSAPP_WEBHOOK_SECRET");
        ProductionSafetyCheck.checkWhatsAppWebhookSecret(true, true, true);
        ProductionSafetyCheck.checkWhatsAppWebhookSecret(true, false, false);
        ProductionSafetyCheck.checkWhatsAppWebhookSecret(false, true, false);
    }
}
