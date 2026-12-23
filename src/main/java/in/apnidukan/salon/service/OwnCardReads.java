package in.apnidukan.salon.service;

import in.apnidukan.common.context.MessageCards;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.repo.CardSendStore;
import in.apnidukan.salon.repo.CardSendStore.View;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The salons' own cards as the people they went to may see them ({@link MessageCards}): two reads however many cards. As
 * long as the messages list shows a message, its card is there.
 */
@Component
class OwnCardReads implements MessageCards {

    private final CardSendStore sends;
    private final FileRefs files;
    private final Clock clock;
    private final Duration shown;

    OwnCardReads(CardSendStore sends, FileRefs files, Clock clock,
                 @Value("${app.notifications.keep-days:90}") int keepDays) {
        this.sends = sends;
        this.files = files;
        this.clock = clock;
        this.shown = Duration.ofDays(keepDays);
    }

    @Override
    public Map<UUID, MessageCard> find(UUID userId, Collection<UUID> ids) {
        List<View> views = sends.views(userId, ids, oldest());
        List<UUID> photos = views.stream().filter(View::available).map(View::photoFileId).filter(Objects::nonNull)
                .distinct().toList();
        Map<UUID, String> urls = photos.isEmpty() ? Map.of() : files.links(photos);
        return views.stream().collect(Collectors.toMap(View::id, v -> picture(v, urls)));
    }

    Optional<View> view(UUID userId, UUID id) {
        return sends.views(userId, List.of(id), oldest()).stream().findFirst();
    }

    MessageCard picture(View v) {
        UUID photo = v.available() ? v.photoFileId() : null;
        return picture(v, photo == null ? Map.of() : files.links(List.of(photo)));
    }

    /** From when on cards are shown and kept. */
    Instant oldest() {
        return clock.instant().minus(shown);
    }

    private static MessageCard picture(View v, Map<UUID, String> urls) {
        Salon salon = new Salon(v.shopId(), v.salonName(), v.area(), v.city());
        if (!v.available()) {
            return new MessageCard(v.id(), v.kind().name(), false, null, null, null, List.of(), null, false, salon);
        }
        return new MessageCard(v.id(), v.kind().name(), true, v.design(), v.line() == null ? null
                : v.line().name(), v.words(), v.services(), v.photoFileId() == null ? null : urls.get(v.photoFileId()),
                v.photoFileId() != null && v.madeWithAi(), salon);
    }
}
