package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.WhatsAppOptOuts;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;

/** The helpdesk's opt-out list (whatsapp_opt_outs), for the salon module's walk-in messages (10-digit numbers). */
@Component
public class WhatsAppOptOutList implements WhatsAppOptOuts {

    private final WhatsAppStore store;

    public WhatsAppOptOutList(WhatsAppStore store) {
        this.store = store;
    }

    @Override
    public Optional<Instant> stoppedAt(String phone) {
        return store.optedOutSince("91" + phone);
    }

    /** One query for many numbers (the Dashboard's Due: who Clozest reminds on WhatsApp). */
    @Override
    public java.util.Set<String> stoppedAmong(java.util.Collection<String> phones) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String p : store.optedOutAmong(phones.stream().map(x -> "91" + x).toList())) {
            out.add(p.startsWith("91") ? p.substring(2) : p);
        }
        return out;
    }
}
