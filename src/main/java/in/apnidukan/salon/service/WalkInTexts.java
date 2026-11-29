package in.apnidukan.salon.service;

import in.apnidukan.common.async.BackgroundTasks;
import in.apnidukan.common.notify.MessageText;
import in.apnidukan.common.notify.TextMessages;
import in.apnidukan.common.security.JwtProperties;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.salon.domain.SalonTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The SMS to a walk-in customer whose time was kept for later ("Your time at Raju's Salon: 4:15 PM"), from its own
 * DLT-approved MSG91 template (SMS_TEMPLATE_SALON_WALK_IN_TIME, read as app.sms.template.salon-walk-in-time; empty:
 * no SMS, and the walk-in screen doesn't ask for the number). Variables: SALON, TIME.
 *
 * The number is used for this SMS only and never written anywhere (not the database, not a log; its daily count in
 * Redis is under a keyed hash of it, never the number). It goes out after
 * the walk-in is saved (never for one that rolled back), from the bounded background line, so the reply doesn't wait
 * for MSG91. Spending guards, counted in Redis for every copy of the backend: at most {@value #PER_SALON_A_DAY} a day
 * per salon, {@value #PER_PHONE_A_DAY} a day per number, and none once the day's booking-SMS limit
 * (SMS_BOOKING_DAILY_LIMIT, shared with every booking SMS) is reached; past them the walk-in is still kept, only
 * without the SMS.
 */
@Component
public class WalkInTexts {

    private static final Logger log = LoggerFactory.getLogger(WalkInTexts.class);
    static final int PER_SALON_A_DAY = 50;
    static final int PER_PHONE_A_DAY = 3;
    /** The booking SMS' day counter (NotificationSendJob), which these count toward too. */
    static final String DAY_KEY = "sms-booking-day";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)
            .withZone(SalonTime.ZONE);

    private final TextMessages texts;
    private final BackgroundTasks background;
    private final RateLimiter limits;
    private final String templateId;
    private final byte[] phoneKey;
    private final int dailyLimit;

    public WalkInTexts(TextMessages texts, BackgroundTasks background, RateLimiter limits, JwtProperties jwt,
                       @Value("${app.sms.template.salon-walk-in-time:}") String templateId,
                       @Value("${app.sms.booking-daily-limit:100000}") int dailyLimit) {
        this.dailyLimit = dailyLimit;
        this.phoneKey = ("walk-in-phone:" + jwt.secret()).getBytes(StandardCharsets.UTF_8);
        this.texts = texts;
        this.background = background;
        this.limits = limits;
        this.templateId = templateId == null ? "" : templateId.strip();
    }

    /** Whether the SMS can go out at all (its template is set). */
    public boolean available() {
        return !templateId.isEmpty();
    }

    /**
     * The 10-digit mobile number in what was typed ("+91 98480 12345", "098480 12345"), empty if it isn't one.
     */
    public static Optional<String> mobile(String typed) {
        if (typed == null) {
            return Optional.empty();
        }
        String digits = typed.replaceAll("[^0-9]", "");
        if (digits.length() == 12 && digits.startsWith("91")) {
            digits = digits.substring(2);
        } else if (digits.length() == 11 && digits.startsWith("0")) {
            digits = digits.substring(1);
        }
        return digits.matches("[6-9][0-9]{9}") ? Optional.of(digits) : Optional.empty();
    }

    /**
     * Sends the SMS once the current transaction commits (never for a walk-in that rolled back); returns whether it
     * will try. Called inside the walk-in's transaction. The guards are counted after the commit, on the background
     * line, so a rollback spends nothing, and one that refuses gives back what the others took.
     */
    public boolean sendAfterCommit(UUID shopId, String phone, String salon, Instant start) {
        if (!available()) {
            return false;
        }
        Map<String, String> variables = Map.of("SALON", MessageText.cutPlain(salon, 30), "TIME", TIME.format(start));
        // All of it on the background line: the walk-in is saved by now, and Redis or MSG91 failing never turns its
        // answer into an error
        Runnable send = () -> background.run("walk-in time SMS", () -> {
            if (!withinGuards(shopId, phone)) {
                return;
            }
            if (texts.send(phone, templateId, variables)) {
                limits.hit(DAY_KEY, Duration.ofDays(1));   // counts toward the day's booking-SMS limit
            } else {
                log.warn("Walk-in time SMS of shop {} refused by MSG91", shopId);
            }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
        } else {
            send.run();
        }
        return true;
    }

    /**
     * The day's booking-SMS limit (shared with every booking SMS: when it is reached they all pause), then this
     * number's and this salon's day. A refusal gives back what was taken.
     */
    private boolean withinGuards(UUID shopId, String phone) {
        if (limits.current(DAY_KEY) >= dailyLimit) {
            log.warn("Walk-in time SMS of shop {} not sent: the day's booking-SMS limit is reached", shopId);
            return false;
        }
        String number = "walk-in-sms-phone:" + hashed(phone);
        if (!limits.tryHit(number, PER_PHONE_A_DAY, Duration.ofDays(1))) {
            log.info("Walk-in time SMS of shop {} not sent: this number's limit today", shopId);
            return false;
        }
        if (!limits.tryHit("walk-in-sms-salon:" + shopId, PER_SALON_A_DAY, Duration.ofDays(1))) {
            limits.giveBack(number);
            log.info("Walk-in time SMS of shop {} not sent: the salon's limit today", shopId);
            return false;
        }
        return true;
    }

    /** A keyed hash of the number for its Redis counter: the number itself is never kept. */
    String hashed(String phone) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(phoneKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(phone.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
