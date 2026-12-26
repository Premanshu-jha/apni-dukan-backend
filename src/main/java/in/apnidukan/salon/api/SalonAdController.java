package in.apnidukan.salon.api;

import in.apnidukan.common.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * "Featured nearby" is gone (V308). Customer apps installed before still ask for it on Home: the answer is that there is
 * nothing, and nothing is read or kept. To be deleted when those apps are too old to be let in. Sign-in needed, as before.
 */
@RestController
@RequestMapping("/api/v1/featured")
public class SalonAdController {

    private final Clock clock;

    public SalonAdController(Clock clock) {
        this.clock = clock;
    }

    /** @param ad always null */
    public record NoAd(String ad, boolean more) {
    }

    /** @param ads always empty */
    public record NoAds(List<String> ads, Instant asOf, boolean more) {
        public NoAds {
            ads = List.copyOf(ads);
        }
    }

    public record Hidden(boolean hidden) {
    }

    @GetMapping
    public NoAd home() {
        return new NoAd(null, false);
    }

    @GetMapping("/all")
    public NoAds all() {
        return new NoAds(List.of(), clock.instant(), false);
    }

    /** One shared, or still open on a phone. 404 CARD_NOT_FOUND. */
    @GetMapping("/{cardId}")
    public void open(@PathVariable UUID cardId) {
        throw gone();
    }

    /** What an app counted before it was updated: put away. */
    @PostMapping("/seen")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void seen() {
        // nothing is kept
    }

    @PutMapping("/hidden/{salonId}")
    public Hidden hide(@PathVariable UUID salonId) {
        return new Hidden(true);
    }

    @DeleteMapping("/hidden/{salonId}")
    public Hidden showAgain(@PathVariable UUID salonId) {
        return new Hidden(false);
    }

    /** 404 CARD_NOT_FOUND. */
    @PostMapping("/{cardId}/report")
    public void report(@PathVariable UUID cardId) {
        throw gone();
    }

    private static ApiException gone() {
        return new ApiException(HttpStatus.NOT_FOUND, "CARD_NOT_FOUND", "This card isn't here any more.");
    }
}
