package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Prices and discounts in a salon's own words, in the app's languages. */
class PriceWordsTest {

    @Test
    void aPriceOrACutIsFound() {
        for (String s : new String[] {"50% off on haircut", "Only 99", "only 99!", "₹200 haircut", "Haircut Rs. 200", "rs200",
            "Haircut 200/-", "Half price today", "half off", "20 off", "Flat 20 off", "buy 1 get 1", "Free haircut",
            "A free head massage", "Facial free with haircut", "५० प्रतिशत", "सिर्फ ₹९९", "१५० रुपये", "आज छूट है", "రూ. 200",
            "50 శాతం", "తగ్గింపు", "ரூ.200", "தள்ளுபடி", "ರೂ 200", "ರಿಯಾಯಿತಿ", "२००रु", "सवलत"}) {
            assertThat(PriceWords.in(s)).as(s).isTrue();
        }
    }

    @Test
    void ordinaryWordsAreFine() {
        for (String s : new String[] {null, "", "Free parking", "Open 7 days", "Only 3 chairs, book before", "only 30 minutes",
            "Show off your new look", "We offer bridal make-up", "Same Imran bhai. Come and see!", "Since 1998",
            "Come after 5 pm", "हमारे यहाँ आइए", "మళ్లీ రండి", "24 hours", "Just 5 minutes away", "Off on Tuesday",
            "For him and her", "रुकिए मत", "रूप निखारें", "రూపం మార్చుకోండి", "Your chair is waiting"}) {
            assertThat(PriceWords.in(s)).as(s).isFalse();
        }
    }
}
