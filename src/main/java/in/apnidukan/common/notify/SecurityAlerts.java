package in.apnidukan.common.notify;

import in.apnidukan.common.async.BackgroundTasks;
import in.apnidukan.common.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * H3 (pre-launch audit): emails the super admins, through {@link TeamEmails} (the licence AI check's channel), when
 * something happens that could mean someone got in: an admin signed in to the admin website, the team changed (an
 * admin added, removed, or their role, phone or email changed), a copied refresh token came back (a stolen sign-in),
 * a support person looked up or deleted many walk-in numbers or looked at many customers' numbers, or the Play review number signed in (or someone is
 * guessing its code). Each alert is also a WARN log line
 * ("Security alert KIND: ..."), so Railway can alert on it even when no email goes out.
 * <ul>
 *   <li><b>No phone numbers:</b> callers write names and roles, never numbers; as a second guard every run of 10 or
 *       more digits standing alone is replaced before sending ({@link #withoutNumbers}).</li>
 *   <li><b>A flood can't fill the inbox:</b> at most {@link Kind#perHour} emails of each kind an hour, counted in
 *       Redis across servers (each server counts on its own while Redis doesn't answer). Past that, only the log line.
 *       </li>
 *   <li><b>After the change is saved:</b> called inside a transaction, the email goes after it commits (none if it
 *       rolls back). It is sent in the background, so a slow email provider never slows a sign-in.</li>
 * </ul>
 */
@Component
public final class SecurityAlerts {

    private static final Logger log = LoggerFactory.getLogger(SecurityAlerts.class);

    /** Every alert's subject starts with this (an inbox rule can file them). */
    public static final String SUBJECT_START = "Clozest security: ";
    static final Duration HOUR = Duration.ofHours(1);
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", Locale.ENGLISH);
    /**
     * 10 or more digits (spaces allowed between them, a "+" before) standing alone: a phone number however written.
     * Never part of a word or an id (a UUID's last group can be all digits; it is joined to the rest by "-").
     */
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w-])\\+?\\d(?: ?\\d){9,}(?![\\w-])");
    static final String HIDDEN = "(number hidden)";

    /** What happened, and how many emails of it may go out an hour. */
    public enum Kind {
        ADMIN_SIGN_IN(20), ADMIN_CHANGED(20), TOKEN_REUSED(10), WALK_IN_LOOKUPS(10), WALK_IN_DELETES(10),
        /** One person of the team looked at many customers' numbers within a day (a booking that reached no phone). */
        CUSTOMER_NUMBERS(10),
        PLAY_REVIEW(10), SUPPORT_ACCOUNT_DELETION(30),
        /** Deepak's 2: refunds or AutoPay cancels stuck (a digest, itself at most once every 6 hours). */
        PAYMENTS_WAITING(2),
        /** A salon paid for days we gave it free: which payment to give back. */
        PAID_FOR_FREE_DAYS(20),
        /** One support email's copy didn't reach the support inbox (see InboundCopyAlert). */
        SUPPORT_INBOX(1),
        /** Several different ones within an hour: the inbox gets nothing. */
        SUPPORT_INBOX_DOWN(1),
        /** So many support emails in a day that new ones make no ticket (EmailLimitAlert). */
        SUPPORT_EMAIL_LIMIT(2),
        /** MSG91's WhatsApp webhook keeps getting a wrong secret (10 in an hour): someone guessing, or a changed secret. */
        WHATSAPP_WEBHOOK(1),
        /** WhatsApp messages went but no delivery report came for 6 hours: the webhook or MSG91 is down. */
        WHATSAPP_REPORTS(1),
        /** A salon gave more new WhatsApp yeses in a day than the safety brake allows: its thank-yous are held. */
        WHATSAPP_HELD(5);

        private final int perHour;

        Kind(int perHour) {
            this.perHour = perHour;
        }

        public int perHour() {
            return perHour;
        }
    }

    private final TeamEmails emails;
    private final BackgroundTasks background;
    private final RateLimiter limits;
    private final Clock clock;
    /** While Redis doesn't answer: this server's own count per kind, {window start (epoch ms), count}. */
    private final Map<Kind, long[]> localCounts = new EnumMap<>(Kind.class);
    /** The super admins' admin website browsers, told too (looked up when needed: it uses the modules' own beans). */
    private final ObjectProvider<TeamAlarm> alarm;

    public SecurityAlerts(TeamEmails emails, BackgroundTasks background, RateLimiter limits, Clock clock,
                          ObjectProvider<TeamAlarm> alarm) {
        this.alarm = alarm;
        this.emails = emails;
        this.background = background;
        this.limits = limits;
        this.clock = clock;
    }

    /**
     * The notification beside the email: what happened, never who. Null: the email is enough. An admin signing in is
     * every day's work, and waiting payments have a notification of their own (PaymentTeamWork).
     */
    static String shortly(Kind kind) {
        return switch (kind) {
            case ADMIN_CHANGED -> "Someone on the team was added, removed or changed.";
            case TOKEN_REUSED -> "A copied sign-in was used. That account was signed out everywhere.";
            case WALK_IN_LOOKUPS -> "Many walk-in numbers were looked up.";
            case WALK_IN_DELETES -> "Many walk-in numbers were deleted.";
            case CUSTOMER_NUMBERS -> "One person looked at many customers' numbers.";
            case PLAY_REVIEW -> "The Play review number was used.";
            case SUPPORT_ACCOUNT_DELETION -> "Support deleted an account.";
            case SUPPORT_INBOX -> "One support email's copy failed.";
            case SUPPORT_INBOX_DOWN -> "Support emails aren't reaching the support inbox.";
            case SUPPORT_EMAIL_LIMIT -> "Support emails make no more tickets today. Look in the support Gmail.";
            case WHATSAPP_WEBHOOK -> "The WhatsApp webhook keeps getting a wrong secret.";
            case WHATSAPP_REPORTS -> "No WhatsApp delivery reports for 6 hours.";
            case WHATSAPP_HELD -> "A salon's WhatsApp thank-yous are held for a check.";
            case ADMIN_SIGN_IN, PAYMENTS_WAITING, PAID_FOR_FREE_DAYS -> null;
        };
    }

    /**
     * Emails every super admin with a verified email (after the caller's transaction commits, if there is one).
     * Never throws: an alert must not undo or refuse what it reports.
     *
     * @param subject after {@link #SUBJECT_START}; no phone numbers (any are hidden)
     * @param body    plain text; no phone numbers (any are hidden)
     */
    public void send(Kind kind, String subject, String body) {
        String s = SUBJECT_START + withoutNumbers(subject);
        String b = withoutNumbers(body) + footer(kind);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    queue(kind, s, b);
                }
            });
        } else {
            queue(kind, s, b);
        }
    }

    /** India's date and time, as the emails show it ("17 Dec 2026, 1:32 PM"). */
    public String now() {
        return time(clock.instant());
    }

    static String time(Instant at) {
        return TIME.format(at.atZone(INDIA));
    }

    /** N7's longest device name in an alert. */
    static final int DEVICE_NAME_MAX = 40;

    /**
     * N7: a device name as a phone (or anyone signing in) wrote it, safe to put in an alert: letters, digits and
     * spaces only (no quotes, links, new lines or markup; an Indian script's vowel signs stay with their letters), runs of spaces as one, at most {@value #DEVICE_NAME_MAX}
     * characters; "unknown device" when nothing is left.
     */
    public static String deviceName(String device) {
        if (device == null) {
            return "unknown device";
        }
        String kept = device.replaceAll("[^\\p{L}\\p{M}\\p{N} ]", "").replaceAll(" {2,}", " ").strip();
        if (kept.length() > DEVICE_NAME_MAX) {
            kept = kept.substring(0, DEVICE_NAME_MAX).strip();
        }
        return kept.isEmpty() ? "unknown device" : kept;
    }

    /** Every phone-number-like run of digits replaced by {@link #HIDDEN}. */
    public static String withoutNumbers(String text) {
        return text == null ? "" : NUMBER.matcher(text).replaceAll(HIDDEN);
    }

    private void queue(Kind kind, String subject, String body) {
        try {
            if (!allowed(kind)) {
                log.warn("Security alert {}: not emailed, over {} emails an hour of this kind", kind, kind.perHour());
                return;
            }
            log.warn("Security alert {}: emailing the super admins", kind);
            background.runAlways("security alert " + kind, () -> {
                TeamEmails.Sent sent = emails.toSuperAdmins(subject, body);
                if (!sent.done()) {
                    log.error("Security alert {}: the email reached no super admin", kind);
                }
            });
            String words = shortly(kind);
            if (words != null) {
                background.runAlways("security alert push " + kind, () -> alarm.getObject().superAdmins("TEAM_SECURITY",
                        "Clozest security", words + " Details are in the email.", null));
            }
        } catch (RuntimeException e) {   // never let the alert fail what it reports
            log.error("Security alert {}: not sent ({})", kind, e.getClass().getSimpleName());
        }
    }

    /** One more email of this kind within the hour's allowance? Redis across servers; this server alone without it. */
    boolean allowed(Kind kind) {
        try {
            return limits.tryHit("security-alert:" + kind.name(), kind.perHour(), HOUR);
        } catch (DataAccessException redisDown) {
            return localHit(kind, clock.millis());
        }
    }

    private synchronized boolean localHit(Kind kind, long nowMillis) {
        long[] window = localCounts.get(kind);
        if (window == null || nowMillis - window[0] >= HOUR.toMillis() || nowMillis < window[0]) {
            window = new long[] {nowMillis, 0};
            localCounts.put(kind, window);
        }
        window[1]++;
        return window[1] <= kind.perHour();
    }

    private static String footer(Kind kind) {
        return "\n\nThis email goes to every super admin with a verified email. At most " + kind.perHour()
                + " of this kind go out an hour; past that they are only in the backend's logs on Railway (search for "
                + "\"Security alert " + kind.name() + "\").";
    }
}
