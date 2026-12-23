package in.apnidukan.salon.domain;

/** What the owner answers to "Do you have any of these?" (one answer), and what customers are then told. */
public enum RegistrationKind {

    GST(Shown.GST, true),
    UDYAM(Shown.UDYAM, true),
    /** A company or an LLP. */
    COMPANY(Shown.COMPANY, true),
    TRADE_LICENCE(Shown.TRADE_LICENCE, false),
    SHOP_REGISTRATION(Shown.SHOP_REGISTRATION, false),
    NONE(Shown.NONE_GIVEN, false),
    /** Asked again after 30 days. */
    NOT_SURE(Shown.NOT_TOLD, false);

    private final Shown shown;
    private final boolean numbered;

    RegistrationKind(Shown shown, boolean numbered) {
        this.shown = shown;
        this.numbered = numbered;
    }

    public Shown shown() {
        return shown;
    }

    /** Its number is asked for, and customers see it. */
    public boolean numbered() {
        return numbered;
    }

    /**
     * The one line on the salon's page. It names the paper and never says "registered" or "not registered": which papers
     * count isn't settled in law.
     */
    public enum Shown {
        GST, UDYAM, COMPANY, TRADE_LICENCE, SHOP_REGISTRATION,
        /** "none given by the salon" */
        NONE_GIVEN,
        /** "the salon hasn't told us yet": no answer, or "not sure" */
        NOT_TOLD
    }
}
