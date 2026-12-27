package in.apnidukan.salon.domain;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.ShopDirectory.Cursor;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a page of GET /salons/list ended, as one text the app only sends back. It also carries what the first page decided (the
 * city or everywhere, the group the search moved to, what kind of search it was), so the later pages can't decide otherwise
 * while salons come and go.
 *
 * @param everywhere not the city only: it has no salon, or isn't known
 * @param group      the group these salons are of; null: all
 * @param matchedBy  null without a search
 */
public record ListCursor(boolean everywhere, PriceGroup group, MatchedBy matchedBy, Cursor after) {

    /** Distances are at most half the way round the earth. */
    private static final double FURTHEST = 21_000_000;
    private static final Pattern FORM = Pattern.compile("1([CE])([0-9]{1,2})([NS-])([0-9a-f]{1,16})\\.([0-9a-f]{8}"
            + "-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})");

    public String text() {
        return "1" + (everywhere ? 'E' : 'C') + (group == null ? 0 : group.number())
                + (matchedBy == null ? "-" : matchedBy.name().substring(0, 1))
                + Long.toHexString(Double.doubleToLongBits(after.distanceMetres())) + "." + after.id();
    }

    /** Empty for a text this version didn't make. */
    public static Optional<ListCursor> parse(String text) {
        Matcher m = FORM.matcher(text);
        if (!m.matches()) {
            return Optional.empty();
        }
        int number = Integer.parseInt(m.group(2));
        PriceGroup group = PriceGroup.of(number);
        double metres = Double.longBitsToDouble(Long.parseUnsignedLong(m.group(4), 16));
        if ((group == null && number != 0) || !(metres >= 0 && metres <= FURTHEST)) {   // also NaN
            return Optional.empty();
        }
        MatchedBy by = switch (m.group(3)) {
            case "N" -> MatchedBy.NAME;
            case "S" -> MatchedBy.SERVICE;
            default -> null;
        };
        return Optional.of(new ListCursor("E".equals(m.group(1)), group, by, new Cursor(metres, UUID.fromString(m.group(5)))));
    }
}
