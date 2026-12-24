package in.apnidukan.salon.domain;

/** Why an appointment was cancelled, where the apps have words of their own. */
public enum CancelReasonCode {
    /** It was a no-show, and the salon took that back: the strike is gone. */
    NO_SHOW_UNDONE,
    /** She came late to her missed booking and was added as a walk-in: the strike is gone. */
    CAME_LATE
}
