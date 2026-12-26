package in.apnidukan.files.service;

import in.apnidukan.common.privacy.Retention;

import in.apnidukan.common.files.FileRefs;
import in.apnidukan.files.domain.StoredFile;
import in.apnidukan.files.repo.StoredFileRepository;
import in.apnidukan.files.storage.FileStorage;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Files for other modules (see {@link FileRefs}).
 *
 * Photo links in lists (salons near you, the field team's lists) are signed with the time rounded down to the hour,
 * valid from then for an hour plus {@code app.files.photo-link-minutes} (60). So every copy of the backend gives the
 * very same link for a photo during the whole hour, and a link handed out at :59 still works for at least 60 more
 * minutes. A list refreshed every minute, served by any copy, shows the same photo links: the phone's browser shows
 * the photos it already downloaded instead of fetching every photo again on mobile data, and the answer's ETag stays
 * the same when nothing changed (an unchanged list costs no data at all). Signing is done in memory (no call to R2);
 * each server keeps up to 20,000 links (Caffeine: bounded, no lock for the whole map), for the hour they were signed.
 */
@Service
public class FileRefService implements FileRefs {

    /** The extra minutes may not be fewer than this: a link handed out at the end of the hour must still be usable. */
    static final Duration MIN_LEFT = Duration.ofMinutes(15);
    static final int MAX_CACHED = 20_000;
    /**
     * A card's own picture must be gone soon after our team takes it off: its links work 30 minutes from the start of the
     * quarter of an hour, so at least 15 more, and stay the same meanwhile.
     */
    static final Duration OWN_PICTURE = Duration.ofMinutes(30);

    /** A link and the hour it was signed for. */
    private record Cached(String url, Instant hour) {
    }

    private final StoredFileRepository repository;
    private final in.apnidukan.files.repo.FileDeletionStore deletions;
    private final in.apnidukan.files.repo.VideoUploadStore videoUploads;
    private final FileStorage storage;
    private final Clock clock;
    private final Duration linkValidity;
    private final Cache<UUID, Cached> cache = Caffeine.newBuilder().maximumSize(MAX_CACHED).build();
    /** The same, for the links that download the file under its name. */
    private final Cache<UUID, Cached> downloads = Caffeine.newBuilder().maximumSize(MAX_CACHED).build();

    /** The small copies' links; an empty one: it has none yet, asked again in the next hour. */
    private final Cache<UUID, Cached> smalls = Caffeine.newBuilder().maximumSize(MAX_CACHED).build();
    private static final String NONE = "";

    public FileRefService(StoredFileRepository repository, in.apnidukan.files.repo.FileDeletionStore deletions,
                          FileStorage storage, Clock clock,
                          @Value("${app.files.photo-link-minutes:60}") long linkMinutes,
                          in.apnidukan.files.repo.VideoUploadStore videoUploads) {
        this.videoUploads = videoUploads;
        this.deletions = deletions;
        if (linkMinutes <= MIN_LEFT.toMinutes()) {
            throw new IllegalStateException("app.files.photo-link-minutes must be more than " + MIN_LEFT.toMinutes());
        }
        this.repository = repository;
        this.storage = storage;
        this.clock = clock;
        // From the hour's start: the rest of the hour, then the extra minutes
        this.linkValidity = Duration.ofHours(1).plusMinutes(linkMinutes);
    }

    @Override
    public Optional<byte[]> read(UUID fileId, long maxBytes) {
        // One short read of the row (no transaction kept open while the bytes download)
        return repository.findById(fileId).filter(f -> !f.isLocked()).map(f -> storage.read(f.getStorageKey(), maxBytes));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<FileRef> find(UUID fileId) {
        return repository.findById(fileId).map(FileRefService::ref);
    }

    @Override
    @Transactional
    public void lockAway(UUID fileId, boolean locked) {
        deletions.lockAway(fileId, locked);
        forgetLinks(fileId);
    }

    @Override
    @Transactional
    public void keepAway(UUID fileId, Instant until) {
        deletions.keepAway(fileId, until);
        forgetLinks(fileId);
    }

    @Override
    @Transactional
    public void useAgain(UUID fileId) {
        deletions.useAgain(fileId);
        forgetLinks(fileId);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Away> away(Collection<UUID> fileIds) {
        Map<UUID, Away> out = new HashMap<>();
        if (!fileIds.isEmpty()) {
            deletions.locked(fileIds).forEach((id, until) -> out.put(id, new Away(until)));
        }
        return out;
    }

    @Override
    @Transactional
    public boolean erase(UUID fileId, Instant now) {
        Optional<String> key = deletions.endKept(fileId, now);
        key.ifPresent(k -> deletions.queueRetained(k, now, now));
        forgetLinks(fileId);
        return key.isPresent();
    }

    /** On this server. Another one may give a link of a salon's own photo for the rest of the hour: a dead one, once its bytes moved. */
    private void forgetLinks(UUID fileId) {
        cache.invalidate(fileId);
        smalls.invalidate(fileId);
        downloads.invalidate(fileId);
    }

    @Override
    @Transactional
    public void holdBytes(String storageKey, boolean held) {
        if (held) {
            deletions.done(storageKey);
        } else {
            Instant now = clock.instant();
            deletions.queueRetained(storageKey, now, now.plus(Retention.KEEP));
        }
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> storageKey(UUID fileId) {
        return deletions.storageKey(fileId);   // not through JPA: what is read there stays as it was for the rest of the transaction
    }

    @Override
    @Transactional(readOnly = true)
    public boolean saysMadeWithAi(UUID fileId) {
        return repository.findById(fileId).filter(StoredFile::isMadeWithAi).isPresent();
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.Map<UUID, FileRef> findAll(java.util.Collection<UUID> fileIds) {
        java.util.Map<UUID, FileRef> out = new java.util.HashMap<>();
        if (!fileIds.isEmpty()) {
            repository.findAllById(fileIds).forEach(f -> out.put(f.getId(), ref(f)));
        }
        return out;
    }

    private static FileRef ref(StoredFile f) {
        return new FileRef(f.getId(), f.getShopId(), f.getPurpose().name(), f.getContentType(), f.getUploadedBy(),
                f.getSizeBytes(), f.getOriginalName(), f.getDurationSeconds());
    }

    @Override
    @Transactional(readOnly = true)
    public String link(UUID fileId) {
        Instant hour = hour(clock.instant());
        String cached = cached(fileId, hour);
        if (cached != null) {
            return cached;
        }
        StoredFile file = repository.findById(fileId).orElseThrow();
        return file.isLocked() ? null : sign(file, hour);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> links(Collection<UUID> fileIds) {
        Map<UUID, String> out = new HashMap<>();
        Instant hour = hour(clock.instant());
        Set<UUID> missing = new HashSet<>();
        for (UUID id : fileIds) {
            String cached = cached(id, hour);
            if (cached != null) {
                out.put(id, cached);
            } else {
                missing.add(id);
            }
        }
        if (!missing.isEmpty()) {
            // Signing is done in memory (no call to R2), so only the database read needs batching
            for (StoredFile f : repository.findAllById(missing)) {
                if (!f.isLocked()) {
                    out.put(f.getId(), sign(f, hour));
                }
            }
        }
        return out;
    }

    static final Duration TEAM_LINK = Duration.ofMinutes(15);

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> teamLinks(Collection<UUID> fileIds, boolean download) {
        Map<UUID, String> out = new HashMap<>();
        if (fileIds.isEmpty()) {
            return out;
        }
        Instant now = clock.instant();
        Instant from = now.minusSeconds(Math.floorMod(now.getEpochSecond(), 300)).truncatedTo(ChronoUnit.SECONDS);
        for (StoredFile f : repository.findAllById(fileIds)) {
            if (!f.isLocked()) {
                out.put(f.getId(), storage.unkeptLinkAt(f.getStorageKey(), from, TEAM_LINK, download ? safeDownloadName(f.getOriginalName()) : null));
            }
        }
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> smallLinks(Collection<UUID> fileIds) {
        Map<UUID, String> out = new HashMap<>();
        Instant hour = hour(clock.instant());
        Set<UUID> missing = new HashSet<>();
        for (UUID id : fileIds) {
            Cached c = smalls.getIfPresent(id);
            if (c == null || !c.hour().equals(hour)) {
                missing.add(id);
            } else if (!c.url().isEmpty()) {
                out.put(id, c.url());
            }
        }
        if (!missing.isEmpty()) {
            for (StoredFile f : repository.findAllById(missing)) {
                String key = f.isSmall() && !f.isLocked() ? SmallPhotos.keyOf(f.getStorageKey()) : null;
                boolean brief = brief(f);
                String url = key == null ? NONE : brief ? storage.signedLinkAt(key, quarter(), OWN_PICTURE)
                        : storage.signedLinkAt(key, hour, linkValidity);
                if (!brief) {
                    smalls.put(f.getId(), new Cached(url, hour));
                }
                if (key != null) {
                    out.put(f.getId(), url);
                }
            }
        }
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> downloadLinks(Collection<UUID> fileIds) {
        Map<UUID, String> out = new HashMap<>();
        Instant hour = hour(clock.instant());
        Set<UUID> missing = new HashSet<>();
        for (UUID id : fileIds) {
            Cached c = downloads.getIfPresent(id);
            if (c != null && c.hour().equals(hour)) {
                out.put(id, c.url());
            } else {
                missing.add(id);
            }
        }
        if (!missing.isEmpty()) {
            for (StoredFile f : repository.findAllById(missing)) {
                if (f.isLocked()) {
                    continue;
                }
                String name = safeDownloadName(f.getOriginalName());
                String url = storage.signedLinkAt(f.getStorageKey(), hour, linkValidity, name);
                downloads.put(f.getId(), new Cached(url, hour));
                out.put(f.getId(), url);
            }
        }
        return out;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> downloadLinkFor(UUID fileId, Duration validFor) {
        return repository.findById(fileId).filter(f -> !f.isLocked()).map(f -> storage.signedLinkAt(f.getStorageKey(), clock.instant(),
                validFor, safeDownloadName(f.getOriginalName())));
    }

    @Override
    @Transactional
    public void keep(UUID fileId) {
        StoredFile f = repository.findById(fileId).orElseThrow(FileRefService::gone);
        // Locked first: a claim of the deletion job under way is waited for; one not yet started skips this row
        deletions.lock(f.getStorageKey());
        if (!deletions.fileExists(fileId)) {
            throw gone();   // the job purged it (a video completed but not set within a day)
        }
        deletions.done(f.getStorageKey());
    }

    @Override
    @Transactional
    public boolean tryKeep(UUID fileId) {
        Optional<StoredFile> f = repository.findById(fileId);
        if (f.isEmpty()) {
            return false;
        }
        deletions.lock(f.get().getStorageKey());   // as keep: waits for a deletion claim under way
        if (!deletions.fileExists(fileId)) {
            return false;
        }
        deletions.done(f.get().getStorageKey());
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean expiredVideo(UUID fileId) {
        return !repository.existsById(fileId) && videoUploads.completedWith(fileId);
    }

    /** 409 UPLOAD_GONE: the salon video is no longer stored. */
    public static in.apnidukan.common.error.ApiException gone() {
        return new in.apnidukan.common.error.ApiException(org.springframework.http.HttpStatus.CONFLICT, "UPLOAD_GONE",
                "This video expired. Upload it again.");
    }

    @Override
    @Transactional
    public void release(UUID fileId) {
        retire(fileId);
    }

    /** The kinds a closed shop's profile is made of (photos, video, registration documents). */
    static final java.util.Set<in.apnidukan.files.domain.FilePurpose> PROFILE = java.util.EnumSet.of(
            in.apnidukan.files.domain.FilePurpose.SHOP_PHOTO, in.apnidukan.files.domain.FilePurpose.OWNER_PHOTO,
            in.apnidukan.files.domain.FilePurpose.STAFF_PHOTO, in.apnidukan.files.domain.FilePurpose.CARD_PHOTO,
            in.apnidukan.files.domain.FilePurpose.WORK_PHOTO, in.apnidukan.files.domain.FilePurpose.SHOP_VIDEO,
            in.apnidukan.files.domain.FilePurpose.REG_DOC);

    @Override
    @Transactional
    public java.util.List<String> retireProfileFiles(UUID shopId, java.util.Set<UUID> except) {
        java.util.List<String> keys = new java.util.ArrayList<>();
        for (StoredFile f : repository.findByShopIdAndPurposeIn(shopId, PROFILE)) {
            if (!f.isLocked() && !except.contains(f.getId())) {   // a locked one is kept as it is, until a super admin ends the lock
                retire(f.getId()).ifPresent(keys::add);
            }
        }
        return keys;
    }

    @Override
    @Transactional
    public void releaseUntil(UUID fileId, Instant dueAt) {
        retire(fileId, clock.instant(), dueAt);
    }

    @Override
    @Transactional
    public Optional<String> retire(UUID fileId) {
        Instant now = clock.instant();
        return retire(fileId, now, now.plus(Retention.KEEP));
    }

    private Optional<String> retire(UUID fileId, Instant now, Instant dueAt) {
        return repository.findById(fileId).filter(f -> !f.isLocked()).map(f -> {
            if (f.getShopId() == null) {
                repository.deleteById(f.getId());   // a ticket file: a person's, no shop
            } else {
                repository.deleteByIdAndShopId(f.getId(), f.getShopId());
            }
            deletions.queueRetained(f.getStorageKey(), now, dueAt);
            cache.invalidate(f.getId());
            smalls.invalidate(f.getId());
            downloads.invalidate(f.getId());
            return f.getStorageKey();
        });
    }

    /**
     * Kinds that run when opened (programs, scripts, web pages, macro documents): anyone can email support a file, so
     * one of these is saved as "name.exe.download", never run by a double click. Everything else keeps its name.
     */
    static final java.util.Set<String> RUNS = java.util.Set.of("exe", "msi", "bat", "cmd", "com", "scr", "pif", "ps1",
            "psm1", "vbs", "vbe", "js", "jse", "mjs", "wsf", "wsh", "hta", "html", "htm", "xhtml", "shtml", "svg",
            "mht", "mhtml", "lnk", "url", "apk", "aab", "jar", "dll", "sys", "cpl", "msc", "reg", "sh", "bash", "command",
            "app", "dmg", "pkg", "iso", "img", "vhd", "vhdx", "docm", "xlsm", "pptm", "dotm", "xltm", "xlam", "ppam",
            "chm", "inf", "gadget", "appx", "msix", "py", "pyw", "pl", "rb", "php", "asp", "aspx", "jsp", "xml", "xsl");

    static String safeDownloadName(String name) {
        String n = name == null || name.isBlank() ? "file" : name.strip();
        int dot = n.lastIndexOf('.');
        String ext = dot < 0 ? "" : n.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        return RUNS.contains(ext) ? n + ".download" : n;
    }

    /** The start of the hour this moment falls in (the same on every server, whatever its own clock's seconds). */
    static Instant hour(Instant now) {
        return now.truncatedTo(ChronoUnit.HOURS);
    }

    private String cached(UUID fileId, Instant hour) {
        Cached c = cache.getIfPresent(fileId);
        return c != null && c.hour().equals(hour) ? c.url() : null;
    }

    /** An owner's own picture, on a card or of his work: it may be hidden or locked away at any moment, so its links are short. */
    private static boolean brief(StoredFile file) {
        return file.getPurpose() == in.apnidukan.files.domain.FilePurpose.CARD_PHOTO
                || file.getPurpose() == in.apnidukan.files.domain.FilePurpose.WORK_PHOTO;
    }

    /** The start of this quarter of an hour: links asked for within it are the same. */
    private Instant quarter() {
        Instant now = clock.instant();
        return now.minusSeconds(Math.floorMod(now.getEpochSecond(), 900)).truncatedTo(ChronoUnit.SECONDS);
    }

    private String sign(StoredFile file, Instant hour) {
        if (brief(file)) {
            // Most of those that are locked away are of these kinds: always read again, so no server goes on giving its link
            return storage.signedLinkAt(file.getStorageKey(), quarter(), OWN_PICTURE);
        }
        String url = storage.signedLinkAt(file.getStorageKey(), hour, linkValidity);
        cache.put(file.getId(), new Cached(url, hour));
        return url;
    }
}
