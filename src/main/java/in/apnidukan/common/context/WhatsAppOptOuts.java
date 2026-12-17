package in.apnidukan.common.context;

import java.time.Instant;
import java.util.Optional;

/**
 * The one list of numbers that asked for no WhatsApp from Clozest (STOP, or support set it). Kept by the helpdesk
 * module (whatsapp_opt_outs, V106), which receives the messages; read by the salon module before every walk-in
 * message. Numbers are the 10-digit Indian mobile (M6: one format; the list itself keeps WhatsApp's 91 form).
 */
public interface WhatsAppOptOuts {

    /** When this number asked for no WhatsApp (still so), if it did. */
    Optional<Instant> stoppedAt(String phone);

    default boolean stopped(String phone) {
        return stoppedAt(phone).isPresent();
    }

    /** Which of these numbers asked for no WhatsApp (still so). */
    default java.util.Set<String> stoppedAmong(java.util.Collection<String> phones) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String p : phones) {
            if (stopped(p)) {
                out.add(p);
            }
        }
        return out;
    }
}
