package in.apnidukan.helpdesk.service;

import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.security.RateLimiter;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * The worker couldn't put a support email's copy in the support Gmail. One email alone may be that email's own trouble
 * (Gmail refused it), so the super admins are told of one email. Several different ones within an hour mean the inbox gets
 * nothing, and are said so. The sender's server brings the same email again and again: that is still one.
 */
@Component
public class InboundCopyAlert {

    /** This many different emails within an hour: the inbox itself is the trouble. */
    static final int SEVERAL = 3;
    private static final String TRIES_AGAIN = "Nothing is lost yet: the sender's mail server tries again, usually for up to a "
            + "few days, and the sender is told if it never works.\n\n";

    private final SecurityAlerts alerts;
    private final RateLimiter limits;

    public InboundCopyAlert(SecurityAlerts alerts, RateLimiter limits) {
        this.alerts = alerts;
        this.limits = limits;
    }

    /** @param raw what the worker posted (checked by its signature first) */
    public void copyFailed(byte[] raw, boolean truncated, String ourDomain) {
        if (several(emailId(raw, truncated, ourDomain))) {
            alerts.send(SecurityAlerts.Kind.SUPPORT_INBOX_DOWN, "support emails aren't reaching the support inbox",
                    "At least " + SEVERAL + " different support emails couldn't be copied into the support Gmail within an hour, "
                            + "the latest at " + alerts.now() + ". Until this is fixed, emails to support reach nobody.\n\n"
                            + TRIES_AGAIN + "Check in Cloudflare, Email Routing, that the support Gmail is still a verified "
                            + "destination address, and that the worker's GMAIL_COPY is that address.");
        } else {
            alerts.send(SecurityAlerts.Kind.SUPPORT_INBOX, "one support email's copy failed",
                    "One support email couldn't be copied into the support Gmail at " + alerts.now() + ".\n\n" + TRIES_AGAIN
                            + "It may be only that email. If " + SEVERAL + " different ones fail within an hour, you get "
                            + "another alert that says so.");
        }
    }

    private boolean several(String email) {
        try {
            return !limits.tryAddDistinct("inbound-copy-failed", email, SEVERAL - 1, Duration.ofHours(1));
        } catch (DataAccessException redisDown) {
            return false;   // can't be counted: what is certain is this one
        }
    }

    /** The same for the same email however often it comes: a hash of its sender and Message-ID, or of what was posted. */
    private static String emailId(byte[] raw, boolean truncated, String ourDomain) {
        try {
            return InboundEmail.parse(raw, truncated, ourDomain).messageId();
        } catch (IllegalArgumentException notAnEmail) {
            return UUID.nameUUIDFromBytes(raw).toString();
        }
    }
}
