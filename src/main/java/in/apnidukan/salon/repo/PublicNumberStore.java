package in.apnidukan.salon.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Owners' answers to "Which number can customers call?" (salon_public_numbers, V304). */
@Repository
public class PublicNumberStore {

    /**
     * @param same   the number he signs in with
     * @param number another one, confirmed; null: none yet
     * @param next   the one that waits for its code, or for our team's call when it is a landline
     */
    public record Answer(UUID shopId, UUID ownerId, boolean same, String number, boolean landline, String next, boolean nextLandline,
                         Instant nextAt, boolean refused) {

        /** There is a number customers can have. */
        public boolean settled() {
            return same || number != null;
        }
    }

    private final JdbcTemplate jdbc;

    public PublicNumberStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Answer> of(UUID shopId) {
        return jdbc.query("SELECT * FROM salon_public_numbers WHERE shop_id = ?", (rs, i) -> new Answer(rs.getObject("shop_id", UUID.class),
                rs.getObject("owner_id", UUID.class), rs.getBoolean("same"), rs.getString("number"), rs.getBoolean("landline"),
                rs.getString("next_number"), rs.getBoolean("next_landline"), SalonOwnCardStore.instant(rs, "next_at"),
                rs.getBoolean("refused")), shopId).stream().findFirst();
    }

    /** The answer of the owner the salon has now, once there is a number: never one of somebody who left. */
    public Optional<Answer> settled(UUID shopId) {
        return of(shopId).filter(Answer::settled).filter(a -> !jdbc.queryForList("SELECT 1 FROM shop_members WHERE shop_id = ? AND user_id "
                + "= ? AND role = 'OWNER'", Integer.class, shopId, a.ownerId()).isEmpty());
    }

    /** Another owner's answer, from before a hand-over, is gone first. The caller holds the owner. */
    private void begin(UUID shopId, UUID ownerId, Instant now) {
        jdbc.update("DELETE FROM salon_public_numbers WHERE shop_id = ? AND owner_id <> ?", shopId, ownerId);
        jdbc.update("INSERT INTO salon_public_numbers (shop_id, owner_id, answered_at) VALUES (?, ?, ?) ON CONFLICT (shop_id) DO NOTHING",
                shopId, ownerId, AppointmentStore.at(now));
    }

    public void same(UUID shopId, UUID ownerId, Instant now) {
        begin(shopId, ownerId, now);
        jdbc.update("UPDATE salon_public_numbers SET same = true, number = NULL, landline = false, confirmed_at = NULL, confirmed_by = NULL, "
                + "next_number = NULL, next_landline = false, next_at = NULL, refused = false, answered_at = ? WHERE shop_id = ?",
                AppointmentStore.at(now), shopId);
    }

    /** Waits; the same landline again keeps its place in our team's list. */
    public void next(UUID shopId, UUID ownerId, String number, boolean landline, Instant now) {
        begin(shopId, ownerId, now);
        jdbc.update("UPDATE salon_public_numbers SET next_at = CASE WHEN next_number = ? AND next_landline = ? THEN next_at ELSE ? END, "
                        + "next_number = ?, next_landline = ?, refused = false, answered_at = ? WHERE shop_id = ?", number, landline,
                AppointmentStore.at(now), number, landline, AppointmentStore.at(now), shopId);
    }

    /** The waiting number is the salon's from now on, if it is still this one. @param by who of our team called; null: a code */
    public boolean confirmed(UUID shopId, String number, UUID by, Instant now) {
        return jdbc.update("UPDATE salon_public_numbers SET same = false, number = next_number, landline = next_landline, confirmed_at = ?, "
                + "confirmed_by = ?, next_number = NULL, next_landline = false, next_at = NULL WHERE shop_id = ? AND next_number = ?",
                AppointmentStore.at(now), by, shopId, number) == 1;
    }

    /** The same for a landline only: our team never confirms a mobile number, whose code shows more. */
    public boolean confirmedLandline(UUID shopId, String number, UUID by, Instant now) {
        return of(shopId).filter(Answer::nextLandline).isPresent() && confirmed(shopId, number, by, now);
    }

    /** Our team called a landline that isn't the salon's. */
    public boolean refused(UUID shopId, String number) {
        return jdbc.update("UPDATE salon_public_numbers SET next_number = NULL, next_landline = false, next_at = NULL, refused = true "
                + "WHERE shop_id = ? AND next_number = ? AND next_landline", shopId, number) == 1;
    }

    public record ToCall(UUID shopId, String salonName, long shopCode, String number, Instant since) {
    }

    /** The longest waiting first. */
    public List<ToCall> toCall(int most) {
        return jdbc.query("SELECT n.shop_id, s.name, s.shop_code, n.next_number, n.next_at FROM salon_public_numbers n JOIN shops s ON s.id "
                + "= n.shop_id WHERE n.next_landline AND n.next_number IS NOT NULL ORDER BY n.next_at, n.shop_id LIMIT ?",
                (rs, i) -> new ToCall(rs.getObject("shop_id", UUID.class), rs.getString("name"), rs.getLong("shop_code"),
                        rs.getString("next_number"), SalonOwnCardStore.instant(rs, "next_at")), most);
    }

    public int waiting() {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM salon_public_numbers WHERE next_landline AND next_number IS NOT NULL",
                Integer.class);
        return n == null ? 0 : n;
    }

    /** He left the salon, or deleted his account: his number goes with him. */
    public void forgetOwner(UUID shopId, UUID ownerId) {
        jdbc.update("DELETE FROM salon_public_numbers WHERE shop_id = ? AND owner_id = ?", shopId, ownerId);
    }

    // ---------- salons live before the rule (NumberNeeded) ----------

    public boolean liveBefore(UUID shopId) {
        return !jdbc.queryForList("SELECT 1 FROM salon_number_grace WHERE shop_id = ?", Integer.class, shopId).isEmpty();
    }

    /** Approved before anybody could answer. */
    public void wasLiveBefore(UUID shopId) {
        jdbc.update("INSERT INTO salon_number_grace (shop_id) VALUES (?) ON CONFLICT DO NOTHING", shopId);
    }

    public void retire(UUID shopId) {
        jdbc.update("DELETE FROM salon_number_grace WHERE shop_id = ?", shopId);
        jdbc.update("DELETE FROM salon_public_numbers WHERE shop_id = ?", shopId);
    }
}
