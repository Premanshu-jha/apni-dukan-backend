package in.apnidukan.helpdesk.domain;

/**
 * The quick choices of the support chat. Customer app: "My booking", "Problem with a salon", "Something else"; partner app:
 * "A booking", "My salon or plan", "Something else".
 */
public enum SupportTopic {
    BOOKING("My booking"),
    /** From the customer app only. */
    SALON_PROBLEM("Problem with a salon"),
    /** From the partner app only. */
    MY_SALON("My salon or plan"),
    OTHER("Something else");

    private final String label;

    SupportTopic(String label) {
        this.label = label;
    }

    /** In English, for the team (a message without words is titled by it). */
    public String label() {
        return label;
    }
}
