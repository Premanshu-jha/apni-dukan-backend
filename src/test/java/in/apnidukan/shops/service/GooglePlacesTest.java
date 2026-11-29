package in.apnidukan.shops.service;

import in.apnidukan.shops.service.GooglePlaces.Listing;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** How Google Places' answer is read: only a clear "no such salon near its pin" is MISSING. */
class GooglePlacesTest {

    private static final double LAT = 17.465;
    private static final double LNG = 78.364;

    private static String answer(String... places) {
        return "{\"places\":[" + String.join(",", places) + "]}";
    }

    private static String place(String name, double lat, double lng) {
        return "{\"displayName\":{\"text\":\"" + name + "\"},\"location\":{\"latitude\":" + lat + ",\"longitude\":"
                + lng + "}}";
    }

    @Test
    void aPlaceSharingTheSalonsOwnWordCloseToItsPinIsTheSalon() {
        assertThat(GooglePlaces.listing("Raju's Hair Salon", LAT, LNG,
                answer(place("RAJU SALOON", 17.4651, 78.3641)))).isEqualTo(Listing.FOUND);
        // Accents and case don't matter
        assertThat(GooglePlaces.listing("Café Noir Salon", LAT, LNG,
                answer(place("cafe noir", 17.4652, 78.3641)))).isEqualTo(Listing.FOUND);
    }

    @Test
    void onlySharedCommonWordsOrNobodyNearIsMissingAndInBetweenIsUnsure() {
        // Many places say "salon": that says nothing
        assertThat(GooglePlaces.listing("Raju's Salon", LAT, LNG,
                answer(place("Sharma Salon", 17.4651, 78.3641)))).isEqualTo(Listing.MISSING);
        assertThat(GooglePlaces.listing("Raju's Salon", LAT, LNG, "{}")).isEqualTo(Listing.MISSING);
        // Its name 400 m away: maybe the salon with a pin off, maybe another: nothing said
        assertThat(GooglePlaces.listing("Raju's Salon", LAT, LNG,
                answer(place("Raju Gents Parlour", 17.4686, 78.3640)))).isEqualTo(Listing.UNSURE);
        // Far away: another place
        assertThat(GooglePlaces.listing("Raju's Salon", LAT, LNG,
                answer(place("Raju Salon", 17.50, 78.40)))).isEqualTo(Listing.MISSING);
    }

    @Test
    void aNameOfCommonWordsOnlyCantBeToldApartAndAnUnreadableAnswerIsAnError() {
        assertThat(GooglePlaces.distinctive("The Unisex Hair Salon & Spa")).isEmpty();
        assertThat(GooglePlaces.distinctive("Raju's Unisex Salon")).containsExactly("raju");
        assertThat(new GooglePlaces("k", java.net.URI.create("http://127.0.0.1:9/")).check("Hair Salon", LAT, LNG))
                .isEqualTo(Listing.UNSURE);
        assertThat(GooglePlaces.listing("Raju's Salon", LAT, LNG, "<html>")).isEqualTo(Listing.ERROR);
        // A name in another script can't be compared with Google's names: unsure, never "not on Google"
        assertThat(GooglePlaces.listing("राजू सैलून", LAT, LNG, "{}")).isEqualTo(Listing.UNSURE);
        assertThat(GooglePlaces.listing("రాజు సెలూన్", LAT, LNG, "{}")).isEqualTo(Listing.UNSURE);
        assertThat(GooglePlaces.listing("Raju's Salon", LAT, LNG, "[]")).isEqualTo(Listing.ERROR);
    }

    @Test
    void metresAreRightAtAFewHundredMetres() {
        // 0.001 degrees of latitude is about 111 m
        assertThat(GooglePlaces.metres(LAT, LNG, LAT + 0.001, LNG)).isBetween(110.0, 112.5);
    }
}
