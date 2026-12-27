package in.apnidukan.salon.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.notify.LockScreenName;
import in.apnidukan.common.text.TextCleaner;
import in.apnidukan.common.text.TextCleaner.TextField;
import in.apnidukan.salon.domain.PhoneInText;
import in.apnidukan.salon.domain.PriceWords;
import org.springframework.http.HttpStatus;

import java.util.Map;

/**
 * What an owner writes himself on his salon's page, by the rules of his own words on a card (SalonOwnCards.words): no phone number,
 * link or price, nothing hidden; the joiners of Telugu and Hindi typing stay inside a word.
 */
final class PageText {

    /** What must be taken out first; the apps have words for each. */
    enum Problem {
        PHONE, LINK, PRICE
    }

    private PageText() {
    }

    /**
     * As it is kept; null for nothing. 400 PAGE_TEXT_REFUSED (details field, reason), VALIDATION_FAILED for its length.
     *
     * @param prices false: a price in it is refused
     */
    static String clean(String field, int most, boolean prices, String typed) {
        if (typed == null || typed.isBlank()) {
            return null;
        }
        String kept = SalonOwnCards.LOOSE_JOINERS.matcher(typed).replaceAll("");
        String plain = SalonOwnCards.JOINERS.matcher(kept).replaceAll("");
        String tidy = TextCleaner.tidy(plain);
        if (WalkInWhatsApp.SIX_DIGITS.matcher(tidy).find() || PhoneInText.in(tidy)) {
            throw refused(field, Problem.PHONE, "Take out the phone number.");
        }
        if (LockScreenName.hasLink(tidy)) {
            throw refused(field, Problem.LINK, "Take out the link.");
        }
        if (!prices && PriceWords.in(tidy)) {
            throw refused(field, Problem.PRICE, "Take out the price. Customers see your prices on your page.");
        }
        String clean = TextCleaner.clean(new TextField(field, 2, most), plain);
        String joined = kept.equals(plain) ? clean : TextCleaner.tidy(kept);
        if (joined.codePointCount(0, joined.length()) > most) {
            throw SalonCalendar.invalid(field, "must be at most " + most + " characters");
        }
        return joined;
    }

    private static ApiException refused(String field, Problem why, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "PAGE_TEXT_REFUSED", message, Map.of("field", field, "reason", why.name()));
    }
}
