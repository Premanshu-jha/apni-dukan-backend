package in.apnidukan.salon.domain;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Whether a salon's own words name a price or announce a cut ("50% off", "only 99", "₹200"). Those go in Offers, where the
 * lowest price of the 30 days before stands beside them; a card or a line under a reminder has no place for it, and goes on
 * after the offer ended. In the app's six languages and in digits of any script. What it misses ("half the usual"), the
 * check of own words finds.
 */
public final class PriceWords {

    private static final String NUMBER = "\\p{Nd}[\\p{Nd},.]*";
    private static final String MONEY = "(?:₹|\\brs(?![a-z])\\.?|\\binr\\b|\\brupees?\\b|रु(?:पये|पए|पया|पयों|पयात)?\\.?|रू\\.?|రూ(?:పాయలు|పాయల|పాయి)?\\.?"
            + "|ரூ(?:பாய்)?\\.?|ರೂ(?:ಪಾಯಿ|ಪಾಯಿಗಳು)?\\.?)";
    private static final String SERVICE = "(?:(?:head|hair|face|foot|body) )?(?:hair ?cut|beard|shave|shaving|trim|facial|massage|wash|spa|clean ?up|threading|"
            + "waxing|mehendi|make ?up|styling|hair ?colou?r)";
    private static final Pattern PRICE = Pattern.compile(String.join("|",
            "[%٪％]",
            "\\bper ?cent\\b|प्रतिशत|फ़ीसदी|फीसदी|टक्के|శాతం|சதவீத|சதவிகித|ಶೇಕಡಾ|ಪ್ರತಿಶತ",
            MONEY + "\\s*" + NUMBER, NUMBER + "\\s*" + MONEY, NUMBER + "\\s*/-",
            "\\bdiscounts?\\b|\\bcash ?back\\b|\\bhalf[ -]?(?:price|rate|off)\\b|" + NUMBER + "\\s*off\\b|\\bflat\\b.{0,20}\\boff\\b",
            "\\bonly\\s+" + NUMBER + "(?!\\p{Nd}|\\s*(?:min|hour|day|chair|seat|am\\b|pm\\b))|\\bjust\\s+" + NUMBER + "\\s*$",
            "\\bbuy\\s+(?:\\p{Nd}+|one|two)\\b.{0,20}\\bget\\b",
            "\\bfree\\s+" + SERVICE + "\\b|\\b" + SERVICE + "\\s+free\\b",
            "डिस्काउंट|छूट|आधे दाम|आधी क़ीमत|आधी कीमत|मुफ़्त|मुफ्त|सवलत|अर्ध्या किमत|मोफत",
            "డిస్కౌంట్|తగ్గింపు|సగం ధర|ఉచిత", "டிஸ்கவுண்ட்|தள்ளுபடி|பாதி விலை|இலவச", "ಡಿಸ್ಕೌಂಟ್|ರಿಯಾಯಿತಿ|ಅರ್ಧ ಬೆಲೆ|ಉಚಿತ"));

    private PriceWords() {
    }

    public static boolean in(String words) {
        return words != null && PRICE.matcher(words.toLowerCase(Locale.ROOT).replace("\u200c", "").replace("\u200d", ""))
                .find();
    }
}
