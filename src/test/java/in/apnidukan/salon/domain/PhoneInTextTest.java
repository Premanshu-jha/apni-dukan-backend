package in.apnidukan.salon.domain;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PhoneInTextTest {

    @ParameterizedTest
    @ValueSource(strings = {"Flat 3, call 98480 12345", "Shop 4, 9848012345", "+91 98480-12345, Main Road", "Ph: 984-801-2345",
            "12 98480 12345", "Landline 040-23456789", "040 2345 6789", "0 98480 12345", "फ़ोन ९८४८० १२३४५", "91.9848012345"})
    void aPhoneNumber(String address) {
        assertThat(PhoneInText.in(address)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Shop 4, Main Road", "8-2-293/82/A/1131, Road No. 36", "1-98-9-3-20 500081", "Plot 12-13-485 500017",
            "Flat 101, Block 2, Survey 64", "H.No. 16-11-741/D/1, Dilsukhnagar 500060", "Near pillar 1234, NH 44", ""})
    void noPhoneNumber(String address) {
        assertThat(PhoneInText.in(address)).isFalse();
    }
}
