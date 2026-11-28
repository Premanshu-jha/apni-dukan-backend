package in.apnidukan.salon.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The walk-in customer's number, as typed on the salon's phone. */
class WalkInTextsTest {

    @Test
    void aTypedMobileNumberIsReadInTheUsualShapes() {
        assertThat(WalkInTexts.mobile("98480 12345")).contains("9848012345");
        assertThat(WalkInTexts.mobile("+91 98480-12345")).contains("9848012345");
        assertThat(WalkInTexts.mobile("09848012345")).contains("9848012345");
        assertThat(WalkInTexts.mobile("919848012345")).contains("9848012345");
    }

    @Test
    void anythingElseIsNotAMobile() {
        assertThat(WalkInTexts.mobile(null)).isEmpty();
        assertThat(WalkInTexts.mobile("")).isEmpty();
        assertThat(WalkInTexts.mobile("12345")).isEmpty();
        assertThat(WalkInTexts.mobile("5848012345")).isEmpty();   // landline-like: mobiles start 6-9
        assertThat(WalkInTexts.mobile("98480123456")).isEmpty();
    }
}
