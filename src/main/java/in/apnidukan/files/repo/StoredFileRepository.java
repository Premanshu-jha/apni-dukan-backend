package in.apnidukan.files.repo;

import in.apnidukan.files.domain.FilePurpose;
import in.apnidukan.files.domain.StoredFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

public interface StoredFileRepository extends JpaRepository<StoredFile, UUID> {

    /** Always look files up together with the shop, so one shop can never reach another shop's file. */
    Optional<StoredFile> findByIdAndShopId(UUID id, UUID shopId);

    Optional<StoredFile> findByShopIdAndPurposeAndSha256(UUID shopId, FilePurpose purpose, String sha256);

    /** A platform file (no shop's) with these bytes (ux_files_shop_purpose_sha256: shop_id IS NULL leads it). */
    Optional<StoredFile> findFirstByShopIdIsNullAndPurposeAndSha256(FilePurpose purpose, String sha256);

    /** Uploads of this shop since a moment (today's count, for the daily limit). */
    long countByShopIdAndPurposeInAndCreatedAtGreaterThanEqual(UUID shopId,
                                                               java.util.Collection<in.apnidukan.files.domain.FilePurpose>
                                                                       purposes, java.time.Instant since);

    long countByShopIdAndPurposeNotInAndCreatedAtGreaterThanEqual(UUID shopId,
                                                                  java.util.Collection<in.apnidukan.files.domain
                                                                          .FilePurpose> purposes,
                                                                  java.time.Instant since);

    /** A person's files of one purpose since a moment (ticket files: ix_files_ticket_uploader). */
    long countByUploadedByAndPurposeAndCreatedAtGreaterThanEqual(UUID uploadedBy, FilePurpose purpose,
                                                                 java.time.Instant since);

    /** The size of all ticket files this person sent that we still have (ix_files_ticket_uploader). */
    @Query("SELECT COALESCE(SUM(f.sizeBytes), 0) FROM StoredFile f WHERE f.uploadedBy = :userId "
            + "AND f.purpose = in.apnidukan.files.domain.FilePurpose.TICKET_FILE")
    long ticketBytesOf(UUID userId);

    /**
     * Deletes the row only if it still exists and belongs to the shop, in one statement.
     * Returns 1 if it was deleted, 0 if someone else deleted it first (e.g. a double tap).
     */
    @Modifying
    @Query("DELETE FROM StoredFile f WHERE f.id = :id AND f.shopId = :shopId")
    int deleteByIdAndShopId(UUID id, UUID shopId);

    /** A shop's files of these kinds (a closed shop's photos, video and documents, ShopRetirement). */
    java.util.List<StoredFile> findByShopIdAndPurposeIn(UUID shopId, java.util.Collection<FilePurpose> purposes);
}
