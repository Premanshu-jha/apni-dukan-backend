package in.apnidukan.common.context;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The short public links (clozest.in/s/{code}). Implemented by the shops module. */
public interface SalonLinks {

    /** The live salons: their ids by their codes, so a made-up link is known as one without looking it up. */
    Map<String, UUID> live();

    /** The shop this code names, whatever its kind or status: the caller decides what may be shown of it. */
    Optional<UUID> find(String code);

    /**
     * The shop's number (as in ?from=1001), for the Play Store link on its own web page: an app installed from there opens
     * this salon. Never taken as an address: numbers could be counted through.
     */
    long number(UUID shopId);
}
