package in.apnidukan.salon.domain;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.salon.domain.PriceGroupRule.Priced;
import in.apnidukan.salon.domain.PriceGroupRule.Range;
import in.apnidukan.salon.domain.PriceGroupRule.Result;
import in.apnidukan.salon.domain.PriceGroupRule.Stood;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static in.apnidukan.common.context.PriceGroup.HIGHER;
import static in.apnidukan.common.context.PriceGroup.MID;
import static in.apnidukan.common.context.PriceGroup.POCKET;
import static in.apnidukan.common.context.SalonCategory.BEAUTY_PARLOUR;
import static in.apnidukan.common.context.SalonCategory.MENS_SALON;
import static in.apnidukan.common.context.SalonCategory.SPA_WELLNESS;
import static in.apnidukan.common.context.SalonCategory.UNISEX_SALON;
import static org.assertj.core.api.Assertions.assertThat;

/** The price group from list prices, with Hyderabad's ranges (V298). */
class PriceGroupRuleTest {

    static final Map<CommonService, Range> HYDERABAD = Map.of(
            CommonService.MENS_HAIRCUT, new Range(200_00, 500_00), CommonService.WOMENS_HAIRCUT, new Range(400_00, 1000_00),
            CommonService.BEARD_TRIM, new Range(150_00, 250_00), CommonService.THREADING, new Range(50_00, 100_00),
            CommonService.CLEAN_UP, new Range(500_00, 1000_00), CommonService.FACIAL, new Range(1000_00, 2500_00),
            CommonService.MASSAGE, new Range(1500_00, 3000_00));

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {"Haircut|MENS_SALON|199|200|499|500",
            "Women's haircut|BEAUTY_PARLOUR|399|400|999|1000", "Beard trim|MENS_SALON|149|150|249|250",
            "Eyebrow threading|BEAUTY_PARLOUR|49|50|99|100", "Face clean-up|BEAUTY_PARLOUR|499|500|999|1000",
            "Facial|BEAUTY_PARLOUR|999|1000|2499|2500", "Body massage, 60 minutes|SPA_WELLNESS|1499|1500|2999|3000"})
    void aPriceOnTheEdgeOfItsRange(String name, SalonCategory kind, long pocketTo, long midFrom, long midTo, long higherFrom) {
        assertThat(groupOf(kind, name, pocketTo)).isEqualTo(POCKET);
        assertThat(groupOf(kind, name, midFrom)).isEqualTo(MID);
        assertThat(groupOf(kind, name, midTo)).isEqualTo(MID);
        assertThat(groupOf(kind, name, higherFrom)).isEqualTo(HIGHER);
    }

    private static PriceGroup groupOf(SalonCategory kind, String name, long rupees) {
        return PriceGroupRule.of(kind, List.of(priced(name, rupees)), HYDERABAD).counted().get(0).group();
    }

    /** Nikhil's S9: "Haircut from ₹99" that costs ₹600 buys no group. */
    @Test
    void aFromPriceDoesntCountAndIsNotMissingEither() {
        Priced from = new Priced(UUID.randomUUID(), "Haircut", 99_00, true, 30);
        PriceGroupRule.Result r = PriceGroupRule.of(MENS_SALON, List.of(from), HYDERABAD);
        assertThat(r.group()).isNull();
        assertThat(r.counted()).isEmpty();
        assertThat(r.from()).containsExactly(from);
        assertThat(r.missing()).containsExactly(CommonService.BEARD_TRIM, CommonService.FACIAL);

        PriceGroupRule.Result two = PriceGroupRule.of(MENS_SALON, List.of(from, priced("Beard trim", 300), priced("Facial", 3000)), HYDERABAD);
        assertThat(two.group()).as("of the fixed ones").isEqualTo(HIGHER);
        assertThat(two.from()).containsExactly(from);
        // One fixed price of the same service is enough: nothing to tell him
        assertThat(PriceGroupRule.of(BEAUTY_PARLOUR, List.of(new Priced(UUID.randomUUID(), "Threading", 30_00, true, 15),
                priced("Eyebrow threading", 120)), HYDERABAD).from()).isEmpty();
    }

    @Test
    void theMiddleGroupAndTheLowerOfTwo() {
        assertThat(of(MENS_SALON, "Haircut", 150, "Beard trim", 200, "Facial", 3000).group()).isEqualTo(MID);
        assertThat(of(MENS_SALON, "Haircut", 150, "Beard trim", 300).group()).isEqualTo(POCKET);
        assertThat(of(UNISEX_SALON, "Haircut", 600, "Women's haircut", 1200, "Beard trim", 100, "Facial", 1500).group())
                .isEqualTo(MID);   // 1 2 3 3: the lower of the two in the middle
        assertThat(of(BEAUTY_PARLOUR, "Threading", 120, "Facial", 2600).group()).isEqualTo(HIGHER);
    }

    @Test
    void twoCommonServicesOrTheMensHaircutOrTheMassageAloneElseNoneAndWhatIsMissing() {
        assertThat(of(MENS_SALON, "Haircut", 150).group()).isEqualTo(POCKET);
        assertThat(of(SPA_WELLNESS, "Body massage, 60 minutes", 1600).group()).isEqualTo(MID);
        Result one = of(BEAUTY_PARLOUR, "Facial", 900);
        assertThat(one.group()).isNull();
        assertThat(one.counted()).hasSize(1);
        assertThat(one.missing()).containsExactly(CommonService.WOMENS_HAIRCUT, CommonService.THREADING, CommonService.CLEAN_UP);
        assertThat(of(MENS_SALON, "Beard trim", 100).group()).isNull();
        assertThat(of(BEAUTY_PARLOUR, "Women's haircut", 500).group()).isNull();
        assertThat(PriceGroupRule.of(null, List.of(), HYDERABAD).missing()).hasSize(6);   // hasn't said its kind: as unisex
    }

    @Test
    void aSpaCountsTheMassageAndTheParloursFourEachInItsOwnRange() {
        Result massage = of(SPA_WELLNESS, "Body massage, 60 minutes", 1600);
        assertThat(massage.missing()).extracting(CommonService::inOurList).containsExactly("Women's haircut", "Eyebrow threading",
                "Face clean-up", "Facial");
        assertThat(PriceGroupRule.of(SPA_WELLNESS, List.of(), HYDERABAD).missing()).extracting(CommonService::inOurList)
                .containsExactly("Body massage, 60 minutes", "Women's haircut", "Eyebrow threading", "Face clean-up", "Facial");
        Result all = of(SPA_WELLNESS, "Facial", 900, "Face clean-up", 600, "Eyebrow threading", 120, "Women's haircut", 1200,
                "Body massage, 60 minutes", 1600);
        assertThat(all.counted()).extracting(PriceGroupRule.Counted::group).containsExactly(MID, HIGHER, HIGHER, MID, POCKET);
        assertThat(all.group()).isEqualTo(MID);
        assertThat(all.missing()).isEmpty();
        // Without the massage two of the others are needed, and a man's haircut or beard doesn't count
        assertThat(of(SPA_WELLNESS, "Facial", 900, "Eyebrow threading", 40).group()).isEqualTo(POCKET);
        assertThat(of(SPA_WELLNESS, "Women's haircut", 500).group()).isNull();
        assertThat(of(SPA_WELLNESS, "Haircut", 300, "Beard trim", 200).counted()).isEmpty();
    }

    @Test
    void onlyWhatCountsForItsKindAndNeverKidsBridalPackagesOrAPriceOfNothing() {
        assertThat(of(MENS_SALON, "Haircut", 150, "Threading", 500, "Women's haircut", 5000).counted()).hasSize(1);
        assertThat(of(UNISEX_SALON, "Kids haircut", 100, "Bridal make-up", 9000, "Haircut and beard", 200, "Bridal trial", 500,
                "Haircut + facial package", 999).counted()).isEmpty();
        assertThat(of(MENS_SALON, "Haircut", 0).group()).isNull();
    }

    @Test
    void onlyTheExactNamesOfOurListAreRecognised() {
        assertThat(recognised("Haircut", 30, UNISEX_SALON)).isEqualTo(CommonService.MENS_HAIRCUT);
        assertThat(recognised("haircut", 30, null)).isEqualTo(CommonService.MENS_HAIRCUT);
        assertThat(recognised("Women’s haircut", 45, UNISEX_SALON)).isEqualTo(CommonService.WOMENS_HAIRCUT);
        assertThat(recognised("Threading", 15, BEAUTY_PARLOUR)).isEqualTo(CommonService.THREADING);   // our list's name before
        assertThat(recognised("Body massage, 60 minutes", 60, SPA_WELLNESS)).isEqualTo(CommonService.MASSAGE);
        assertThat(recognised("Body massage, 60 minutes", 90, SPA_WELLNESS)).isNull();   // the owner changed its time
        for (String typed : List.of("Hair cut", "Ladies haircut", "Haircut and beard", "Kids haircut", "Gold Facial", "Clean up",
                "Body massage", "Beard trimming", "हेयरकट")) {
            assertThat(recognised(typed, 60, UNISEX_SALON)).as(typed).isNull();
        }
    }

    @Test
    void aHaircutIsAMansInMostSalonsAndAWomansInAParlourAndOfTwoBothCount() {
        // ₹300: mid-range for a man, pocket-friendly for a woman
        for (SalonCategory kind : new SalonCategory[] {MENS_SALON, UNISEX_SALON, SalonCategory.OTHER, null}) {
            assertThat(of(kind, "Haircut", 300).group()).as("" + kind).isEqualTo(MID);
        }
        assertThat(of(BEAUTY_PARLOUR, "Haircut", 300, "Facial", 500).group()).isEqualTo(POCKET);
        Result both = of(UNISEX_SALON, "Haircut", 600, "Women's haircut", 600);
        assertThat(both.counted()).extracting(PriceGroupRule.Counted::group).containsExactly(HIGHER, MID);
        Result parlour = of(BEAUTY_PARLOUR, "Haircut", 300, "Women's haircut", 1200);
        assertThat(parlour.counted()).extracting(PriceGroupRule.Counted::group).containsExactly(HIGHER, POCKET);
        assertThat(parlour.group()).isEqualTo(POCKET);
        assertThat(parlour.missing()).containsExactly(CommonService.THREADING, CommonService.CLEAN_UP, CommonService.FACIAL);
        assertThat(of(BEAUTY_PARLOUR, "Haircut", 300).group()).isNull();   // alone it is not enough there
        // One service under its old and its new name
        assertThat(of(BEAUTY_PARLOUR, "Threading", 40, "Eyebrow threading", 120).counted()).extracting(
                PriceGroupRule.Counted::group).containsExactly(HIGHER);
    }

    @Test
    void sinceWhenThePricesGiveAGroupByTheirHistory() {
        UUID haircut = UUID.randomUUID();
        Instant now = day(100);
        List<Stood> history = new ArrayList<>(List.of(stood(haircut, 150, 0, 50), stood(haircut, 600, 50, 60),
                stood(haircut, 300, 60, 70), stood(haircut, 350, 70, -1)));
        // 300 and then 350: the same group since day 60, not since the last change
        assertThat(PriceGroupRule.stoodSince(MID, MENS_SALON, history, HYDERABAD, now)).isEqualTo(day(60));
        assertThat(PriceGroupRule.stoodSince(HIGHER, MENS_SALON, history, HYDERABAD, now)).isNull();
        assertThat(PriceGroupRule.stoodSince(MID, MENS_SALON, List.of(), HYDERABAD, now)).isNull();
        // Switched off for a day in between: the 30 days start again
        history.set(3, stood(haircut, 350, 70, 80));
        history.add(new Stood(new Priced(haircut, "Haircut", 350_00, false, 30), false, day(80), day(81)));
        history.add(stood(haircut, 350, 81, -1));
        assertThat(PriceGroupRule.stoodSince(MID, MENS_SALON, history, HYDERABAD, now)).isEqualTo(day(81));
    }

    private static CommonService recognised(String name, int minutes, SalonCategory kind) {
        return CommonService.recognise(name, minutes, kind).orElse(null);
    }

    private static Instant day(int n) {
        return Instant.parse("2026-01-01T06:00:00Z").plusSeconds(86_400L * n);
    }

    private static Stood stood(UUID service, long rupees, int from, int until) {
        return new Stood(new Priced(service, "Haircut", rupees * 100, false, 30), true, day(from), until < 0 ? null : day(until));
    }

    private static Result of(SalonCategory kind, Object... namesAndRupees) {
        List<Priced> services = new ArrayList<>();
        for (int i = 0; i < namesAndRupees.length; i += 2) {
            services.add(priced((String) namesAndRupees[i], (Integer) namesAndRupees[i + 1]));
        }
        return PriceGroupRule.of(kind, services, HYDERABAD);
    }

    private static Priced priced(String name, long rupees) {
        return new Priced(UUID.randomUUID(), name, rupees * 100, false, name.contains("massage") ? 60 : 30);
    }
}
