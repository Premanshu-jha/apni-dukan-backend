package in.apnidukan.salon.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Prices and discounts in a salon's own words, in the app's languages. */
class PriceWordsTest {

    @Test
    void aPriceOrACutIsFound() {
        for (String s : new String[] {"50% off on haircut", "Only 99", "only 99!", "₹200 haircut", "Haircut Rs. 200", "rs200",
            "Haircut 200/-", "Half price today", "half off", "20 off", "Flat 20 off", "buy 1 get 1", "Free haircut",
            "A free head massage", "Facial free with haircut", "सिर्फ ₹९९", "१५० रुपये", "आज छूट है", "రూ. 200",
            "తగ్గింపు", "ரூ.200", "தள்ளுபடி", "ರೂ 200", "ರಿಯಾಯಿತಿ", "२००रु", "सवलत", "20 percent off", "100% off"}) {
            assertThat(PriceWords.in(s)).as(s).isTrue();
        }
    }

    /** Sneha's, and the same in the other languages: a number with "only", or after a service's name. */
    @Test
    void aBareAmountIsFoundBesideAServiceOrOnly() {
        for (String s : new String[] {"Haircut 99", "Haircut at 149 this week", "Flat 200 on facial", "Combo 299", "Save 50 today",
            "Haircut: 1,500", "Beard trim @ 80", "99 only", "Just 99 for you", "Haircuts from 120", "3 free",
            "सिर्फ 99 में हेयरकट", "सिर्फ़ 99 में", "हेयरकट ९९", "हेयर कट 150", "दाढ़ी 50", "केवल 199", "फक्त 99", "१५० मात्र",
            "కేవలం 99", "99 మాత్రమే", "హెయిర్\u200cకట్ 150", "ఫేషియల్ 499", "50 ఆఫ్", "வெறும் 99", "99 மட்டும்", "ஹேர்கட் 120",
            "ಕೇವಲ 99", "99 ಮಾತ್ರ", "ಹೇರ್\u200cಕಟ್ 150", "20% ऑफ", "rupaye 200"}) {
            assertThat(PriceWords.in(s)).as(s).isTrue();
        }
    }

    /** Lakshmi's: how shops say it. */
    @Test
    void lessFreeAndRupeesAsTheyAreSaidAreFound() {
        for (String s : new String[] {"20% कम", "20% कमी", "20% सूट", "२०% कम दाम", "20% తక్కువ", "20% ఆఫర్", "20% குறைவு", "20% ஆப்",
            "20% ஆஃபர்", "20% ಕಡಿಮೆ", "20 % ऑफर", "20 per cent कम", "फ्री हेयरकट", "फ़्री फेशियल", "ఫ్రీ హెయిర్‌కట్", "ஃப்ரீ ஹேர்கட்",
            "ಫ್ರೀ ಹೇರ್‌ಕಟ್", "हेयरकट फ्री", "मसाज फ्री", "ఫేషియల్ ఫ్రీ", "99 రూపాయలకే", "99 రూపాయలకు", "बाल कटाई 99", "केस कापणे 99",
            "आधा दाम", "अर्धी किंमत", "डिस्काऊंट", "मुफ्त हेयरकट", "ఉచిత హెయిర్‌కట్", "இலவச ஹேர்கட்", "ಉಚಿತ ಹೇರ್‌ಕಟ್", "50 ऑफ"}) {
            assertThat(PriceWords.in(s)).as(s).isTrue();
        }
    }

    @Test
    void anAppAnAppleAndWhatIsFreeOfSomethingAreFine() {
        for (String s : new String[] {"2 ஆப்", "10 ஆப்பிள்", "5 ऑफिस पास में", "Chemical free facial", "Ammonia-free hair colour",
            "Tension free massage", "केमिकल फ्री फेशियल", "अमोनिया-फ्री मेहंदी", "మా కెమికల్ ఫ్రీ ఫేషియల్", "मुफ्त पार्किंग", "मुफ़्त वाई-फाई",
            "मोफत पार्किंग", "मोफत सल्ला", "ఉచిత పార్కింగ్", "ఉచిత వైఫై", "இலவச பார்க்கிங்", "இலவசப் பார்க்கிங்", "இலவச வை-ஃபை", "ಉಚಿತ ಪಾರ್ಕಿಂಗ್",
            "ಉಚಿತ ವೈಫೈ", "Only 100 metres from the station", "Just 200 m from the metro", "Hair colour 12 shades", "Haircut 90 seconds",
            "Only 2 km away", "Hair colour in 24 colours", "सिर्फ 100 मीटर दूर", "కేవలం 100 మీటర్లు", "வெறும் 100 மீட்டர்", "ಕೇವಲ 100 ಮೀಟರ್",
            "फक्त 200 मीटर", "100% कमाल", "फ्री पार्किंग"}) {
            assertThat(PriceWords.in(s)).as(s).isFalse();
        }
    }

    @Test
    void aNumberOrAPercentageAloneIsNone() {
        for (String s : new String[] {"100% Ayurvedic products", "100% clean towels, every time", "100 percent herbal", "10 years in Kondapur",
            "100% प्राकृतिक", "१०० प्रतिशत साफ", "100 శాతం సహజం", "100% இயற்கை", "100% ನೈಸರ್ಗಿಕ", "10 साल से आपके साथ", "Since 1998",
            "Our 25 years with you", "Only 100% cotton towels", "Facial 100% herbal"}) {
            assertThat(PriceWords.in(s)).as(s).isFalse();
        }
    }

    @Test
    void ordinaryWordsAreFine() {
        for (String s : new String[] {null, "", "Free parking", "Open 7 days", "Only 3 chairs, book before", "only 30 minutes",
            "Show off your new look", "We offer bridal make-up", "Same Imran bhai. Come and see!", "Haircut in 30 minutes",
            "Come after 5 pm", "हमारे यहाँ आइए", "మళ్లీ రండి", "24 hours", "Just 5 minutes away", "Off on Tuesday",
            "For him and her", "रुकिए मत", "रूप निखारें", "రూపం మార్చుకోండి", "Your chair is waiting", "Haircut 30 minutes",
            "Haircut 10 to 8", "Haircut 10-8", "Haircut 10:30", "Spa 24x7", "Bridal make-up 2027", "Only 12 seats", "Hair spa, 15 days fresh",
            "सिर्फ 10 मिनट", "केवल 20 मिनट में", "కేవలం 15 నిమిషాలు", "ಕೇವಲ 15 ನಿಮಿಷ", "வெறும் 15 நிமிடம்", "फक्त 15 मिनिटे",
            "हेयरकट 20 मिनट में", "Free Wi-Fi", "Only for you", "Only 20 people a day", "मात्र आपके लिए"}) {
            assertThat(PriceWords.in(s)).as(s).isFalse();
        }
    }
}
