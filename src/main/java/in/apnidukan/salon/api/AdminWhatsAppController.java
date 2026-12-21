package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.WhatsAppPauses;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Our team's one stop for WhatsApp (super admins; 403 SUPER_ADMIN_ONLY for anyone else on the team). Logged.
 * <ul>
 *   <li>{@code POST /api/v1/admin/whatsapp/pause {reason}}: nothing goes on WhatsApp until resumed; 400
 *       VALIDATION_FAILED without a reason (or over 200 characters).</li>
 *   <li>{@code POST /api/v1/admin/whatsapp/resume}: it goes again; what waited goes in its order, or is dropped by its
 *       rule.</li>
 * </ul>
 * Both answer {@code {paused, reason, since}}; the state is also in GET /admin/system/whatsapp.
 */
@RestController
@RequestMapping("/api/v1/admin/whatsapp")
public class AdminWhatsAppController {

    private final WhatsAppPauses pauses;
    private final CurrentUserProvider currentUser;

    public AdminWhatsAppController(WhatsAppPauses pauses, CurrentUserProvider currentUser) {
        this.pauses = pauses;
        this.currentUser = currentUser;
    }

    @PostMapping("/pause")
    public WhatsAppPauses.State pause(@RequestBody(required = false) Pause body) {
        return pauses.pause(currentUser.get().userId(), body == null ? null : body.reason());
    }

    @PostMapping("/resume")
    public WhatsAppPauses.State resume() {
        return pauses.resume(currentUser.get().userId());
    }

    /** @param reason why (at most 200 characters), kept in the log */
    public record Pause(String reason) {
    }
}
