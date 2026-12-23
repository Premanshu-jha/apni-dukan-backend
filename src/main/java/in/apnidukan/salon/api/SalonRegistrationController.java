package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.api.SalonRegistrationViews.OwnerRegistration;
import in.apnidukan.salon.api.SalonRegistrationViews.SetRegistration;
import in.apnidukan.salon.service.SalonRegistrations;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The owner's answer about his business's registration (salon owner only, once the salon is live). */
@RestController
@RequestMapping("/api/v1/salon/registration")
public class SalonRegistrationController {

    private final SalonRegistrations registrations;
    private final CurrentUserProvider currentUser;

    public SalonRegistrationController(SalonRegistrations registrations, CurrentUserProvider currentUser) {
        this.registrations = registrations;
        this.currentUser = currentUser;
    }

    /** His answer, what customers see, and the choices. 403 OWNER_ONLY, 409 SALON_NOT_LIVE. */
    @GetMapping
    public OwnerRegistration get() {
        return registrations.get(currentUser.get().userId());
    }

    /** Answers, or changes the answer; safe to repeat. As above, and 400 VALIDATION_FAILED (details.number). */
    @PutMapping
    public OwnerRegistration save(@Valid @RequestBody SetRegistration body) {
        return registrations.save(currentUser.get().userId(), body);
    }
}
