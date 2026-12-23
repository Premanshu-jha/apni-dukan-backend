package in.apnidukan.salon.domain;

/** What a person did with a card in one of their messages; each implies those before it. */
public enum CardDid {
    /** Its picture was on their screen. */
    SHOWN,
    /** Full screen. */
    OPENED,
    /** The salon's video or page. */
    LINK,
    CALL
}
