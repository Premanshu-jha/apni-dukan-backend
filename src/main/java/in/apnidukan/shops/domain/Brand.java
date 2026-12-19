package in.apnidukan.shops.domain;

import java.util.UUID;

/**
 * A brand with several salons, made and linked by our team.
 * @param branches its live salons on Clozest
 */
public record Brand(UUID id, String name, int branches) {
}
