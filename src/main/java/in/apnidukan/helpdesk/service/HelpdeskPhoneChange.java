package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.PhoneChangeListener;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Someone moved their account to a new phone number: the WhatsApp messages still waiting for the old number (queued,
 * held for the 24-hour window, or not delivered and waiting for Try again) are cancelled, so none reaches whoever gets
 * that number next. Their WhatsApp tickets keep the old number as history; replies on them go by email or in the app
 * (TicketService.whatsAppNumber). An account recovered onto a new phone doesn't come through here: WhatsAppSendJob
 * checks every message's number against the account's phone before sending, and cancels it then.
 */
@Component
public class HelpdeskPhoneChange implements PhoneChangeListener {

    private final WhatsAppStore whatsapp;

    public HelpdeskPhoneChange(WhatsAppStore whatsapp) {
        this.whatsapp = whatsapp;
    }

    @Override
    public void phoneChanged(UUID userId, String oldPhone, String newPhone) {
        if (oldPhone != null) {
            whatsapp.cancelFor("91" + oldPhone, "PHONE_CHANGED");
        }
    }
}
