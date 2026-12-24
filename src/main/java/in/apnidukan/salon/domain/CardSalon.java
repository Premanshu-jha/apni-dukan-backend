package in.apnidukan.salon.domain;

import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.SalonLevel;

import java.util.List;

/**
 * What a card needs to know of the kind of salon, and the ready lines each may have on its card for the next visit (the
 * same as in the apps' src/cards/rules.ts).
 */
public enum CardSalon {
    MEN(CardLine.CHAIR, CardLine.SOON, CardLine.FRESH),
    PARLOUR(CardLine.SERVICES, CardLine.FRESH, CardLine.APPOINT, CardLine.BRIDAL),
    PREMIUM(CardLine.FRESH, CardLine.SOON, CardLine.APPOINT),
    UNISEX(CardLine.FRESH, CardLine.SOON, CardLine.CHAIR),
    SPA(CardLine.RELAX, CardLine.SOON, CardLine.APPOINT);

    private static final List<CardLine> BIRTHDAY = List.of(CardLine.WARM, CardLine.YEAR);
    private static final List<CardLine> NEW_PEOPLE = List.of(CardLine.NEW_HERE, CardLine.BOOK_FIRST);

    private final List<CardLine> visit;

    CardSalon(CardLine... visit) {
        this.visit = List.of(visit);
    }

    /** A spa stays a spa; any other salon above the neighbourhood level is a premium one; "other" or nothing said: unisex. */
    public static CardSalon of(SalonCategory category, SalonLevel level) {
        if (category == SalonCategory.SPA_WELLNESS) {
            return SPA;
        }
        if (level != null && level != SalonLevel.NEIGHBOURHOOD) {
            return PREMIUM;
        }
        return category == SalonCategory.MENS_SALON ? MEN : category == SalonCategory.BEAUTY_PARLOUR ? PARLOUR : UNISEX;
    }

    public boolean has(CardLine line, CardKind kind) {
        List<CardLine> lines = switch (kind) {
            case NEXT_VISIT -> visit;
            case BIRTHDAY -> BIRTHDAY;
            case NEW_PEOPLE -> NEW_PEOPLE;
        };
        return lines.contains(line);
    }
}
