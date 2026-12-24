package in.apnidukan.salon.domain;

import in.apnidukan.common.context.MessageCards;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.SalonLevel;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Which cards and lines fit which salon: the same as the apps' src/cards (types.ts, rules.ts). */
class CardSalonTest {

    @Test
    void theKindOfSalonAsTheAppsSayIt() {
        assertThat(CardSalon.of(SalonCategory.SPA_WELLNESS, SalonLevel.PREMIUM)).as("a spa stays a spa")
                .isEqualTo(CardSalon.SPA);
        assertThat(CardSalon.of(SalonCategory.MENS_SALON, SalonLevel.NEIGHBOURHOOD)).isEqualTo(CardSalon.MEN);
        assertThat(CardSalon.of(SalonCategory.MENS_SALON, null)).isEqualTo(CardSalon.MEN);
        assertThat(CardSalon.of(SalonCategory.MENS_SALON, SalonLevel.CITY_BRAND)).isEqualTo(CardSalon.PREMIUM);
        assertThat(CardSalon.of(SalonCategory.BEAUTY_PARLOUR, null)).isEqualTo(CardSalon.PARLOUR);
        assertThat(CardSalon.of(SalonCategory.OTHER, null)).isEqualTo(CardSalon.UNISEX);
        assertThat(CardSalon.of(null, null)).isEqualTo(CardSalon.UNISEX);
    }

    @Test
    void eachKindHasItsLines() {
        assertThat(lines(CardSalon.MEN, CardKind.NEXT_VISIT)).containsExactly(CardLine.CHAIR, CardLine.SOON, CardLine.FRESH);
        assertThat(lines(CardSalon.PARLOUR, CardKind.NEXT_VISIT)).containsExactly(CardLine.FRESH, CardLine.SERVICES,
                CardLine.APPOINT, CardLine.BRIDAL);
        assertThat(lines(CardSalon.SPA, CardKind.NEXT_VISIT)).as("never the chair").containsExactly(CardLine.SOON,
                CardLine.APPOINT, CardLine.RELAX);
        for (CardSalon s : CardSalon.values()) {
            assertThat(lines(s, CardKind.BIRTHDAY)).containsExactly(CardLine.WARM, CardLine.YEAR);
            assertThat(lines(s, CardKind.NEW_PEOPLE)).containsExactly(CardLine.NEW_HERE, CardLine.BOOK_FIRST);
        }
    }

    private static List<CardLine> lines(CardSalon salon, CardKind kind) {
        return Arrays.stream(CardLine.values()).filter(l -> salon.has(l, kind)).toList();
    }

    @Test
    void aDesignsNumberIsNeverGivenToAnother() {
        assertThat(Arrays.stream(CardDesign.values()).map(d -> d.number() + " " + d.name())).containsExactly("0 OWN",
                "1 POSTER", "2 CHAIR", "3 ARCH", "4 QUIET", "5 MIRROR", "6 MARIGOLD", "7 VANITY", "8 POLES", "9 GOLD", "20 SALON", "21 PRICES");
        assertThat(choices(CardKind.NEXT_VISIT, false)).containsExactly(0, 1, 2, 3, 4, 5);
        assertThat(choices(CardKind.NEXT_VISIT, true)).containsExactly(0, 3, 4, 5);
        assertThat(choices(CardKind.BIRTHDAY, false)).containsExactly(0, 6, 7, 8, 9);
        assertThat(choices(CardKind.BIRTHDAY, true)).containsExactly(0, 6, 7, 9);
        assertThat(choices(CardKind.NEW_PEOPLE, false)).containsExactly(0, 20, 21);
        assertThat(choices(CardKind.NEW_PEOPLE, true)).containsExactly(0, 20, 21);
    }

    @Test
    void whichPlanHasWhichCard() {
        for (CardKind message : List.of(CardKind.NEXT_VISIT, CardKind.BIRTHDAY)) {
            assertThat(Arrays.stream(SalonPlan.values()).filter(message::on)).containsExactly(SalonPlan.GROW, SalonPlan.PRO);
        }
        assertThat(Arrays.stream(SalonPlan.values()).filter(CardKind.NEW_PEOPLE::on)).containsExactly(SalonPlan.PRO);
    }

    private static List<Integer> choices(CardKind kind, boolean spa) {
        return java.util.stream.IntStream.range(-1, 30).filter(n -> CardDesign.choice(n, kind, spa).isPresent()).boxed()
                .toList();
    }

    @Test
    void aLineThatIsntTrueAnyMoreBecomesOneThatIs() {
        assertThat(CardLine.SERVICES.trueFor(1, true)).isEqualTo(CardLine.FRESH);
        assertThat(CardLine.SERVICES.trueFor(2, false)).isEqualTo(CardLine.SERVICES);
        assertThat(CardLine.BRIDAL.trueFor(9, false)).isEqualTo(CardLine.FRESH);
        assertThat(CardLine.CHAIR.trueFor(0, false)).isEqualTo(CardLine.CHAIR);
    }

    @Test
    void aMessagesAddressSaysItsCardAtTheEndOnly() {
        UUID id = UUID.fromString("3f8c2a91-0000-4000-8000-000000000001");
        assertThat(MessageCards.inUrl("/salons/x", id)).isEqualTo("/salons/x?card=" + id);
        assertThat(MessageCards.inUrl("/salons/x?services=a", id)).isEqualTo("/salons/x?services=a&card=" + id);
        assertThat(MessageCards.ofUrl("/salons/x?services=a&card=" + id)).isEqualTo(id);
        for (String none : new String[] {null, "/salons/x", "/salons/x?card=1", "/salons/x?card=" + id + "&a=1",
            "/salons/x?postcard=" + id}) {
            assertThat(MessageCards.ofUrl(none)).as(none).isNull();
        }
    }
}
