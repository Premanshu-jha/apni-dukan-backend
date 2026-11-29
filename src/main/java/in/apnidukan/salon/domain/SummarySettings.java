package in.apnidukan.salon.domain;

/**
 * Whether someone of a salon gets the morning summary (about today) and the evening one (about tomorrow); both on
 * until they switch one off.
 */
public record SummarySettings(boolean morning, boolean evening) {

    public static final SummarySettings BOTH = new SummarySettings(true, true);

    /** A summary: the morning one (about today) or the evening one (about tomorrow). */
    public enum Kind { MORNING, EVENING }

    public boolean wants(Kind kind) {
        return kind == Kind.MORNING ? morning : evening;
    }
}
