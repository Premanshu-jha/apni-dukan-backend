package in.apnidukan.salon.domain;

import in.apnidukan.common.context.SalonCategory;

import java.util.Arrays;
import java.util.List;

/**
 * What an owner may tick under "Good to know". Stored by name (salon_pages.ticks) and sent by name: never rename one, only add.
 * "Women staff" is not one of the ticks: it is who (salon_women_staff), and customers get it as {@link #WOMEN_STAFF}.
 */
public enum GoodToKnow {
    WOMEN_STAFF,
    WOMEN_ONLY,
    WOMEN_ROOM,
    AC,
    PARKING,
    CHILDREN,
    NO_STEPS;

    /** Those an owner of this kind of salon ticks himself. */
    public static List<GoodToKnow> ticksFor(SalonCategory kind) {
        return Arrays.stream(values()).filter(g -> g != WOMEN_STAFF && g.fits(kind)).toList();
    }

    /** A men's salon isn't for women only, whatever was ticked before it became one. */
    public boolean fits(SalonCategory kind) {
        return this != WOMEN_ONLY || kind != SalonCategory.MENS_SALON;
    }
}
