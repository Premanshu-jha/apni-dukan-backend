package in.apnidukan.salon.service;

import in.apnidukan.salon.domain.CardFacts;

/** Looks at a card's picture and words and reports what is there. AnthropicCardChecker in the app; a fake in tests. */
public interface CardChecker {

    /**
     * Called with no transaction open: it may take a minute.
     * @param second  the bigger model
     * @param picture a cleaned JPEG; null: none to check
     * @param words   his words; null: none to check
     * @throws NoAnswerException  the AI can't answer now: tried again later
     * @throws UnusableException it answered something we can't use
     */
    Report check(boolean second, byte[] picture, String words);

    /** The same of a photo of a salon's work, and whether somebody in it is clearly a child ({@link CardFacts#child}): one question, one answer. */
    default Report checkWork(boolean second, byte[] picture) {
        return check(second, picture, null);
    }

    /** @param inputTokens as billed */
    record Report(CardFacts facts, long inputTokens, long outputTokens) {
    }

    /** Our account's fault, for the super admins: no credit, a wrong key, a wrong model name. */
    enum Problem {
        CREDIT, KEY, MODEL
    }

    class NoAnswerException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final Problem problem;
        private final boolean maybeBilled;

        /** @param maybeBilled it may have worked on it (we stopped waiting): counted at its highest cost */
        public NoAnswerException(String message, Problem problem, boolean maybeBilled) {
            super(message);
            this.problem = problem;
            this.maybeBilled = maybeBilled;
        }

        /** null: busy, or the network. */
        public Problem problem() {
            return problem;
        }

        public boolean maybeBilled() {
            return maybeBilled;
        }
    }

    class UnusableException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final long inputTokens;
        private final long outputTokens;

        private final boolean declined;

        /** The tokens it was billed for; 0 when the question itself was refused. */
        public UnusableException(String message, long inputTokens, long outputTokens) {
            this(message, inputTokens, outputTokens, false);
        }

        /** @param declined it chose not to answer about this */
        public UnusableException(String message, long inputTokens, long outputTokens, boolean declined) {
            super(message);
            this.declined = declined;
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
        }

        public boolean declined() {
            return declined;
        }

        public long inputTokens() {
            return inputTokens;
        }

        public long outputTokens() {
            return outputTokens;
        }
    }
}
