package in.apnidukan.common.context;

import java.util.Optional;
import java.util.UUID;

/**
 * The shop's name as our team last approved it (the shops module's review history). What goes to people outside the
 * app (the WhatsApp thank-you, in-app messages) names the salon by it, so a rename waiting for its check never goes out.
 */
public interface ApprovedShopNames {

    /** The name in the last approved version; empty when the shop was never approved. */
    Optional<String> approvedName(UUID shopId);
}
