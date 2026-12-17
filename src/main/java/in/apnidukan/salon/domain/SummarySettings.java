package in.apnidukan.salon.domain;

/**
 * Whether someone of a salon gets the morning summary (about today), the evening one (about tomorrow) and, for the
 * owner of a Pro salon, the Monday one (about last week); each on until they switch it off.
 */
public record SummarySettings(boolean morning, boolean evening, boolean weekly) {

    public static final SummarySettings BOTH = new SummarySettings(true, true, true);

    /** The morning and evening choices; the Monday one on. */
    public SummarySettings(boolean morning, boolean evening) {
        this(morning, evening, true);
    }

    /**
     * A summary: the morning one (about today), the evening one (about tomorrow), or the Monday one (Pro: last week's
     * numbers, SalonDaySummaryJob).
     */
    public enum Kind { MORNING, EVENING, WEEKLY }

    public boolean wants(Kind kind) {
        return switch (kind) {
            case MORNING -> morning;
            case EVENING -> evening;
            case WEEKLY -> weekly;
        };
    }
}
