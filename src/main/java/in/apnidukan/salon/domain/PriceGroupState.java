package in.apnidukan.salon.domain;

import in.apnidukan.common.context.PriceGroup;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * A live salon's price group over time (salon_price_groups). For 7 days it follows the prices at once, so that typing mistakes
 * are put right; after that it moves only once the new prices have given another group for 30 days, so that nobody jumps between
 * tabs. A salon without a group gets one as soon as it has the services for it: there is nothing to jump from.
 *
 * @param group        null: none
 * @param followsUntil the end of its 7 days; {@link #NOT_LIVE} before the salon was ever live
 * @param next         where it is going, while {@code nextSince} isn't null; may be null itself: to none
 * @param nextSince    since when the prices say so; null: it isn't moving
 * @param held         our team set it though the prices say {@code heldAgainst}: it stays while they say that
 * @param levelCard    the owner chose a level once and wasn't told yet that levels are gone
 * @param checkedAt    when it was last held against the prices, or changed
 */
public record PriceGroupState(PriceGroup group, Instant followsUntil, PriceGroup next, Instant nextSince, boolean held,
                              PriceGroup heldAgainst, boolean levelCard, Instant checkedAt) {

    public static final Duration FOLLOWS = Duration.ofDays(7);
    public static final Duration STANDS = Duration.ofDays(30);
    /** Our team corrected it before the salon was approved: its 7 days start with the approval. */
    public static final Instant NOT_LIVE = Instant.parse("9999-01-01T00:00:00Z");

    /** What a step did to the group; NONE: nothing (perhaps to where it is going). */
    public enum Change { NONE, FIRST, FOLLOWED, MOVED }

    public record Step(PriceGroupState state, Change change) {
    }

    /** A salon's first group, when it goes live (or with this version, for one that was): 7 days to put prices right. */
    public static Step first(PriceGroup says, boolean choseALevel, Instant now) {
        return new Step(new PriceGroupState(says, now.plus(FOLLOWS), null, null, false, null, choseALevel, now), Change.FIRST);
    }

    public boolean moving() {
        return nextSince != null;
    }

    /** The prices give this group: is that where the salon is? */
    public boolean agrees(PriceGroup says) {
        return held ? Objects.equals(says, heldAgainst) || Objects.equals(says, group) : Objects.equals(says, group);
    }

    /** When it moves, if the prices stay; null: it isn't moving. */
    public Instant movesAt() {
        return nextSince == null ? null : nextSince.plus(STANDS);
    }

    /**
     * What it is now that the prices give {@code says}.
     *
     * @param stood since when they do, by their history; null when that was just changed, or the history doesn't say
     */
    public Step with(PriceGroup says, Instant stood, Instant now) {
        if (NOT_LIVE.equals(followsUntil)) {
            boolean keeps = agrees(says);
            return new Step(new PriceGroupState(keeps ? group : says, now.plus(FOLLOWS), null, null, keeps && held,
                    keeps ? heldAgainst : null, levelCard, now), Change.FIRST);
        }
        if (agrees(says)) {
            return new Step(settled(group, held, heldAgainst, now), Change.NONE);
        }
        if (now.isBefore(followsUntil)) {
            return new Step(settled(says, false, null, now), Change.FOLLOWED);
        }
        if (group == null && !held) {
            return new Step(settled(says, false, null, now), Change.FOLLOWED);
        }
        Instant since;
        if (moving() && Objects.equals(next, says)) {
            // Going there already; the history knows of a break in between that nobody told us of
            since = stood != null && stood.isAfter(nextSince) ? stood : nextSince;
        } else {
            // New: a price changed just now, or since the last look (a server of an older version saved it). An older date would
            // mean that not a price but the salon's kind or our ranges changed: then the 30 days start now
            since = stood != null && !stood.isBefore(checkedAt) ? stood : now;
        }
        if (!since.plus(STANDS).isAfter(now)) {
            return new Step(settled(says, false, null, now), Change.MOVED);
        }
        return new Step(new PriceGroupState(group, followsUntil, says, since, held, heldAgainst, levelCard, now), Change.NONE);
    }

    /** Our team sets the group itself; it stays while the prices give what they give now. */
    public PriceGroupState corrected(PriceGroup to, PriceGroup says, Instant now) {
        boolean against = !Objects.equals(to, says);
        return settled(to, against, against ? says : null, now);
    }

    public PriceGroupState levelCardSeen() {
        return new PriceGroupState(group, followsUntil, next, nextSince, held, heldAgainst, false, checkedAt);
    }

    /** The same but for when it was looked at. */
    public boolean sameAs(PriceGroupState o) {
        return new PriceGroupState(group, followsUntil, next, nextSince, held, heldAgainst, levelCard, o.checkedAt).equals(o);
    }

    private PriceGroupState settled(PriceGroup to, boolean stays, PriceGroup against, Instant now) {
        return new PriceGroupState(to, followsUntil, null, null, stays, against, levelCard, now);
    }
}
