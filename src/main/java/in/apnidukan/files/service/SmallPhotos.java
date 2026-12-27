package in.apnidukan.files.service;

import in.apnidukan.files.domain.FilePurpose;

import java.util.List;

/**
 * The small copy of a shop's photo, for the salon list's cards, which show it across a phone's width: the whole picture, 640 px
 * wide, about 40 KB instead of about 200. It lies beside the big one in R2 under a name made from its key, so whatever deletes the one can delete
 * the other (FileDeletionJob) without asking anybody whether there is one.
 */
final class SmallPhotos {

    static final int WIDTH = 640;
    /** A very tall picture is kept whole, but no taller than this. */
    static final int HEIGHT = 960;
    /** Lower than the big one's: at this size nobody sees it, and it is half the bytes. */
    static final float QUALITY = 0.75f;

    private static final String BIG = ".jpg";
    private static final String SMALL = "-small.jpg";
    private static final List<String> FOLDERS = List.of("/" + FilePurpose.SHOP_PHOTO.folder() + "/",
            "/" + FilePurpose.WORK_PHOTO.folder() + "/");

    private SmallPhotos() {
    }

    static boolean wanted(FilePurpose purpose) {
        return purpose == FilePurpose.SHOP_PHOTO || purpose == FilePurpose.WORK_PHOTO;
    }

    /** Where the small copy of the photo with this key lies; null when a file with such a key never has one. */
    static String keyOf(String storageKey) {
        return FOLDERS.stream().anyMatch(storageKey::contains) && storageKey.endsWith(BIG) && !storageKey.endsWith(SMALL)
                ? storageKey.substring(0, storageKey.length() - BIG.length()) + SMALL : null;
    }
}
