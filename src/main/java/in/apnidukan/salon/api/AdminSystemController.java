package in.apnidukan.salon.api;

import in.apnidukan.common.context.WalkInWhatsAppLive;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The backend's set-up as the admin website shows it (anyone on the team; /api/v1/admin/** is the team's only).
 * Never a secret, a key or a template's name.
 */
@RestController
@RequestMapping("/api/v1/admin/system")
public class AdminSystemController {

    private final WalkInWhatsAppLive whatsApp;

    public AdminSystemController(WalkInWhatsAppLive whatsApp) {
        this.whatsApp = whatsApp;
    }

    /**
     * Deepak 3: whether walk-ins' WhatsApp is live (the provider set up and the reminder's templates named). False:
     * the apps promise no WhatsApp message (no reminder line, no tick, no "Clozest reminds" count of walk-ins).
     */
    @GetMapping("/whatsapp")
    public WhatsAppStatus whatsApp() {
        return new WhatsAppStatus(whatsApp.live());
    }

    /** @param live messages to walk-ins can go now */
    public record WhatsAppStatus(boolean live) {
    }
}
