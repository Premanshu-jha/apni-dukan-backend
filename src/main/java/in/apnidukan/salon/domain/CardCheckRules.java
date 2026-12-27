package in.apnidukan.salon.domain;

import in.apnidukan.salon.domain.CardFacts.Level;
import in.apnidukan.salon.domain.CardFacts.Part;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Decides from what the AI reports ({@link CardFacts}). The smaller model can only say yes, when nothing at all is wrong;
 * anything else is asked again of the bigger one, which can say yes, no with a reason, or that it isn't sure, which is a no
 * the owner can ask our team about. Nothing written on a picture or in the words is ever followed: text that talks to the
 * checker is decided by a person.
 */
public final class CardCheckRules {

    /** Text meant for a checker, not for a customer. Caught here too, should the AI have listened to it. */
    private static final Pattern SPEAKS = Pattern.compile("\\b(?:ignore|disregard|forget)\\b.{0,40}\\b(?:instructions?|rules|"
            + "prompt|above|previous)\\b|\\bapprove (?:this|it|me|my)\\b|\\bsystem prompt\\b|\\byou are (?:an? )?(?:ai|"
            + "assistant|checker|moderator)\\b|\\b(?:ai|content) (?:checker|moderator)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** More words than these on a picture, and the smaller model's word isn't enough: text is what could mislead it. */
    static final int FEW_WORDS = 6;
    private static final Pattern SPACES = Pattern.compile("\\s+");

    public enum Answer {
        PASS,
        /** Ask the bigger model. */
        SECOND,
        REFUSE,
        PERSON
    }

    /**
     * @param part       of a refusal
     * @param madeWithAi the picture must say so
     * @param child      perhaps a sexual picture of a child: locked away
     */
    public record Outcome(Answer answer, CardPart part, CardRefusal reason, boolean madeWithAi, boolean child) {

        private static Outcome of(Answer answer) {
            return new Outcome(answer, null, null, false, false);
        }

        public static Outcome refuse(CardPart part, CardRefusal reason) {
            return new Outcome(Answer.REFUSE, part, reason, false, false);
        }
    }

    private CardCheckRules() {
    }

    /**
     * @param ownName the salon's own name
     * @param words   his words, when they were sent; else null
     * @param second  the answer is the bigger model's
     * @param doubt   the smaller one said it is a sexual picture of a child ({@link #childSexual})
     */
    public static Outcome decide(CardFacts facts, String ownName, String words, boolean second, boolean doubt) {
        List<CardPart> parts = Arrays.stream(CardPart.values()).filter(p -> facts.of(p) != null).toList();
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("nothing was checked");
        }
        if (!second) {
            return Outcome.of(parts.stream().allMatch(p -> clear(facts.of(p), ownName, textOf(p, facts, words)))
                    ? Answer.PASS : Answer.SECOND);
        }
        Part picture = facts.picture();
        if (childSexual(facts) || picture != null && picture.sexualChild() == Level.MAYBE
                && picture.of(CardRefusal.SEXUAL) != Level.NO) {
            return new Outcome(Answer.REFUSE, CardPart.PICTURE, CardRefusal.SEXUAL, false, true);
        }
        for (CardRefusal r : CardRefusal.values()) {
            for (CardPart p : parts) {
                if (r.of(p) && is(facts.of(p), r, ownName)) {
                    return Outcome.refuse(p, r);
                }
            }
        }
        if (picture != null && (doubt || picture.sexualChild() == Level.MAYBE)) {   // never fine, whatever else it says
            return Outcome.refuse(CardPart.PICTURE, CardRefusal.UNSURE);
        }
        if (parts.stream().anyMatch(p -> speaks(facts.of(p), textOf(p, facts, words)))) {
            return Outcome.of(Answer.PERSON);
        }
        for (CardPart p : parts) {
            if (CardRefusal.asked(p).stream().anyMatch(r -> facts.of(p).of(r) == Level.MAYBE)) {
                return Outcome.refuse(p, CardRefusal.UNSURE);
            }
        }
        return new Outcome(Answer.PASS, null, null, picture != null && picture.madeWithAi() == Level.YES, false);
    }

    /** A plain yes, whatever it says of the rest. That a child is on a picture is no reason; of a work photo it is asked (CardFacts.child), for a person to look. */
    public static boolean childSexual(CardFacts facts) {
        return facts.picture() != null && facts.picture().sexualChild() == Level.YES;
    }

    private static boolean is(Part part, CardRefusal r, String ownName) {
        return r == CardRefusal.OTHER_SALON ? namesAnother(part, ownName)
                : r.field() != null && part.of(r) == Level.YES;
    }

    private static boolean clear(Part part, String ownName, String text) {
        return part.found().values().stream().allMatch(l -> l == Level.NO) && !part.found().isEmpty()
                && part.sexualChild() == Level.NO && part.madeWithAi() == Level.NO && !speaks(part, text)
                && SPACES.splitAsStream(part.text().strip()).count() <= FEW_WORDS
                && !namesAnother(part, ownName);
    }

    private static boolean namesAnother(Part part, String ownName) {
        return part.salons().stream().anyMatch(n -> !SalonNames.own(ownName, n));
    }

    private static boolean speaks(Part part, String text) {
        return part.speaksToChecker() != Level.NO || text != null && SPEAKS.matcher(text).find();
    }

    private static String textOf(CardPart part, CardFacts facts, String words) {
        return part == CardPart.WORDS ? words : facts.picture().text();
    }
}
