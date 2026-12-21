package in.apnidukan.helpdesk.api;

import in.apnidukan.helpdesk.service.Msg91Settings;
import in.apnidukan.helpdesk.service.Msg91Webhook;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * MSG91's WhatsApp webhook: delivery reports and STOP/START (see {@link Msg91Webhook}). Open to the internet without a
 * sign-in: the secret header is the check, made before the body is read. 404 unless WHATSAPP_PROVIDER=msg91; 403
 * BAD_SECRET (nothing read or kept); a body over 64 KB is 413 before anything reads it (RequestSizeLimitFilter); else
 * 200 {"received": n} at once, the events handled afterwards (Msg91Events).
 */
@RestController
@RequestMapping("/api/v1/webhooks/msg91")
public class Msg91WebhookController {

    private final Msg91Webhook webhook;

    public Msg91WebhookController(Msg91Webhook webhook) {
        this.webhook = webhook;
    }

    @PostMapping("/whatsapp")
    public Map<String, Integer> receive(HttpServletRequest request) throws IOException {
        webhook.check(request.getHeader(Msg91Settings.SECRET_HEADER));
        byte[] body = request.getInputStream().readAllBytes();
        return Map.of("received", webhook.receive(body));
    }
}
