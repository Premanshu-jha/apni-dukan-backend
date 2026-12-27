package in.apnidukan.auth.api;

import in.apnidukan.auth.notify.OtpApp;

import in.apnidukan.common.web.ClientAddress;

import in.apnidukan.auth.api.AuthRequests.AdminCode;
import in.apnidukan.auth.api.AuthRequests.ChangePhone;
import in.apnidukan.auth.api.AuthRequests.CompleteRecovery;
import in.apnidukan.auth.api.AuthRequests.DeleteAccount;
import in.apnidukan.auth.api.AuthRequests.GoogleEmailToken;
import in.apnidukan.auth.api.AuthRequests.Logout;
import in.apnidukan.auth.api.AuthRequests.Refresh;
import in.apnidukan.auth.api.AuthRequests.SendEmailCode;
import in.apnidukan.auth.api.AuthRequests.SendOtp;
import in.apnidukan.auth.api.AuthRequests.SendPhoneChangeCode;
import in.apnidukan.auth.api.AuthRequests.StartRecovery;
import in.apnidukan.auth.api.AuthRequests.UpdateMe;
import in.apnidukan.auth.api.AuthRequests.VerifyEmail;
import in.apnidukan.auth.api.AuthRequests.VerifyOtp;
import in.apnidukan.auth.api.AuthResponses.AdminAccessResponse;
import in.apnidukan.auth.api.AuthResponses.TokenResponse;
import in.apnidukan.auth.api.AuthResponses.UserResponse;
import in.apnidukan.auth.service.AuthService;
import in.apnidukan.auth.service.AuthTokens;
import in.apnidukan.auth.service.PolicyConsents;
import in.apnidukan.auth.service.EditUnlockStore;
import in.apnidukan.auth.service.GoogleEmail;
import in.apnidukan.auth.service.AuthService.PhoneChangeSent;
import in.apnidukan.auth.domain.User;
import in.apnidukan.common.context.CurrentUser;
import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.common.context.SignInNumberSeen;
import in.apnidukan.common.error.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService auth;
    private final EditUnlockStore editUnlocks;
    private final CurrentUserProvider currentUser;
    private final ClientAddress client;
    private final PolicyConsents consents;
    private final GoogleEmail googleEmail;
    private final SignInNumberSeen numberSeen;

    public AuthController(AuthService auth, EditUnlockStore editUnlocks, CurrentUserProvider currentUser,
                          ClientAddress client, PolicyConsents consents, GoogleEmail googleEmail,
                          SignInNumberSeen numberSeen) {
        this.numberSeen = numberSeen;
        this.googleEmail = googleEmail;
        this.consents = consents;
        this.auth = auth;
        this.editUnlocks = editUnlocks;
        this.currentUser = currentUser;
        this.client = client;
    }

    /**
     * Step 1 of sign-in: sends a 6-digit OTP to the phone. 202; 429 after 3 codes in 10 minutes; 400
     * CAPTCHA_REQUIRED / CAPTCHA_FAILED without a genuine robot-check token (once Turnstile is switched on).
     */
    @PostMapping("/otp/send")
    public ResponseEntity<Void> sendOtp(@Valid @RequestBody SendOtp body, HttpServletRequest request) {
        auth.sendLoginOtp(body.phone(), client.of(request), body.captchaToken(), OtpApp.of(body.app()));
        return ResponseEntity.accepted().build();
    }

    /** Step 2: correct OTP → tokens. Creates the account on first use (newUser: true). */
    @PostMapping("/otp/verify")
    public TokenResponse verifyOtp(@Valid @RequestBody VerifyOtp body, HttpServletRequest request) {
        return tokens(auth.verifyLoginOtp(body.phone(), body.code(), body.device(), client.of(request)), request);
    }

    /** Swap the refresh token for a fresh pair (call when the access token expires, every 15 minutes). */
    @PostMapping("/refresh")
    public TokenResponse refresh(@Valid @RequestBody Refresh body, HttpServletRequest request) {
        return tokens(auth.refresh(body.refreshToken(), body.device()), request);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody Logout body) {
        auth.logout(body.refreshToken());
        return ResponseEntity.noContent().build();
    }

    /** Sign out of every device, this one included. 204. */
    @PostMapping("/logout-all")
    public ResponseEntity<Void> logoutEverywhere() {
        auth.logoutEverywhere(currentUser.get().userId());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public UserResponse me() {
        return userResponse(auth.me(currentUser.get().userId()));
    }

    /**
     * Set your name (2 to 60 characters; spaces and look-alike letters are tidied; shown to salons you book) and/or
     * your language ({@code "language": "hi"}: en, hi, te, mr, ta, kn; null clears it): your messages are written in
     * it from then on. Only what is sent changes. 400 VALIDATION_FAILED (details.name / details.language), also when
     * neither is sent; nothing is saved then.
     */
    @PatchMapping("/me")
    public UserResponse updateMe(@Valid @RequestBody UpdateMe body) {
        UUID me = currentUser.get().userId();
        if (body.getName() == null && !body.languageSent()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Some fields are not valid",
                    Map.of("name", "send a name or a language"));
        }
        if (body.languageSent()) {
            AuthService.checkedLanguage(body.getLanguage());   // before the name is saved: all or nothing
        }
        if (body.getName() != null) {
            auth.rename(me, body.getName());
        }
        return userResponse(body.languageSent() ? auth.setLanguage(me, body.getLanguage()) : auth.me(me));
    }

    /**
     * Unlocking a verified shop's details for editing, step 1: a code to your own phone (a test number in test mode:
     * no SMS, any 6 digits). 202; 429 as for other codes.
     */
    @PostMapping("/me/edit-code")
    public ResponseEntity<Void> sendEditCode(HttpServletRequest request) {
        auth.sendEditCode(currentUser.get().userId(), client.of(request));
        return ResponseEntity.accepted().build();
    }

    /**
     * Step 2: with the code, editing your verified shop's details (name, papers, photos, video, document, an address
     * change request) is unlocked for 15 minutes: 200 {@code {until, secondsLeft}}. 403 OWNER_ONLY (step 1) for
     * anyone but a shop's owner. 400 WRONG_CODE / CODE_EXPIRED as for others.
     */
    @PostMapping("/me/edit-unlock")
    public EditUnlocked unlockEditing(@Valid @RequestBody AuthRequests.EditUnlock body, HttpServletRequest request) {
        java.time.Instant until = auth.unlockEditing(currentUser.get().userId(), body.code(), client.of(request));
        return new EditUnlocked(until, editUnlocks.secondsLeft(until));
    }

    /** Until when editing is unlocked: {@code {until}}, null when it isn't. */
    @GetMapping("/me/edit-unlock")
    public EditUnlocked editUnlock() {
        java.time.Instant until = editUnlocks.unlockedUntil(currentUser.get().userId()).orElse(null);
        return new EditUnlocked(until, editUnlocks.secondsLeft(until));
    }

    /** Lock editing again now (Done). 204. */
    @DeleteMapping("/me/edit-unlock")
    public ResponseEntity<Void> lockEditing() {
        editUnlocks.lock(currentUser.get().userId());
        return ResponseEntity.noContent().build();
    }

    /**
     * @param until       when editing locks again; null when it is locked
     * @param secondsLeft how long from now (0 when locked): count down from this, a phone's clock may be off
     */
    public record EditUnlocked(java.time.Instant until, long secondsLeft) {
    }

    /**
     * Deleting your account, step 1: a code to your own phone. 202; 409 SHOP_OWNER if you own a shop (close or
     * hand it over first).
     */
    @PostMapping("/me/delete-code")
    public ResponseEntity<Void> sendDeleteCode(HttpServletRequest request) {
        auth.sendDeleteCode(currentUser.get().userId(), client.of(request));
        return ResponseEntity.accepted().build();
    }

    /**
     * Step 2: with the code, the account is deleted and every device signed out. Upcoming bookings are cancelled
     * (no strike); past ones stay for the shops, without your name. 204. Can't be undone; the same phone can sign
     * up again later as a new account.
     */
    @PostMapping("/me/delete")
    public ResponseEntity<Void> deleteAccount(@Valid @RequestBody DeleteAccount body, HttpServletRequest request) {
        auth.deleteAccount(currentUser.get().userId(), body.code(), client.of(request));
        return ResponseEntity.noContent().build();
    }

    /**
     * Changing your phone number, step 1: a code to the new number, and a second code to your verified email (or,
     * without one, to the number you have now). 200 {secondCodeTo: EMAIL|PHONE, sentTo} (masked). 400 INVALID_PHONE,
     * SAME_PHONE; 403 ADMIN_PHONE; 409 PHONE_IN_USE, TEST_ACCOUNT, TEST_PHONE; 409 PHONE_CHANGE_TOO_SOON (no verified
     * email and this sign-in is under 24 hours old: details.retryAt, Retry-After); 429 TOO_MANY_CODES.
     */
    @PostMapping("/me/phone/send-code")
    public PhoneChangeSent sendPhoneChangeCode(@Valid @RequestBody SendPhoneChangeCode body,
                                               HttpServletRequest request) {
        return auth.sendPhoneChangeCode(currentUser.get().userId(), currentUser.get().sessionId(), body.newPhone(),
                client.of(request));
    }

    /**
     * Step 2: with both codes, the account moves to the new number (the same account: bookings, shop and history
     * stay), every other device is signed out, and this one gets new tokens. 400 SEND_CODES_AGAIN, the code errors,
     * 409 PHONE_IN_USE, PHONE_CHANGE_TOO_SOON (as step 1).
     */
    @PostMapping("/me/phone")
    public TokenResponse changePhone(@Valid @RequestBody ChangePhone body, HttpServletRequest request) {
        return moved(auth.changePhone(currentUser.get().userId(), currentUser.get().sessionId(), body.newPhone(),
                body.phoneCode(), body.secondCode(), body.device(), client.of(request)), request);
    }

    /** Signed in, replacing an already verified email: first a code to your own phone. 202. */
    @PostMapping("/email/change-phone-code")
    public ResponseEntity<Void> sendEmailChangePhoneCode(HttpServletRequest request) {
        auth.sendEmailChangePhoneCode(currentUser.get().userId(), client.of(request));
        return ResponseEntity.accepted().build();
    }

    /**
     * Signed in: send a 6-digit code to the email to prove it's yours. Replacing an already verified email also
     * needs phoneCode (from /email/change-phone-code), otherwise 403 PHONE_CODE_REQUIRED.
     */
    @PostMapping("/email/send-code")
    public ResponseEntity<Void> sendEmailCode(@Valid @RequestBody SendEmailCode body, HttpServletRequest request) {
        auth.sendEmailCode(currentUser.get().userId(), body.email(), body.phoneCode(), client.of(request));
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/email/verify")
    public UserResponse verifyEmail(@Valid @RequestBody VerifyEmail body, HttpServletRequest request) {
        return userResponse(auth.verifyEmail(currentUser.get().userId(), currentUser.get().sessionId(), body.email(),
                body.code(), client.of(request)));
    }

    /**
     * Signed in: "Continue with Google" for the email, 1 of 2: {nonce, expiresAt} to ask Google's token with (one use, 10
     * minutes). 503 GOOGLE_SIGN_IN_OFF until it is set up; 429 TOO_MANY_REQUESTS; 503 SERVICE_BUSY.
     */
    @PostMapping("/email/google/start")
    public GoogleEmail.Start startGoogleEmail() {
        return googleEmail.start(currentUser.get().userId());
    }

    /**
     * 2 of 2: the token Google gave; its email is now yours, as after /email/verify. 400 GOOGLE_TOKEN_INVALID,
     * GOOGLE_EMAIL_NOT_PROVEN; 403 PHONE_CODE_REQUIRED (replacing a verified email without phoneCode); 409
     * EMAIL_IN_USE; 429; 503 as above.
     */
    @PostMapping("/email/google")
    public UserResponse verifyGoogleEmail(@Valid @RequestBody GoogleEmailToken body, HttpServletRequest request) {
        return userResponse(googleEmail.verify(currentUser.get().userId(), currentUser.get().sessionId(),
                body.idToken(), body.phoneCode(), client.of(request)));
    }

    /**
     * The admin website's second step, 1 of 2: a 6-digit code to your verified email, for this device's sign-in.
     * 202; 403 NOT_AN_ADMIN; 409 EMAIL_REQUIRED (no verified email yet); 401 SIGN_IN_AGAIN; 429 past 20 a day;
     * 503 EMAIL_FAILED.
     */
    @PostMapping("/admin-code/send")
    public ResponseEntity<Void> sendAdminCode(HttpServletRequest request) {
        CurrentUser me = currentUser.get();
        auth.sendAdminCode(me.userId(), me.sessionId(), client.of(request));
        return ResponseEntity.accepted().build();
    }

    /**
     * 2 of 2: with the emailed code, this device's sign-in gets admin access for 12 hours (every refresh keeps it
     * until then). Returns a new access token that has it; keep the refresh token you have. 400 WRONG_CODE /
     * CODE_EXPIRED, 429, 403 NOT_AN_ADMIN, 401 SIGN_IN_AGAIN.
     */
    @PostMapping("/admin-code/verify")
    public AdminAccessResponse verifyAdminCode(@Valid @RequestBody AdminCode body, HttpServletRequest request) {
        CurrentUser me = currentUser.get();
        return AdminAccessResponse.from(auth.verifyAdminCode(me.userId(), me.sessionId(), body.code(),
                client.of(request)));
    }

    /**
     * The person, with whether this device's sign-in still needs the admin email step and whether the app asking
     * still needs their consent to its privacy policy.
     */
    private UserResponse userResponse(User user) {
        return UserResponse.from(user, auth.adminCodeNeeded(user, currentUser.get().sessionId()), consent(user),
                numberSeen.byCustomers(user.getId()));
    }

    private TokenResponse tokens(AuthTokens t, HttpServletRequest request) {
        return TokenResponse.from(t, consent(t.user(), request), null);   // a refresh runs all day: nothing more is read for it
    }

    /** After the number changed: the app says whether customers see the new one. */
    private TokenResponse moved(AuthTokens t, HttpServletRequest request) {
        return TokenResponse.from(t, consent(t.user(), request), numberSeen.byCustomers(t.user().getId()));
    }

    private AuthResponses.Consent consent(User user) {
        RequestAttributes a = RequestContextHolder.getRequestAttributes();
        return a instanceof ServletRequestAttributes servlet
                ? consent(user, servlet.getRequest()) : AuthResponses.Consent.NONE;
    }

    private AuthResponses.Consent consent(User user, HttpServletRequest request) {
        Optional<String> side = PolicyConsents.sideOf(request.getHeader(CLIENT_HEADER),
                request.getHeader("Origin"));
        if (side.isEmpty() || user.isDeleted()) {
            return AuthResponses.Consent.NONE;
        }
        return new AuthResponses.Consent(consents.needed(user.getId(), side), consents.version(side));
    }

    /** The header the apps name themselves with (customer-app, partner-web, …). */
    static final String CLIENT_HEADER = "X-Clozest-Client";

    /**
     * Agreeing to the privacy policy of the app asking (customer or partner), with the version it showed and the
     * confirmation of being 18 or older: {@code {"version": "2026-12-25", "adult": true}}. 200 with the person
     * (consentNeeded now false). 400 UNKNOWN_APP from the admin website or no app, 400 VALIDATION_FAILED
     * (details.adult) without the confirmation, 409 POLICY_CHANGED (details.version) if the policy changed since the
     * app showed it. Agreeing again to the same version is fine.
     */
    @PostMapping("/me/consent")
    public UserResponse agree(@Valid @RequestBody AuthRequests.Consent body, HttpServletRequest request) {
        User user = consents.accept(currentUser.get().userId(), PolicyConsents.sideOf(request.getHeader(CLIENT_HEADER),
                request.getHeader("Origin")), body.version(), body.adult(), client.of(request));
        return userResponse(user);
    }

    /** Lost your phone number: codes go to your verified email and to the new phone. Always 202, account or not. */
    @PostMapping("/recover/start")
    public ResponseEntity<Void> startRecovery(@Valid @RequestBody StartRecovery body, HttpServletRequest request) {
        auth.startRecovery(body.email(), body.newPhone(), client.of(request), body.captchaToken());
        return ResponseEntity.accepted().build();
    }

    /** Both codes correct → your account now uses the new phone; all old sessions are signed out. */
    @PostMapping("/recover/complete")
    public TokenResponse completeRecovery(@Valid @RequestBody CompleteRecovery body, HttpServletRequest request) {
        return moved(auth.completeRecovery(body.email(), body.emailCode(), body.newPhone(),
                body.phoneCode(), body.device(), client.of(request)), request);
    }
}
