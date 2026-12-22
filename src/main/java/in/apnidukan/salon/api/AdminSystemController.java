package in.apnidukan.salon.api;

import in.apnidukan.common.context.WalkInWhatsAppLive;
import in.apnidukan.salon.service.WhatsAppPauses;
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
    private final WhatsAppPauses pauses;

    public AdminSystemController(WalkInWhatsAppLive whatsApp, WhatsAppPauses pauses) {
        this.whatsApp = whatsApp;
        this.pauses = pauses;
    }

    /**
     * Deepak 3: whether walk-ins' WhatsApp is live (the provider set up and the reminder's templates named). False:
     * the apps promise no WhatsApp message (no reminder line, no tick, no "Clozest reminds" count of walk-ins).
     */
    @GetMapping("/whatsapp")
    public WhatsAppStatus whatsApp() {
        return new WhatsAppStatus(whatsApp.live(), pauses.state().paused());
    }

    /**
     * @param live   messages to walk-ins can go now (set up)
     * @param paused our team stopped WhatsApp (POST /admin/whatsapp/pause): nothing goes until resumed
     */
    public record WhatsAppStatus(boolean live, boolean paused) {
    }
}
