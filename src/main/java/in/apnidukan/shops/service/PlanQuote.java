package in.apnidukan.shops.service;

import in.apnidukan.shops.domain.Plan;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * An upgrade's pro-rated difference (Premanshu's rule): {@code (new price − old price) × days left ÷ days in this
 * paid month}, rounded down to the rupee. Days left count today (India time) and stop the day before the next payment;
 * the paid month's days are its own length (28 to 31: the next payment's day a month back, to it; this can differ by a
 * day from Razorpay's own cycle start after a 29th–31st, which moves the amount by at most 1/28 of the difference, and
 * never above what is shown, since the quote is fixed). Example: paid 29 Nov,
 * next 29 Dec (30 days), today 16 Dec: 13 days left, Grow → Pro = 1000 × 13 ÷ 30 = 433.33, so ₹433.
 *
 * @param amountRupees what is paid now (0 for a downgrade or a change to the same price)
 * @param diffRupees   the monthly price difference (0 or less: nothing to pay now)
 * @param daysLeft     days left in the paid month, today included
 * @param cycleDays    the paid month's own length
 * @param exact        the exact amount before rounding down, to two places ("433.33"), for the app's sum line
 */
public record PlanQuote(int amountRupees, int diffRupees, int daysLeft, int cycleDays, String exact) {

    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");

    /** The quote at {@code now} for moving from {@code paid} (this month's plan) to {@code to}, next paying at nextPay. */
    public static PlanQuote of(Plan paid, Plan to, Instant nextPay, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, INDIA);
        LocalDate next = LocalDate.ofInstant(nextPay, INDIA);
        int cycle = (int) ChronoUnit.DAYS.between(next.minusMonths(1), next);
        int left = (int) Math.max(0, Math.min(cycle, ChronoUnit.DAYS.between(today, next)));
        int diff = to.priceRupees() - paid.priceRupees();
        if (diff <= 0 || left == 0) {
            return new PlanQuote(0, diff, left, cycle, "0.00");
        }
        long numerator = (long) diff * left;
        int amount = (int) (numerator / cycle);   // whole rupees, rounded down
        return new PlanQuote(amount, diff, left, cycle, exact(diff, left, cycle));
    }

    /** {@code diff × days ÷ cycle} to two places ("433.33"), before rounding down. */
    public static String exact(int diff, int days, int cycle) {
        if (diff <= 0 || days <= 0 || cycle <= 0) {
            return "0.00";
        }
        return BigDecimal.valueOf((long) diff * days).divide(BigDecimal.valueOf(cycle), 2, RoundingMode.HALF_UP)
                .toPlainString();
    }

    /** In paise, as Razorpay takes it. */
    public long amountPaise() {
        return amountRupees * 100L;
    }
}
