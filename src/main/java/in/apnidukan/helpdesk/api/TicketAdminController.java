package in.apnidukan.helpdesk.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.helpdesk.service.TicketService;
import in.apnidukan.helpdesk.service.TicketService.Counts;
import in.apnidukan.helpdesk.service.TicketService.Detail;
import in.apnidukan.helpdesk.service.TicketService.Stats;
import in.apnidukan.helpdesk.service.TicketService.Summary;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Support tickets on the admin website: support people see and answer their own; super admins everyone's, plus
 * Unassigned, reassigning and the counts per person. Field agents: 404.
 */
@RestController
@RequestMapping("/api/v1/admin/tickets")
public class TicketAdminController {

    private final TicketService tickets;
    private final CurrentUserProvider currentUser;
    private final in.apnidukan.helpdesk.service.SupportAccountDeletion accountDeletion;
    private final in.apnidukan.common.web.ClientAddress client;

    public TicketAdminController(TicketService tickets, CurrentUserProvider currentUser,
                                 in.apnidukan.helpdesk.service.SupportAccountDeletion accountDeletion,
                                 in.apnidukan.common.web.ClientAddress client) {
        this.tickets = tickets;
        this.currentUser = currentUser;
        this.accountDeletion = accountDeletion;
        this.client = client;
    }

    /**
     * M13, step 1: the account this ticket's verified request names, for support to confirm with the person:
     * {userId, kind (CUSTOMER or SHOP_OWNER), name, shop: {shopId, shopCode, name, type, status, autoPay, googlePlay} or
     * null, deleted}. See SupportAccountDeletion for the refusals.
     */
    @PostMapping("/{id}/account-deletion/check")
    public in.apnidukan.helpdesk.service.SupportAccountDeletion.AccountToDelete checkAccountDeletion(
            @PathVariable UUID id) {
        return accountDeletion.check(me(), id);
    }

    /**
     * M13, step 2: deletes the account step 1 named ({@code userId}), closing the shop it owns first: {userId,
     * shopClosed, autoPayStopped, googlePlayStopped, alreadyDeleted}. 409 ACCOUNT_CHANGED if the ticket now names
     * another account.
     */
    @PostMapping("/{id}/account-deletion")
    public in.apnidukan.helpdesk.service.SupportAccountDeletion.AccountDeleted deleteAccount(@PathVariable UUID id,
            @Valid @RequestBody DeleteAccount body) {
        return accountDeletion.delete(me(), id, body.userId());
    }

    /** @param userId the account step 1 named */
    public record DeleteAccount(@NotNull UUID userId) {
    }

    /**
     * M13 (N1), a ticket made by hand only: sends a one-time code by SMS to the phone of the account the ticket names,
     * for the person to read out: 202 {userId, sentTo: "ending 45"}. 409 CODE_NOT_NEEDED (not made by hand), 404
     * ACCOUNT_NOT_FOUND, 429 TOO_MANY_CODES (3 an account's phone in 10 minutes) and TOO_MANY_REQUESTS, 503
     * SMS_PAUSED (the SMS budget), SMS_FAILED, SERVICE_BUSY.
     */
    @PostMapping("/{id}/account-deletion/send-code")
    public ResponseEntity<in.apnidukan.helpdesk.service.SupportAccountDeletion.CodeSent> sendAccountDeletionCode(
            @PathVariable UUID id, jakarta.servlet.http.HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(accountDeletion.sendCode(me(), id, client.of(request)));
    }

    /**
     * M13 (N1): the code the person read out, for the account send-code named: 200 {userId, verifiedUntil}; then step
     * 1 and 2 work on this ticket for that account for 30 minutes. 400 WRONG_CODE, CODE_EXPIRED; 429 TOO_MANY_ATTEMPTS
     * (send a new one), TRY_LATER, LOCKED_FOR_TODAY, TOO_MANY_REQUESTS; 409 ACCOUNT_CHANGED (the ticket now names
     * another account), CODE_NOT_NEEDED.
     */
    @PostMapping("/{id}/account-deletion/verify-code")
    public in.apnidukan.helpdesk.service.SupportAccountDeletion.CodeVerified verifyAccountDeletionCode(
            @PathVariable UUID id, @Valid @RequestBody DeletionCode body, jakarta.servlet.http.HttpServletRequest request) {
        return accountDeletion.verifyCode(me(), id, body.userId(), body.code(), client.of(request));
    }

    /** @param userId the account send-code named; @param code the 6 digits the person read out */
    public record DeletionCode(@NotNull UUID userId,
                               @NotNull @jakarta.validation.constraints.Pattern(regexp = "\\d{6}") String code) {
    }

    /**
     * @param view     ACTIVE (default), OPEN, WAITING, RESOLVED or UNASSIGNED (super admins)
     * @param assignee super admins: one person's tickets
     * @param pro      true: only tickets from Pro salons (priority support)
     * @param before   the next page: the previous page's last lastMessageAt, exactly as received
     * @param beforeId and its id
     * @param beforePro and its pro (Pro salons' tickets come first on every page; null: read from that ticket)
     */
    @GetMapping
    public List<Summary> list(@RequestParam(required = false) String view,
                              @RequestParam(required = false) UUID assignee,
                              @RequestParam(required = false) Boolean pro,
                              @RequestParam(required = false) Instant before,
                              @RequestParam(required = false) UUID beforeId,
                              @RequestParam(required = false) Boolean beforePro) {
        return tickets.list(me(), view, assignee, Boolean.TRUE.equals(pro), before, beforeId, beforePro);
    }

    /**
     * Finds tickets by a ticket number (CLZ-1042), a mobile number or an email ({@code q}), or one account's
     * ({@code requester}), 50 a page: the next page with the last one's lastMessageAt and id as before and beforeId
     * (both or neither). 400 VALIDATION_FAILED for anything else.
     */
    @GetMapping("/search")
    public List<Summary> search(@RequestParam(required = false) String q,
                                @RequestParam(required = false) UUID requester,
                                @RequestParam(required = false) Instant before,
                                @RequestParam(required = false) UUID beforeId) {
        return tickets.search(me(), q, requester, before, beforeId);
    }

    /**
     * "Tell me when one opens": who asked, with the place they wrote, the oldest first, 50 a page (the next one with the last one's
     * askedAt and id as after and afterId, both or neither). view: OPEN (default) or ALL. Writing and resolving: the ticket's own page.
     */
    @GetMapping("/tell-me")
    public TicketService.TellMeList tellMe(@RequestParam(required = false) String view,
                                           @RequestParam(required = false) Instant after,
                                           @RequestParam(required = false) UUID afterId) {
        return tickets.tellMe(me(), view, after, afterId);
    }

    /** Super admins: every open ticket of one person to another (toUserId), or (null) shared out by the rule. */
    @PostMapping("/move")
    public TicketService.Moved move(@Valid @RequestBody Move body) {
        return tickets.moveAll(me(), body.fromUserId(), body.toUserId());
    }

    /** Who is away: everyone for a super admin, themselves for a support person. */
    @GetMapping("/away")
    public List<TicketService.Away> away() {
        return tickets.away(me());
    }

    /** Marks a support person away (their open tickets go to the others) or back. */
    @PutMapping("/away/{userId}")
    public TicketService.AwayChange setAway(@PathVariable UUID userId, @Valid @RequestBody SetAway body) {
        return tickets.setAway(me(), userId, body.away());
    }

    @GetMapping("/counts")
    public Counts counts() {
        return tickets.counts(me());
    }

    /** Super admins: open, waiting and resolved per person. */
    @GetMapping("/stats")
    public Stats stats() {
        return tickets.stats(me());
    }

    /**
     * "New ticket by hand" (extra to the automatic email tickets): support makes a numbered ticket for a complaint by
     * phone, letter, in person, or an email that didn't arrive as a ticket. 201
     * with the ticket as the ticket screen shows it; 200 with the same ticket when this form ({@code requestId}) was
     * sent already. See TicketService.fromEmail for the rules and refusals.
     */
    @PostMapping("/from-email")
    public ResponseEntity<Detail> fromEmail(@Valid @RequestBody FromEmail body) {
        TicketService.FromEmail made = tickets.fromEmail(me(), body.requestId(), body.email(), body.phone(),
                Boolean.TRUE.equals(body.phoneConfirmed()), body.name(), body.subject(), body.message(),
                body.arrivedAt(), body.fileIds());
        return ResponseEntity.status(made.created() ? HttpStatus.CREATED : HttpStatus.OK).body(made.ticket());
    }

    /**
     * "Add to CLZ-1042 as their message": an email about this ticket, added to it (as their message when it came from
     * the address on the ticket, else as support's internal note). See TicketService.addEmail.
     */
    @PostMapping("/{id}/from-email")
    public Detail addEmail(@PathVariable UUID id, @Valid @RequestBody AddEmail body) {
        return tickets.addEmail(me(), id, body.email(), body.message(), body.arrivedAt(), body.fileIds());
    }

    /** "I've sent the acknowledgement": the ticket is no longer "Not acknowledged". */
    @PostMapping("/{id}/acknowledged")
    public Detail acknowledged(@PathVariable UUID id) {
        return tickets.acknowledged(me(), id);
    }

    /** Nobody may see this file any more, nor can it be deleted. 404 when it isn't in this ticket, 409 FILE_REMOVED. */
    @PostMapping("/{id}/files/{fileId}/lock")
    public Detail lockFile(@PathVariable UUID id, @PathVariable UUID fileId) {
        return tickets.lockFile(me(), id, fileId);
    }

    @GetMapping("/{id}")
    public Detail get(@PathVariable UUID id) {
        return tickets.get(me(), id);
    }

    /** Older messages of the ticket, 100 a page, oldest first: {@code before} is the first shown one's seq. */
    @GetMapping("/{id}/messages")
    public TicketService.MessagePage olderMessages(@PathVariable UUID id, @RequestParam long before) {
        return tickets.olderMessages(me(), id, before);
    }

    /**
     * Answers by email, or on WhatsApp when their newest message came by WhatsApp (files as WhatsApp media);
     * resolve=true also resolves the ticket. See TicketService.reply for the refusals.
     */
    @PostMapping("/{id}/reply")
    public Detail reply(@PathVariable UUID id, @Valid @RequestBody Reply body) {
        return tickets.reply(me(), id, body.seenSeq(), body.body(), Boolean.TRUE.equals(body.resolve()),
                body.fileIds());
    }

    /** Resolves without emailing anyone (409 NEW_MESSAGE if they wrote after seenSeq). */
    @PostMapping("/{id}/close")
    public Detail close(@PathVariable UUID id, @Valid @RequestBody Close body) {
        return tickets.close(me(), id, body.seenSeq(), body.version());
    }

    /** Opens a resolved ticket again without emailing anyone. */
    @PostMapping("/{id}/reopen")
    public Detail reopen(@PathVariable UUID id, @Valid @RequestBody Reopen body) {
        return tickets.reopen(me(), id, body.version());
    }

    /**
     * "Move to a new ticket" on one of their own messages (with {@code andLater}: and their later ones): a new ticket
     * for the same person with them (and their files), dated at the first; they are told the new number. Answers the
     * new ticket. 400 NOT_THEIRS (not theirs, or not proven) / FIRST_MESSAGE; 404 (not this support person's, or no
     * such message); 409 TICKET_CHANGED (the version is old).
     */
    @PostMapping("/{id}/messages/{seq}/move")
    public Detail moveMessage(@PathVariable UUID id, @PathVariable long seq, @Valid @RequestBody MoveMessage body) {
        return tickets.moveMessage(me(), id, seq, body.version(), Boolean.TRUE.equals(body.andLater()));
    }

    /** @param andLater this message and every later one of theirs, together, to the one new ticket */
    public record MoveMessage(@NotNull Long version, Boolean andLater) {
    }

    /** Super admins: gives it to someone else (assigneeId null = Unassigned). */
    @PostMapping("/{id}/assign")
    public Detail assign(@PathVariable UUID id, @Valid @RequestBody Assign body) {
        return tickets.assign(me(), id, body.version(), body.assigneeId());
    }

    /**
     * Sends a WhatsApp message that wasn't delivered again ({@code deliveryId}: one of the ticket's
     * whatsappDeliveries with status FAILED). 409 NOT_FAILED when it isn't one any more.
     */
    @PostMapping("/{id}/whatsapp/{deliveryId}/retry")
    public Detail retryWhatsApp(@PathVariable UUID id, @PathVariable UUID deliveryId) {
        return tickets.retryWhatsApp(me(), id, deliveryId);
    }

    /** Whether WhatsApp is on and linked, and (super admins) how many webhook events were given up on. */
    @GetMapping("/whatsapp")
    public TicketService.WhatsAppHealth whatsApp() {
        return tickets.whatsAppHealth(me());
    }

    /** Super admins: the WhatsApp events given up on are handled again. */
    @PostMapping("/whatsapp/requeue")
    public java.util.Map<String, Integer> requeueWhatsApp() {
        return java.util.Map.of("requeued", tickets.requeueWhatsAppEvents(me()));
    }

    /** "Don't WhatsApp" on the ticket's number (or allowed again): replies then go only in the app. */
    @PostMapping("/{id}/whatsapp/opt-out")
    public Detail whatsAppOptOut(@PathVariable UUID id, @Valid @RequestBody OptOut body) {
        return tickets.setWhatsAppOptOut(me(), id, body.optOut());
    }

    /** Forgets a WhatsApp number with no account, on their request (its words and files too). */
    @PostMapping("/{id}/whatsapp/forget")
    public Detail forgetWhatsApp(@PathVariable UUID id) {
        return tickets.forgetWhatsAppNumber(me(), id);
    }

    public record OptOut(@NotNull Boolean optOut) {
    }

    /**
     * @param requestId made by the admin website when the form opens: the same form sent twice is one ticket
     * @param email     their email address (optional when a phone is given; one of the two is required)
     * @param phone     an Indian mobile they gave (optional when an address is given)
     * @param phoneConfirmed "I've confirmed this is their own number" (default off): only then is the ticket
     *                  linked to that phone's account and answered on WhatsApp
     * @param name      their name
     * @param subject   what it is about (optional: the first words)
     * @param message   what they said, typed or pasted
     * @param arrivedAt "When it came in" (required: not in the future, at most 7 days back): the ticket's created_at
     * @param fileIds   its files, uploaded first (POST /files/ticket), at most 5; may be null
     */
    public record FromEmail(@NotNull UUID requestId, @Size(max = 300) String email,
                            @Size(max = 30) String phone, Boolean phoneConfirmed, @NotNull @Size(max = 200) String name,
                            @Size(max = 300) String subject, @NotNull @Size(max = 12000) String message,
                            Instant arrivedAt, @Size(max = 5) List<UUID> fileIds) {
    }

    /**
     * @param email     the address the email came from
     * @param message   the email's text, pasted
     * @param arrivedAt when it arrived (as for a new ticket)
     * @param fileIds   its files, uploaded first, at most 5; may be null
     */
    public record AddEmail(@NotNull @Size(max = 300) String email, @NotNull @Size(max = 12000) String message,
                           Instant arrivedAt, @Size(max = 5) List<UUID> fileIds) {
    }

    private UUID me() {
        return currentUser.get().userId();
    }

    /** @param seenSeq the ticket's lastIncomingSeq when the reply was written */
    /** @param fileIds photos, videos or PDFs to send with it (POST /files/ticket), at most 5; may be null */
    public record Reply(@NotNull Long seenSeq, @NotNull @Size(max = 6000) String body, Boolean resolve,
                        @Size(max = 5) List<UUID> fileIds) {
    }

    public record Assign(@NotNull Long version, UUID assigneeId) {
    }

    public record Move(@NotNull UUID fromUserId, UUID toUserId) {
    }

    public record SetAway(@NotNull Boolean away) {
    }

    public record Reopen(@NotNull Long version) {
    }

    /** @param seenSeq the ticket's lastIncomingSeq when they chose to close it */
    /** @param version the ticket's version on screen (a change meanwhile: 409 TICKET_CHANGED); may be null */
    public record Close(@NotNull Long seenSeq, Long version) {
    }
}
