package in.apnidukan.shops.service;

import in.apnidukan.common.context.PublicPhotos;
import in.apnidukan.common.files.PublicPhotoFiles;
import in.apnidukan.shops.repo.PublicPhotoStore;
import in.apnidukan.shops.repo.PublicPhotoStore.Place;
import in.apnidukan.shops.repo.PublicPhotoStore.Shown;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The public links of a salon's photos (see {@link PublicPhotos}): of the photos customers see at this moment, those whose
 * copy is up. So a photo taken away, or a salon suspended, is gone from here at once, before its copy is deleted.
 */
@Service
public class ShopPublicPhotos implements PublicPhotos {

    private final PublicPhotoStore store;
    private final PublicPhotoFiles files;

    public ShopPublicPhotos(PublicPhotoStore store, PublicPhotoFiles files) {
        this.store = store;
        this.files = files;
    }

    @Override
    public Links of(UUID shopId) {
        if (!files.on()) {
            return Links.NONE;
        }
        List<Shown> shown = store.shown(shopId);
        return new Links(shown.stream().filter(s -> s.place() == Place.FRONT).map(s -> files.url(s.key())).findFirst().orElse(null),
                shown.stream().filter(s -> s.place() == Place.INSIDE).map(s -> files.url(s.key())).toList(),
                // A photo that is both the front one and an inside one has one copy
                shown.stream().collect(Collectors.toMap(Shown::fileId, s -> files.url(s.key()), (one, same) -> one)));
    }
}
