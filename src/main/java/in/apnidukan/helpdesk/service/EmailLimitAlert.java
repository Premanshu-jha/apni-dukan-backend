package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** So many emails made tickets in a day that no more do: the rest wait in the support Gmail, and somebody must look there. Told once a day. */
@Component
public class EmailLimitAlert {

    private static final Logger log = LoggerFactory.getLogger(EmailLimitAlert.class);

    private final SecurityAlerts alerts;
    private final RateLimiter limits;

    public EmailLimitAlert(SecurityAlerts alerts, RateLimiter limits) {
        this.alerts = alerts;
        this.limits = limits;
    }

    /** @param proven which of the two limits: that of senders whose address is proven, or of all the others together */
    void reached(boolean proven, int most) {
        String who = proven ? "proven" : "unproven";
        try {
            if (!limits.tryHit("support-email-limit:" + who, 1, Duration.ofDays(1))) {
                return;
            }
        } catch (DataAccessException redisDown) {
            log.warn("The limit of {} tickets a day from {} addresses is reached; not told, as it can't be counted", most, who);
            return;
        }
        alerts.send(SecurityAlerts.Kind.SUPPORT_EMAIL_LIMIT, "support emails make no more tickets today",
                "Emails " + (proven ? "from proven addresses" : "whose address isn't proven") + " made " + most + " tickets within a day, the most there "
                        + "may be. New ones " + (proven ? "" : "of that kind ") + "make no ticket and get no answer until some are a day old: they "
                        + "are in the support Gmail only.\n\nOpen the support Gmail and look through what came since " + alerts.now() + ". "
                        + (proven ? "If they are real, SUPPORT_EMAIL_TICKETS_PER_DAY can be raised." : "Many at once are usually forged; emails from "
                        + "proven addresses still make tickets."));
    }
}
