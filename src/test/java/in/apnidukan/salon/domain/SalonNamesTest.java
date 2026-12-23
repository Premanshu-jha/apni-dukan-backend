package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Is a name read on a picture this salon's own? */
class SalonNamesTest {

    @Test
    void theSalonsOwnNameHoweverItIsPainted() {
        for (String own : new String[] {"New Look Hair Studio", "NEW LOOK", "Newlook Salon", "New Luk unisex saloon"}) {
            assertThat(SalonNames.own("New Look Hair Studio", own)).as(own).isTrue();
        }
        assertThat(SalonNames.own("Green Trends", "Green Trends Kondapur")).isTrue();
        assertThat(SalonNames.own("Kavya Beauty Parlour", "Kavya's")).isTrue();
        assertThat(SalonNames.own("Sri Lakshmi Ladies Beauty Parlour", "Shri Laxmi")).as("another spelling").isTrue();
    }

    @Test
    void anotherSalonsNameIsNotHis() {
        for (String other : new String[] {"Green Trends", "New Style Hair Studio", "Naturals", "Outlook"}) {
            assertThat(SalonNames.own("New Look Hair Studio", other)).as(other).isFalse();
        }
        assertThat(SalonNames.own("Hair Studio", "Naturals")).as("a name of common words only").isFalse();
        assertThat(SalonNames.own("Hair Studio", "HAIR STUDIO")).isTrue();
    }

    @Test
    void aNameThatNamesNobodyIsFine() {
        assertThat(SalonNames.own("New Look", "Beauty Parlour")).isTrue();
        assertThat(SalonNames.own("New Look", "Gents Hair Cutting Salon")).isTrue();
    }

    @Test
    void aSignInAnotherScriptIsReadInEnglishLettersOrAsItIs() {
        assertThat(SalonNames.own("New Look", new CardFacts.Name("న్యూ లుక్", "New Look"))).isTrue();
        assertThat(SalonNames.own("న్యూ లుక్", new CardFacts.Name("న్యూ లుక్", "Nyu Luk"))).isTrue();
        assertThat(SalonNames.own("New Look", new CardFacts.Name("గ్రీన్ ట్రెండ్స్", "Green Trends"))).isFalse();
        assertThat(SalonNames.own("New Look", new CardFacts.Name("", ""))).as("nothing readable").isFalse();
    }
}
