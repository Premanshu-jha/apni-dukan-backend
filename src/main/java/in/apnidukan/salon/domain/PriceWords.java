package in.apnidukan.salon.domain;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Whether a salon's own words name a price or announce a cut ("50% off", "only 99", "₹200", "Haircut 99"). Those go in
 * Offers, where the lowest price of the 30 days before stands beside them; a card or a line under a reminder has no place for
 * it, and goes on after the offer ended.
 *
 * <p>A number or a percentage alone is none ("100% Ayurvedic", "10 years"). One with rupees, only, just, off, discount or
 * free is, and so is a service's name followed by a bare number: one that isn't a time, a date or a count of something. In
 * the app's six languages and in digits of any script. What it can't tell, the check of own words does; the line under
 * reminders has only this.
 */
public final class PriceWords {

    private static final String NUMBER = "\\p{Nd}[\\p{Nd},.]*";
    /** What a number that is no price counts. */
    private static final String COUNTED = "%|٪|％|per ?cent|met(?:er|re)|m\\b|kms?\\b|kilomet|sec|shade|colou?r|min|hour|hr|day|week|month|year|yr|chair|seat|barber|stylist|people|person|"
            + "customer|slot|table|step|type|style|kind|am\\b|pm\\b|a\\.m|p\\.m|o'?clock|times?\\b|st\\b|nd\\b|rd\\b|th\\b|"
            + "मीटर|किमी|किलोमीटर|सेकंड|शेड|रंग|మీటర|కిలోమీటర|సెకన|షేడ|రంగు|மீட்டர்|கிலோமீட்டர்|நொடி|ஷேட்|நிற|ಮೀಟರ್|ಕಿಲೋಮೀಟರ್|ಸೆಕೆಂಡ|ಶೇಡ್|ಬಣ್ಣ|प्रतिशत|फीसदी|टक्के|मिनट|मिनिट|घंट|तास|दिन|दिवस|साल|वर्ष|हफ्|महीन|आठवड|महिन|कुर्सी|खुर्च|लोग|लोक|जन|बजे|वाज|तरह|"
            + "శాతం|నిమిష|గంట|రోజు|సంవత్సర|ఏళ్|వారం|నెల|కుర్చీ|మంది|రకాల|"
            + "சதவீத|சதவிகித|நிமிட|மணி|நாள்|நாட்|ஆண்டு|வருட|வார|மாத|நாற்காலி|பேர்|வகை|"
            + "ಶೇಕಡಾ|ಪ್ರತಿಶತ|ನಿಮಿಷ|ಗಂಟೆ|ದಿನ|ವರ್ಷ|ವಾರ|ತಿಂಗಳ|ಕುರ್ಚಿ|ಜನ|ಬಗೆ";
    /** Two to five digits that stand for an amount: not a time (10:30, 10-8, 24x7), a year of these days, or a count. */
    private static final String BARE = "(?<![\\p{Nd}:./-])(?!20[2-4]\\p{Nd}(?!\\p{Nd}))\\p{Nd}{1,2}(?:,?\\p{Nd}){1,3}(?![\\p{Nd}])"
            + "(?!\\s*(?:[:x/–-]\\s*\\p{Nd}|to\\s+\\p{Nd}|\\+?\\s*(?:" + COUNTED + ")))";
    private static final String MONEY = "(?:₹|\\brs(?![a-z])\\.?|\\binr\\b|\\brupees?\\b|\\brupa(?:y|iy)[ae]+\\b|"
            + "रु(?:पये|पए|पया|पयों|पयात)?(?![\\p{L}\\p{M}])\\.?|रू(?![\\p{L}\\p{M}])\\.?|రూ(?:పాయలకే|పాయలకు|పాయలు|పాయల|పాయి)?(?![\\p{L}\\p{M}])\\.?|"
            + "ரூ(?:பாய்)?(?![\\p{L}\\p{M}])\\.?|ರೂ(?:ಪಾಯಿ|ಪಾಯಿಗಳು)?(?![\\p{L}\\p{M}])\\.?)";
    private static final String ONLY = "(?:\\bonly\\b|\\bjust\\b|\\bsirf\\b|सिर्फ|केवल|मात्र|फक्त|केवळ|మాత్రమే|కేవలం|மட்டும்|மட்டுமே|வெறும்|"
            + "ಮಾತ್ರ|ಕೇವಲ)";
    private static final String OFF = "(?:off\\b|(?:ऑफ|ఆఫ్|ஆஃப்|ಆಫ್)(?![\\p{L}\\p{M}]))";
    private static final String SERVICE = "(?:(?:head|hair|face|foot|body) )?(?:hair ?cut|beard|shave|shaving|trim|facial|massage|wash|spa|clean ?up|"
            + "threading|waxing|mehendi|mehndi|make ?up|styling|hair ?colou?r|manicure|pedicure|bleach|keratin|combo|package)s?";
    private static final String SERVICE_HERE = "(?:हेयर ?कट|कटिंग|कटाई|केस ?कापणे|दाढी|दाढ़ी|शेव|शेविंग|शेव्हिंग|फेशियल|मसाज|मालिश|मेहंदी|मेहँदी|मेंदी|वैक्सिंग|वॅक्सिंग|"
            + "थ्रेडिंग|स्पा|मेकअप|कॉम्बो|హెయిర్ ?కట్|కటింగ్|గడ్డం|షేవింగ్|ఫేషియల్|మసాజ్|మెహందీ|మెహెందీ|వాక్సింగ్|థ్రెడింగ్|స్పా|మేకప్|కాంబో|"
            + "ஹேர் ?கட்|கட்டிங்|முடி ?வெட்டு|தாடி|ஷேவிங்|ஃபேஷியல்|பேஷியல்|மசாஜ்|மெஹந்தி|மருதாணி|வேக்சிங்|வாக்சிங்|த்ரெட்டிங்|ஸ்பா|மேக்கப்|காம்போ|"
            + "ಹೇರ್ ?ಕಟ್|ಕಟಿಂಗ್|ಗಡ್ಡ|ಶೇವಿಂಗ್|ಫೇಶಿಯಲ್|ಫೇಷಿಯಲ್|ಮಸಾಜ್|ಮೆಹಂದಿ|ವ್ಯಾಕ್ಸಿಂಗ್|ಥ್ರೆಡಿಂಗ್|ಸ್ಪಾ|ಮೇಕಪ್|ಕಾಂಬೊ)[\\p{L}\\p{M}]*";
    /** Less, beside a percentage; ஆப் only there, as it is "app" too. */
    private static final String LESS = "(?:(?:कम|कमी|सूट|छुट|குறைவு|ஆப்)(?![\\p{L}\\p{M}])|ऑफर|తక్కువ|ఆఫర్|ஆஃபர்|ಕಡಿಮೆ|ಆಫರ್)";
    /** Free of something: not an offer. */
    private static final String WITHOUT = "(?:chemical|ammonia|tension|stress|paraben|sulphate|sulfate|alcohol|cruelty|pain)";
    private static final String WITHOUT_HERE = "(?:केमिकल|अमोनिया|टेंशन|కెమికల్|అమ్మోనియా|టెన్షన్|கெமிக்கல்|அம்மோனியா|டென்ஷன்|ಕೆಮಿಕಲ್|"
            + "ಅಮೋನಿಯಾ|ಟೆನ್ಷನ್)";
    private static final String FREE_HERE = "(?:फ्री|ఫ్రీ|ஃப்ரீ|ஃபிரீ|ಫ್ರೀ)";
    private static final Pattern PRICE = Pattern.compile(plain(String.join("|",
            MONEY + "\\s*" + NUMBER, NUMBER + "\\s*" + MONEY, NUMBER + "\\s*/-", NUMBER + "\\s*(?:%|per ?cent)\\s*" + LESS,
            "(?<!" + WITHOUT_HERE + "[ -])" + FREE_HERE + "\\s*" + SERVICE_HERE + "|" + SERVICE_HERE + "\\s*" + FREE_HERE,
            "\\bdiscounts?\\b|\\bcash ?back\\b|\\bhalf[ -]?(?:price|rate|off)\\b|\\bflat\\b.{0,20}\\boff\\b",
            NUMBER + "\\s*(?:%|per ?cent)?\\s*(?:flat )?" + OFF, "\\b(?:flat|save|saving)\\s+(?:up ?to )?" + BARE,
            ONLY + "\\s+(?:at |for )?" + BARE, BARE + "\\s*" + ONLY + "(?!\\s*\\p{Nd})",
            "(?:\\b" + SERVICE + "|" + SERVICE_HERE + ")\\s*(?:at|for|from|@|=|:|-|–)?\\s*" + BARE,
            "\\bbuy\\s+(?:\\p{Nd}+|one|two)\\b.{0,20}\\bget\\b",
            "(?<!" + WITHOUT + "[ -])\\bfree\\s+" + SERVICE + "\\b|\\b" + SERVICE + "\\s+free\\b|" + NUMBER + "\\s*free\\b|\\bfree\\s+" + BARE,
            "डिस्काउंट|डिस्काऊंट|छूट|आधे दाम|आधा दाम|आधी कीमत|सवलत|अर्ध्या किमत|अर्धी किंमत",
            "(?:मुफ्त|मोफत)(?!\\s*(?:पार्किंग|वाई|सलाह|सल्ला))",
            "డిస్కౌంట్|తగ్గింపు|సగం ధర|ఉచిత(?!\\s*(?:పార్కింగ్|వై[ -]?ఫై|సలహా))",
            "டிஸ்கவுண்ட்|தள்ளுபடி|பாதி விலை|இலவச(?!(?:ப்)?\\s*(?:பார்க்கிங்|வை[ -]?ஃபை|ஆலோசனை))",
            "ಡಿಸ್ಕೌಂಟ್|ರಿಯಾಯಿತಿ|ಅರ್ಧ ಬೆಲೆ|ಉಚಿತ(?!\\s*(?:ಪಾರ್ಕಿಂಗ್|ವೈ[ -]?ಫೈ|ಸಲಹೆ))")));

    private PriceWords() {
    }

    public static boolean in(String words) {
        return words != null && PRICE.matcher(plain(words.toLowerCase(Locale.ROOT))).find();
    }

    /** Letters that can be typed in two ways, one way: signs of their own, no dot below (फ़), no joiners. */
    private static String plain(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("[\\u093C\\u200C\\u200D]", "");
    }
}
