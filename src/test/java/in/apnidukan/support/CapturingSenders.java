package in.apnidukan.support;

import in.apnidukan.auth.notify.EmailSender;
import in.apnidukan.auth.notify.SmsSender;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Replaces SMS and email sending in tests: keeps the last message per recipient so tests can read the code. */
@TestConfiguration
public class CapturingSenders {

    private static final Pattern CODE = Pattern.compile("(\\d{6})");

    public static final Map<String, String> LAST_SMS = new ConcurrentHashMap<>();
    public static final Map<String, String> LAST_EMAIL = new ConcurrentHashMap<>();
    /** Which app each phone's last code was sent for: CUSTOMER, PARTNER, or "none" when the request didn't say. */
    public static final Map<String, String> LAST_OTP_APP = new ConcurrentHashMap<>();
    /** How many emails each address got (tests that care clear it). */
    public static final Map<String, Integer> EMAILS_SENT = new ConcurrentHashMap<>();
    /**
     * The super admins' security alerts (SecurityAlerts), in the order sent: kept apart from LAST_EMAIL and
     * EMAILS_SENT, so an alert about a sign-in never takes the place of the code a test is waiting for.
     */
    public static final java.util.List<Email> ALERTS = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Who got an email marked as an automatic reply, one entry each. */
    public static final java.util.List<String> AUTOMATIC_TO = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** One email as sent. */
    public record Email(String to, String subject, String body) {
    }

    /** Set to act as a server without the support code's SMS template (Pooja's M1): tests reset it. */
    public static volatile boolean supportCodeOff;

    /** Set to make the email provider refuse (as Resend or SMTP do when down): tests reset it. */
    public static volatile boolean emailDown;

    @Bean
    @Primary
    SmsSender capturingSms() {
        return new SmsSender() {
            @Override
            public void sendOtp(String phone, String code) {
                LAST_SMS.put(phone, "code " + code);
            }

            @Override
            public void sendOtp(String phone, String code, in.apnidukan.auth.notify.OtpApp app) {
                LAST_OTP_APP.put(phone, app == null ? "none" : app.name());
                sendOtp(phone, code);
            }

            @Override
            public void sendSupportCode(String phone, String code) {
                LAST_SMS.put(phone, "support code " + code);
            }

            @Override
            public boolean supportCodeReady() {
                return !supportCodeOff;
            }

            @Override
            public void sendAccountMoved(String phone, String newPhoneEnding) {
                LAST_SMS.put(phone, "account moved to a new number ending " + newPhoneEnding);
            }
        };
    }

    @Bean
    @Primary
    EmailSender capturingEmail() {
        return new EmailSender() {
            @Override
            public void send(Email email) {
                send(email.to(), email.subject(), email.body());
                if (email.automatic()) {
                    AUTOMATIC_TO.add(email.to());
                }
            }

            @Override
            public void send(String to, String subject, String body) {
                if (emailDown) {
                    throw new in.apnidukan.common.error.ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                            "EMAIL_FAILED", "We couldn't send the email. Please try again in a minute.");
                }
                if (subject.startsWith(in.apnidukan.common.notify.SecurityAlerts.SUBJECT_START)) {
                    ALERTS.add(new CapturingSenders.Email(to, subject, body));
                    return;
                }
                LAST_EMAIL.put(to, body);
                EMAILS_SENT.merge(to, 1, Integer::sum);
            }
        };
    }

    /** The last message to this recipient; waits up to 3 s, because some messages are sent in the background. */
    public static String messageTo(Map<String, String> box, String recipient) {
        long until = System.nanoTime() + 3_000_000_000L;
        while (System.nanoTime() < until) {
            String message = box.get(recipient);
            if (message != null) {
                return message;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("Nothing was sent to " + recipient);
    }

    public static String codeSentTo(Map<String, String> box, String recipient) {
        String message = messageTo(box, recipient);
        Matcher m = CODE.matcher(message);
        if (!m.find()) {
            throw new AssertionError("No 6-digit code in: " + message);
        }
        return m.group(1);
    }
}
