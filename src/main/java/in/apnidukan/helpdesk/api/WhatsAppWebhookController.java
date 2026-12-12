package in.apnidukan.helpdesk.api;

import in.apnidukan.helpdesk.service.WhatsAppInbox;
import in.apnidukan.helpdesk.service.WhatsAppSettings;
import in.apnidukan.helpdesk.service.WhatsAppWebhook;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The support number's WhatsApp webhook (Meta's Cloud API format; a BSP relays it unchanged). Open to the internet
 * without a sign-in: the signature is the check (see {@link WhatsAppWebhook}). 404 while WHATSAPP_ENABLED is off.
 * <ul>
 *   <li>GET: Meta's subscription check; answers hub.challenge as plain text for our verify token, 403 otherwise.</li>
 *   <li>POST: 200 {"received": n} as soon as the events are saved (handled afterwards, so Meta never waits or retries
 *       because we were slow); 403 BAD_SIGNATURE; 400 NOT_JSON.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/helpdesk/whatsapp")
public class WhatsAppWebhookController {

    private final WhatsAppWebhook webhook;
    private final WhatsAppInbox inbox;
    private final WhatsAppSettings settings;

    public WhatsAppWebhookController(WhatsAppWebhook webhook, WhatsAppInbox inbox, WhatsAppSettings settings) {
        this.webhook = webhook;
        this.inbox = inbox;
        this.settings = settings;
    }

    @GetMapping(value = "/webhook", produces = MediaType.TEXT_PLAIN_VALUE)
    public String verify(@RequestParam(value = "hub.mode", required = false) String mode,
                         @RequestParam(value = "hub.verify_token", required = false) String token,
                         @RequestParam(value = "hub.challenge", required = false) String challenge) {
        return webhook.verify(mode, token, challenge);
    }

    @PostMapping("/webhook")
    public Map<String, Integer> receive(@RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
                                        HttpServletRequest request, @RequestBody byte[] body) {
        webhook.checkSignature(signature, request.getHeader(WhatsAppSettings.DIALOG_SIGNATURE_HEADER),
                request.getHeader(settings.secretHeader()), body);
        int added = webhook.receive(body);
        if (added > 0) {
            inbox.nudge();   // handled now on a worker (the job also looks every few seconds)
        }
        return Map.of("received", added);
    }
}
