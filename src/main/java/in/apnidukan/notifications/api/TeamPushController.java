package in.apnidukan.notifications.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.notifications.service.TeamPush;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Notifications on the admin website, per browser (see TeamPush). For the team only: 404 for anyone else. */
@RestController
@RequestMapping("/api/v1/admin")
public class TeamPushController {

    private final TeamPush push;
    private final CurrentUserProvider currentUser;

    public TeamPushController(TeamPush push, CurrentUserProvider currentUser) {
        this.push = push;
        this.currentUser = currentUser;
    }

    /** The key for the browser's pushManager.subscribe; empty while Web Push isn't set up on the server. */
    @GetMapping("/push-key")
    public Key key() {
        return new Key(push.publicKey(currentUser.get().userId()));
    }

    /** Turns notifications on in this browser for this sign-in: the browser's PushSubscription as JSON. 204. */
    @PostMapping("/push-subscriptions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void subscribe(@Valid @RequestBody PushController.Subscription body) {
        push.subscribe(currentUser.get(), body.endpoint(), body.keys().p256dh(), body.keys().auth());
    }

    /** Turns them off in this browser. 204, also if they weren't on. */
    @DeleteMapping("/push-subscriptions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unsubscribe(@Valid @RequestBody PushController.Unsubscribe body) {
        push.unsubscribe(currentUser.get().userId(), body.endpoint());
    }

    /** @param publicKey empty while Web Push isn't set up */
    public record Key(String publicKey) {
    }
}
