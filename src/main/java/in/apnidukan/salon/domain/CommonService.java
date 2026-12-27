package in.apnidukan.salon.domain;

import in.apnidukan.common.context.SalonCategory;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The common services a salon's price group is worked out from (PriceGroupRule), each compared only with its own range
 * (price_group_ranges.service has these names). A salon's service is one of them only by the exact name in our service list
 * (ServiceCatalog), capitals and the kind of apostrophe aside: a name the owner typed is never guessed at.
 */
public enum CommonService {
    MENS_HAIRCUT("Haircut"),
    WOMENS_HAIRCUT("Women's haircut"),
    BEARD_TRIM("Beard trim"),
    /** "Threading" in our list until this version. */
    THREADING("Eyebrow threading", "Threading"),
    CLEAN_UP("Face clean-up"),
    FACIAL("Facial"),
    /** While it takes 60 minutes: an owner may give it another time. */
    MASSAGE("Body massage, 60 minutes");

    static final int MASSAGE_MINUTES = 60;
    private static final Pattern APOSTROPHES = Pattern.compile("[’‘`]");

    private static final List<CommonService> MENS = List.of(MENS_HAIRCUT, BEARD_TRIM, FACIAL);
    private static final List<CommonService> WOMENS = List.of(WOMENS_HAIRCUT, THREADING, CLEAN_UP, FACIAL);
    private static final List<CommonService> UNISEX = List.of(MENS_HAIRCUT, WOMENS_HAIRCUT, BEARD_TRIM, THREADING, CLEAN_UP,
            FACIAL);
    private static final List<CommonService> SPA = List.of(MASSAGE, WOMENS_HAIRCUT, THREADING, CLEAN_UP, FACIAL);

    private final String inOurList;
    private final String before;

    CommonService(String inOurList) {
        this(inOurList, inOurList);
    }

    CommonService(String inOurList, String before) {
        this.inOurList = inOurList;
        this.before = before;
    }

    /** Its name in our service list, for telling the owner what to add. */
    public String inOurList() {
        return inOurList;
    }

    /** Alone it is enough for a group: everyone who goes there has it. */
    public boolean enoughAlone() {
        return this == MENS_HAIRCUT || this == MASSAGE;
    }

    /** Those that count for this kind of salon; null, one that hasn't said, as unisex. */
    public static List<CommonService> of(SalonCategory kind) {
        if (kind == null) {
            return UNISEX;
        }
        return switch (kind) {
            case MENS_SALON -> MENS;
            case BEAUTY_PARLOUR -> WOMENS;
            case SPA_WELLNESS -> SPA;
            case UNISEX_SALON, OTHER -> UNISEX;
        };
    }

    /**
     * Which one a salon's service is; empty for any other. A plain "Haircut" in a beauty parlour is compared as a woman's.
     */
    public static Optional<CommonService> recognise(String name, int minutes, SalonCategory kind) {
        String plain = plain(name);
        for (CommonService s : values()) {
            if ((plain(s.inOurList).equals(plain) || plain(s.before).equals(plain))
                    && (s != MASSAGE || minutes == MASSAGE_MINUTES)) {
                return Optional.of(s == MENS_HAIRCUT && kind == SalonCategory.BEAUTY_PARLOUR ? WOMENS_HAIRCUT : s);
            }
        }
        return Optional.empty();
    }

    boolean calledAsInOurList(String name) {
        return plain(name).equals(plain(inOurList));
    }

    private static String plain(String name) {
        return APOSTROPHES.matcher(name.strip()).replaceAll("'").toLowerCase(Locale.ROOT);
    }
}
