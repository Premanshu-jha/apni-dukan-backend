package in.apnidukan.salon.api;

import in.apnidukan.salon.domain.CardCheck.WhyPerson;
import in.apnidukan.salon.domain.CardRefusal;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.repo.WorkPhotoStore.How;
import in.apnidukan.salon.repo.WorkPhotoStore.State;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** "Our work": the photos on a salon's page. */
public final class WorkPhotoViews {

    private WorkPhotoViews() {
    }

    // ---------- the owner ----------

    /** @param photos in the order customers see them; the first is "Shown first" */
    public record OwnPhotos(int max, List<OwnPhoto> photos) {
        public OwnPhotos {
            photos = List.copyOf(photos);
        }
    }

    /**
     * @param url       null for one that is locked away, or that we took off after it was up: kept out of use
     * @param state     CHECKING also while our team knows something about it that he isn't told yet
     * @param smallUrl  640 px wide; null: use url
     * @param reason    of REFUSED, also when our team took it off
     * @param hiddenFor of HIDDEN: what he was told, never by whom
     * @param canReply  he can write to us about it: a refusal once, a hidden one as often as he likes
     */
    public record OwnPhoto(UUID id, String url, String smallUrl, UUID serviceId, State state, CardRefusal reason, Why hiddenFor,
                           boolean canReply, String reply, Instant repliedAt) {
        /** For the owner's words. */
        public enum Why {
            /** The person in it may not want it shown. */
            PERSON, UNDER_18, NOT_RIGHT;

            public static Why of(PhotoReport r) {
                return switch (r) {
                    case ME -> PERSON;
                    case UNDER_18 -> UNDER_18;
                    case NUDITY_OR_FAKE, NOT_THEIRS, OTHER -> NOT_RIGHT;
                };
            }
        }
    }

    /** @param agreed the one tick for all of them: his own work, everyone in them 18 or older, and they agreed */
    public record AddPhotos(@NotNull @Size(min = 1, max = 12) @Valid List<@NotNull AddPhoto> photos, Boolean agreed) {
    }

    /** @param fileId POST /files with purpose WORK_PHOTO */
    public record AddPhoto(@NotNull UUID fileId, @NotNull UUID serviceId) {
    }

    public record PhotoService(@NotNull UUID serviceId) {
    }

    // ---------- customers ----------

    /** On the salon's page. @param serviceName null: the salon doesn't offer that service any more */
    public record WorkPhoto(UUID id, String url, String smallUrl, String serviceName) {
    }

    public record ReportPhoto(@NotNull PhotoReport reason) {
    }

    /**
     * @param hidden  nobody sees it from now on, until our team has looked
     * @param already they told us of this photo before
     */
    public record Reported(boolean hidden, boolean already) {
    }

    // ---------- our team ----------

    /** @param photos the most urgent first, at most 50 */
    public record TeamPhotos(List<TeamPhoto> photos) {
        public TeamPhotos {
            photos = List.copyOf(photos);
        }
    }

    /**
     * @param url      null: not to be met by surprise ({@code covered}); POST show gives it
     * @param check    why the check left it to a person; null: it is here because of the reports
     * @param refusal  what was found before, when the owner asks about a refusal
     * @param reports  who told us what; for our team only, never for the owner
     * @param dueBy    when we must have decided
     * @param removedByOwner he took it away meanwhile; it stays here until we decided
     * @param version   moves with each decision; sent back with the next one, which is refused when somebody decided since
     * @param locked    nobody gets it any more
     * @param keptUntil it was up and we took it off: no link for anybody, and it erases itself then; null: neither
     * @param ownerTold false: he doesn't know yet what we were told, or decided
     * @param ownSalon  whoever reads this belongs to the salon: they don't decide on it, and the reports don't say who told us
     */
    public record TeamPhoto(UUID id, UUID shopId, String salonName, long shopCode, String serviceName, String url, boolean covered, State state,
                            WhyPerson check, CardRefusal refusal, List<PhotoReportView> reports, String reply, Instant repliedAt,
                            Instant since, Instant dueBy, boolean removedByOwner, long version, boolean locked, Instant keptUntil,
                            boolean ownerTold, boolean ownSalon) {
        public TeamPhoto {
            reports = List.copyOf(reports);
        }

        public TeamPhoto uncovered(String link) {
            return new TeamPhoto(id, shopId, salonName, shopCode, serviceName, link, false, state, check, refusal, reports, reply, repliedAt, since,
                    dueBy, removedByOwner, version, locked, keptUntil, ownerTold, ownSalon);
        }
    }

    /**
     * @param userId      null, as the name, for one that didn't come in the app; both, and the note, also for whoever belongs to the salon
     * @param falseBefore we found an earlier report of this person false
     */
    public record PhotoReportView(UUID userId, String name, PhotoReport reason, Instant at, boolean hid, boolean falseBefore, How how,
                                  String note) {
    }

    /** @param at when they told us; null: now. @param note a ticket's number, never a name */
    public record ToldUs(@NotNull PhotoReport reason, @NotNull How how, Instant at, @Size(max = 300) String note) {
    }

    /** What our team does with a photo. */
    public enum PhotoDecision {
        /** It is fine: on, or on again; what was said of it can't hide it by itself any more. */
        BACK,
        /** The same, and one who told us said something false: their next report is looked at before anything is hidden. */
        FALSE_REPORT,
        /** Off for a reason, which counts. */
        OFF,
        /** We can't tell who is in it or whose it is: it stays off, with no mark against the salon. */
        CANT_TELL
    }

    /**
     * @param reason         needed for OFF only
     * @param falseReportsOf for FALSE_REPORT: whose reports were false ({@code reports[].userId}); needed when more than one person told us
     * @param version        TeamPhoto.version as the screen has it; null: from before there was one
     * @param tellOwner      for OFF and CANT_TELL; null: yes
     */
    public record DecidePhoto(@NotNull PhotoDecision decision, CardRefusal reason, @Size(max = 50) List<@NotNull UUID> falseReportsOf, Long version,
                              Boolean tellOwner) {
    }
}
