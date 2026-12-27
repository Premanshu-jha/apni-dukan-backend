package in.apnidukan.helpdesk.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What the customer app writes for "Tell me when one opens" (its list.tellText, in its six languages), and what is kept of such a request
 * once she was told: only that sentence. Everything she added to it, before, after or below, may say where she lives.
 */
public final class TellMeWords {

    /** In the place of words that were all her own. */
    public static final String NOTHING = "-";

    /** As in the customer app's src/i18n. One it changes later and that isn't here counts as her own words: erased, never kept. */
    static final List<String> OURS = List.of(
            "Please tell me when a salon opens near me.",
            "मेरे पास कोई सैलून खुले तो कृपया मुझे बताएँ।",
            "నా దగ్గర్లో సెలూన్ వస్తే దయచేసి నాకు చెప్పండి.",
            "ನನ್ನ ಹತ್ತಿರ ಸಲೂನ್ ಬಂದರೆ ದಯವಿಟ್ಟು ನನಗೆ ತಿಳಿಸಿ.",
            "माझ्या जवळ सलून सुरू झाले की कृपया मला सांगा.",
            "என் அருகில் சலூன் வந்தால் எனக்குச் சொல்லுங்கள்.");

    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");

    private TellMeWords() {
    }

    /** The app's sentence, if these words hold it (its full stop may be gone, as the app itself reads it); else {@link #NOTHING}. */
    public static String kept(String words) {
        String text = spaced(words);
        for (String ours : OURS) {
            if (text.contains(ours.substring(0, ours.length() - 1))) {
                return ours;
            }
        }
        return NOTHING;
    }

    /** One of our emails, with only that kept of the words of hers it quotes (TicketEmails: "> " before each line). */
    public static String keptInQuotes(String email) {
        List<String> out = new ArrayList<>();
        StringBuilder quoted = new StringBuilder();
        for (String line : email.split("\n", -1)) {
            if (line.startsWith(">")) {
                quoted.append(line, 1, line.length()).append('\n');
                continue;
            }
            if (!quoted.isEmpty()) {
                out.add("> " + kept(quoted.toString()));
                quoted.setLength(0);
            }
            out.add(line);
        }
        if (!quoted.isEmpty()) {
            out.add("> " + kept(quoted.toString()));
        }
        return String.join("\n", out);
    }

    private static String spaced(String s) {
        return SPACES.matcher(s).replaceAll(" ");
    }
}
