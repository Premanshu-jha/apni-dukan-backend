package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** An owner's own words on his card: no number, no link, one short line, in any language. */
class CardWordsTest {

    @Test
    void ordinaryWordsStayAsTyped() {
        assertThat(SalonOwnCards.words("  New chairs,  same Imran bhai. Come and see! ")).isEqualTo(
                "New chairs, same Imran bhai. Come and see!");
        assertThat(SalonOwnCards.words("Open 10am to 8pm, 7 days")).isEqualTo("Open 10am to 8pm, 7 days");
        assertThat(SalonOwnCards.words("धन्यवाद, फिर आइए")).isEqualTo("धन्यवाद, फिर आइए");
        // Telugu typing puts a joiner inside "haircut"; a loose one goes
        String haircut = "హెయిర్\u200cకట్";
        assertThat(SalonOwnCards.words(haircut + " బాగుంటుంది\u200c ")).isEqualTo(haircut + " బాగుంటుంది");
        assertThat(SalonOwnCards.words("x".repeat(100))).hasSize(100);
    }

    @Test
    void aNumberAndALinkHaveTheirOwnCodes() {
        for (String n : new String[] {"Call 98480 12345", "Call 98765/43210", "Call 98765x43210", "९८४८०१२३४५",
            "98480\u200c12345", "9 8 4 8 0 1"}) {
            assertThat(code(n)).as(n).isEqualTo("CARD_WORDS_PHONE");
        }
        for (String n : new String[] {"See my work: newlookcuts.com", "www.newlook.in", "https://x", "me@new.in",
            "insta @newlook", "new\u200clook.com"}) {
            assertThat(code(n)).as(n).isEqualTo("CARD_WORDS_LINK");
        }
    }

    @Test
    void aPriceHasItsOwnCode() {
        for (String n : new String[] {"Open 10am to 8pm, 20% off", "Haircut only 99", "आज छूट है"}) {
            assertThat(code(n)).as(n).isEqualTo("CARD_WORDS_PRICE");
        }
    }

    @Test
    void anythingElseWrongNamesTheWords() {
        for (String n : new String[] {"x".repeat(101), "One\nTwo", "Look\u202eright", "!!", "a\u0000b"}) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> SalonOwnCards.words(n));
            assertThat(e.getCode()).as(n).isEqualTo("VALIDATION_FAILED");
            assertThat(e.getDetails()).containsKey("words");
        }
        String joined = "హెయిర్\u200cకట్".repeat(11);
        assertThat(joined.codePointCount(0, joined.length())).isBetween(101, 110);
        assertThat(code(joined)).isEqualTo("VALIDATION_FAILED");
    }

    private static String code(String typed) {
        return catchThrowableOfType(ApiException.class, () -> SalonOwnCards.words(typed)).getCode();
    }
}
