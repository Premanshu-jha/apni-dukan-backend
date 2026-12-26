package in.apnidukan.salon.domain;

import java.time.Duration;

/**
 * What a customer says of a work photo. Stored by name (salon_work_photo_reports.reason, salon_work_photos.hidden_for): never rename
 * one, only add. In this order our team looks at them.
 */
public enum PhotoReport {
    /**
     * Hidden at once: the law gives us two hours. Only on a photo we already found fine for this, and from somebody who was wrong before or
     * never booked there, our team looks first, and it is hidden when those two hours end undecided (WorkPhotoReports).
     */
    NUDITY_OR_FAKE(true, Duration.ofHours(2)),
    /** Somebody in it is under 18. */
    UNDER_18(true, Duration.ofDays(1)),
    /** "This is me." */
    ME(true, Duration.ofDays(1)),
    /** "This isn't the salon's work." */
    NOT_THEIRS(false, Duration.ofDays(7)),
    OTHER(false, Duration.ofDays(7));

    private final boolean hides;
    private final Duration within;

    PhotoReport(boolean hides, Duration within) {
        this.hides = hides;
        this.within = within;
    }

    /** Hides the photo by itself, unless a guard of WorkPhotoReports says that our team looks first. */
    public boolean hides() {
        return hides;
    }

    /** The owner taking the photo away doesn't settle it: our team must see it, and may have to lock it away. */
    public boolean staysUntilDecided() {
        return this == NUDITY_OR_FAKE || this == UNDER_18;
    }

    /** How long our team has. */
    public Duration within() {
        return within;
    }
}
