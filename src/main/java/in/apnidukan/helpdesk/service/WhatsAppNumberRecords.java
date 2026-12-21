package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.WhatsAppNumbers;
import in.apnidukan.helpdesk.repo.Msg91EventStore;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Collection;

/**
 * {@link WhatsAppNumbers}: MSG91's STOP/START words and Meta's user ids of a number, forgotten when the number is gone.
 * Words newer than a day are left to the orphan sweep's next day: they still order a STOP and a START arriving late.
 */
@Component
public class WhatsAppNumberRecords implements WhatsAppNumbers {

    /** Words younger than this are kept by the orphan sweep (a late STOP or START still needs them). */
    static final Duration WORDS_AT_LEAST = Duration.ofDays(1);

    private final Msg91EventStore store;
    private final Clock clock;

    public WhatsAppNumberRecords(Msg91EventStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Override
    public void forget(String phone) {
        if (phone != null) {
            store.forgetPhone(phone);
        }
    }

    @Override
    public void forgetIfHeldNowhere(Collection<String> phones) {
        store.forgetIfHeldNowhere(phones);
    }

    @Override
    public int forgetOrphans(int limit) {
        return store.forgetOrphans(clock.instant().minus(WORDS_AT_LEAST), limit);
    }
}
