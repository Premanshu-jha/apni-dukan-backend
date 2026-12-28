package in.apnidukan.config;

import in.apnidukan.support.TestContainers;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.flywaydb.core.api.migration.JavaMigration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.util.FileSystemUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The upgrade production goes through: a database at V20 (what is live) holding rows of every kind, then every later
 * migration on top, exactly as Flyway runs them on deploy. The rows stay as they were, and the new columns and tables
 * are there.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
class MigrationUpgradeIntegrationTest {

    @Test
    void aDatabaseFullOfV20RowsUpgradesToTheLatestKeepingEveryRow() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("20")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Timestamp now = Timestamp.from(Instant.parse("2026-11-01T04:30:00Z"));
            UUID owner = UUID.randomUUID();
            UUID customer = UUID.randomUUID();
            for (UUID[] p : new UUID[][] {{owner}, {customer}}) {
                jdbc.update("INSERT INTO users (id, phone, name, admin, created_at, updated_at) VALUES (?, ?, 'P', "
                        + "false, ?, ?)", p[0], p[0].equals(owner) ? "9000000001" : "9000000101", now, now);
            }
            jdbc.update("INSERT INTO refresh_tokens (id, user_id, token_hash, created_at, expires_at, revoked_at, "
                    + "revoke_reason, replaced_by) VALUES (?, ?, 'h1', ?, ?, ?, 'ROTATED', ?)", UUID.randomUUID(), owner,
                    now, Timestamp.from(now.toInstant().plusSeconds(86_400 * 30L)), now, UUID.randomUUID());
            UUID shop = UUID.randomUUID();
            jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                    + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Sharma Hair', 'Owner', "
                    + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, ?, ?)",
                    shop, now, now);
            jdbc.update("INSERT INTO shop_members (id, shop_id, user_id, role, created_at) VALUES (?, ?, ?, 'OWNER', ?)",
                    UUID.randomUUID(), shop, owner, now);
            UUID barber = UUID.randomUUID();
            jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                    + "VALUES (?, ?, 'Raju', true, 0, ?, ?)", barber, shop, now, now);
            UUID booking = UUID.randomUUID();
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, "
                    + "starts_at, ends_at, status, created_by, created_at, updated_at) VALUES (?, ?, ?, 'BOOKING', ?, "
                    + "'AB12CDE', '4827', ?, ?, 'CONFIRMED', ?, ?, ?)", booking, shop, barber, customer,
                    Timestamp.from(now.toInstant().plusSeconds(7200)), Timestamp.from(now.toInstant().plusSeconds(9000)),
                    customer, now, now);
            jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, send_at, status, "
                    + "attempts, next_try_at, created_at) VALUES (?, ?, 'PUSH', 'SALON_NEW_BOOKING', 't', 'b', ?, "
                    + "'SENT', 1, ?, ?)", UUID.randomUUID(), owner, now, now, now);

            flyway(ds, MigrationVersion.LATEST).migrate();

            Map<String, Object> after = jdbc.queryForMap("SELECT (SELECT count(*) FROM users) AS users, "
                    + "(SELECT count(*) FROM refresh_tokens) AS tokens, (SELECT status FROM shops) AS shop, "
                    + "(SELECT count(*) FROM shop_members) AS members, (SELECT status FROM appointments) AS booking, "
                    + "(SELECT change_xid FROM appointments) AS xid, (SELECT count(*) FROM notification_jobs) AS jobs, "
                    + "(SELECT count(*) FROM shop_invites) AS invites, (SELECT count(*) FROM salon_closings) AS closings, "
                    + "(SELECT count(*) FROM salon_message_purges) AS purges");
            assertThat(after).containsEntry("users", 2L).containsEntry("tokens", 1L).containsEntry("shop", "APPROVED")
                    .containsEntry("members", 1L).containsEntry("booking", "CONFIRMED").containsEntry("jobs", 1L)
                    .containsEntry("invites", 0L).containsEntry("closings", 0L).containsEntry("purges", 0L);
            assertThat(after.get("xid")).isNull();   // rows from before V21 carry no stamp
            // A write after the upgrade is stamped and moves the salon's counter at commit
            jdbc.update("UPDATE appointments SET updated_at = updated_at WHERE id = ?", booking);
            assertThat(jdbc.queryForObject("SELECT change_xid IS NOT NULL FROM appointments", Boolean.class)).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM salon_versions WHERE shop_id = ?", Long.class, shop))
                    .isEqualTo(1L);
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void existingAdminsBecomeFieldAgentsWithNoPincodesAndWaitingShopsStayUnassigned() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("29")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Timestamp now = Timestamp.from(Instant.parse("2026-11-08T04:30:00Z"));
            UUID boss = UUID.randomUUID();
            UUID fieldAdmin = UUID.randomUUID();
            UUID customer = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, name, admin, admin_role, created_at, updated_at) VALUES "
                    + "(?, '9000000001', 'Prem', true, 'SUPER_ADMIN', ?, ?), (?, '9000000002', 'Ravi', true, 'ADMIN', "
                    + "?, ?), (?, '9000000003', 'Sita', false, 'NONE', ?, ?)", boss, now, now, fieldAdmin, now, now,
                    customer, now, now);
            UUID shop = UUID.randomUUID();
            jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                    + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Raju Hair', 'Owner', "
                    + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'PENDING_VISIT', 'SALON', 0, ?, ?)",
                    shop, now, now);

            flyway(ds, MigrationVersion.LATEST).migrate();

            assertThat(jdbc.queryForList("SELECT admin_role || '/' || COALESCE(admin_designation, '-') FROM users "
                    + "ORDER BY phone", String.class)).containsExactly("SUPER_ADMIN/-", "ADMIN/FIELD_AGENT", "NONE/-");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_pincodes", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT assigned_admin_id IS NULL FROM shops", Boolean.class)).isTrue();
            // More than one super admin is allowed now
            jdbc.update("UPDATE users SET admin_role = 'SUPER_ADMIN', admin_designation = NULL WHERE id = ?",
                    fieldAdmin);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE admin_role = 'SUPER_ADMIN'", Long.class))
                    .isEqualTo(2L);
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void salonsGetOpeningHoursFromTheirBarbersAndServicesATwoWeekComeBackInterval() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("33")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Timestamp now = Timestamp.from(Instant.parse("2026-11-09T04:30:00Z"));
            UUID salon = UUID.randomUUID();
            UUID empty = UUID.randomUUID();
            for (UUID s : new UUID[] {salon, empty}) {
                jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                        + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Hair', 'Owner', "
                        + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, ?, ?)",
                        s, now, now);
            }
            UUID raju = UUID.randomUUID();
            UUID left = UUID.randomUUID();   // switched off: not counted (his hours are cut to fit if he comes back)
            jdbc.update("INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at) "
                    + "VALUES (?, ?, 'Raju', true, 0, ?, ?), (?, ?, 'Old', false, 0, ?, ?)", raju, salon, now, now,
                    left, salon, now, now);
            // Monday: Raju 10:00-14:00 and 15:00-20:00 → 10:00-20:00 (the one who left, 09:00-12:00, doesn't count)
            // Tuesday: Raju 11:00-19:00 → 11:00-19:00; the other days: nobody working → closed (the one who left
            // worked Sundays: customers mustn't see Sunday open with nobody to book)
            jdbc.update("INSERT INTO staff_hours (id, staff_id, weekday, start_min, end_min) VALUES "
                    + "(?, ?, 1, 600, 840), (?, ?, 1, 900, 1200), (?, ?, 1, 540, 720), (?, ?, 2, 660, 1140), "
                    + "(?, ?, 7, 480, 1320)",
                    UUID.randomUUID(), raju, UUID.randomUUID(), raju, UUID.randomUUID(), left, UUID.randomUUID(), raju,
                    UUID.randomUUID(), left);
            jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, "
                    + "active, sort_order, version, created_at, updated_at) VALUES (?, ?, 'Haircut', 30, 15000, false, "
                    + "true, 0, 0, ?, ?)", UUID.randomUUID(), salon, now, now);

            // A closed day made before: Raju's CLOSED block for 12 Nov (India day)
            UUID closure = UUID.randomUUID();
            UUID ownerUser = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, name, admin, admin_role, created_at, updated_at) VALUES (?, "
                    + "'9000000777', 'Owner', false, 'NONE', ?, ?)", ownerUser, now, now);
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, closure_id, starts_at, "
                    + "ends_at, status, created_by, created_at, updated_at) VALUES (?, ?, ?, 'BLOCK', 'CLOSED', ?, ?, ?, "
                    + "'BLOCKED', ?, ?, ?)", UUID.randomUUID(), salon, raju, closure,
                    Timestamp.from(Instant.parse("2026-11-11T18:30:00Z")),
                    Timestamp.from(Instant.parse("2026-11-12T18:30:00Z")), ownerUser, now, now);
            // A second closure id for that same day (shouldn't happen, but must not be left behind)
            jdbc.update("INSERT INTO appointments (id, shop_id, staff_id, kind, block_type, closure_id, starts_at, "
                    + "ends_at, status, created_by, created_at, updated_at) VALUES (?, ?, ?, 'BLOCK', 'CLOSED', ?, ?, ?, "
                    + "'BLOCKED', ?, ?, ?)", UUID.randomUUID(), salon, left, UUID.randomUUID(),
                    Timestamp.from(Instant.parse("2026-11-11T18:30:00Z")),
                    Timestamp.from(Instant.parse("2026-11-12T18:30:00Z")), ownerUser, now, now);

            flyway(ds, MigrationVersion.LATEST).migrate();

            // It is now the salon's one closed day, and every block of that day carries its id
            assertThat(jdbc.queryForObject("SELECT day::text FROM salon_closed_days WHERE shop_id = ?",
                    String.class, salon)).isEqualTo("2026-11-12");
            UUID day = jdbc.queryForObject("SELECT id FROM salon_closed_days WHERE shop_id = ?", UUID.class, salon);
            assertThat(jdbc.queryForList("SELECT DISTINCT closure_id FROM appointments WHERE shop_id = ? "
                    + "AND closure_id IS NOT NULL", UUID.class, salon)).containsExactly(day);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = "
                    + "'ix_appointments_shop_closures'", Long.class)).isZero();
            assertThat(jdbc.queryForList("SELECT weekday || ' ' || open_min || '-' || close_min FROM salon_hours "
                    + "WHERE shop_id = ? ORDER BY weekday", String.class, salon))
                    .containsExactly("1 600-1200", "2 660-1140");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM salon_hours WHERE shop_id = ?", Long.class, empty))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT return_after_days FROM salon_services", Integer.class))
                    .isEqualTo(14);
            assertThat(jdbc.queryForObject("SELECT registration_doc_type IS NULL FROM shops WHERE id = ?",
                    Boolean.class, salon)).isTrue();
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void registrationDocumentsGetTheirLicenceCheckOnlyATradeLicenceCounts() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("54")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Timestamp now = Timestamp.from(Instant.parse("2026-11-14T04:30:00Z"));
            UUID owner = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, admin, created_at, updated_at) VALUES (?, '9000000888', false, "
                    + "?, ?)", owner, now, now);
            UUID checkedLicence = UUID.randomUUID();
            UUID newLicence = UUID.randomUUID();
            UUID udyam = UUID.randomUUID();
            UUID none = UUID.randomUUID();
            UUID closed = UUID.randomUUID();
            for (UUID s : new UUID[] {checkedLicence, newLicence, udyam, none, closed}) {
                jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                        + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Hair', 'Owner', "
                        + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, ?, ?)",
                        s, now, now);
            }
            String[][] docs = {{checkedLicence.toString(), "TRADE_LICENCE", "now()"},
                    {newLicence.toString(), "TRADE_LICENCE", "NULL"}, {udyam.toString(), "UDYAM", "now()"},
                    {closed.toString(), "TRADE_LICENCE", "now()"}};
            for (String[] d : docs) {
                UUID shop = UUID.fromString(d[0]);
                UUID file = UUID.randomUUID();
                jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, "
                        + "uploaded_by, created_at) VALUES (?, ?, 'REG_DOC', ?, 'image/jpeg', 10, ?, ?, ?)", file, shop,
                        "test/" + file, file.toString().replace("-", "") + "0".repeat(32), owner, now);
                jdbc.update("UPDATE shops SET registration_doc_type = ?, registration_doc_file_id = ?, "
                        + "registration_doc_checked_at = " + d[2] + " WHERE id = ?", d[1], file, shop);
            }

            jdbc.update("UPDATE shops SET status = 'CLOSED' WHERE id = ?", closed);

            flyway(ds, MigrationVersion.LATEST).migrate();

            // A closed salon's document goes (its number must never block a new registration)
            assertThat(jdbc.queryForObject("SELECT registration_doc_file_id IS NULL AND licence_check_status IS NULL "
                    + "FROM shops WHERE id = ?", Boolean.class, closed)).isTrue();
            // Every trade licence is read again by the job (the field team's check gave no number or last day);
            // another kind no longer counts; no document, no check
            assertThat(jdbc.queryForList("SELECT licence_check_status || ' ' || coalesce(licence_check_reason, '-') "
                    + "|| ' ' || (registration_doc_checked_at IS NULL) || ' ' || (licence_check_due_at IS NOT NULL) "
                    + "FROM shops WHERE id IN (?, ?, ?) ORDER BY array_position(ARRAY[?, ?, ?]::uuid[], id)",
                    String.class, checkedLicence, newLicence, udyam, checkedLicence, newLicence, udyam))
                    .containsExactly("PENDING - true true", "PENDING - true true", "FAILED NOT_TRADE_LICENCE true false");
            assertThat(jdbc.queryForObject("SELECT licence_check_status IS NULL FROM shops WHERE id = ?",
                    Boolean.class, none)).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname IN "
                    + "('ix_shops_licence_due', 'ux_shops_licence_number', 'ix_shops_licence_expiry', "
                    + "'ix_shops_licence_follow_up')", Long.class)).isEqualTo(4L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = "
                    + "'ix_shops_registration_doc_to_check'", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT bool_and(convalidated) FROM pg_constraint WHERE conname LIKE "
                    + "'ck_shops_licence%'", Boolean.class)).isTrue();
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void licencesWronglyFailedAsNotReadAreCheckedAgain() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("58")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Timestamp now = Timestamp.from(Instant.parse("2026-11-14T11:30:00Z"));
            // due a day from the real clock (the migration compares with now()), so a check not re-queued stays waiting
            UUID owner = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, admin, created_at, updated_at) VALUES (?, '9000000777', false, "
                    + "?, ?)", owner, now, now);
            UUID notRead = UUID.randomUUID();
            UUID nameMismatch = UUID.randomUUID();
            UUID waiting = UUID.randomUUID();
            String[][] rows = {{notRead.toString(), "FAILED", "NOT_READ", "3"},
                    {nameMismatch.toString(), "FAILED", "NAME_MISMATCH", "0"}, {waiting.toString(), "PENDING", null, "2"}};
            for (String[] r : rows) {
                UUID shop = UUID.fromString(r[0]);
                jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                        + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Hair', 'Owner', "
                        + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, ?, ?)",
                        shop, now, now);
                UUID file = UUID.randomUUID();
                jdbc.update("INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, "
                        + "uploaded_by, created_at) VALUES (?, ?, 'REG_DOC', ?, 'image/jpeg', 10, ?, ?, ?)", file, shop,
                        "test/" + file, file.toString().replace("-", "") + "0".repeat(32), owner, now);
                jdbc.update("UPDATE shops SET registration_doc_type = 'TRADE_LICENCE', registration_doc_file_id = ?, "
                        + "licence_check_status = ?, licence_check_reason = ?, licence_check_unusable = ?, "
                        + "licence_check_attempts = 3, licence_check_due_at = ?, licence_check_since = ? WHERE id = ?",
                        file, r[1], r[2], Integer.parseInt(r[3]), Timestamp.from(Instant.now().plusSeconds(86_400)),
                        now, shop);
            }

            flyway(ds, MigrationVersion.LATEST).migrate();

            // Failed only because the reader asked in a way Sonnet 5.5 refuses: checked again from the start, now;
            // a real answer stays; a waiting check forgets the refusals it counted and is read now
            assertThat(jdbc.queryForList("SELECT licence_check_status || ' ' || coalesce(licence_check_reason, '-') "
                    + "|| ' ' || licence_check_unusable || ' ' || (licence_check_due_at <= now()) FROM shops "
                    + "WHERE id IN (?, ?, ?) ORDER BY array_position(ARRAY[?, ?, ?]::uuid[], id)", String.class,
                    notRead, nameMismatch, waiting, notRead, nameMismatch, waiting))
                    .containsExactly("PENDING - 0 true", "FAILED NAME_MISMATCH 0 false", "PENDING - 0 true");
            assertThat(jdbc.queryForObject("SELECT licence_check_attempts FROM shops WHERE id = ?", Integer.class,
                    notRead)).isZero();
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void serviceIconsRetiredInTheSecondSetBecomeTheirClosestPicture() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("62")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            Timestamp now = Timestamp.from(Instant.parse("2026-11-15T02:00:00Z"));
            UUID salon = UUID.randomUUID();
            jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                    + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Hair', 'Owner', "
                    + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, ?, ?)",
                    salon, now, now);
            Long rev = jdbc.queryForObject("INSERT INTO revinfo (revtstmp) VALUES (0) RETURNING rev", Long.class);
            String[][] saved = {{"Clean-up", "CLEANUP"}, {"Nail art", "NAIL_ART"}, {"Head massage", "MASSAGE"},
                    {"Champi", "MASSAGE"}, {"Body massage", "MASSAGE"}, {"Foot maalish", "MASSAGE"}, {"Hair trim", "HAIRCUT"}, {"Haircut", "HAIRCUT"},
                    {"Old", null}};
            for (int i = 0; i < saved.length; i++) {
                UUID id = UUID.randomUUID();
                jdbc.update("INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, "
                        + "active, sort_order, version, created_at, updated_at, icon) VALUES (?, ?, ?, 30, 15000, "
                        + "false, true, ?, 0, ?, ?, ?)", id, salon, saved[i][0], i, now, now, saved[i][1]);
                jdbc.update("INSERT INTO salon_services_aud (id, rev, revtype, shop_id, name, icon) VALUES (?, ?, 0, ?, "
                        + "?, ?)", id, rev, salon, saved[i][0], saved[i][1]);
            }
            Long setupBefore = jdbc.queryForObject("SELECT setup_version FROM salon_versions WHERE shop_id = ?",
                    Long.class, salon);

            flyway(ds, MigrationVersion.LATEST).migrate();

            // Clean-up's picture is the facial's now, nail art's the manicure's; a head massage or a trim saved with the
            // nearest picture the first set had gets its own; the others are as they were
            assertThat(jdbc.queryForList("SELECT coalesce(icon, '-') FROM salon_services ORDER BY sort_order",
                    String.class)).containsExactly("FACIAL", "MANICURE", "HEAD_MASSAGE", "HEAD_MASSAGE", "MASSAGE",
                    "MASSAGE", "TRIM", "HAIRCUT", "-");
            assertThat(jdbc.queryForList("SELECT DISTINCT icon FROM salon_services_aud WHERE icon IS NOT NULL ORDER BY 1",
                    String.class)).containsExactly("FACIAL", "HAIRCUT", "MANICURE", "MASSAGE");
            // The servers' setups reload (the pictures changed), the check is validated, a second-set name is saved and
            // a retired one refused by the database
            assertThat(jdbc.queryForObject("SELECT setup_version FROM salon_versions WHERE shop_id = ?", Long.class,
                    salon)).isGreaterThan(setupBefore);
            assertThat(jdbc.queryForObject("SELECT convalidated FROM pg_constraint WHERE conname = "
                    + "'ck_salon_services_icon'", Boolean.class)).isTrue();
            jdbc.update("UPDATE salon_services SET icon = 'BRAIDS' WHERE name = 'Old'");
            assertThatThrownBy(() -> jdbc.update("UPDATE salon_services SET icon = 'NAIL_ART' WHERE name = 'Old'"))
                    .hasMessageContaining("ck_salon_services_icon");
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void signInsAndMessagesMoveIntoWeeklyPartsKeepingEveryRowAndColumn() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("87")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            UUID person = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, name, admin, created_at, updated_at) VALUES (?, '9000000001', "
                    + "'P', false, now(), now())", person);
            UUID session = UUID.randomUUID();
            UUID next = UUID.randomUUID();
            // One sign-in from today (this week), one from two months ago (no week of its own)
            jdbc.update("INSERT INTO refresh_tokens (id, user_id, token_hash, device, created_at, expires_at, "
                    + "revoked_at, revoke_reason, replaced_by, session_id) VALUES (?, ?, 'now', 'Pixel', now(), "
                    + "now() + interval '30 days', now(), 'ROTATED', ?, ?)", UUID.randomUUID(), person, next, session);
            jdbc.update("INSERT INTO refresh_tokens (id, user_id, token_hash, created_at, expires_at) VALUES "
                    + "(?, ?, 'old', now() - interval '60 days', now() - interval '30 days')", UUID.randomUUID(),
                    person);
            jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, ref_id, title, body, url, "
                    + "sms_variables, send_at, status, attempts, next_try_at, created_at, finished_at, read_at, "
                    + "about_user_id) VALUES (?, ?, 'PUSH', 'BOOKING_CONFIRMED', ?, 'T', 'B', '/b', NULL, now(), "
                    + "'SENT', 1, now(), now(), now(), now(), ?)", UUID.randomUUID(), person, session, person);
            jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, sms_variables, "
                    + "send_at, status, attempts, next_try_at, created_at) VALUES (?, ?, 'SMS', 'BOOKING_REMINDER', "
                    + "'', '', 'A=1', now(), 'PENDING', 0, now(), now() - interval '60 days')", UUID.randomUUID(),
                    person);

            flyway(ds, MigrationVersion.LATEST).migrate();

            // Today's rows are in this week's part, the old ones in the default part; nothing lost on the way
            String week = jdbc.queryForObject("SELECT to_char(date_trunc('week', now() AT TIME ZONE 'UTC'), "
                    + "'YYYYMMDD')", String.class);
            assertThat(jdbc.queryForList("SELECT token_hash || ' ' || tableoid::regclass FROM refresh_tokens "
                    + "ORDER BY 1", String.class)).containsExactly("now refresh_tokens_w" + week,
                    "old refresh_tokens_default");
            assertThat(jdbc.queryForList("SELECT channel || ' ' || tableoid::regclass FROM notification_jobs "
                    + "ORDER BY 1", String.class)).containsExactly("PUSH notification_jobs_w" + week,
                    "SMS notification_jobs_default");
            Map<String, Object> token = jdbc.queryForMap("SELECT device, revoke_reason, replaced_by, session_id "
                    + "FROM refresh_tokens WHERE token_hash = 'now'");
            assertThat(token).containsEntry("device", "Pixel").containsEntry("revoke_reason", "ROTATED")
                    .containsEntry("replaced_by", next).containsEntry("session_id", session);
            Map<String, Object> message = jdbc.queryForMap("SELECT url, ref_id, about_user_id, read_at IS NOT NULL "
                    + "AS read FROM notification_jobs WHERE channel = 'PUSH'");
            assertThat(message).containsEntry("url", "/b").containsEntry("ref_id", session)
                    .containsEntry("about_user_id", person).containsEntry("read", true);
            // This week and the next 4 have parts
            assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_inherits WHERE inhparent = "
                    + "'refresh_tokens'::regclass", Integer.class)).isEqualTo(1 + 5);
            // The rules still hold: a reason must come with an end, and the user must exist
            assertThatThrownBy(() -> jdbc.update("INSERT INTO refresh_tokens (id, user_id, token_hash, created_at, "
                    + "expires_at, revoke_reason) VALUES (?, ?, 'x', now(), now(), 'ROTATED')", UUID.randomUUID(),
                    person)).hasMessageContaining("refresh_tokens");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, "
                    + "body, send_at, status, attempts, next_try_at, created_at) VALUES (?, ?, 'PUSH', 'X', '', '', "
                    + "now(), 'PENDING', 0, now(), now())", UUID.randomUUID(), UUID.randomUUID()))
                    .hasMessageContaining("notification_jobs");
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void savedBrowsersBecomeWebDevicesOnlyAnAppMayHaveNoKeysAndSalonsGetTheInAppColumns() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("88")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            UUID person = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, name, admin, created_at, updated_at) VALUES (?, '9000000001', "
                    + "'P', false, now(), now())", person);
            jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, created_at) VALUES (?, "
                    + "?, 'https://fcm.googleapis.com/fcm/send/a', 'key', 'secret', now())", UUID.randomUUID(), person);
            // A salon paying on the website before the app (V90 adds the in-app columns beside its row)
            UUID shop = UUID.randomUUID();
            jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                    + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Raju Hair', 'Owner', "
                    + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, now(), "
                    + "now())", shop);
            jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, paid_until, bookable_until, "
                    + "razorpay_subscription_id, razorpay_status, created_at, updated_at) VALUES (?, now(), "
                    + "now() + INTERVAL '30 days', now() + INTERVAL '34 days', 'sub_OLD', 'ACTIVE', now(), now())",
                    shop);

            flyway(ds, MigrationVersion.LATEST).migrate();

            // The salon's row: as it was, with no Google Play purchase, nothing reported, nothing to acknowledge
            assertThat(jdbc.queryForObject("SELECT razorpay_status || ' ' || play_auto_renewing || ' ' "
                    + "|| play_acknowledged || ' ' || (play_purchase_token IS NULL) || ' ' "
                    + "|| (app_billing_token IS NULL) FROM salon_subscriptions", String.class))
                    .isEqualTo("ACTIVE false false true true");
            // One salon per Google purchase; the first report of a subscription carries the token, the later ones don't
            jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = 'gp-1'");
            UUID other = UUID.randomUUID();
            jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                    + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Other', 'Owner', "
                    + "'Shop 5', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, now(), "
                    + "now())", other);
            jdbc.update("INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, created_at, "
                    + "updated_at) VALUES (?, now(), now(), now(), now())", other);
            assertThatThrownBy(() -> jdbc.update("UPDATE salon_subscriptions SET play_purchase_token = 'gp-1' "
                    + "WHERE shop_id = ?", other)).hasMessageContaining("ux_salon_subscriptions_play_token");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO play_external_transactions (id, payment_id, shop_id, "
                    + "razorpay_subscription_id, amount_paise, transaction_time, tax_state, next_try_at, created_at) "
                    + "VALUES ('s-x', 'pay_x', ?, 'sub_x', 50000, now(), 'TELANGANA', now(), now())", shop))
                    .hasMessageContaining("ck_play_external_first");

            // The browser saved before is a WEB device with its keys, the check is validated
            assertThat(jdbc.queryForObject("SELECT kind || ' ' || p256dh || ' ' || auth FROM push_subscriptions",
                    String.class)).isEqualTo("WEB key secret");
            assertThat(jdbc.queryForObject("SELECT convalidated FROM pg_constraint WHERE conname = "
                    + "'ck_push_subscriptions_kind'", Boolean.class)).isTrue();
            // An app without keys is fine; a browser without keys, or an app with them, is refused
            jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, kind, created_at) VALUES (?, ?, "
                    + "'app-token', 'APP', now())", UUID.randomUUID(), person);
            assertThatThrownBy(() -> jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, created_at) "
                    + "VALUES (?, ?, 'https://fcm.googleapis.com/fcm/send/b', now())", UUID.randomUUID(), person))
                    .hasMessageContaining("ck_push_subscriptions_kind");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, "
                    + "kind, created_at) VALUES (?, ?, 'other-token', 'k', 'a', 'APP', now())", UUID.randomUUID(),
                    person)).hasMessageContaining("ck_push_subscriptions_kind");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO push_subscriptions (id, user_id, endpoint, kind, "
                    + "created_at) VALUES (?, ?, 'third-token', 'IOS', now())", UUID.randomUUID(), person))
                    .hasMessageContaining("ck_push_subscriptions_kind");
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void theTeamsLoggedChangesStayAndBothAppsStartWithNoUpdateRules() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("91")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            UUID boss = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, name, admin, created_at, updated_at) VALUES (?, '9000000001', "
                    + "'Prem', true, now(), now())", boss);
            for (String event : new String[] {"ADMIN_ADDED", "ADMIN_EDITED", "TEST_EMAIL_ADDED", "TEST_MODE_OFF"}) {
                jdbc.update("INSERT INTO admin_events (id, at, by_user, event) VALUES (?, now(), ?, ?)",
                        UUID.randomUUID(), boss, event);
            }

            flyway(ds, MigrationVersion.LATEST).migrate();

            // Every logged change is still there; the App releases page's changes are logged too, nothing else is
            assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_events", Integer.class)).isEqualTo(4);
            jdbc.update("INSERT INTO admin_events (id, at, by_user, event) VALUES (?, now(), ?, 'APP_RELEASE_PULLED')",
                    UUID.randomUUID(), boss);
            assertThatThrownBy(() -> jdbc.update("INSERT INTO admin_events (id, at, by_user, event) VALUES (?, now(), "
                    + "?, 'SOMETHING_ELSE')", UUID.randomUUID(), boss)).hasMessageContaining("admin_events_event_check");
            // Both apps, nobody made to update, no version approved yet (no Play Store phone gets screen updates)
            assertThat(jdbc.queryForList("SELECT app || ' ' || coalesce(min_version_code, 0) || ' ' "
                    + "|| coalesce(store_version_code, 0) FROM app_update_settings ORDER BY app", String.class))
                    .containsExactly("customer 0 0", "partner 0 0");
            // A build once per app; another app may have the same number
            jdbc.update("INSERT INTO app_releases (id, app, build, native_level, version_name, commit_sha, size_bytes, "
                    + "checksum, session_key, storage_key, status, created_at) VALUES (?, 'partner', 5, 1, '1', 'abc1234', "
                    + "10, 'c', 's', 'k1', 'LIVE', now())", UUID.randomUUID());
            jdbc.update("INSERT INTO app_releases (id, app, build, native_level, version_name, commit_sha, size_bytes, "
                    + "checksum, session_key, storage_key, status, created_at) VALUES (?, 'customer', 5, 1, '1', "
                    + "'abc1234', 10, 'c', 's', 'k2', 'LIVE', now())", UUID.randomUUID());
            assertThatThrownBy(() -> jdbc.update("INSERT INTO app_releases (id, app, build, native_level, version_name, "
                    + "commit_sha, size_bytes, checksum, session_key, storage_key, status, created_at) VALUES (?, "
                    + "'partner', 5, 1, '1', 'abc1234', 10, 'c', 's', 'k3', 'LIVE', now())", UUID.randomUUID()))
                    .hasMessageContaining("app_releases_app_build_key");
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void offersSentInTheWeekBeforeCountForOneAWeek() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("286")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            UUID shop = UUID.randomUUID();
            jdbc.update("INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, "
                    + "longitude, status, type, version, created_at, updated_at) VALUES (?, 'Sharma Hair', 'Owner', "
                    + "'Shop 4', 'Kondapur', 'Hyderabad', '500084', 17.465, 78.364, 'APPROVED', 'SALON', 0, now(), "
                    + "now())", shop);
            // Told 2 days ago (twice), told 10 days ago, stopped before it went
            String[] cases = {"2 days SENT", "10 days SENT", "2 days CANCELLED"};
            UUID[] people = new UUID[cases.length];
            for (int i = 0; i < cases.length; i++) {
                people[i] = UUID.randomUUID();
                jdbc.update("INSERT INTO users (id, phone, name, admin, created_at, updated_at) VALUES (?, ?, 'P', false, "
                        + "now(), now())", people[i], "900000000" + (i + 1));
                String[] c = cases[i].split(" ", 3);
                for (int n = 0; n < 2; n++) {
                    UUID offer = UUID.randomUUID();
                    jdbc.update("INSERT INTO salon_offers (id, shop_id, percent_off, all_services, starts_on, ends_on, "
                            + "notified, created_by, created_at) VALUES (?, ?, 20, true, current_date, current_date, 1, ?, "
                            + "now())", offer, shop, people[i]);
                    jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, ref_id, title, body, url, "
                            + "send_at, status, attempts, next_try_at, created_at, finished_at) SELECT ?, ?, 'PUSH', "
                            + "'BOOKING_OFFER', ?, 'T', 'B', '/x', t, ?, 1, t, t, t FROM (SELECT now() - ?::interval AS t) x",
                            UUID.randomUUID(), people[i], offer, c[2], c[0] + " " + c[1]);
                }
            }
            flyway(ds, MigrationVersion.LATEST).migrate();
            assertThat(jdbc.queryForList("SELECT user_id FROM salon_message_turns WHERE shop_id = ? AND last_on = "
                    + "((now() - INTERVAL '2 days') AT TIME ZONE 'Asia/Kolkata')::date", UUID.class, shop))
                    .containsExactly(people[0]);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM salon_message_turns", Integer.class)).isEqualTo(1);
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    @Test
    void messagesTheListsDidntShowAppearAsReadAndLaterOnesUnread() {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        String url = TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(url, TestContainers.DB_USER,
                TestContainers.DB_PASSWORD);
        try {
            flyway(ds, MigrationVersion.fromVersion("334")).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            UUID who = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, phone, name, admin, created_at, updated_at) VALUES (?, '9000000001', 'P', false, now(), now())", who);
            for (String type : List.of("SUBSCRIPTION_ENDED", "PLAN_CHANGE_REMIND", "CANT_FIND_ANSWERED", "STRIKE_REMOVED", "ACCOUNT_MOVED",
                    "EMAIL_ADDED", "SALON_NEW_BOOKING", "BOOKING_CONFIRMED", "SHOP_APPROVED")) {
                message(jdbc, who, type, "SENT", "-2 days");
            }
            message(jdbc, who, "CANT_FIND_NO_ANSWER", "PENDING", "3 minutes");   // not told yet
            flyway(ds, MigrationVersion.LATEST).migrate();
            assertThat(jdbc.queryForList("SELECT type FROM notification_jobs WHERE read_at IS NULL", String.class)).containsExactlyInAnyOrder(
                    "SALON_NEW_BOOKING", "BOOKING_CONFIRMED", "SHOP_APPROVED", "CANT_FIND_NO_ANSWER");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_jobs", Integer.class)).as("none is taken away").isEqualTo(10);
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        }
    }

    private static void message(JdbcTemplate jdbc, UUID who, String type, String status, String when) {
        jdbc.update("INSERT INTO notification_jobs (id, user_id, channel, type, title, body, send_at, status, attempts, next_try_at, created_at) "
                + "SELECT gen_random_uuid(), ?, 'PUSH', ?, 'T', 'B', t, ?, 1, t, now() FROM (SELECT now() + ?::interval AS t) x", who, type, status, when);
    }

    /** What the version before this round's main (b46b998e) has of the repeatable migrations; its data isn't needed here. */
    public static class R__India_places extends BaseJavaMigration {
        @Override
        public Integer getChecksum() {
            return 1;
        }

        @Override
        public void migrate(Context context) {
            // the older version loads its own files again
        }
    }

    /** A repeatable migration the older version doesn't know. */
    public static class R__Of_a_newer_version extends R__India_places {
    }

    /**
     * Siddharth's S5: main is reverted after this round went out, and the Migrate job (or a server that migrates at its start) runs the
     * older version on the newer database. Newer numbers are left alone; an unknown repeatable migration would be refused, so there is none.
     */
    @Test
    void theVersionBeforeStillMigratesADatabaseOfThisOne() throws Exception {
        String name = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(TestContainers.jdbcUrl(),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD));
        admin.execute("CREATE DATABASE " + name);
        DriverManagerDataSource ds = new DriverManagerDataSource(TestContainers.jdbcUrl().replaceAll("/[^/]+$", "/" + name),
                TestContainers.DB_USER, TestContainers.DB_PASSWORD);
        Path files = Files.createTempDirectory("older-version");
        try {
            for (Resource sql : new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*.sql")) {
                String file = sql.getFilename();
                if (Integer.parseInt(file.substring(1, file.indexOf("__"))) <= 297) {
                    Files.write(files.resolve(file), sql.getContentAsByteArray());
                }
            }
            flyway(ds, MigrationVersion.LATEST).migrate();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM city_pincodes", Integer.class)).as("filled").isGreaterThan(19_000);
            assertThat(jdbc.queryForList("SELECT script FROM flyway_schema_history WHERE version IS NULL", String.class))
                    .as("what older versions know").containsExactly("db.migration.R__India_places");

            older(ds, files).migrate();
            flyway(ds, MigrationVersion.LATEST).migrate();   // and forward again

            older(ds, files, new R__Of_a_newer_version()).migrate();
            assertThatThrownBy(() -> older(ds, files).migrate()).as("why there must be none of its own")
                    .isInstanceOf(org.flywaydb.core.api.FlywayException.class).hasMessageContaining("not resolved locally");
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            FileSystemUtils.deleteRecursively(files);
        }
    }

    private static Flyway older(DriverManagerDataSource ds, Path files, BaseJavaMigration... more) {
        List<JavaMigration> repeatable = new ArrayList<>(List.of(more));
        repeatable.add(new R__India_places());
        return Flyway.configure().dataSource(ds).locations("filesystem:" + files).javaMigrations(repeatable.toArray(JavaMigration[]::new))
                .mixed(true).initSql("SET statement_timeout = 0")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load();
    }

    /** As the app runs Flyway (application.properties): mixed files, no transactional lock, no statement limit. */
    private static Flyway flyway(DriverManagerDataSource ds, MigrationVersion target) {
        return Flyway.configure().dataSource(ds).locations("classpath:db/migration").target(target).mixed(true)
                .initSql("SET statement_timeout = 0")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load();
    }
}
