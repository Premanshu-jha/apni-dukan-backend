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
}
