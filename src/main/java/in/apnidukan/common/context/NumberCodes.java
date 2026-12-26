package in.apnidukan.common.context;

import java.util.UUID;

/** Codes by SMS that show a number a signed-in person gives us reaches them. Implemented by the auth module. */
public interface NumberCodes {

    /** The 10 digits we keep of a mobile number however it is typed. 400 INVALID_PHONE. */
    String mobile(String typed);

    /**
     * Sends a 6-digit code to this number; an earlier one for it stops working. 429 TOO_MANY_CODES with Retry-After, also past a few
     * numbers a day for one person: nobody can use us to write to strangers. Call it with no transaction open.
     */
    void send(UUID userId, String mobile, String ip);

    /** Uses the code up. 400 WRONG_CODE, CODE_EXPIRED; 429 TOO_MANY_ATTEMPTS. Call it with no transaction open. */
    void verify(UUID userId, String mobile, String code, String ip);
}
