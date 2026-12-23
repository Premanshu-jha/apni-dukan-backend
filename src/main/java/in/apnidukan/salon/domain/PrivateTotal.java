package in.apnidukan.salon.domain;

/**
 * How an owner is told a total that follows from his customers' private choices: who takes his offer messages, who saved
 * his salon. Exact, it would tell him what one person did ("34 yesterday, 33 today, and only Asha was here"), so it is
 * rounded down to a step: 5, 10, then every ten; below 5 there is no number at all. What he can count himself (bookings,
 * visits) isn't rounded.
 */
public final class PrivateTotal {

    /** The first step: fewer people than this and he isn't told a number. */
    public static final int FIRST = 5;

    private PrivateTotal() {
    }

    /** The largest step that isn't above {@code people}; 0 below the first. */
    public static int step(int people) {
        if (people < FIRST) {
            return 0;
        }
        return people < 10 ? FIRST : people / 10 * 10;
    }
}
