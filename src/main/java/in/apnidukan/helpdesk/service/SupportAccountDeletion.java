package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.AccountDeletions;
import in.apnidukan.common.context.OwnedShops;
import in.apnidukan.common.context.OwnedShops.OwnedShop;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.security.RateLimiter;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.repo.AccountDeletionLog;
import in.apnidukan.helpdesk.repo.TicketStore;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * M13 (Pooja; Google Play's "delete your account without the app"): support deletes an account on a verified request,
 * from its ticket, in two steps as M11's delete: {@link #check} says which account the ticket names (and the shop it
 * owns, with its AutoPay or Google Play renewal), {@link #delete} deletes that account and no other.
 * <ul>
 *   <li>Support people and super admins only (403 SUPPORT_ONLY otherwise, field agents too); a support person only on
 *       a ticket given to them (404 otherwise, as the ticket itself).</li>
 *   <li>The account is the ticket's: the account it came from, else the WhatsApp number's (Meta confirms the number)
 *       or the verified email's. A request is verified when it came from the app, from WhatsApp, as an email whose
 *       sender was proven (409 REQUEST_NOT_VERIFIED otherwise); 404 ACCOUNT_NOT_FOUND when it names no live account.
 *       A ticket made by hand (EMAIL_MANUAL) is never verified by support's word alone (N1): support sends a one-time
 *       code by SMS to the account's own phone ({@link #sendCode}), the person reads it out, support enters it
 *       ({@link #verifyCode}); only a right code, in its lifetime, verifies that ticket for that account, for
 *       {@value #VERIFIED_MINUTES} minutes (409 CODE_NEEDED otherwise).</li>
 *   <li>A shop the person owns is closed first, the owner's own closing (OwnedShops: its AutoPay stopped at Razorpay,
 *       its Google Play purchase stopped renewing, bookings ahead cancelled, everyone's membership ended); then the
 *       app's own deletion (AccountDeletions), in the same transaction. Never someone on the team (409 TEAM_MEMBER),
 *       nor while the app would refuse (a booking about to start).</li>
 *   <li>Two taps, or two support people at once, delete it once (a lock per account); the second answers
 *       {@code alreadyDeleted}.</li>
 *   <li>At most {@value #PER_HOUR} checks and deletions an hour per support person (429; Redis not answering: 503
 *       SERVICE_BUSY, never let through). Each check and each deletion is written to the team's change log (who,
 *       when, the ticket, the account, the shop), and the deletion to the ticket's history; never a phone or an email.
 *       Every deletion also emails the super admins (SecurityAlerts SUPPORT_ACCOUNT_DELETION): the team member by
 *       name and role (staff, Deepak 12), the ticket's number and ids; nothing about the customer.</li>
 * </ul>
 */
@Service
public class SupportAccountDeletion {

    static final int PER_HOUR = 30;
    /** How long a right code read out by the person keeps the ticket verified for that account. */
    static final int VERIFIED_MINUTES = 30;

    private final TicketStore tickets;
    private final UserDirectory users;
    private final AccountDeletions accounts;
    private final OwnedShops shops;
    private final AccountDeletionLog log;
    private final RateLimiter limits;
    private final SecurityAlerts alerts;
    private final TransactionTemplate tx;
    private final Clock clock;

    public SupportAccountDeletion(TicketStore tickets, UserDirectory users, AccountDeletions accounts, OwnedShops shops,
                                  AccountDeletionLog log, RateLimiter limits, SecurityAlerts alerts,
                                  PlatformTransactionManager transactions, Clock clock) {
        this.tickets = tickets;
        this.users = users;
        this.accounts = accounts;
        this.shops = shops;
        this.log = log;
        this.limits = limits;
        this.alerts = alerts;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /**
     * Step 1: the account the ticket names, for support to confirm with the person.
     * @param kind    CUSTOMER (a helper's or barber's membership ends with it), or SHOP_OWNER (the shop is closed first)
     * @param name    the account's name (null when none)
     * @param shop    the shop they own, with its AutoPay and Google Play renewal; null for a customer
     * @param deleted already deleted from this ticket (a second tap): nothing more to do
     */
    public record AccountToDelete(UUID userId, String kind, String name, OwnedShop shop, boolean deleted) {
    }

    /**
     * Step 2's answer.
     * @param shopClosed        the shop closed first; null for a customer
     * @param autoPayStopped    its Razorpay AutoPay was on and is cancelled at Razorpay
     * @param googlePlayStopped its Google Play subscription renewed and is stopped renewing
     * @param autoPayStopPending the AutoPay cancel was asked of Razorpay and it hasn't confirmed yet (tried again until
     *                           it does; Neha's L1): say "AutoPay stop pending", not "stopped". Nothing is refunded.
     * @param googlePlayStopPending the stop of its Google Play renewal was asked of Google and it hasn't confirmed yet
     *                          (tried again until it does; Neha's A2, the name Divya's M3 uses): "Google Play stop
     *                          pending". Nothing is refunded.
     * @param alreadyDeleted    deleted before (a second tap, another support person, or from another ticket of the
     *                          same person): nothing done now
     */
    public record AccountDeleted(UUID userId, UUID shopClosed, boolean autoPayStopped, boolean autoPayStopPending,
                                 boolean googlePlayStopped, boolean googlePlayStopPending, boolean alreadyDeleted) {
    }

    /** @param sentTo the account's phone as support may say it: "ending 45" (never the number) */
    public record CodeSent(UUID userId, String sentTo) {
    }

    /** @param verifiedUntil the ticket counts as verified for this account until then */
    public record CodeVerified(UUID userId, Instant verifiedUntil) {
    }

    /**
     * N1: for a ticket made by hand (EMAIL_MANUAL), sends a one-time code by SMS to the phone of the account the ticket
     * names (the login code's sender and limits: 3 an account's phone in 10 minutes, the SMS budget). 409
     * CODE_NOT_NEEDED for other tickets.
     */
    public CodeSent sendCode(UUID adminId, UUID ticketId, String ip) {
        Ticket t = manualTicket(adminId, ticketId);
        UUID userId = named(t).orElseThrow(SupportAccountDeletion::accountNotFound);
        accounts.checkCanDeleteForSupport(userId);
        String lastTwo = accounts.sendSupportCode(userId, ip);
        Instant now = clock.instant();
        tx.executeWithoutResult(s -> tickets.addEvent(t.id(), adminId, "ACCOUNT_CODE_SENT",
                "A code was sent by SMS to the account's phone, to confirm the deletion request", now));
        return new CodeSent(userId, "ending " + lastTwo);
    }

    /**
     * N1: the code the person read out. Right and in its lifetime (10 minutes): this ticket is verified for this
     * account for {@value #VERIFIED_MINUTES} minutes. Wrong: 400 WRONG_CODE (5 tries a code, 10 wrong a day, as the
     * login code). 409 ACCOUNT_CHANGED if the ticket now names another account than the one the code went to.
     */
    public CodeVerified verifyCode(UUID adminId, UUID ticketId, UUID userId, String code, String ip) {
        Ticket t = manualTicket(adminId, ticketId);
        UUID named = named(t).orElseThrow(SupportAccountDeletion::accountNotFound);
        if (!named.equals(userId)) {
            throw accountChanged();
        }
        accounts.verifySupportCode(userId, code, ip);
        Instant now = clock.instant();
        tx.executeWithoutResult(s -> {
            log.codeVerified(t.id(), userId, adminId, now);
            tickets.addEvent(t.id(), adminId, "ACCOUNT_CODE_VERIFIED",
                    "The account's owner read back the code sent to the account's phone", now);
        });
        return new CodeVerified(userId, now.plus(Duration.ofMinutes(VERIFIED_MINUTES)));
    }

    private Ticket manualTicket(UUID adminId, UUID ticketId) {
        Ticket t = ticket(adminId, ticketId);
        if (t.source() != in.apnidukan.helpdesk.domain.TicketSource.EMAIL_MANUAL) {
            throw new ApiException(HttpStatus.CONFLICT, "CODE_NOT_NEEDED",
                    "This request came from the app, WhatsApp or the account's email: no code is needed.");
        }
        return t;
    }

    public AccountToDelete check(UUID adminId, UUID ticketId) {
        Ticket t = ticket(adminId, ticketId);
        Optional<UUID> found = accountOf(t);
        Instant now = clock.instant();
        if (found.isEmpty()) {
            Optional<UUID> gone = Optional.ofNullable(t.requesterId()).filter(log::deletedBySupport);
            if (gone.isPresent()) {
                return new AccountToDelete(gone.get(), "CUSTOMER", null, null, true);
            }
            throw accountNotFound();
        }
        UUID userId = found.get();
        accounts.checkCanDeleteForSupport(userId);
        OwnedShop shop = shops.ownedBy(userId).orElse(null);
        String name = users.find(List.of(userId)).values().stream().findFirst().map(UserDirectory.Person::name)
                .orElse(null);
        tx.executeWithoutResult(s -> log.record(adminId, AccountDeletionLog.CHECKED,
                AccountDeletionLog.detail(t.label(), userId, shop == null ? null : shop.shopId()), now));
        return new AccountToDelete(userId, shop == null ? "CUSTOMER" : "SHOP_OWNER", name, shop, false);
    }

    /** Step 2: deletes the account step 1 named ({@code userId}); 409 ACCOUNT_CHANGED if the ticket now names another. */
    public AccountDeleted delete(UUID adminId, UUID ticketId, UUID userId) {
        Ticket t = ticket(adminId, ticketId);
        AccountDeleted done = tx.execute(s -> {
            log.lock(userId);
            if (!users.isActive(userId)) {
                if (log.deletedBySupport(userId)) {
                    return new AccountDeleted(userId, null, false, false, false, false, true);
                }
                throw accountNotFound();
            }
            UUID named = accountOf(t).orElseThrow(SupportAccountDeletion::accountNotFound);
            if (!named.equals(userId)) {
                throw accountChanged();
            }
            accounts.checkCanDeleteForSupport(userId);
            Instant now = clock.instant();
            Optional<OwnedShop> closed = shops.closeForAccountDeletion(userId, adminId);
            accounts.deleteForSupport(userId);
            UUID shopId = closed.map(OwnedShop::shopId).orElse(null);
            log.record(adminId, AccountDeletionLog.DELETED, AccountDeletionLog.detail(t.label(), userId, shopId), now);
            tickets.addEvent(t.id(), adminId, "ACCOUNT_DELETED", closed.isPresent()
                    ? "Their account was deleted on their request, after their shop was closed"
                    : "Their account was deleted on their request", now);
            alerts.send(SecurityAlerts.Kind.SUPPORT_ACCOUNT_DELETION, "an account was deleted by support",
                    "Support deleted an account on a request, at " + alerts.now() + ".\n\nTicket: " + t.label()
                            + "\nBy: " + teamMember(adminId) + " (team member id " + adminId + ")"
                            + "\nAccount (user id): " + userId
                            + (shopId == null ? "" : "\nShop closed first (shop id): " + shopId)
                            + "\nRequest came as: " + t.source()
                            + "\n\nIf nobody on the team should have done this, remove that person's access now.");
            return new AccountDeleted(userId, shopId, closed.map(OwnedShop::autoPay).orElse(false), false,
                    closed.map(OwnedShop::googlePlay).orElse(false), false, false);
        });
        if (done != null && done.shopClosed() != null && (done.autoPayStopped() || done.googlePlayStopped())) {
            // read after the commit: each cancel is tried right then (SubscriptionService's after-commit cancels)
            boolean autoPayPending = done.autoPayStopped() && shops.autoPayStopPending(done.shopClosed());
            boolean playPending = done.googlePlayStopped() && shops.googlePlayStopPending(done.shopClosed());
            return new AccountDeleted(done.userId(), done.shopClosed(), done.autoPayStopped(), autoPayPending,
                    done.googlePlayStopped(), playPending, false);
        }
        return done;
    }

    /** The ticket, for a support person or super admin who may act on it, within the hourly limit. */
    private Ticket ticket(UUID adminId, UUID ticketId) {
        TeamRole role = users.teamRole(adminId);
        if (!role.handlesTickets()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SUPPORT_ONLY", "Only support can do this.");
        }
        Ticket t = tickets.find(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        String key = "account-deletion:" + adminId;
        boolean allowed;
        try {
            allowed = limits.tryHit(key, PER_HOUR, Duration.ofHours(1));
        } catch (DataAccessException redisDown) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_BUSY",
                    "We're having a short problem. Try again in a few seconds.").retryAfter(5);
        }
        if (!allowed) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many account deletions in the last hour. Please try again a little later.")
                    .retryAfter(limits.secondsLeft(key));
        }
        return t;
    }

    /**
     * The live account the ticket names, if its request is verified (409 REQUEST_NOT_VERIFIED otherwise). A ticket
     * made by hand: only by the code the person read back, for that account, in the last {@value #VERIFIED_MINUTES}
     * minutes (409 CODE_NEEDED otherwise); support's tick that the phone was confirmed is never enough (N1).
     */
    private Optional<UUID> accountOf(Ticket t) {
        if (t.source() == in.apnidukan.helpdesk.domain.TicketSource.EMAIL_MANUAL) {
            Optional<UUID> named = named(t);
            if (named.isPresent() && !log.codeVerifiedSince(t.id(), named.get(),
                    clock.instant().minus(Duration.ofMinutes(VERIFIED_MINUTES)))) {
                throw new ApiException(HttpStatus.CONFLICT, "CODE_NEEDED",
                        "Send a code to the account's phone and enter the code the person reads out to you.");
            }
            return named;
        }
        boolean verified = switch (t.source()) {
            case CUSTOMER, PARTNER, WHATSAPP -> true;
            case EMAIL -> t.senderVerified();
            case EMAIL_MANUAL -> false;   // above
        };
        if (!verified) {
            throw new ApiException(HttpStatus.CONFLICT, "REQUEST_NOT_VERIFIED",
                    "We can't be sure this request came from the account's owner. Ask them to write from the app, "
                            + "from WhatsApp on the account's number, or from the account's email.");
        }
        return named(t);
    }

    /** The live account the ticket names, verified or not. */
    private Optional<UUID> named(Ticket t) {
        if (t.requesterId() != null) {
            return users.isActive(t.requesterId()) ? Optional.of(t.requesterId()) : Optional.empty();
        }
        String mobile = TicketService.tenDigits(t.requesterPhone());
        if (mobile != null) {
            return users.findByPhone(mobile).filter(users::isActive);
        }
        if (t.source() == in.apnidukan.helpdesk.domain.TicketSource.EMAIL && t.requesterEmail() != null) {
            return users.findByVerifiedEmail(t.requesterEmail()).filter(users::isActive);
        }
        return Optional.empty();
    }

    /** Deepak 12: the support person as the team knows them: "Neha (support)"; never anything of the customer's. */
    private String teamMember(UUID adminId) {
        UserDirectory.Person p = users.find(List.of(adminId)).get(adminId);
        String name = p == null || p.name() == null || p.name().isBlank() ? "A team member" : p.name().strip();
        String role = switch (users.teamRole(adminId)) {
            case SUPER_ADMIN -> "super admin";
            case SUPPORT -> "support";
            case FIELD_AGENT -> "field agent";
            case NONE -> "no longer on the team";
        };
        return name + " (" + role + ")";
    }

    private static ApiException accountChanged() {
        return new ApiException(HttpStatus.CONFLICT, "ACCOUNT_CHANGED",
                "This ticket now names another account. Check it again.");
    }

    private static ApiException accountNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND",
                "This ticket doesn't name a Clozest account (or it was deleted already).");
    }
}
