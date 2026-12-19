package in.apnidukan.common.context;

/**
 * How a salon places itself (shops.level, V263); customers see it and filter the list by it. The owner picks an ordinary
 * level himself; a brand's shows only once our team approved it and linked its brand.
 */
public enum SalonLevel {
    NEIGHBOURHOOD,
    PREMIUM,
    /** A brand with a few branches in one city. */
    CITY_BRAND,
    /** A brand with many branches. */
    BIG_BRAND;

    public boolean isBrand() {
        return this == CITY_BRAND || this == BIG_BRAND;
    }

    /** As our team's English messages say it. */
    public String label() {
        return switch (this) {
            case NEIGHBOURHOOD -> "Neighbourhood";
            case PREMIUM -> "Premium";
            case CITY_BRAND -> "City Brand";
            case BIG_BRAND -> "Big Brand";
        };
    }
}
