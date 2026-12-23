package in.apnidukan.common.context;

import java.util.Optional;
import java.util.UUID;

/** The short public links (clozest.in/s/{code}). Implemented by the shops module. */
public interface SalonLinks {

    /** The shop this code names, whatever its kind or status: the caller decides what may be shown of it. */
    Optional<UUID> find(String code);
}
