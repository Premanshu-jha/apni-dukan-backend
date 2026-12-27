package in.apnidukan.support;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/** Cleans the test database and seeds rows directly, in an order the foreign keys allow. */
public final class TestData {

    private TestData() {
    }

    /** Empties every table the tests write to (children first). */
    public static void clean(JdbcTemplate jdbc) {
        // Photos point at files and files point at shops: let go of the photos first
        jdbc.update("UPDATE shops SET owner_photo_file_id = NULL, shop_photo_file_id = NULL, shop_video_file_id = NULL, "
                + "registration_doc_type = NULL, registration_doc_file_id = NULL, registration_doc_checked_at = NULL, "
                + "licence_check_status = NULL, licence_check_reason = NULL, licence_number = NULL, "
                + "licence_valid_until = NULL, licence_extract = NULL, licence_check_due_at = NULL");
        jdbc.update("UPDATE salon_staff SET photo_file_id = NULL");
        jdbc.update("DELETE FROM licence_ai_spend");
        jdbc.update("UPDATE licence_ai_alert SET problem = NULL, problem_since = NULL, emailed_at = NULL, announced = false, owed_problem = NULL, owed_since = NULL");
        jdbc.update("UPDATE files SET locked = false WHERE locked");
        jdbc.update("UPDATE otp_test_mode SET until = NULL, turned_on_by = NULL, turned_on_at = NULL");
        jdbc.update("DELETE FROM price_group_ranges WHERE city_id IS NOT NULL");
        jdbc.update("DELETE FROM app_releases");
        jdbc.update("UPDATE whatsapp_connection SET disconnected_at = NULL, disconnect_event = NULL");
        jdbc.update("UPDATE analytics_settings SET play_fee_bps = 1500, user_choice_fee_bps = 1100, version = 0, "
                + "changed_at = NULL, changed_by = NULL");
        jdbc.update("UPDATE app_update_settings SET min_version_code = NULL, store_version_code = NULL, version = 0, "
                + "changed_at = NULL, changed_by = NULL");
        for (String table : new String[] {"booking_paused_numbers", "salon_free_days", "directions_yes", "salon_cant_find", "salon_cant_find_free", "salon_number_notices", "salon_price_answers", "salon_price_checks", "salon_work_photo_reports", "salon_work_photos", "salon_public_numbers", "salon_number_grace", "salon_page_decisions", "salon_page_checks", "salon_women_staff", "salon_pages",
                "salon_price_suggestions", "salon_price_group_notes", "salon_price_group_events", "salon_price_groups",
                "whatsapp_thanked", "whatsapp_salon_holds", "whatsapp_day_slots",
                "whatsapp_day_people", "whatsapp_events", "whatsapp_words", "whatsapp_user_ids", "whatsapp_pauses",
                "plan_launch_notices", "leave_requests", "loyalty_settings", "loyalty_visits", "loyalty_rewards",
                "loyalty_marks", "loyalty_seen", "job_marks", "walk_in_birthdays", "user_birthdays", "birthday_sent",
                "whatsapp_noticed", "whatsapp_messages", "whatsapp_month_counts", "walk_in_follow_ups",
                "razorpay_payment_methods", "policy_consents", "retained_personal_data", "security_events", "salon_summary_sent", "salon_summary_done", "salon_summary_settings", "salon_google_listing", "lead_events", "leads", "mapbox_usage", "kirana_khata_entries", "kirana_stock_moves", "kirana_unknown_scans", "kirana_purchase_scans", "kirana_purchase_lines",
                "kirana_wordings", "kirana_purchases", "kirana_list_lines", "kirana_gs1_lookups", "kirana_reads", "kirana_shop_ai_calls", "kirana_scan_batches",
                "kirana_scan_stats", "kirana_barcode_votes", "kirana_catalogue_reviews", "kirana_razorpay_events", "kirana_payout_accounts",
                "kirana_earnings", "kirana_payouts", "kirana_refunds", "kirana_order_lines", "kirana_order_parts",
                "kirana_orders", "kirana_checkouts", "kirana_ai_calls", "kirana_photo_ai_calls", "kirana_gs1_ai_calls", "kirana_online", "kirana_catalogue_barcodes",
                "kirana_bill_return_lines", "salon_ad_seen", "salon_ad_hides", "salon_card_sends", "salon_card_checks", "salon_card_locks", "salon_card_check_days", "salon_card_allowed", "salon_cards",
                "kirana_bill_returns", "kirana_bill_changes", "kirana_bill_lines", "kirana_bills", "kirana_barcodes", "kirana_khata_customers", "kirana_products", "kirana_catalogue_items", "kirana_settings", "subscription_payments", "subscription_refunds_waiting", "salon_usage", "daily_activity", "app_version_daily", "analytics_daily", "analytics_jobs", "play_external_refunds", "payment_follow_ups", "payment_attention", "play_external_transactions", "play_dropped_purchases", "salon_plan_changes", "subscription_refunds_due", "payment_digest_sent", "salon_subscriptions", "razorpay_events", "razorpay_cancellations", "subscription_enforcement", "support_deletion_codes", "ticket_whatsapp", "whatsapp_inbox", "whatsapp_opt_outs", "ticket_emails", "ticket_events", "ticket_messages", "tickets", "salon_ratings", "salon_rating_totals", "visit_follow_ups",
                "salon_customer_prefs", "customer_places", "salon_saves", "salon_registrations", "salon_offer_mutes", "salon_hours_aud", "salon_hours", "salon_closed_days", "salon_plans", "earlier_slot_alerts", "shop_assignments", "admin_pincodes", "video_uploads", "shop_photos", "salon_message_lines", "shop_invites", "salon_closings", "salon_message_purges", "shop_handovers", "job_leases", "account_wipes", "file_deletions", "shop_events", "admin_events", "test_emails", "test_phones", "files", "appointment_events", "customer_strikes", "appointment_services",
                "salon_message_turns", "salon_offer_messages", "salon_offer_services", "salon_offer_prices", "salon_offers", "walk_in_contacts",
                "appointments", "walk_in_access", "salon_pauses", "notification_jobs", "push_devices_retired", "team_told", "support_chat_reads", "admin_push_devices", "push_subscriptions",
                "staff_hours_aud", "staff_services_aud", "salon_staff_aud",
                "salon_services_aud", "salon_settings_aud", "shop_members_aud", "shops_aud", "revinfo", "staff_hours",
                "staff_services", "salon_staff_former", "salon_staff", "salon_services", "salon_settings", "shop_members", "public_photos",
                "public_photo_checks", "shops", "brands",
                "admin_sessions", "refresh_tokens", "users", "salon_versions", "salon_list",
                "salon_list_words"}) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    /**
     * Editing a verified shop's details unlocked for an hour for everyone in the database, as if each had entered the
     * code from POST /auth/me/edit-code (EditUnlockStore; its own tests go through the code). For tests that change
     * an approved shop and are about something else.
     */
    public static void unlockEditing(JdbcTemplate jdbc, StringRedisTemplate redis) {
        String until = Long.toString(Instant.parse("9999-01-01T00:00:00Z").toEpochMilli());   // whatever the test clock says
        for (UUID id : jdbc.queryForList("SELECT id FROM users", UUID.class)) {
            // Test tokens carry no device session ("-"), see EditUnlockStore
            redis.opsForValue().set("edit-unlock:" + id + ":-", until, java.time.Duration.ofHours(1));
        }
    }

    /** Gives a kirana its UPI ID, as its owner would in the app (needed before Submit for visit). */
    public static void kiranaUpiId(JdbcTemplate jdbc, UUID shopId) {
        jdbc.update("INSERT INTO kirana_settings (shop_id, next_bill_no, upi_id, upi_updated_at) VALUES (?, 1, "
                + "'teststore@okhdfcbank', now()) ON CONFLICT (shop_id) DO UPDATE SET upi_id = EXCLUDED.upi_id, "
                + "upi_updated_at = EXCLUDED.upi_updated_at", shopId);
    }

    /** A person who finished sign-up: a verified email (phone@test.in) and the name "Test person". */
    public static void user(JdbcTemplate jdbc, UUID id, String phone) {
        bareUser(jdbc, id, phone);
        completeProfile(jdbc, phone);
    }

    /** A person who only signed in with the phone: no verified email, no name yet. */
    public static void bareUser(JdbcTemplate jdbc, UUID id, String phone) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO users (id, phone, admin, created_at, updated_at) VALUES (?, ?, false, ?, ?)",
                id, phone, now, now);
    }

    /** Gives the account with this phone a verified email and a name, as the sign-up screens would. */
    public static void completeProfile(JdbcTemplate jdbc, String phone) {
        jdbc.update("UPDATE users SET name = 'Test person', email = phone || '@test.in', email_verified_at = now() "
                + "WHERE phone = ?", phone);
    }

    /**
     * A DRAFT kirana in Hyderabad with the given person as its owner. The shop code comes from the column's default.
     */
    public static void shop(JdbcTemplate jdbc, UUID shopId, UUID ownerId) {
        shop(jdbc, shopId, ownerId, "KIRANA");
    }

    /** Like {@link #shop}, but a salon. */
    public static void salon(JdbcTemplate jdbc, UUID shopId, UUID ownerId) {
        shop(jdbc, shopId, ownerId, "SALON");
    }

    private static void shop(JdbcTemplate jdbc, UUID shopId, UUID ownerId, String type) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                        + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Test Shop', "
                        + "'Test Owner', 'Shop 4, Main Road', 'Kondapur', 'Hyderabad', '500084', 17.465000, 78.364000, "
                        + "'DRAFT', ?, 0, ?, ?)",
                shopId, type, now, now);
        member(jdbc, shopId, ownerId, "OWNER");
    }

    /**
     * What a salon needs besides its photos and video before Submit for visit, written directly: a registration
     * document (a REG_DOC photo), one service (Haircut, 30 min, ₹150) and opening hours all day, every day (so no
     * barber's hours fall outside them).
     */
    public static void setUpForVisit(JdbcTemplate jdbc, UUID shopId, UUID ownerId) {
        UUID doc = UUID.randomUUID();
        jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, "
                + "uploaded_by, created_at) VALUES (?, ?, 'REG_DOC', ?, 'image/jpeg', 10, ?, ?, now())", doc, shopId,
                "test/" + doc + ".jpg", doc.toString().replace("-", "") + "0".repeat(32), ownerId);
        jdbc.update("UPDATE shops SET registration_doc_type = 'TRADE_LICENCE', registration_doc_file_id = ?, "
                + "licence_check_status = 'PENDING', licence_check_due_at = now() WHERE id = ?", doc, shopId);
        jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, "
                + "sort_order, version, created_at, updated_at) VALUES (?, ?, 'Haircut', 30, 15000, false, true, 0, 0, "
                + "now(), now())", UUID.randomUUID(), shopId);
        for (int day = 1; day <= 7; day++) {
            jdbc.update("INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at) "
                    + "VALUES (?, ?, ?, 0, 1440, now())", UUID.randomUUID(), shopId, day);
        }
    }

    public static void member(JdbcTemplate jdbc, UUID shopId, UUID userId, String role) {
        jdbc.update("INSERT INTO shop_members (id, shop_id, user_id, role, created_at) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), shopId, userId, role, Timestamp.from(Instant.now()));
    }
}
