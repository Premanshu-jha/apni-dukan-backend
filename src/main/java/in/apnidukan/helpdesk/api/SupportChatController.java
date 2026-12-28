package in.apnidukan.helpdesk.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.helpdesk.domain.SupportTopic;
import in.apnidukan.helpdesk.domain.TicketSource;
import in.apnidukan.helpdesk.service.SupportChat;
import in.apnidukan.helpdesk.service.SupportChat.ChatView;
import in.apnidukan.helpdesk.service.SupportChat.Outcome;
import in.apnidukan.helpdesk.service.SupportChat.Sent;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** "Chat with Clozest support" in the customer and partner apps: the signed-in person's one conversation. */
@RestController
@RequestMapping("/api/v1/helpdesk/chat")
public class SupportChatController {

    private final SupportChat chat;
    private final CurrentUserProvider currentUser;

    public SupportChatController(SupportChat chat, CurrentUserProvider currentUser) {
        this.chat = chat;
        this.currentUser = currentUser;
    }

    /**
     * The newest 30 messages, oldest first; {@code before}: the 30 before that number; {@code after}: what came after
     * it, for a screen that stays open (a few already shown may come again: keep each seq once). Not both: 400.
     */
    @GetMapping
    public ChatView read(@RequestParam(required = false) Long before, @RequestParam(required = false) Long after) {
        UUID userId = currentUser.get().userId();
        chat.requireCalm(userId);
        return chat.read(userId, before, after);
    }

    /** The chat in short, for the home page: unread answers, the newest one, the request. */
    @GetMapping("/state")
    public SupportChat.StateView state() {
        UUID userId = currentUser.get().userId();
        chat.requireCalm(userId);
        return chat.state(userId);
    }

    /** They have read up to this message (its seq); never moves back. Answers the state as it is now. */
    @PutMapping("/read")
    public SupportChat.StateView markRead(@Valid @RequestBody ReadUpTo body) {
        UUID userId = currentUser.get().userId();
        chat.requireCalm(userId);
        return chat.markRead(userId, body.seq());
    }

    /** @param seq the newest message they have seen */
    public record ReadUpTo(@NotNull Long seq) {
    }

    /**
     * Writes a message: 201, or 200 with outcome REPEATED when this clientMessageId was saved already. 400
     * VALIDATION_FAILED, FILE_NOT_FOUND; 404 BOOKING_NOT_FOUND; 409 FILE_ALREADY_SENT; 429 TOO_MANY_MESSAGES
     * or TOO_MANY_REQUESTS (Retry-After). No email or name is needed.
     */
    @PostMapping("/messages")
    public ResponseEntity<Sent> write(@Valid @RequestBody Write body) {
        UUID userId = currentUser.get().userId();
        chat.requireCalm(userId);
        Sent sent = chat.write(userId, new SupportChat.Message(body.app(),
                body.clientMessageId(), body.message(), body.fileIds(), body.topic(), body.bookingId(),
                body.about(), Boolean.TRUE.equals(body.readyWords())));
        return ResponseEntity.status(sent.outcome() == Outcome.REPEATED ? HttpStatus.OK : HttpStatus.CREATED)
                .body(sent);
    }

    /**
     * A message to write.
     * @param app             CUSTOMER or PARTNER: the app it is written in (our answer is told there)
     * @param clientMessageId a new UUID per message, the same one when trying again
     * @param message         at most 5,000 characters; may be left out with a file
     * @param fileIds         photos, files, videos or voice messages sent up first (POST /files/ticket…), at most 5
     * @param topic           the quick choice tapped; may be null
     * @param bookingId       one of their own bookings, with BOOKING or SALON_PROBLEM, from the customer app; may be null
     * @param about           the app screen it was written from (a key such as "bookings"); may be null
     * @param readyWords      only for about "salons/tell-me": the words are the app's own, nothing was added; it needs no answer
     */
    public record Write(@NotNull TicketSource app, @NotNull UUID clientMessageId, @Size(max = 6000) String message,
                        @Size(max = 5) List<@NotNull UUID> fileIds, SupportTopic topic, UUID bookingId,
                        @Size(max = 60) String about, Boolean readyWords) {
    }
}
