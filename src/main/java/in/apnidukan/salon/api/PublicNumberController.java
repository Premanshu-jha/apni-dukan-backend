package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.web.ClientAddress;
import in.apnidukan.salon.api.PublicNumberViews.ChooseNumber;
import in.apnidukan.salon.api.PublicNumberViews.ConfirmNumber;
import in.apnidukan.salon.api.PublicNumberViews.PublicNumber;
import in.apnidukan.salon.service.SalonPublicNumbers;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** The partner app: the number customers can call. The owner's only (403 OWNER_ONLY), from sign-up on. */
@RestController
@RequestMapping("/api/v1/salon/public-number")
public class PublicNumberController {

    private final SalonPublicNumbers numbers;
    private final CurrentUserProvider currentUser;
    private final ClientAddress client;

    public PublicNumberController(SalonPublicNumbers numbers, CurrentUserProvider currentUser, ClientAddress client) {
        this.numbers = numbers;
        this.currentUser = currentUser;
        this.client = client;
    }

    @GetMapping
    public PublicNumber mine() {
        return numbers.mine(me());
    }

    /** {sameAsSignIn: true}, or {number, landline}. The same number again sends another code. 400 INVALID_PHONE, 429 TOO_MANY_CODES. */
    @PutMapping
    public PublicNumber choose(@Valid @RequestBody ChooseNumber body, HttpServletRequest request) {
        return numbers.choose(me(), Boolean.TRUE.equals(body.sameAsSignIn()), body.number(), Boolean.TRUE.equals(body.landline()),
                client.of(request));
    }

    /** 400 WRONG_CODE, CODE_EXPIRED; 409 NOTHING_TO_CONFIRM; 429 TOO_MANY_ATTEMPTS. */
    @PostMapping("/confirm")
    public PublicNumber confirm(@Valid @RequestBody ConfirmNumber body, HttpServletRequest request) {
        return numbers.confirm(me(), body.code(), client.of(request));
    }

    private UUID me() {
        return currentUser.get().userId();
    }
}
