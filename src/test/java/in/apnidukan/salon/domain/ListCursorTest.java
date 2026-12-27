package in.apnidukan.salon.domain;

import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.ShopDirectory.Cursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ListCursorTest {

    private static final UUID ID = UUID.fromString("0f0e0d0c-0b0a-0908-0706-050403020100");

    @Test
    void comesBackAsItWasToTheLastBit() {
        for (double metres : new double[] {0, 0.1 + 0.2, 1999.9999999999998, 15_234.567890123456}) {
            for (MatchedBy by : new MatchedBy[] {null, MatchedBy.NAME, MatchedBy.SERVICE}) {
                ListCursor c = new ListCursor(by == null, by == null ? null : PriceGroup.HIGHER, by, new Cursor(metres, ID));
                assertThat(ListCursor.parse(c.text())).contains(c);
                assertThat(c.text()).matches("[A-Za-z0-9.-]+");   // nothing to encode in an address
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"x", "1C0-", "2C0-0.0f0e0d0c-0b0a-0908-0706-050403020100", "1C9-0.0f0e0d0c-0b0a-0908-0706-050403020100",
            "1C0-7ff8000000000000.0f0e0d0c-0b0a-0908-0706-050403020100", "1C0-bff0000000000000.0f0e0d0c-0b0a-0908-0706-050403020100",
            "1C0-7ff0000000000000.0f0e0d0c-0b0a-0908-0706-050403020100", "1C0-0.not-an-id"})
    void aTextWeDidntMakeIsNone(String text) {
        assertThat(ListCursor.parse(text)).isEmpty();
    }
}
