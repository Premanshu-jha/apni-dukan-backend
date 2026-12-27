package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.DirectionsViews.AskWay;
import in.apnidukan.salon.api.DirectionsViews.GoogleYes;
import in.apnidukan.salon.api.DirectionsViews.SetYes;
import in.apnidukan.salon.api.DirectionsViews.Way;
import in.apnidukan.salon.service.Directions;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Directions inside the customer app. */
@RestController
public class DirectionsController {

    private final Directions directions;
    private final CurrentUserProvider currentUser;

    public DirectionsController(Directions directions, CurrentUserProvider currentUser) {
        this.directions = directions;
        this.currentUser = currentUser;
    }

    /**
     * The way to a salon (a POST: the point never stands in an address). 409 DIRECTIONS_YES_NEEDED, NO_ROUTE; 429 DIRECTIONS_LIMIT with
     * Retry-After; 503 DIRECTIONS_OFF, DIRECTIONS_UNAVAILABLE; 404 SALON_NOT_FOUND.
     */
    @PostMapping("/api/v1/directions")
    public ResponseEntity<Way> way(@Valid @RequestBody AskWay body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(directions.way(currentUser.get().userId(), body.fromLat(), body.fromLng(), body.salonId()));
    }

    /** Whether this person's location may go to Google. */
    @GetMapping("/api/v1/me/directions")
    public GoogleYes mine() {
        return directions.mine(currentUser.get().userId());
    }

    @PutMapping("/api/v1/me/directions")
    public GoogleYes set(@Valid @RequestBody SetYes body) {
        return directions.set(currentUser.get().userId(), body.allowed());
    }
}
