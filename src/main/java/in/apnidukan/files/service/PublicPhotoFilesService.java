package in.apnidukan.files.service;

import in.apnidukan.common.error.ApiException;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.common.files.PublicPhotoFiles;
import in.apnidukan.files.storage.PublicPhotoBucket;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/** Copies photos into the public bucket (see {@link PublicPhotoFiles}). */
@Service
class PublicPhotoFilesService implements PublicPhotoFiles {

    private final FileRefs files;
    private final PhotoCleaning photos;
    private final PublicPhotoBucket bucket;

    PublicPhotoFilesService(FileRefs files, PhotoCleaning photos, PublicPhotoBucket bucket) {
        this.files = files;
        this.photos = photos;
        this.bucket = bucket;
    }

    @Override
    public boolean on() {
        return bucket.on();
    }

    @Override
    public String url(String key) {
        return bucket.url(key);
    }

    @Override
    public boolean put(UUID fileId, String key) {
        Optional<byte[]> stored = files.read(fileId, FileService.MAX_BYTES);
        if (stored.isEmpty()) {
            return false;
        }
        byte[] clean;
        try {
            clean = photos.clean(stored.get());
        } catch (ApiException e) {
            if (e.getStatus() == HttpStatus.BAD_REQUEST) {
                return false;   // UNREADABLE_PHOTO: trying again changes nothing
            }
            throw e;
        }
        bucket.put(key, clean);
        return true;
    }

    @Override
    public void delete(String key) {
        bucket.delete(key);
    }
}
