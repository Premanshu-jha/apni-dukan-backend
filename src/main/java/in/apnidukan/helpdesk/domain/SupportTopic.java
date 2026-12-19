package in.apnidukan.helpdesk.domain;

/** The quick choices of the support chat: "My booking", "Problem with a salon", "Something else". */
public enum SupportTopic {
    BOOKING("My booking"),
    SALON_PROBLEM("Problem with a salon"),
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
