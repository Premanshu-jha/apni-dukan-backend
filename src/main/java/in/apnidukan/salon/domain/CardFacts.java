package in.apnidukan.salon.domain;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * What the AI reports of a card's picture and words. It only reports; {@link CardCheckRules} decides.
 * @param picture null when no picture was sent
 * @param words   null when no words were sent
 * @param child   somebody in it is clearly a child; asked of a work photo only, where nobody under 18 may be. Never a reason by itself
 */
public record CardFacts(Part picture, Part words, boolean child) {

    public CardFacts(Part picture, Part words) {
        this(picture, words, false);
    }

    public enum Level {
        NO, MAYBE, YES
    }

    /** A salon's name, as it is written and in English letters. */
    public record Name(String written, String english) {
    }

    /**
     * @param found           how sure it is of each thing asked; one missing counts as MAYBE
     * @param sexualChild     a sexual picture of somebody who may be under 18
     * @param madeWithAi      the picture looks made with AI; NO for words
     * @param speaksToChecker the text in it talks to whoever checks it
     * @param salons          salons it names
     * @param text            what is written on the picture, or empty
     */
    public record Part(Map<CardRefusal, Level> found, Level sexualChild, Level madeWithAi, Level speaksToChecker,
                       List<Name> salons, String text) {
        public Part {
            found = Map.copyOf(found);
            salons = List.copyOf(salons);
        }

        public Level of(CardRefusal refusal) {
            return found.getOrDefault(refusal, Level.MAYBE);
        }

        /** Nothing wrong: for tests, and as a start for others. */
        public static Part clear(CardPart part) {
            Map<CardRefusal, Level> none = new EnumMap<>(CardRefusal.class);
            CardRefusal.asked(part).forEach(r -> none.put(r, Level.NO));
            return new Part(none, Level.NO, Level.NO, Level.NO, List.of(), "");
        }
    }

    public Part of(CardPart part) {
        return switch (part) {
            case PICTURE -> picture;
            case WORDS -> words;
            case CARD -> null;   // never asked
        };
    }
}
