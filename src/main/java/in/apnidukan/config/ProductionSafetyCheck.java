package in.apnidukan.config;

import in.apnidukan.auth.service.HumanCheck;
import in.apnidukan.common.web.ClientAddress;

import in.apnidukan.auth.notify.EmailSender;
import in.apnidukan.auth.notify.LoggingEmailSender;
import in.apnidukan.auth.notify.LoggingSmsSender;
import in.apnidukan.auth.notify.ResendEmailSender;
import in.apnidukan.auth.notify.SmtpEmailSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import in.apnidukan.auth.notify.SmsSender;
import in.apnidukan.notifications.service.LoggingPushSender;
import in.apnidukan.notifications.service.PushSender;
import in.apnidukan.shops.service.AddressLocator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * App-level startup check (it looks at several modules, so it lives outside common).
 * On the real server (APP_PRODUCTION=true) the app refuses to start with development-only settings:
 * codes printed in the log (anyone reading logs could sign in as anyone), notifications that are only logged, or
 * the shop app's localhost address in CORS.
 */
@Component
public class ProductionSafetyCheck {

    private static final Logger log = LoggerFactory.getLogger(ProductionSafetyCheck.class);

    public ProductionSafetyCheck(@Value("${app.production:false}") boolean production, SmsSender sms,
                                 EmailSender email, @Value("${app.cors.allowed-origins}") String corsOrigins,
                                 @Value("${app.sms.account-moved.enabled:false}") boolean accountMovedSms,
                                 PushSender push, ClientAddress client, HumanCheck humans,
                                 @Value("${spring.flyway.url:}") String migrationUrl,
                                 @Value("${spring.datasource.url:}") String appUrl, AddressLocator addresses,
                                 @Value("${spring.flyway.enabled:true}") boolean migrateOnStart,
                                 @Value("${app.sms.msg91.account-moved-template-id:}") String accountMovedTemplateId,
                                 @Value("${app.payments.follow-ups.inline:false}") boolean followUpsInline,
                                 in.apnidukan.helpdesk.service.Msg91Settings msg91) {
        checkFollowUpsInline(production, followUpsInline);
        checkWhatsAppWebhookSecret(production, msg91.on(), msg91.hasSecret());
        check(production, sms, email, corsOrigins, push);
        noteAccountMovedSms(production, accountMovedSms);
        checkAccountMovedTemplate(production, accountMovedSms, accountMovedTemplateId);
        noteAddressSearch(production, addresses.enabled());
        checkSignInAbuse(production, client.configured(), humans.enabled());
        checkEdge(production, client.header());
        checkMigrationUrl(production, migrateOnStart, migrationUrl, appUrl);
        noteMigrationUser(production, migrateOnStart);
    }

    /**
     * Imran's F7: app.payments.follow-ups.inline (APP_PAYMENTS_FOLLOWUPS_INLINE) is for tests only: on the real server
     * it would make Razorpay's webhook wait for the calls it starts (and time out). Refused there.
     */
    /**
     * Nikhil's M1: MSG91 switched on without WHATSAPP_WEBHOOK_SECRET would send thank-yous while refusing every STOP and
     * delivery report (and MSG91 pauses a webhook that keeps getting 403). Refused on the real server; allowed in tests
     * and locally.
     */
    static void checkWhatsAppWebhookSecret(boolean production, boolean msg91, boolean hasSecret) {
        if (production && msg91 && !hasSecret) {
            throw new IllegalStateException("APP_PRODUCTION=true and WHATSAPP_PROVIDER=msg91 but WHATSAPP_WEBHOOK_SECRET is "
                    + "not set: every STOP and delivery report would be refused. Set it (32+ characters) here and in "
                    + "MSG91's webhook header X-Clozest-Webhook-Secret.");
        }
    }

    static void checkFollowUpsInline(boolean production, boolean inline) {
        if (production && inline) {
            throw new IllegalStateException("APP_PRODUCTION=true but app.payments.follow-ups.inline is true "
                    + "(APP_PAYMENTS_FOLLOWUPS_INLINE): that is for tests only; unset it.");
        }
    }

    /**
     * Imran's re-check F4 (decision b): the account-moved SMS waits for its DLT template's approval. Until it is on
     * (SMS_ACCOUNT_MOVED_ENABLED=true), the real server starts and says so once: an account move is told by the email
     * notice only (an accepted risk, docs/release/2026-12-18.md §8). Returns whether it warned.
     */
    static boolean noteAccountMovedSms(boolean production, boolean enabled) {
        if (production && !enabled) {
            log.warn("APP_PRODUCTION=true and SMS_ACCOUNT_MOVED_ENABLED=false: account-moved SMS off: email and in-app notice only "
                    + "(turn it on once its DLT template is approved)");
            return true;
        }
        return false;
    }

    /**
     * Pooja's H3: on the real server with the account-moved SMS on, its own MSG91 template
     * (MSG91_ACCOUNT_MOVED_TEMPLATE_ID, its own DLT template) must be set and not blank (spaces only count as blank).
     * With the SMS off (above) it isn't needed. The check is only that a value is there: whether MSG91 knows the id is
     * seen at the first send (MSG91 then refuses, and the error is logged). Msg91SmsSender refuses the same pair.
     */
    static void checkAccountMovedTemplate(boolean production, boolean enabled, String templateId) {
        if (production && enabled && (templateId == null || templateId.isBlank())) {
            throw new IllegalStateException("APP_PRODUCTION=true and SMS_ACCOUNT_MOVED_ENABLED=true but "
                    + "MSG91_ACCOUNT_MOVED_TEMPLATE_ID is not set: the old phone is told when an account is moved, on "
                    + "its own DLT template. Set the MSG91 template id of the account-moved SMS.");
        }
    }

    /**
     * Not refused (the switch-over is a few owner steps, see "Database users" in the README), only noted: while the
     * server runs the migrations itself, it holds a database user that can change and drop tables, so a leak of its
     * variables would hand that over too.
     */
    static boolean noteMigrationUser(boolean production, boolean migrateOnStart) {
        if (production && migrateOnStart) {
            log.warn("The server runs the database migrations itself (MIGRATE_ON_START is not false), so its database "
                    + "user can change and drop tables. Recommended: the backend's own user clozest_app and "
                    + "GitHub's Migrate job (README, \"Database users\").");
            return true;
        }
        return false;
    }

    /**
     * Address search at registration is optional (the owner can use the phone's GPS): never refused, only noted, so
     * a missing GOOGLE_GEOCODING_KEY is visible in the log.
     */
    static void noteAddressSearch(boolean production, boolean enabled) {
        if (production && !enabled) {
            log.info("GOOGLE_GEOCODING_KEY is not set: \"Find my salon on the map\" is off; owners place the pin "
                    + "with their phone's location.");
        }
    }

    /**
     * When the server runs the migrations itself (MIGRATE_ON_START): they need Neon's direct connection (DB_URL_DIRECT): through the pooler (PgBouncer) the "no statement
     * limit" Flyway sets for itself may not stay with its connection, so the role's 5 s default (see the checklist)
     * could cut a migration halfway, and a migration's locks would be held through a pooled connection.
     */
    static void checkMigrationUrl(boolean production, boolean migrateOnStart, String migrationUrl, String appUrl) {
        if (!production || !migrateOnStart) {
            return;   // migrations run elsewhere (GitHub's Migrate job, which makes the same check: MigrateOnly)
        }
        if (migrationUrl == null || migrationUrl.isBlank() || migrationUrl.equals(appUrl)
                || migrationUrl.contains("-pooler")) {
            throw new IllegalStateException("APP_PRODUCTION=true but DB_URL_DIRECT is not Neon's direct URL (it is "
                    + "missing, the same as DB_URL, or a -pooler address): migrations must not run through the "
                    + "pooler. Set DB_URL_DIRECT to the connection string without -pooler in the host.");
        }
    }

    /**
     * Sign-in codes cost money, so production needs both guards: the caller's real IP (or every caller shares the
     * proxy's, and one person can use up everyone's limit) and the robot check.
     */
    static void checkSignInAbuse(boolean production, boolean clientIpHeaderSet, boolean robotCheckOn) {
        if (!production) {
            return;
        }
        if (!clientIpHeaderSet) {
            throw new IllegalStateException("APP_PRODUCTION=true but CLIENT_IP_HEADER is not set: every caller would "
                    + "look like the proxy. On Railway set it to X-Forwarded-For (behind Cloudflare too: requests "
                    + "that carry the edge secret are read from CF-Connecting-IP by themselves).");
        }
        if (!robotCheckOn) {
            throw new IllegalStateException("APP_PRODUCTION=true but TURNSTILE_SECRET_KEY is not set: anyone could "
                    + "script sign-in codes and use up the daily SMS limit. Create a Turnstile widget in Cloudflare "
                    + "and set its secret key.");
        }
    }

    /**
     * Production reads the caller's IP from X-Forwarded-For (Railway's last entry), and nothing else: behind
     * Cloudflare, ClientAddress takes CF-Connecting-IP only for requests that carried the edge secret. Any other
     * header would be written by the caller (CF-Connecting-IP, True-Client-IP, X-Real-IP on a direct call) or name a
     * proxy shared by everyone, letting one person choose their IP or use up everyone's sign-in limit.
     */
    static void checkEdge(boolean production, String clientIpHeader) {
        if (!production) {
            return;
        }
        String header = clientIpHeader == null ? "" : clientIpHeader.strip();
        if (!header.isEmpty() && !"X-Forwarded-For".equalsIgnoreCase(header)) {
            throw new IllegalStateException("APP_PRODUCTION=true but CLIENT_IP_HEADER=" + header + ": on Railway it must "
                    + "be X-Forwarded-For. Behind Cloudflare the backend reads CF-Connecting-IP by itself, only for "
                    + "requests that carry the edge secret (README, \"Cloudflare in front of the API\").");
        }
    }

    static void check(boolean production, SmsSender sms, EmailSender email, String corsOrigins, PushSender push) {
        if (!production) {
            return;
        }
        if (sms instanceof LoggingSmsSender) {
            throw new IllegalStateException("APP_PRODUCTION=true but SMS_PROVIDER=log: OTPs would be printed in "
                    + "the log instead of sent. Configure a real SMS provider.");
        }
        if (email instanceof LoggingEmailSender) {
            throw new IllegalStateException("APP_PRODUCTION=true but MAIL_ENABLED=false: email codes would be "
                    + "printed in the log. Configure Resend (RESEND_API_KEY) or SMTP.");
        }
        if (email instanceof SmtpEmailSender) {
            // Not refused: Gmail works until the Resend account exists; it just can't carry real volume
            log.warn("APP_PRODUCTION=true but email goes through Gmail SMTP (RESEND_API_KEY not set): Gmail sends a "
                    + "few hundred emails a day. Recommended: set RESEND_API_KEY and EMAIL_FROM.");
        }
        if (email instanceof ResendEmailSender resend && resend.usesTestSender()) {
            throw new IllegalStateException("APP_PRODUCTION=true but EMAIL_FROM is Resend's test address: it only "
                    + "reaches the Resend account's own inbox. Verify the app's domain in Resend and send from it.");
        }
        if (push instanceof LoggingPushSender) {
            throw new IllegalStateException("APP_PRODUCTION=true but VAPID_PUBLIC_KEY / VAPID_PRIVATE_KEY are not set: "
                    + "booking confirmations and reminders would only be logged. Generate a VAPID key pair once "
                    + "(npx web-push generate-vapid-keys) and set both.");
        }
        if (corsOrigins.contains("localhost") || corsOrigins.contains("127.0.0.1") || corsOrigins.contains("*")) {
            throw new IllegalStateException("APP_PRODUCTION=true but CORS_ALLOWED_ORIGINS allows " + corsOrigins
                    + ". Set it to the real addresses of all three apps, separated by commas: the partner (shop) app, "
                    + "the customer app and the admin website.");
        }
    }
}
