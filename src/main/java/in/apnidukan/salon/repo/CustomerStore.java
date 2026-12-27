package in.apnidukan.salon.repo;

import in.apnidukan.common.config.ReadCopy;
import in.apnidukan.salon.domain.CustomerFilter;
import in.apnidukan.salon.domain.SalonTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The salon's customers, worked out from its completed visits (appointments with status COMPLETED, their
 * appointment_services and salon_staff), and the walk_in_contacts table (V118).
 *
 * <p>Who a customer is: an online booking's customer_id; a walk-in's phone number when one was typed; else the walk-in's
 * typed name (trimmed, case ignored, so the same name may be two people). Walk-ins with neither are only counted.
 * A walk-in who later books on Clozest is two customers (their account and their number): joining them is not built.
 * Each customer's id is the id of their first completed visit: it carries no phone or name in a URL, and stays the
 * same as visits are added. It changes only if an even earlier visit of theirs completes later (a walk-in left in the
 * chair overnight, ended by the automatic end) or that first visit leaves the group: an old id then answers 404 or
 * the same customer, never someone else's visits (the id is always looked up again in this salon).
 *
 * <p>Load (measured on Postgres 16, 1.5 million other completed visits and 1.6 million service rows in the tables,
 * 500,000 other walk-in numbers; warm, the second run of each): the list is one statement over one salon's completed
 * visits, read by ix_appointments_shop_completed (V119) as an index-only scan, each visit's services by
 * appointment_services' key, then grouped: 7 ms for a salon with 1,500 completed visits, 0.5 to 1.0 s for one with
 * 60,000 (55 a day for 3 years; that cost is the 60,000 service lookups, and depends on the plan Postgres picks). One walk-in customer by number: 0.5 ms (the
 * number's rows by ix_walk_in_contacts_shop_phone, this salon only), their visits 0.3 ms; an online customer 0.4 ms
 * (ix_appointments_customer); a walk-in by name 6 ms (the salon's completed visits, filtered). Read from the read
 * copy when there is one (ReadCopy): the list may be a moment behind, which is fine for a visit that ended. Lists are
 * held to a few at a time per server (SalonCustomers' bulkhead).
 */
@Repository
public class CustomerStore {

    /**
     * A customer as the list shows them.
     * @param id            their first completed visit's id (see the class comment for when it changes)
     * @param customerId    an online customer's user id; null for a walk-in
     * @param name          the account's name now (null once the account was deleted or never had one), or the
     *                      walk-in's latest typed name (null for a number without a name)
     * @param userPhone     an online customer's phone number now (null once deleted); shown to the owner only
     * @param walkInPhone   the latest number typed for this walk-in customer
     * @param usual         their usual services' names now, most frequent first (at most 2)
     */
    public record Customer(UUID id, UUID customerId, String name, String userPhone, String walkInPhone, int visits,
                           Instant firstVisitAt, Instant lastVisitAt, List<String> usual, boolean regular,
                           boolean fresh, boolean away) {

        public Customer {
            usual = List.copyOf(usual);
        }

        public boolean walkIn() {
            return customerId == null;
        }
    }

    /** How many customers each chip has (with the search applied), and the visits of walk-ins without a name. */
    /** due: how many are due (CustomerFilter.DUE), on the DUE list only; else null. */
    public record Counts(int all, int regular, int fresh, int away, int unnamedWalkInVisits, Integer due) {
    }

    public record Page(Counts counts, List<Customer> items) {

        public Page {
            items = List.copyOf(items);
        }
    }

    /** Who a customer is (see the class comment): exactly one of the three is set. */
    public record Key(UUID customerId, String phone, String name) {
    }

    /** A walk-in's number and whether that customer said yes to WhatsApp then. */
    public record Contact(String phone, boolean whatsappOk) {
    }

    /** One completed visit. */
    public record Visit(UUID id, Instant at, List<String> services, String barber) {

        public Visit {
            services = List.copyOf(services);
        }
    }

    // ---------- the statements (constants only: what the owner typed is always a parameter) ----------

    /**
     * The salon's completed visits, each with its customer's key (null: a walk-in with no name and no number). Also
     * read by DashboardStore, so the Dashboard's customers are the same people as on Customers.
     */
    static final String VISITS_WITH_KEYS = """
            n AS (SELECT ?::timestamptz AS now_at),
            v AS (
                SELECT a.id, a.starts_at, a.customer_id, a.guest_name, w.phone,
                       CASE WHEN a.kind = 'BOOKING' THEN 'u' || a.customer_id::text
                            WHEN w.phone IS NOT NULL THEN 'p' || w.phone
                            WHEN btrim(coalesce(a.guest_name, '')) <> '' THEN 'n' || lower(btrim(a.guest_name))
                       END AS k,
                       ARRAY(SELECT s.service_id FROM appointment_services s WHERE s.appointment_id = a.id) AS svc
                FROM appointments a
                LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id AND w.shop_id = a.shop_id
                WHERE a.shop_id = ? AND a.status = 'COMPLETED'
            """;

    /** The customers of the visits in v, with their rules worked out (CustomerFilter). Also read by DashboardStore. */
    static final String CUSTOMERS = "), "
            + "g AS ("
            + " SELECT k, count(*) AS visits, min(starts_at) AS first_at, max(starts_at) AS last_at,"
            + " (array_agg(id ORDER BY starts_at, id))[1] AS ref_id,"
            + " (array_agg(id ORDER BY starts_at DESC, id DESC))[1] AS last_id,"
            + " (array_agg(customer_id) FILTER (WHERE customer_id IS NOT NULL))[1] AS customer_id,"
            + " (array_agg(btrim(guest_name) ORDER BY starts_at DESC, id DESC)"
            + " FILTER (WHERE btrim(coalesce(guest_name, '')) <> ''))[1] AS guest_name,"
            + " (array_agg(phone ORDER BY starts_at DESC, id DESC) FILTER (WHERE phone IS NOT NULL))[1]"
            + " AS walk_in_phone"
            + " FROM v WHERE k IS NOT NULL GROUP BY k"
            + "), "
            // How often each customer had each service, and when last (the services were read with each visit, by
            // its key, so this is no second join over the services table)
            + "sv AS ("
            + " SELECT v.k, x.service_id, count(*) AS times, max(v.starts_at) AS latest"
            + " FROM v CROSS JOIN LATERAL unnest(v.svc) AS x(service_id)"
            + " WHERE v.k IS NOT NULL GROUP BY v.k, x.service_id"
            + "), "
            // Their usual services (the most frequent, the latest first on a tie) and the shortest come-back interval
            + "usual AS ("
            + " SELECT u.k, array_agg(ss.name ORDER BY u.r) AS names,"
            + " min(ss.return_after_days) FILTER (WHERE ss.return_after_days > 0) AS come_back_days"
            + " FROM (SELECT k, service_id,"
            + " row_number() OVER (PARTITION BY k ORDER BY times DESC, latest DESC, service_id) AS r FROM sv) u"
            + " JOIN salon_services ss ON ss.id = u.service_id AND ss.shop_id = ?"
            + " WHERE u.r <= " + CustomerFilter.USUAL_SERVICES
            + " GROUP BY u.k"
            + "), "
            + "c AS ("
            + " SELECT g.k, g.ref_id, g.last_id, g.visits, g.first_at, g.last_at, g.customer_id, g.walk_in_phone,"
            + " CASE WHEN g.customer_id IS NULL THEN g.guest_name ELSE p.name END AS name,"
            + " p.phone AS user_phone, coalesce(u.names, '{}') AS usual,"
            + " g.visits >= " + CustomerFilter.REGULAR_VISITS + " AS regular,"
            + " g.first_at >= n.now_at - interval '" + CustomerFilter.NEW_DAYS + " days' AS fresh,"
            + " g.last_at < n.now_at - make_interval(days => coalesce(u.come_back_days, "
            + CustomerFilter.AWAY_DEFAULT_DAYS + ")) AS away"
            + " FROM g CROSS JOIN n"
            + " LEFT JOIN usual u ON u.k = g.k"
            + " LEFT JOIN users p ON p.id = g.customer_id"
            + ") ";

    /**
     * A page of the list with the counts. Parameters: now, shop, shop (its services), search (null: none) twice,
     * filter four times, after last visit twice and after id (null on the first page), page size.
     */
    private static final String LIST = "WITH " + VISITS_WITH_KEYS + CUSTOMERS + """
            , f AS (
                SELECT * FROM c WHERE ?::text IS NULL OR strpos(lower(name), lower(?::text)) > 0
            ),
            t AS (
                SELECT count(*) AS n_all, count(*) FILTER (WHERE regular) AS n_regular,
                       count(*) FILTER (WHERE fresh) AS n_new, count(*) FILTER (WHERE away) AS n_away,
                       (SELECT count(*) FROM v WHERE k IS NULL) AS n_unnamed
                FROM f
            )
            SELECT t.*, p.* FROM t LEFT JOIN LATERAL (
                SELECT * FROM f
                WHERE (?::text = 'ALL' OR (?::text = 'REGULAR' AND regular) OR (?::text = 'NEW' AND fresh)
                       OR (?::text = 'AWAY' AND away))
                  AND (?::timestamptz IS NULL OR (last_at, ref_id) < (?::timestamptz, ?::uuid))
                ORDER BY last_at DESC, ref_id DESC
                LIMIT ?
            ) p ON true
            """;

    /**
     * The keys (as in VISITS_WITH_KEYS) of the customers with a booking or a walk-in kept for later still to come, or
     * in the chair now (IN_SERVICE, even past its planned end): not due. Also read by DashboardStore's Due. Parameter:
     * shop (now comes from n).
     */
    static final String UPCOMING_KEYS = """
            up AS (
                SELECT DISTINCT CASE WHEN a.kind = 'BOOKING' THEN 'u' || a.customer_id::text
                            WHEN w.phone IS NOT NULL THEN 'p' || w.phone
                            WHEN btrim(coalesce(a.guest_name, '')) <> '' THEN 'n' || lower(btrim(a.guest_name))
                       END AS k
                FROM appointments a
                LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id AND w.shop_id = a.shop_id
                WHERE a.shop_id = ? AND a.kind <> 'BLOCK'
                  AND (a.status = 'IN_SERVICE' OR (a.status = 'CONFIRMED' AND a.ends_at > (SELECT now_at FROM n)))
            )
            """;

    /**
     * The day a customer whose last visit is {@code a} (its walk-in contact {@code w} joined LEFT) is due, as their
     * come-back reminder works it out: on Grow and Pro (the one parameter, true) their own usual gap when they have one
     * (VisitFollowUpStore.ownGapAt: 3+ visit days at the salon, the median of the last up to 5 gaps, kept within 7 to
     * 180 days, after the visit's India date), else the services' (the visit's India end date plus the shortest
     * non-zero come-back interval of its services); null when every service of it has 0 ("no reminder": nobody is
     * due, own gap included). Online customers and walk-ins with a number have an own gap, as their reminders do; a
     * walk-in known only by name keeps the services' days. Also read by DashboardStore's Due.
     */
    static final String DUE_ON = "coalesce(CASE WHEN ?::boolean THEN date((CASE WHEN a.kind = 'BOOKING' THEN "
            + VisitFollowUpStore.ownGapAt(VisitFollowUpStore.BOOKING_VISITS) + " WHEN w.phone IS NOT NULL THEN "
            + VisitFollowUpStore.ownGapAt(VisitFollowUpStore.WALK_IN_VISITS) + " END) AT TIME ZONE 'Asia/Kolkata') END, "
            + "(SELECT date(a.ends_at AT TIME ZONE 'Asia/Kolkata') + min(ss.return_after_days) "
            + "FROM appointment_services aps JOIN salon_services ss ON ss.id = aps.service_id "
            + "WHERE aps.appointment_id = a.id AND ss.return_after_days > 0))";

    /**
     * The DUE list (CustomerFilter.DUE): as LIST, with the chips' counts the same, but the page holds only those due
     * in the days given, and their count. The due day ({@link #DUE_ON}) is worked out once per customer (a LATERAL on
     * their last visit, by key; its OFFSET 0 keeps Postgres from pulling it up into a hash join over every completed
     * visit, which ran the own-gap subplan once per visit: 16.9 s against 1.06 s on a 60k-visit salon); a customer whose last visit has no come-back interval is never due.
     * Parameters: now, shop, shop (its services), search twice, shop (still to come), own gap (Grow and Pro), first
     * day, last day, after last visit twice and after id (null on the first page), page size.
     */
    static final String LIST_DUE = "WITH " + VISITS_WITH_KEYS + CUSTOMERS + """
            , f AS (
                SELECT * FROM c WHERE ?::text IS NULL OR strpos(lower(name), lower(?::text)) > 0
            ),
            """ + UPCOMING_KEYS + """
            , fd AS (
                SELECT f.* FROM f
                CROSS JOIN LATERAL (
                    SELECT
                    """ + DUE_ON + """
                         AS due_on
                    FROM appointments a
                    LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id AND w.shop_id = a.shop_id
                    WHERE a.id = f.last_id
                    OFFSET 0
                ) d
                WHERE NOT EXISTS (SELECT 1 FROM up WHERE up.k = f.k)
                  AND d.due_on BETWEEN ?::date AND ?::date
            ),
            t AS (
                SELECT count(*) AS n_all, count(*) FILTER (WHERE regular) AS n_regular,
                       count(*) FILTER (WHERE fresh) AS n_new, count(*) FILTER (WHERE away) AS n_away,
                       (SELECT count(*) FROM v WHERE k IS NULL) AS n_unnamed, (SELECT count(*) FROM fd) AS n_due
                FROM f
            )
            SELECT t.*, p.* FROM t LEFT JOIN LATERAL (
                SELECT * FROM fd
                WHERE (?::timestamptz IS NULL OR (last_at, ref_id) < (?::timestamptz, ?::uuid))
                ORDER BY last_at DESC, ref_id DESC
                LIMIT ?
            ) p ON true
            """;

    private static final String ONE_ONLINE ="WITH " + VISITS_WITH_KEYS
            + " AND a.kind = 'BOOKING' AND a.customer_id = ?" + CUSTOMERS + "SELECT * FROM c";
    private static final String ONE_BY_PHONE = "WITH " + VISITS_WITH_KEYS
            + " AND a.kind = 'WALK_IN' AND w.shop_id = a.shop_id AND w.phone = ?" + CUSTOMERS + "SELECT * FROM c";
    private static final String ONE_BY_NAME = "WITH " + VISITS_WITH_KEYS
            + " AND a.kind = 'WALK_IN' AND w.phone IS NULL AND lower(btrim(a.guest_name)) = lower(btrim(?))" + CUSTOMERS
            + "SELECT * FROM c";

    /** The visits of one customer, newest first, after the cursor. */
    private static final String VISITS_BASE = """
            SELECT a.id, a.starts_at, st.name AS barber,
                   ARRAY(SELECT s.name FROM appointment_services s WHERE s.appointment_id = a.id ORDER BY s.position)
                       AS services
            FROM appointments a
            LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id AND w.shop_id = a.shop_id
            LEFT JOIN salon_staff st ON st.id = a.staff_id
            WHERE a.shop_id = ? AND a.status = 'COMPLETED'
            """;
    private static final String VISITS_PAGE = """
             AND (?::timestamptz IS NULL OR (a.starts_at, a.id) < (?::timestamptz, ?::uuid))
            ORDER BY a.starts_at DESC, a.id DESC
            LIMIT ?
            """;
    private static final String VISITS_ONLINE = VISITS_BASE + " AND a.kind = 'BOOKING' AND a.customer_id = ?"
            + VISITS_PAGE;
    private static final String VISITS_BY_PHONE = VISITS_BASE
            + " AND a.kind = 'WALK_IN' AND w.shop_id = a.shop_id AND w.phone = ?"
            + VISITS_PAGE;
    private static final String VISITS_BY_NAME = VISITS_BASE
            + " AND a.kind = 'WALK_IN' AND w.phone IS NULL AND lower(btrim(a.guest_name)) = lower(btrim(?))" + VISITS_PAGE;

    private final JdbcTemplate main;
    private final ReadCopy reads;

    public CustomerStore(JdbcTemplate main, ReadCopy reads) {
        this.main = main;
        this.reads = reads;
    }

    /**
     * One page of the salon's customers, latest visit first, with the counts per chip (the search applied to both).
     *
     * @param search   part of a name, any case (null: everyone)
     * @param afterAt  the last item's lastVisitAt (null on the first page), with afterId its id
     * @param ownGap   the DUE list uses the customers' own usual gap (Grow and Pro: {@link #DUE_ON})
     */
    public Page page(UUID shopId, Instant now, String search, CustomerFilter filter, Instant afterAt, UUID afterId,
                     int size, boolean ownGap) {
        return reads.read(jdbc -> {
            List<Customer> items = new ArrayList<>();
            Counts[] counts = new Counts[1];
            boolean due = filter == CustomerFilter.DUE;
            LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
            jdbc.query(due ? LIST_DUE : LIST, ps -> {
                int i = 0;
                ps.setObject(++i, at(now));
                ps.setObject(++i, shopId);
                ps.setObject(++i, shopId);   // its services
                ps.setString(++i, search);
                ps.setString(++i, search);
                if (due) {
                    ps.setObject(++i, shopId);   // still to come
                    ps.setBoolean(++i, ownGap);
                    ps.setObject(++i, today);
                    ps.setObject(++i, today.plusDays(CustomerFilter.DUE_DAYS - 1L));
                } else {
                    for (int n = 0; n < 4; n++) {
                        ps.setString(++i, filter.name());
                    }
                }
                ps.setObject(++i, at(afterAt));
                ps.setObject(++i, at(afterAt));
                ps.setObject(++i, afterId);
                ps.setInt(++i, size);
            }, rs -> {
                if (counts[0] == null) {
                    counts[0] = new Counts(rs.getInt("n_all"), rs.getInt("n_regular"), rs.getInt("n_new"),
                            rs.getInt("n_away"), rs.getInt("n_unnamed"), due ? rs.getInt("n_due") : null);
                }
                if (rs.getObject("ref_id") != null) {
                    items.add(customer(rs));
                }
            });
            return new Page(counts[0] == null ? new Counts(0, 0, 0, 0, 0, due ? 0 : null) : counts[0], items);
        });
    }

    /**
     * Who the customer with this id is: their first completed visit at this salon. Empty when there's no such visit
     * (another salon's, not completed, or a walk-in with neither a number nor a name).
     */
    public Optional<Key> key(UUID shopId, UUID id) {
        return reads.read(jdbc -> jdbc.query("""
                        SELECT a.kind, a.customer_id, a.guest_name, w.phone
                        FROM appointments a
                        LEFT JOIN walk_in_contacts w ON w.appointment_id = a.id AND w.shop_id = a.shop_id
                        WHERE a.id = ? AND a.shop_id = ? AND a.status = 'COMPLETED'
                        """, rs -> {
                    if (!rs.next()) {
                        return Optional.<Key>empty();
                    }
                    if ("BOOKING".equals(rs.getString("kind"))) {
                        return Optional.of(new Key(rs.getObject("customer_id", UUID.class), null, null));
                    }
                    String phone = rs.getString("phone");
                    if (phone != null) {
                        return Optional.of(new Key(null, phone, null));
                    }
                    String name = rs.getString("guest_name");
                    return name == null || name.isBlank() ? Optional.<Key>empty()
                            : Optional.of(new Key(null, null, name));
                }, id, shopId));
    }

    /** The customer with this key, as the list shows them; empty when none of their visits is left. */
    public Optional<Customer> one(UUID shopId, Key key, Instant now) {
        ResultSetExtractor<Optional<Customer>> first = rs -> rs.next() ? Optional.of(customer(rs)) : Optional.empty();
        Object value = keyValue(key);
        // Each statement named where it runs (a constant; what the owner typed is only ever a parameter)
        if (key.customerId() != null) {
            return reads.read(jdbc -> jdbc.query(ONE_ONLINE, first, at(now), shopId, value, shopId));
        }
        if (key.phone() != null) {
            return reads.read(jdbc -> jdbc.query(ONE_BY_PHONE, first, at(now), shopId, value, shopId));
        }
        return reads.read(jdbc -> jdbc.query(ONE_BY_NAME, first, at(now), shopId, value, shopId));
    }

    /** A page of the customer's completed visits, newest first, after the cursor (both null: the first page). */
    public List<Visit> visits(UUID shopId, Key key, Instant afterAt, UUID afterId, int size) {
        RowMapper<Visit> row = (rs, n) -> new Visit(rs.getObject("id", UUID.class), instant(rs, "starts_at"),
                strings(rs.getArray("services")), rs.getString("barber"));
        Object value = keyValue(key);
        if (key.customerId() != null) {
            return reads.read(jdbc -> jdbc.query(VISITS_ONLINE, row, shopId, value, at(afterAt), at(afterAt), afterId,
                    size));
        }
        if (key.phone() != null) {
            return reads.read(jdbc -> jdbc.query(VISITS_BY_PHONE, row, shopId, value, at(afterAt), at(afterAt),
                    afterId, size));
        }
        return reads.read(jdbc -> jdbc.query(VISITS_BY_NAME, row, shopId, value, at(afterAt), at(afterAt), afterId,
                size));
    }

    // ---------- walk-ins' numbers ----------

    /** The first words of the tick ("OK with WhatsApp reminders"): they cover visit reminders only (M2). */
    public static final String WORDS_REMINDERS_ONLY = "V1";
    /**
     * The words of 17 Dec 2026 ("... visit reminders and birthday wishes"). Today's partner app still sends them; a yes
     * under them is kept, but covers nothing that goes on WhatsApp any more (those messages are in the app now).
     */
    public static final String WORDS_REMINDERS_AND_BIRTHDAYS = "2026-12-17";
    /**
     * The words of 21 Dec 2026 ("18 or older and OK with one WhatsApp thank-you from Clozest for this salon, after this
     * visit, with a link to book in the Clozest app"): the thank-you, the only WhatsApp message to walk-ins.
     */
    public static final String WORDS_LINK_TO_APP = "2026-12-21";
    /**
     * Today's words: the same one thank-you, "with a link to this salon's page". The day they went live; the only place it
     * stands in the backend (the partner app's WA_WORDS says the same).
     */
    public static final String WORDS_CURRENT = "2026-12-25";
    /** The words that cover the thank-you. A yes keeps the version it was given under, and counts as long as it is here. */
    public static final java.util.Set<String> WORDS_THANK_YOU = java.util.Set.of(WORDS_LINK_TO_APP, WORDS_CURRENT);
    /** The versions an app may send (an app without the new screens sends none: the first words). */
    public static final java.util.Set<String> WORDS = java.util.Set.of(WORDS_REMINDERS_ONLY,
            WORDS_REMINDERS_AND_BIRTHDAYS, WORDS_LINK_TO_APP, WORDS_CURRENT);

    /**
     * A salon's yes for a number (its latest walk-in row): the words' version, the language of whoever ticked (the
     * templates'), and when.
     */
    public record WhatsAppYes(String words, String language, Instant at) {

        /** The words cover the thank-you: those of 21 Dec 2026 and today's ({@link #WORDS_THANK_YOU}). */
        public boolean thankYou() {
            return WORDS_THANK_YOU.contains(words);
        }
    }

    /**
     * Keeps the number typed for this walk-in, in the transaction that adds it, and the customer's WhatsApp yes:
     * {@code whatsappOk} true is a new yes under {@code words} (when, who, the ticker's language), false a no, and
     * null keeps what the number's latest walk-in at this salon had (the tick isn't shown for a number that said yes:
     * a yes ends only with STOP, or an explicit untick).
     */
    public void addWalkInContact(UUID appointmentId, UUID shopId, String phone, Boolean whatsappOk, String words,
                                 String language, UUID by, Instant now) {
        if (whatsappOk == null) {
            int carried = main.update("""
                    INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, whatsapp_ok_at,
                                                  whatsapp_ok_by, wa_words, wa_language, created_by, created_at)
                    SELECT ?, ?, ?, l.whatsapp_ok, l.whatsapp_ok_at, l.whatsapp_ok_by, l.wa_words, l.wa_language, ?, ?
                    FROM (SELECT whatsapp_ok, whatsapp_ok_at, whatsapp_ok_by, wa_words, wa_language
                          FROM walk_in_contacts WHERE shop_id = ? AND phone = ?
                          ORDER BY created_at DESC, appointment_id DESC LIMIT 1) l
                    """, appointmentId, shopId, phone, by, at(now), shopId, phone);
            if (carried == 1) {
                return;
            }
        }
        boolean yes = Boolean.TRUE.equals(whatsappOk);
        main.update("""
                        INSERT INTO walk_in_contacts (appointment_id, shop_id, phone, whatsapp_ok, whatsapp_ok_at,
                                                      whatsapp_ok_by, wa_words, wa_language, created_by, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, appointmentId, shopId, phone, yes, yes ? at(now) : null,
                yes ? by : null, yes ? words : null, yes ? language : null, by, at(now));
    }

    /**
     * A6: the language of this number's latest yes at any salon (the ticker's, the templates'), for the answer to START
     * (T4); empty when it never said yes. ix_walk_in_contacts_phone.
     */
    public Optional<String> latestYesLanguage(String phone) {
        return main.queryForList("""
                SELECT wa_language FROM walk_in_contacts WHERE phone = ? AND whatsapp_ok AND wa_language IS NOT NULL
                ORDER BY whatsapp_ok_at DESC NULLS LAST, created_at DESC LIMIT 1""", String.class, phone).stream()
                .findFirst();
    }

    /** The salon's yes for this number, if its latest walk-in row has one (see {@link #whatsAppYes}). */
    public Optional<WhatsAppYes> whatsAppYesOf(UUID shopId, String phone) {
        return main.query("""
                        SELECT whatsapp_ok, wa_words, wa_language, whatsapp_ok_at FROM walk_in_contacts
                        WHERE shop_id = ? AND phone = ? ORDER BY created_at DESC, appointment_id DESC LIMIT 1
                        """, rs -> rs.next() && rs.getBoolean(1)
                        ? Optional.of(new WhatsAppYes(rs.getString(2) == null ? WORDS_REMINDERS_ONLY : rs.getString(2),
                                rs.getString(3) == null ? "en" : rs.getString(3), instant(rs, "whatsapp_ok_at")))
                        : Optional.<WhatsAppYes>empty(), shopId, phone);
    }

    /** Whether this online customer completed a visit at the salon since {@code since}. */
    public boolean visitedSince(UUID shopId, UUID customerId, Instant since) {
        return Boolean.TRUE.equals(main.queryForObject("SELECT EXISTS (SELECT 1 FROM appointments WHERE "
                + "customer_id = ? AND shop_id = ? AND status = 'COMPLETED' AND ends_at >= ?)", Boolean.class,
                customerId, shopId, at(since)));
    }

    /**
     * The walk-ins' latest typed name for this number at this salon (the birthday wish's {name}), or null.
     */
    public String walkInName(UUID shopId, String phone) {
        return main.query("""
                        SELECT a.guest_name FROM walk_in_contacts w JOIN appointments a ON a.id = w.appointment_id
                        WHERE w.shop_id = ? AND w.phone = ? AND a.guest_name IS NOT NULL AND a.status = 'COMPLETED'
                        ORDER BY w.created_at DESC LIMIT 1
                        """, rs -> rs.next() ? rs.getString(1) : null, shopId, phone);
    }

    /** The numbers typed for these walk-ins; those without one are left out. */
    public Map<UUID, String> walkInNumbers(java.util.Collection<UUID> appointmentIds) {
        Map<UUID, String> out = new java.util.HashMap<>();
        main.query("SELECT appointment_id, phone FROM walk_in_contacts WHERE appointment_id = ANY (?)", ps -> ps.setArray(1,
                ps.getConnection().createArrayOf("uuid", appointmentIds.toArray())), rs -> {
            out.put(rs.getObject("appointment_id", UUID.class), rs.getString("phone"));
        });
        return out;
    }

    /** The number and WhatsApp yes kept with this walk-in, if any (a retried request is compared with them). */
    public Optional<Contact> walkInContact(UUID appointmentId) {
        return main.query("SELECT phone, whatsapp_ok FROM walk_in_contacts WHERE appointment_id = ?",
                rs -> rs.next() ? Optional.of(new Contact(rs.getString("phone"), rs.getBoolean("whatsapp_ok")))
                        : Optional.<Contact>empty(), appointmentId);
    }

    /**
     * Whether this salon may remind this number on WhatsApp: <b>only the latest row for (salon, number) counts</b>
     * (the newest walk-in with that number, by when it was added). A yes ticked at one visit and not ticked at a later
     * one is a no from then on; a later yes counts again. Nothing sends on WhatsApp yet; whatever does must ask here.
     */
    public boolean whatsAppYes(UUID shopId, String phone) {
        return Boolean.TRUE.equals(main.query("""
                        SELECT whatsapp_ok FROM walk_in_contacts WHERE shop_id = ? AND phone = ?
                        ORDER BY created_at DESC, appointment_id DESC LIMIT 1
                        """, rs -> rs.next() && rs.getBoolean(1), shopId, phone));
    }

    /**
     * Deletes the rows, and makes sure that never brings back an older yes: when a deleted row's tick was a no, the
     * same salon's older yes rows for that number become no (a later "no" counts as taking the yes back; the privacy
     * side wins). Without this, deleting the latest row would make an older yes the latest again (whatsAppYes).
     * Rows deleted in the same statement are left alone. Between the two halves: the SELECT of the walk-ins' ids.
     * (Constants only, joined at compile time.)
     */
    private static final String DELETE_KEEPING_NOS_HEAD = """
            WITH gone AS (
                DELETE FROM walk_in_contacts WHERE appointment_id = ANY (ARRAY(""";
    private static final String DELETE_KEEPING_NOS_TAIL = """
            ))
                RETURNING appointment_id, shop_id, phone, whatsapp_ok, created_at
            ),
            withdrawn AS (
                UPDATE walk_in_contacts w SET whatsapp_ok = false, whatsapp_ok_at = NULL, whatsapp_ok_by = NULL,
                    wa_words = NULL, wa_language = NULL
                FROM gone g
                WHERE NOT g.whatsapp_ok AND w.whatsapp_ok AND w.shop_id = g.shop_id AND w.phone = g.phone
                  AND (w.created_at, w.appointment_id) < (g.created_at, g.appointment_id)
                  AND w.appointment_id NOT IN (SELECT appointment_id FROM gone)
                RETURNING 1
            ),
            unnamed AS (
                UPDATE appointments SET guest_name = NULL
                WHERE id IN (SELECT appointment_id FROM gone) AND guest_name IS NOT NULL
                RETURNING 1
            )
            SELECT count(*) FROM gone
            """;

    /**
     * The walk-in was cancelled: its number goes with it, and so does the name typed with it (Pooja's G3: a walk-in
     * that never became a visit keeps nothing), an older yes never comes back (caller's transaction). The same for
     * purgeUnfinished (the no-shows and cancels whose day is over), in the same statement.
     */
    public void dropWalkInContact(UUID appointmentId) {
        main.queryForObject(DROP_ONE, Integer.class, appointmentId);
    }

    private static final String DROP_ONE = DELETE_KEEPING_NOS_HEAD + "SELECT ?::uuid" + DELETE_KEEPING_NOS_TAIL;

    /**
     * Numbers of walk-ins that ended without becoming a visit (a no-show, or cancelled: by the salon, or a no-show
     * undone, which closes it as cancelled) once their day is over (they started before {@code dayStart}), added since
     * {@code since}: a walk-in is for today, so only the last {@link
     * in.apnidukan.salon.service.WalkInContactPurgeJob#LOOK_BACK} are looked at; a row older than that whose walk-in
     * was closed even later is left (scenario 18.34). One booked by phone may have been written down a month before, so those are looked
     * for by their day (ix_appointments_by_phone). A walk-in still in the chair past midnight is never touched (it
     * will be COMPLETED). Up to {@code limit} at a time; returns how many went; an older yes never comes back
     * (DELETE_KEEPING_NOS_HEAD). The ids are collected first and deleted by the primary key (= ANY (ARRAY(...))), so a
     * generic plan uses the key too; each recent row's walk-in is looked up by its key (a scalar subquery the planner
     * can't turn into a scan of appointments): 25 to 55 ms a slice, whatever the size of appointments.
     */
    public int purgeUnfinished(Instant dayStart, Instant since, int limit) {
        Integer n = main.queryForObject(PURGE, Integer.class, at(since), at(dayStart), at(since), at(dayStart), at(since), limit);
        return n == null ? 0 : n;
    }

    private static final String PURGE = DELETE_KEEPING_NOS_HEAD + """
            SELECT x.appointment_id FROM (
                SELECT w.appointment_id FROM walk_in_contacts w
                WHERE w.created_at >= ?
                  AND (SELECT a.status IN ('NO_SHOW', 'CANCELLED_BY_SALON', 'CANCELLED_BY_CUSTOMER') AND a.starts_at < ?
                       FROM appointments a WHERE a.id = w.appointment_id)
                UNION ALL
                SELECT w.appointment_id FROM appointments a JOIN walk_in_contacts w ON w.appointment_id = a.id
                WHERE a.by_phone AND a.starts_at >= ? AND a.starts_at < ? AND w.created_at < ?
                  AND a.status IN ('NO_SHOW', 'CANCELLED_BY_SALON', 'CANCELLED_BY_CUSTOMER')
            ) x LIMIT ?""" + DELETE_KEEPING_NOS_TAIL;

    /**
     * M5: every walk-in row of a number at a salon whose latest walk-in there is older than {@code before} (12 months
     * after the last visit): deleted, up to {@code limit} numbers at a time. All of a number's rows go together, so
     * no older yes can come back. Found from the old rows (ix_walk_in_contacts_created) with an anti-join, never by
     * grouping the whole table (Siddharth's D2), and only from rows added since {@code from} (Siddharth's F1: the
     * job's mark less its overlap, so its last round each hour reads a few days of rows, not every old row a regular has;
     * a number whose latest row is older than {@code from} went in an earlier round). Returns how many rows went.
     * A booking by phone that isn't a visit (yet) keeps only itself: it may be written down a month before its day, and the older visits'
     * rows would have left the job's window by the time nobody came.
     * In the same statement: the walk-in's name on those visits (P1), and the number's first-notice record where no
     * other salon holds the number any more (Nikhil's N4; the 90-day-old messages can't be asked which numbers had
     * one).
     */
    public int purgeOld(Instant from, Instant before, int limit) {
        Integer n = main.queryForObject("""
                WITH doomed AS MATERIALIZED (
                    SELECT DISTINCT x.shop_id, x.phone FROM walk_in_contacts x
                    WHERE x.created_at >= ? AND x.created_at < ?
                      AND NOT EXISTS (SELECT 1 FROM walk_in_contacts n WHERE n.shop_id = x.shop_id
                                      AND n.phone = x.phone AND n.created_at >= ?
                                      AND NOT EXISTS (SELECT 1 FROM appointments p WHERE p.id = n.appointment_id AND p.by_phone
                                                      AND p.status NOT IN ('IN_SERVICE', 'COMPLETED')))
                    LIMIT ?),
                gone AS (DELETE FROM walk_in_contacts w USING doomed d
                         WHERE w.shop_id = d.shop_id AND w.phone = d.phone AND w.created_at < ? RETURNING w.appointment_id),
                cleared AS (UPDATE appointments SET guest_name = NULL WHERE id IN (SELECT appointment_id FROM gone)
                            AND guest_name IS NOT NULL RETURNING id),
                noticed AS (DELETE FROM whatsapp_noticed t WHERE t.phone IN (SELECT phone FROM doomed)
                            AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.phone = t.phone
                                            AND (w.created_at >= ? OR NOT EXISTS (SELECT 1 FROM doomed d
                                                 WHERE d.shop_id = w.shop_id AND d.phone = w.phone)))
                            RETURNING 1)
                SELECT count(*) FROM gone""", Integer.class, at(from), at(before), at(before), limit, at(before),
                at(before));
        return n == null ? 0 : n;
    }

    /**
     * Pooja's G3: the typed name of walk-ins that kept no number (none was typed, or it went with a cancel or a
     * no-show), started from {@code from} (the job's mark less its overlap) and before {@code before} (12 months ago):
     * cleared, up to {@code limit} at a time; returns how many. A walk-in that still has its number keeps its name
     * until the number goes (12 months after the number's last visit there, M5; or support's delete, M11; or the
     * salon's closing, M10), which clears it in the same statement. Read through ix_appointments_walk_in_named (V220),
     * each probe by walk_in_contacts' key.
     */
    public int forgetOldNames(Instant from, Instant before, int limit) {
        return main.update("""
                UPDATE appointments SET guest_name = NULL WHERE id = ANY (ARRAY(
                    SELECT a.id FROM appointments a
                    WHERE a.kind = 'WALK_IN' AND a.guest_name IS NOT NULL AND a.starts_at >= ? AND a.starts_at < ?
                      AND NOT EXISTS (SELECT 1 FROM walk_in_contacts w WHERE w.appointment_id = a.id)
                    LIMIT ?)) AND guest_name IS NOT NULL""", at(from), at(before), limit);
    }

    /**
     * M11: a salon holding one walk-in number (support finds where to delete it): how many walk-in rows it has for the
     * number, and whether a birthday is kept for it there.
     */
    public record NumberHolder(UUID shopId, long shopCode, String salonName, int walkIns, boolean birthday,
                               boolean loyalty) {
    }

    /**
     * M11: every salon holding this walk-in number (walk-in rows, a birthday, or loyalty visits or rewards, kept as
     * who 'P' + the number), by name, at most {@code limit}. Read from the main database (support deletes right after).
     * Indexes: ix_walk_in_contacts_phone (V151), ix_walk_in_birthdays_phone, ix_loyalty_visits_who_only,
     * ix_loyalty_rewards_who.
     */
    public List<NumberHolder> salonsWithNumber(String phone, int limit) {
        return main.query("""
                WITH w AS (SELECT shop_id, count(*) AS walk_ins FROM walk_in_contacts WHERE phone = ? GROUP BY shop_id),
                b AS (SELECT DISTINCT shop_id FROM walk_in_birthdays WHERE phone = ?),
                l AS (SELECT shop_id FROM loyalty_visits WHERE who = ? UNION SELECT shop_id FROM loyalty_rewards WHERE who = ?),
                held AS (SELECT shop_id FROM w UNION SELECT shop_id FROM b UNION SELECT shop_id FROM l)
                SELECT s.id, s.shop_code, s.name, coalesce(w.walk_ins, 0) AS walk_ins, b.shop_id IS NOT NULL AS birthday,
                       l.shop_id IS NOT NULL AS loyalty
                FROM held h JOIN shops s ON s.id = h.shop_id
                LEFT JOIN w ON w.shop_id = h.shop_id LEFT JOIN b ON b.shop_id = h.shop_id
                LEFT JOIN l ON l.shop_id = h.shop_id
                ORDER BY lower(s.name), s.id
                LIMIT ?""", (rs, n) -> new NumberHolder(rs.getObject("id", UUID.class), rs.getLong("shop_code"),
                rs.getString("name"), rs.getInt("walk_ins"), rs.getBoolean("birthday"), rs.getBoolean("loyalty")),
                phone, phone, "P" + phone, "P" + phone, limit);
    }

    /**
     * M11: one number's walk-in rows at one salon (support deletes them on request), and the walk-in's name on those
     * visits (Pooja's P1: the policy promises the walk-in's details go); returns how many rows went. One statement.
     */
    public int deleteNumber(UUID shopId, String phone) {
        Integer n = main.queryForObject("""
                WITH gone AS (DELETE FROM walk_in_contacts WHERE shop_id = ? AND phone = ? RETURNING appointment_id),
                cleared AS (UPDATE appointments SET guest_name = NULL WHERE id IN (SELECT appointment_id FROM gone)
                            AND guest_name IS NOT NULL RETURNING id)
                SELECT count(*) FROM gone""", Integer.class, shopId, phone);
        return n == null ? 0 : n;
    }

    /**
     * Whether the number has a completed walk-in at this salon (Nikhil's F2: messages, wishes and the name come only
     * from real visits; a walk-in added and cancelled never feeds one).
     */
    public boolean completedWalkIn(UUID shopId, String phone) {
        return Boolean.TRUE.equals(main.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM walk_in_contacts w JOIN appointments a ON a.id = w.appointment_id
                               WHERE w.shop_id = ? AND w.phone = ? AND a.status = 'COMPLETED')""", Boolean.class,
                shopId, phone));
    }

    /** Of these numbers, those whose latest walk-in row at the salon has the yes ({@link #whatsAppYesOf}), in one read. */
    public java.util.Set<String> withWhatsAppYes(UUID shopId, java.util.Collection<String> phones) {
        if (phones.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.HashSet<>(main.query("""
                        SELECT phone FROM (SELECT DISTINCT ON (phone) phone, whatsapp_ok FROM walk_in_contacts
                                           WHERE shop_id = ? AND phone = ANY(?)
                                           ORDER BY phone, created_at DESC, appointment_id DESC) x
                        WHERE whatsapp_ok""",
                ps -> {
                    ps.setObject(1, shopId);
                    ps.setArray(2, ps.getConnection().createArrayOf("varchar", phones.toArray()));
                }, (rs, i) -> rs.getString(1)));
    }

    /** Of these numbers, those with a completed walk-in at the salon ({@link #completedWalkIn}), in one read. */
    public java.util.Set<String> withCompletedWalkIn(UUID shopId, java.util.Collection<String> phones) {
        if (phones.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.HashSet<>(main.query("""
                        SELECT DISTINCT w.phone FROM walk_in_contacts w JOIN appointments a ON a.id = w.appointment_id
                        WHERE w.shop_id = ? AND w.phone = ANY(?) AND a.status = 'COMPLETED'""",
                ps -> {
                    ps.setObject(1, shopId);
                    ps.setArray(2, ps.getConnection().createArrayOf("varchar", phones.toArray()));
                }, (rs, i) -> rs.getString(1)));
    }

    /** Whether any salon still holds a walk-in row for the number (the first-notice record goes with the last). */
    public boolean heldAnywhere(String phone) {
        return Boolean.TRUE.equals(main.queryForObject("SELECT EXISTS (SELECT 1 FROM walk_in_contacts "
                + "WHERE phone = ?)", Boolean.class, phone));
    }

    /**
     * A closed salon's walk-in numbers, taken out of use (ShopRetirement): deleted, and returned for the locked copy,
     * in one statement in the caller's transaction.
     */
    public List<Map<String, Object>> retireWalkInContacts(UUID shopId) {
        // ...and the walk-ins' names on those visits (P1), kept in the locked copy with the number, in one statement
        return main.query("""
                WITH gone AS (DELETE FROM walk_in_contacts WHERE shop_id = ?
                              RETURNING appointment_id, phone, whatsapp_ok, whatsapp_ok_at, whatsapp_ok_by),
                named AS (SELECT a.id, a.guest_name FROM appointments a WHERE a.id IN (SELECT appointment_id FROM gone)),
                cleared AS (UPDATE appointments SET guest_name = NULL WHERE id IN (SELECT appointment_id FROM gone)
                            AND guest_name IS NOT NULL RETURNING id)
                SELECT g.*, n.guest_name FROM gone g LEFT JOIN named n ON n.id = g.appointment_id
                """, (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("appointmentId", rs.getObject("appointment_id", UUID.class).toString());
            m.put("phone", rs.getString("phone"));
            m.put("name", rs.getString("guest_name"));
            m.put("whatsappOk", rs.getBoolean("whatsapp_ok"));
            Instant okAt = instant(rs, "whatsapp_ok_at");
            m.put("whatsappOkAt", okAt == null ? null : okAt.toString());
            UUID okBy = rs.getObject("whatsapp_ok_by", UUID.class);
            m.put("whatsappOkBy", okBy == null ? null : okBy.toString());
            return m;
        }, shopId);
    }

    // ---------- rows ----------

    private static Object keyValue(Key key) {
        return key.customerId() != null ? key.customerId()
                : key.phone() != null ? key.phone() : key.name();
    }

    private static Customer customer(ResultSet rs) throws SQLException {
        return new Customer(rs.getObject("ref_id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getString("name"), rs.getString("user_phone"), rs.getString("walk_in_phone"), rs.getInt("visits"),
                instant(rs, "first_at"), instant(rs, "last_at"), strings(rs.getArray("usual")),
                rs.getBoolean("regular"), rs.getBoolean("fresh"), rs.getBoolean("away"));
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object[] values = (Object[]) array.getArray();
        return Arrays.stream(values).map(String::valueOf).toList();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime at(Instant instant) {
        return AppointmentStore.at(instant);
    }
}
