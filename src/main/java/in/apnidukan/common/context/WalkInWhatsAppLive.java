package in.apnidukan.common.context;

/**
 * Deepak 3: whether walk-ins' WhatsApp messages can go now: the provider is set up and the reminder's templates are
 * named (both its forms). Not live: the apps are never told a WhatsApp message will go (no reminder line, no tick, no
 * "Clozest reminds" count), and the admin website shows it (GET /admin/system/whatsapp). There is no switch: it is
 * live once the provider and the templates are set on Railway.
 */
@FunctionalInterface
public interface WalkInWhatsAppLive {

    boolean live();

    /**
     * How many of these numbers a walk-in message from this salon would go to now, by the one rule the sending and
     * the walk-in screens use (Sneha's A5: WhatsApp set up, the salon live, its plan with WhatsApp, this month's
     * messages not used up, the number not STOPped, under 1 a day and 4 a month from the salon, with the salon's yes
     * and a completed walk-in there, and the come-back's own template named: Sneha's A5b). The Dashboard's "Clozest
     * reminds" count. None when not live.
     */
    default int wouldMessage(java.util.UUID shopId, java.util.Collection<String> phones) {
        return 0;
    }
}
