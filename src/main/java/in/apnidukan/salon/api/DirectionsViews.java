package in.apnidukan.salon.api;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The way to a salon, on the map inside the customer app. */
public final class DirectionsViews {

    private DirectionsViews() {
    }

    /** Where the customer is, inside India, and the salon. Prints without the point: it must reach no log. */
    public record AskWay(@NotNull @DecimalMin("6.0") @DecimalMax("37.6") BigDecimal fromLat,
                         @NotNull @DecimalMin("68.0") @DecimalMax("97.5") BigDecimal fromLng, @NotNull UUID salonId) {

        @Override
        public String toString() {
            return "AskWay";
        }
    }

    /** How Google works the way out. */
    public enum Mode { WALK, TWO_WHEELER }

    /**
     * @param line           the way as Google's encoded polyline: for the screen only, never kept
     * @param warnings       what Google wants shown with it
     * @param straightMetres as the crow flies, our own sum
     * @param bearing        from the customer to the salon, 0 to 359, 0 north
     */
    public record Way(Mode mode, int metres, int seconds, String line, List<String> warnings, int straightMetres, int bearing) {

        public Way {
            warnings = List.copyOf(warnings);
        }

        @Override
        public String toString() {
            return "Way";
        }
    }

    public record SetYes(@NotNull Boolean allowed) {
    }

    /** @param since null: no yes */
    public record GoogleYes(boolean allowed, Instant since) {
    }
}
