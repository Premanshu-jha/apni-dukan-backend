package in.apnidukan.auth.service;

import in.apnidukan.auth.domain.AdminDesignation;
import in.apnidukan.auth.domain.AdminRole;
import in.apnidukan.auth.domain.User;
import in.apnidukan.common.notify.SecurityAlerts;
import in.apnidukan.common.notify.SecurityAlerts.Kind;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * H3: the sign-in module's security alerts to the super admins (see {@link SecurityAlerts}): an admin signed in to
 * the admin website, the team changed, a copied refresh token came back. The texts name people by name and role
 * only: never a phone number, an email address or a token.
 */
@Component
class TeamAlerts {

    private static final String TEAM_PAGE = "the admin website's Team page";

    private final SecurityAlerts alerts;

    TeamAlerts(SecurityAlerts alerts) {
        this.alerts = alerts;
    }

    /** The admin website's email step was passed: this device now has admin access. */
    void adminSignedIn(User admin) {
        alerts.send(Kind.ADMIN_SIGN_IN, who(admin) + " signed in to the admin website",
                who(admin) + " signed in to the Clozest admin website at " + alerts.now() + " (India time).\n\n"
                        + "Nothing to do if that was them. If it wasn't, someone has their phone's sign-in code and "
                        + "their email's code: remove them from the team on " + TEAM_PAGE + " (that ends every "
                        + "session at once), then ask them to secure their email account.");
    }

    /** Someone was put on the team. */
    void adminAdded(String byName, User member) {
        alerts.send(Kind.ADMIN_CHANGED, "an admin was added",
                by(byName) + " added " + who(member) + " to the Clozest team at " + alerts.now()
                        + " (India time).\n\n" + ifNotExpected());
    }

    /**
     * A member's role, designation, phone or email changed (what changed is named, never the values).
     *
     * @param changes e.g. "role: field agent → super admin", "phone number", "email"
     */
    void adminChanged(String byName, User member, List<String> changes) {
        alerts.send(Kind.ADMIN_CHANGED, "an admin's access was changed",
                by(byName) + " changed " + who(member) + " on the Clozest team at " + alerts.now()
                        + " (India time): " + String.join("; ", changes) + ".\n\n" + ifNotExpected());
    }

    /** Someone was taken off the team. */
    void adminRemoved(String byName, User member, AdminRole wasRole, AdminDesignation wasDesignation) {
        alerts.send(Kind.ADMIN_CHANGED, "an admin was removed",
                by(byName) + " removed " + named(member) + " (" + role(wasRole, wasDesignation)
                        + ") from the Clozest team at " + alerts.now() + " (India time).\n\n" + ifNotExpected());
    }

    /** A copied refresh token came back: every session of the account was ended (AuthService.refresh). */
    void tokenReused(User user) {
        String whose = user.isAdmin() ? who(user) + ", on the Clozest team"
                : "a Clozest account that is not on the team (account id " + user.getId() + ")";
        alerts.send(Kind.TOKEN_REUSED, user.isAdmin() ? "a team member's sign-in was copied" : "a sign-in was copied",
                "At " + alerts.now() + " (India time) an old sign-in of " + whose + " came back after it had been "
                        + "replaced: someone had a copy of it. Every device of that account was signed out at once; "
                        + "the owner signs in again with a code to their phone.\n\n"
                        + (user.isAdmin()
                                ? "Ask them whether their phone or laptop was lost or shared. If this repeats, remove "
                                        + "them from the team on " + TEAM_PAGE + " until it is cleared up."
                                : "Nothing to do unless it repeats for the same account id or for many accounts at "
                                        + "once: then tell the security owner."));
    }

    /**
     * The Play review number signed in with its fixed code (PlayReviewNumber). The device name is what the phone said:
     * only its letters, digits and spaces, at most 40 (N7: no link, quote or line of its own in the email).
     */
    void playReviewSignedIn(String device) {
        alerts.send(Kind.PLAY_REVIEW, "the Play review number signed in",
                "The Play review number signed in to the apps at " + alerts.now() + " (India time)"
                        + (device == null || device.isBlank() ? ""
                                : ", on \"" + in.apnidukan.common.notify.SecurityAlerts.deviceName(device) + "\"")
                        + ".\n\n"
                        + "Expected while Google reviews the apps (the first review can take a week). If no review is "
                        + "waiting, take PLAY_REVIEW_PHONE and PLAY_REVIEW_CODE off the backend in Railway and deploy: "
                        + "the number then gets no fixed code, and whoever is signed in with it is signed out within "
                        + "15 minutes. It only ever opens its own test account and test salon.");
    }

    /** The review number's code was tried too often within an hour: someone may be guessing it. */
    void playReviewGuessing(int triesPerHour) {
        alerts.send(Kind.PLAY_REVIEW, "the Play review code is being guessed",
                "The Play review number's code was tried more than " + triesPerHour + " times within an hour (by "
                        + alerts.now() + ", India time). Further tries are refused until the hour is up.\n\n"
                        + "Google's reviewer types it once or twice; this many tries means someone may be guessing "
                        + "it. If no review is waiting, take PLAY_REVIEW_PHONE and PLAY_REVIEW_CODE off the backend "
                        + "in Railway and deploy; otherwise change PLAY_REVIEW_CODE and the Play Console "
                        + "instructions together.");
    }

    /** "Prem (super admin)". */
    static String who(User user) {
        return named(user) + " (" + role(user.getAdminRole(), user.getAdminDesignation()) + ")";
    }

    static String role(AdminRole role, AdminDesignation designation) {
        if (role == AdminRole.SUPER_ADMIN) {
            return "super admin";
        }
        if (role == null || role == AdminRole.NONE) {
            return "not on the team";
        }
        return designation == AdminDesignation.SUPPORT ? "support"
                : designation == AdminDesignation.FIELD_AGENT ? "field agent" : "admin";
    }

    private static String named(User user) {
        return user.getName() == null || user.getName().isBlank() ? "a team member without a name" : user.getName();
    }

    private static String by(String byName) {
        return byName == null || byName.isBlank() ? "A super admin" : byName;
    }

    private static String ifNotExpected() {
        return "Nothing to do if this was planned. If nobody on the team did it, a super admin's account may be in "
                + "someone else's hands: check " + TEAM_PAGE + " and tell the security owner at once.";
    }
}
