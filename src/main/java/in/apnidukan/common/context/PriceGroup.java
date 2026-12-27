package in.apnidukan.common.context;

/**
 * What a salon usually costs, from its own list prices (PriceGroupRule), never the owner's choice: it says price, not quality.
 * The names and how many there are live here only; the database keeps the number (salon_list.price_group), with no fixed check.
 */
public enum PriceGroup {
    POCKET(1),
    MID(2),
    HIGHER(3);

    private final short number;

    PriceGroup(int number) {
        this.number = (short) number;
    }

    public short number() {
        return number;
    }

    /** Null for null, and for a number this version doesn't know. */
    public static PriceGroup of(Number number) {
        if (number != null) {
            for (PriceGroup g : values()) {
                if (g.number == number.intValue()) {
                    return g;
                }
            }
        }
        return null;
    }
}
