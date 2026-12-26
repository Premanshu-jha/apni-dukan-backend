package in.apnidukan.salon.service;

import in.apnidukan.common.notify.TeamEmails;
import in.apnidukan.salon.domain.CardCheck;
import in.apnidukan.salon.domain.SalonTime;
import in.apnidukan.salon.repo.CardCheckStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * What the card checks may cost a day (CARD_CHECK_USD_PER_DAY, India's day). Over it nothing is asked until tomorrow: the
 * checks wait. The highest cost of a question is held before it is asked and put right after, so the limit holds whatever
 * several servers do; a server that dies in between leaves it held for that day, never the other way. The super admins get
 * one email a day about the limit, and one when the AI refuses our account.
 */
@Component
class CardCheckBudget {

    private static final Logger log = LoggerFactory.getLogger(CardCheckBudget.class);

    private final CardCheckStore store;
    private final CardCheckSettings settings;
    private final TeamEmails emails;
    private final Clock clock;

    CardCheckBudget(CardCheckStore store, CardCheckSettings settings, TeamEmails emails, Clock clock) {
        this.store = store;
        this.settings = settings;
        this.emails = emails;
        this.clock = clock;
    }

    record Held(LocalDate day, boolean bigger, long micros) {
    }

    /** Empty: the day's limit is reached. */
    Optional<Held> hold(boolean bigger) {
        LocalDate day = today();
        long most = settings.mostMicros(bigger);
        if (store.hold(day, most, settings.limitMicros())) {
            return Optional.of(new Held(day, bigger, most));
        }
        if (store.tellLimit(day)) {
            log.warn("Card checks reached the day's limit of ${}", settings.usdPerDay());
            email("Clozest: card checks stopped for today", "The checks of salons' own card pictures and words reached the "
                    + "day's limit of $" + settings.usdPerDay() + " (CARD_CHECK_USD_PER_DAY). New ones wait until tomorrow; "
                    + "after 24 hours one goes to our team (admin website, Salon cards). Nothing is shown unchecked.");
        }
        return Optional.empty();
    }

    void settle(Held held, long inputTokens, long outputTokens) {
        store.settle(held.day(), held.micros(), settings.costMicros(held.bigger(), inputTokens, outputTokens));
    }

    /** No answer: counted in full when it may have been billed. */
    void noAnswer(Held held, boolean maybeBilled) {
        store.settle(held.day(), held.micros(), maybeBilled ? held.micros() : 0);
    }

    void answered() {
        store.problem(today(), null);
    }

    void problem(CardChecker.Problem problem) {
        LocalDate day = today();
        store.problem(day, problem.name());
        if (store.tellProblem(day)) {
            email("Clozest: card checks stopped (" + switch (problem) {
                case CREDIT -> "AI credit";
                case KEY -> "AI key";
                case MODEL -> "AI model name";
            } + ")", "The AI refuses to check salons' own card pictures and words. " + switch (problem) {
                case CREDIT -> "The account has no credit left or reached its spend limit: add credit in the Claude Console.";
                case KEY -> "CARD_CHECK_AI_KEY on the backend is wrong, disabled or expired.";
                case MODEL -> "It doesn't know CARD_CHECK_FIRST_MODEL or CARD_CHECK_SECOND_MODEL.";
            } + " The checks wait and are tried again by themselves; after 24 hours one goes to our team (admin website, "
                    + "Salon cards). Nothing is shown unchecked.");
        }
    }

    /** Not a word about the salon or the owner, and no link: who acts, and how, is in the written procedure. */
    void lockedEmail(CardCheck.LockedKind kind, CardCheck.WhyLocked why, UUID picture) {
        String what = switch (kind) {
            case CARD -> "a salon's own card picture";
            case WORK -> "a photo of a salon's work";
            case SHOP -> "a salon's outside or inside photo";
            case CHAT -> "a file in a support ticket";
        };
        email("Clozest: a picture was locked", switch (why) {
            case CHILD -> "The check found that " + what + " may show a child in a sexual way.";
            case NO_LOOK -> "The AI refused to look at " + what + ". That proves nothing about the owner, but it may show a child in a sexual "
                    + "way.";
            case TEAM -> "Somebody of our team locked " + what + ".";
        } + " Nobody gets a link to it, and it can't be deleted"
                + (kind == CardCheck.LockedKind.CHAT ? "" : "; the salon's own pictures are stopped until a super admin decides")
                + ". Follow the written procedure first: don't open, send or delete the picture. It is on the admin "
                + "website, Salon cards, Locked. Picture: " + picture);
    }

    void email(String subject, String body) {
        try {
            emails.toSuperAdmins(subject, body);
        } catch (RuntimeException e) {   // never stops a check; the admin page shows it too
            log.warn("Email \"{}\" not sent: {}", subject, e.getClass().getSimpleName());
        }
    }

    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), SalonTime.ZONE);
    }
}
