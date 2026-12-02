package in.apnidukan.shops.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Closed shops whose personal data still has to go, and the shops' history (shops_aud), wiped when it does. */
@Repository
public class ShopRetirementStore {

    private final JdbcTemplate jdbc;

    public ShopRetirementStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Up to {@code max} closed shops not retired yet, oldest change first (ix_shops_closed_unretired); a shop another
     * server holds right now is skipped (SKIP LOCKED), so two servers never retire the same one.
     */
    public List<UUID> due(int max) {
        return jdbc.queryForList("SELECT id FROM shops WHERE status = 'CLOSED' AND personal_data_retired_at IS NULL "
                + "ORDER BY updated_at, id LIMIT ? FOR UPDATE SKIP LOCKED", UUID.class, max);
    }

    /**
     * Every copy of the shop in its history loses the owner's name, the address line, GSTIN, Udyam, its files and
     * the exact pin (rounded as the row is: ShopRetirement).
     */
    public void wipeHistory(UUID shopId, String removed) {
        jdbc.update("UPDATE shops_aud SET owner_name = ?, address_line = ?, gstin = NULL, udyam_number = NULL, "
                + "latitude = round(latitude, 2), longitude = round(longitude, 2), owner_photo_file_id = NULL, "
                + "shop_photo_file_id = NULL, shop_video_file_id = NULL, registration_doc_file_id = NULL, "
                + "registration_doc_type = NULL, registration_doc_checked_at = NULL, status_reason = NULL WHERE id = ?",
                removed, removed, shopId);
        // The owner's words on why they closed, in the shop's timeline
        jdbc.update("UPDATE shop_events SET reason = NULL WHERE shop_id = ? AND event = 'CLOSED'", shopId);
    }

    /**
     * What else about the shop's people is kept outside its row: the addresses and exact pins the owner asked to move
     * to, and the phone numbers the shop was handed over or invited to. Read for the locked copy, then {@link #wipeOthers}.
     */
    public Map<String, Object> others(UUID shopId) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> moves = jdbc.query("SELECT address_line, area, city, pincode, latitude, longitude, "
                + "status FROM address_change_requests WHERE shop_id = ? ORDER BY seq", (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("addressLine", rs.getString(1));
                    m.put("area", rs.getString(2));
                    m.put("city", rs.getString(3));
                    m.put("pincode", rs.getString(4));
                    m.put("latitude", rs.getBigDecimal(5).toPlainString());
                    m.put("longitude", rs.getBigDecimal(6).toPlainString());
                    m.put("status", rs.getString(7));
                    return m;
                }, shopId);
        List<String> handovers = jdbc.queryForList("SELECT to_phone FROM shop_handovers WHERE shop_id = ? "
                + "AND to_phone <> ? ORDER BY created_at", String.class, shopId, NO_PHONE);
        List<String> invites = jdbc.queryForList("SELECT to_phone FROM shop_invites WHERE shop_id = ? "
                + "AND to_phone <> ? ORDER BY created_at", String.class, shopId, NO_PHONE);
        if (!moves.isEmpty()) {
            out.put("addressRequests", moves);
        }
        if (!handovers.isEmpty()) {
            out.put("handoverPhones", handovers);
        }
        if (!invites.isEmpty()) {
            out.put("invitePhones", invites);
        }
        return out;
    }

    /** {@link #others}, wiped: address lines "Removed", pins rounded to the area, phone numbers gone (all zeros). */
    public void wipeOthers(UUID shopId, String removed) {
        jdbc.update("UPDATE address_change_requests SET address_line = ?, latitude = round(latitude, 2), "
                + "longitude = round(longitude, 2) WHERE shop_id = ?", removed, shopId);
        jdbc.update("UPDATE shop_handovers SET to_phone = ? WHERE shop_id = ?", NO_PHONE, shopId);
        jdbc.update("UPDATE shop_invites SET to_phone = ? WHERE shop_id = ?", NO_PHONE, shopId);
    }

    /** A phone number taken out (the column needs 10 characters; no real number starts with 0). */
    static final String NO_PHONE = "0000000000";
}
