package in.apnidukan.salon.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One check of the owner's own words, or of one work photo (salon_page_checks, V303). The states, reasons and who decided are
 * those of the cards' checks.
 *
 * @param photo   the work photo; null: it is about his own words
 * @param reason  of a refusal; kept while our team looks at one he asked about
 * @param reply   what he wrote to us about a refusal
 * @param askedAt when he did; he can once
 */
public record PageCheck(UUID id, UUID shopId, UUID ownerId, UUID photo, CardCheck.State state, CardCheck.WhyPerson whyPerson,
                        CardRefusal reason, Instant createdAt, Instant personSince, Instant askedAt, String reply,
                        Instant decidedAt) {

    public boolean words() {
        return photo == null;
    }
}
