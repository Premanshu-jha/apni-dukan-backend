package in.apnidukan.salon.service;

import in.apnidukan.common.notify.Language;
import in.apnidukan.common.notify.MessageText;
import in.apnidukan.common.notify.NoticeTexts;
import in.apnidukan.common.notify.Notifications.Text;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.OfferPrice;
import in.apnidukan.salon.domain.SalonOffer;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The words of a new offer's message, in every language. */
class OfferMessageTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 29);

    private static SalonOffer offer(LocalDate last, Integer from, Integer to) {
        return new SalonOffer(UUID.randomUUID(), UUID.randomUUID(), 20, true, Set.of(), DAY, last, from, to, null, 0,
                Instant.parse("2026-12-28T05:00:00Z"));
    }

    private static BookedService line(String name, long paise, long lowest, boolean from, boolean full) {
        UUID id = UUID.randomUUID();
        return new BookedService(id, name, 30, paise, from, UUID.randomUUID(), lowest,
                new OfferPrice(id, lowest, paise, from, lowest, from, full));
    }

    private static final BookedService HAIRCUT = line("Haircut", 16_000, 18_000, false, true);

    private static String body(SalonOffer o, BookedService... lines) {
        return OfferMessage.englishBody(OfferMessage.of("BOOKING_OFFER", "Sharma Hair", List.of(lines), o));
    }

    @Test
    void itNamesTheServiceWithBothPricesAndNeverAPercentage() {
        SalonOffer o = offer(DAY, 600, 720);
        assertThat(OfferMessage.englishTitle(OfferMessage.of("BOOKING_OFFER", "Sharma Hair", List.of(HAIRCUT), o)))
                .isEqualTo("New offer at Sharma Hair");
        assertThat(body(o, HAIRCUT)).isEqualTo("Haircut ₹160. Lowest in the 30 days before this offer: ₹180. "
                + "Offer: 29 Dec, 10 AM to 12 PM. See all prices in the app.");
    }

    @Test
    void twoAreNamedAndTheRestCounted() {
        SalonOffer o = offer(DAY.plusDays(4), null, null);
        BookedService colour = line("Hair colour", 160_000, 210_050, true, false);
        String two = "Haircut ₹160. Lowest in the 30 days before this offer: ₹180. Hair colour from ₹1,600. "
                + "Lowest price before this offer: from ₹2,100.50. ";
        assertThat(body(o, HAIRCUT, colour)).isEqualTo(two + "Offer: 29 Dec – 2 Jan. See all prices in the app.");
        assertThat(body(o, HAIRCUT, colour, HAIRCUT)).startsWith(two + "Offer on 1 more service. Offer: 29 Dec");
        assertThat(body(o, HAIRCUT, colour, HAIRCUT, HAIRCUT)).startsWith(two + "Offers on 2 more services. Offer: 29 Dec");
    }

    @Test
    void timesAreWrittenAsPeopleSayThem() {
        assertThat(body(offer(DAY, 615, 24 * 60), HAIRCUT)).contains("29 Dec, 10:15 AM to 12 AM.");
    }

    @Test
    void everyLanguageHasTheLowestPriceLineAndFitsHoweverLongTheNames() {
        SalonOffer o = offer(DAY.plusDays(4), 615, 1_425);
        String name = "శ".repeat(60);
        BookedService wide = line(name, 9_999_900, 10_000_000, true, true);
        Text text = OfferMessage.of("BOOKING_OFFER", "స".repeat(60), List.of(wide, wide, wide, wide), o);
        for (Language l : Language.values()) {
            assertThat(NoticeTexts.title(l, text).orElseThrow()).as(l.code()).hasSizeLessThan(MessageText.MAX_TITLE);
            assertThat(NoticeTexts.body(l, text).orElseThrow()).as(l.code()).hasSizeLessThan(MessageText.MAX_BODY)
                    .contains("₹1,00,000").contains("₹99,999").contains("30").doesNotContain("{").doesNotContain("%");
        }
        assertThat(NoticeTexts.body(Language.HI, OfferMessage.of("BOOKING_OFFER", "S", List.of(HAIRCUT), o)))
                .get().asString().startsWith("Haircut ₹160। इस ऑफ़र से पहले के 30 दिनों में सबसे कम दाम: ₹180।");
        assertThat(NoticeTexts.body(Language.TE, OfferMessage.of("BOOKING_OFFER", "S", List.of(HAIRCUT), o)))
                .get().asString().contains("ఈ ఆఫర్‌కు ముందు 30 రోజుల్లో అతి తక్కువ ధర: ₹180.");
    }
}
