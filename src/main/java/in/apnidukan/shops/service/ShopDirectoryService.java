package in.apnidukan.shops.service;

import in.apnidukan.shops.repo.ShopPhotoStore;
import in.apnidukan.shops.repo.BrandStore;
import in.apnidukan.common.context.SalonLevel;
import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.PaymentsReady;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.shops.domain.PhotoKind;
import in.apnidukan.shops.domain.Shop;
import in.apnidukan.shops.domain.ShopDetails;
import in.apnidukan.shops.repo.ShopRepository;
import in.apnidukan.common.config.ReadCopy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Public shop facts for customer pages (see {@link ShopDirectory}). */
@Service
public class ShopDirectoryService implements ShopDirectory {

    /**
     * Shops near a point, in the database (PostGIS, V12): ST_DWithin finds the shops within the radius through the
     * map index on shops.location (approved shops only), ST_Distance measures each in metres, and the database sorts
     * and returns one page. Distances are on a sphere (use_spheroid = false): within 0.3% of the exact earth, the
     * same function for the filter, the sort and the page cursor, and cheaper.
     */
    private static final String POINT = "WITH p AS (SELECT ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography AS g) ";
    private static final String CARD = "SELECT s.id, s.name, s.address_line, s.area, s.city, s.pincode, s.latitude, "
            + "s.longitude, s.status, s.type, COALESCE(s.shown_photo_file_id, s.shop_photo_file_id) AS photo_file_id, "
            + "s.category, s.level, CASE WHEN s.level IN ('CITY_BRAND', 'BIG_BRAND') THEN (SELECT b.name FROM brands b "
            + "WHERE b.id = s.brand_id) END AS brand_name, ST_Distance(s.location, p.g, false) AS metres FROM shops s, p ";
    private static final String NEAR = "WHERE s.status = 'APPROVED' AND s.type = ? "
            + "AND ST_DWithin(s.location, p.g, ?, false)";

    /**
     * The city's salons outside the radius (those inside are the first part's), by pincode: the pincodes come as one
     * comma-separated text. The type is written out, as ix_shops_salon_pincode is for salons only.
     */
    private static final String IN_CITY = "WHERE s.status = 'APPROVED' AND s.type = 'SALON' "
            + "AND s.pincode = ANY (string_to_array(?, ',')) AND NOT ST_DWithin(s.location, p.g, ?, false)";

    private static final String OF_CATEGORY = " AND s.category = ANY (string_to_array(?, ','))";
    private static final String OF_LEVEL = " AND s.level = ANY (string_to_array(?, ','))";

    /** Deepak 7: shops whose owner is a test account (the Play review salon), for real customers. */
    private static final String NOT_TEST_SALON = " AND NOT EXISTS (SELECT 1 FROM shop_members o JOIN users ou "
            + "ON ou.id = o.user_id WHERE o.shop_id = s.id AND o.role = 'OWNER' AND ou.test_account)";

    /** Salons that paused online bookings (a salon-module table, read here so a page is never cut short by them). */
    private static final String NOT_PAUSED = " AND NOT EXISTS (SELECT 1 FROM salon_pauses sp "
            + "WHERE sp.shop_id = s.id AND sp.paused_until > ?)";

 /**
     * Salons whose subscription lapsed (trial or paid month over, and the 3 days' grace too: salon_subscriptions,
     * V65), only while payments are set up (PaymentsReady: a salon that couldn't pay is never hidden for it). A salon
     * without a row is never left out by it.
     */
    private static final String NOT_LAPSED = " AND NOT EXISTS (SELECT 1 FROM salon_subscriptions ss "
            + "WHERE ss.shop_id = s.id AND ss.bookable_until <= ?)";

    /** Those that need a number for customers and have none. */
    private static final String NUMBER = " AND (" + NumberNeeded.HAS + "s.id)";
    private static final String LIVE_BEFORE = " OR " + NumberNeeded.LIVE_BEFORE + "s.id)";

    private static final String AFTER = " AND (ST_Distance(s.location, p.g, false), s.id) > (?, ?)";

    /**
     * A customer's search (ShopDirectory.Search): the salon's name, or one of its active services that an active
     * barber with weekly hours does (the same services its card counts, and someone can be booked for it: a barber
     * without hours has no free time ever, so a salon is never found by a service nobody there can do). It only
     * narrows the shops near the point: the map index still finds those (a few hundred within 2 km even in
     * the busiest area), and the radius, order and page cursor are unchanged. Each of them is then checked in the
     * same statement, never a read per salon from Java: its services from ix_salon_services_search (V85: the
     * salon's active services with their name, picture and id in the index itself, so no table rows are read), its
     * barbers by ix_salon_staff_shop, staff_services' (staff_id, service_id) key and ix_staff_hours_staff. Starting
     * from the words instead (a trigram index) would be slower for the common ones: "haircut" is in nearly every salon
     * in India. The names are matched by Search.textMatches (in part, and word by word with small slips forgiven when
     * the search allows them); the pictures come as one comma-separated text (empty: none).
     */
    private static final String SERVICE_MATCHES = " OR EXISTS (SELECT 1 FROM salon_services v WHERE v.shop_id = s.id"
            + " AND v.active AND (";
    private static final String SERVICE_DONE = " OR v.icon = ANY (string_to_array(?, ','))) AND v.id IN ("
            + "SELECT k.service_id FROM salon_staff st JOIN staff_services k ON k.staff_id = st.id"
            + " WHERE st.shop_id = s.id AND st.active"
            + " AND EXISTS (SELECT 1 FROM staff_hours sh WHERE sh.staff_id = st.id))))";

    private final ShopRepository shops;
    private final JdbcTemplate jdbc;
    /** The salon list's reads (nearby): the read copy when READ_DB_URL is set, else the main database. */
    private final ReadCopy listReads;
    private final Clock clock;
    private final PaymentsReady payments;
    private final NumberNeeded numbers;
    private final ShopPhotoStore photos;
    private final BrandStore brands;

    public ShopDirectoryService(ShopRepository shops, JdbcTemplate jdbc, ReadCopy readCopy, Clock clock,
                                PaymentsReady payments, NumberNeeded numbers, ShopPhotoStore photos, BrandStore brands) {
        this.photos = photos;
        this.brands = brands;
        this.payments = payments;
        this.numbers = numbers;
        this.shops = shops;
        this.jdbc = jdbc;
        this.listReads = readCopy;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean needsEditCode(UUID shopId) {
        return shops.needsEditCode(shopId);
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean approvedNow(UUID shopId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT status = 'APPROVED' FROM shops WHERE id = ? FOR SHARE",
                (rs, i) -> rs.getBoolean(1), shopId).stream().findFirst().orElse(false));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ShopCard> find(UUID shopId) {
        return shops.findById(shopId).map(ShopDirectoryService::card);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ShopCard> findByCode(long shopCode) {
        return shops.findByShopCode(shopCode).map(ShopDirectoryService::card);
    }

    @Override
    public boolean usesFile(UUID fileId) {
        return shops.existsByOwnerPhotoFileIdOrShopPhotoFileIdOrShopVideoFileId(fileId, fileId, fileId)
                || shops.existsByRegistrationDocFileId(fileId) || shops.existsByShownPhotoFileId(fileId)
                || photos.uses(fileId);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, ShopCard> findAll(Collection<UUID> shopIds) {
        Map<UUID, ShopCard> out = new HashMap<>();
        if (!shopIds.isEmpty()) {
            shops.findAllById(new HashSet<>(shopIds)).forEach(s -> out.put(s.getId(), card(s)));
        }
        return out;
    }

    private static final String OWNER_PHONES = "SELECT m.shop_id, u.phone FROM shop_members m JOIN users u ON u.id = m.user_id "
            + "WHERE m.role = 'OWNER' AND m.shop_id = ANY (?) AND u.phone IS NOT NULL";

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, String> ownerPhones(Collection<UUID> shopIds) {
        Map<UUID, String> out = new HashMap<>();
        if (!shopIds.isEmpty()) {
            jdbc.query(OWNER_PHONES, ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid",
                    new HashSet<>(shopIds).toArray())), rs -> {
                out.put(rs.getObject("shop_id", UUID.class), rs.getString("phone"));
            });
        }
        return out;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ShopCard> findForBooking(UUID shopId) {
        return shops.findForShare(shopId).map(ShopDirectoryService::card);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void holdAgainstBookings(UUID shopId) {
        shops.holdAgainstBookings(shopId);
    }

    /**
     * No transaction: one statement, read from the read copy when there is one (holding none of the main's). With a
     * city (Reach.cityPincodes) and a search, a second part of the same statement finds the salons outside the radius
     * whose own name matches, by their pincode (ix_shops_salon_pincode, V98). Each part is ordered, starts after the
     * cursor and stops at the page's size by itself, so together they hold the page, read from two short lists.
     */
    @Override
    public List<ShopCard> nearby(String type, java.math.BigDecimal latitude, java.math.BigDecimal longitude,
                                 int radiusMetres, int limit, Cursor after, boolean skipPausedSalons,
                                 Search search, boolean withTestSalons, Reach reach) {
        List<Object> args = new ArrayList<>();
        String sql = found(args, type, latitude, longitude, radiusMetres, limit, after, skipPausedSalons, search,
                withTestSalons, reach, false);
        return listReads.read(read -> read.query(sql, (rs, i) -> {
            double metres = rs.getDouble("metres");
            String category = rs.getString("category");
            String level = rs.getString("level");
            return new ShopCard(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("address_line"),
                    rs.getString("area"), rs.getString("city"), rs.getString("pincode"),
                    rs.getBigDecimal("latitude"), rs.getBigDecimal("longitude"), rs.getString("status"),
                    rs.getString("type"), rs.getObject("photo_file_id", UUID.class),
                    Math.round(metres / 100.0) / 10.0, metres,
                    category == null ? null : SalonCategory.valueOf(category),
                    level == null ? null : SalonLevel.valueOf(level), rs.getString("brand_name"));
        }, args.toArray()));
    }

    @Override
    public int countNearby(String type, java.math.BigDecimal latitude, java.math.BigDecimal longitude,
                           int radiusMetres, int most, boolean skipPausedSalons, Search search,
                           boolean withTestSalons, Reach reach) {
        List<Object> args = new ArrayList<>();
        String sql = found(args, type, latitude, longitude, radiusMetres, most, null, skipPausedSalons, search,
                withTestSalons, reach, true);
        List<Integer> n = listReads.read(read -> read.query(sql, (rs, i) -> rs.getInt(1), args.toArray()));
        return n.isEmpty() ? 0 : n.get(0);
    }

    @Override
    @Transactional(readOnly = true)
    public SalonLooks salonLooks(UUID shopId) {
        Shop shop = shops.findById(shopId).orElseThrow();
        Brand brand = brands.find(shop.salonBrandId()).map(b -> new Brand(b.name(), shop.salonBranchName(), b.branches()))
                .orElse(null);
        return new SalonLooks(photos.insideShown(shopId, PhotoKind.INSIDE_MAX), brand);
    }

    @Override
    public List<UUID> insidePhotos(UUID shopId) {
        return photos.insideShown(shopId, Integer.MAX_VALUE);
    }

    private static final String COUNT_OF = "SELECT count(*) FROM (";

    /** The statement of nearby(), its parameters added to {@code args}; {@code counted}: only how many rows it gives. */
    private String found(List<Object> args, String type, java.math.BigDecimal latitude, java.math.BigDecimal longitude,
                         int radiusMetres, int limit, Cursor after, boolean skipPausedSalons, Search search,
                         boolean withTestSalons, Reach reach, boolean counted) {
        boolean wholeCity = search != null && "SALON".equals(type) && !reach.cityPincodes().isEmpty();
        StringBuilder sql = new StringBuilder(counted ? COUNT_OF : "").append(POINT);
        args.addAll(List.of(longitude.doubleValue(), latitude.doubleValue()));
        sql.append(wholeCity ? "SELECT * FROM ((" : "").append(CARD).append(NEAR);
        args.add(type);
        args.add((double) radiusMetres);
        narrow(sql, args, skipPausedSalons, withTestSalons, reach);
        if (search != null) {
            sql.append(" AND (").append(search.textMatches("lower(s.name)"));
            args.addAll(search.textArgs());
            sql.append(SERVICE_MATCHES).append(search.textMatches("lower(v.name)"));
            args.addAll(search.textArgs());
            sql.append(SERVICE_DONE);
            args.add(String.join(",", search.serviceIcons()));
        }
        page(sql, args, after, limit);
        if (wholeCity) {
            sql.append(") UNION ALL (").append(CARD).append(IN_CITY);
            args.add(String.join(",", reach.cityPincodes()));
            args.add((double) radiusMetres);
            narrow(sql, args, skipPausedSalons, withTestSalons, reach);
            sql.append(" AND ").append(search.textMatches("lower(s.name)"));
            args.addAll(search.textArgs());
            page(sql, args, after, limit);
            sql.append(")) found ORDER BY metres, id LIMIT ?");
            args.add(limit);
        }
        return (counted ? sql.append(") counted") : sql).toString();
    }

    /** What both parts leave out: salons paused, lapsed or without a number for customers, test salons, and other categories than those asked for. */
    private void narrow(StringBuilder sql, List<Object> args, boolean skipPausedSalons, boolean withTestSalons,
                        Reach reach) {
        if (skipPausedSalons) {
            sql.append(NOT_PAUSED);
            args.add(Timestamp.from(Instant.now(clock)));
            if (payments.ready()) {
                sql.append(NOT_LAPSED);
                args.add(Timestamp.from(Instant.now(clock)));
            }
            NumberNeeded.Who who = numbers.who();
            if (who == NumberNeeded.Who.NEW_SALONS || who == NumberNeeded.Who.EVERYBODY) {
                sql.append(NUMBER);
                args.add(numbers.version());
                sql.append(who == NumberNeeded.Who.NEW_SALONS ? LIVE_BEFORE : "").append(')');
            }
        }
        if (!withTestSalons) {
            sql.append(NOT_TEST_SALON);
        }
        if (!reach.categories().isEmpty()) {
            sql.append(OF_CATEGORY);
            args.add(reach.categories().stream().map(Enum::name).sorted()
                    .collect(java.util.stream.Collectors.joining(",")));
        }
        if (!reach.levels().isEmpty()) {
            sql.append(OF_LEVEL);
            args.add(reach.levels().stream().map(Enum::name).sorted()
                    .collect(java.util.stream.Collectors.joining(",")));
        }
    }

    private static void page(StringBuilder sql, List<Object> args, Cursor after, int limit) {
        if (after != null) {
            sql.append(AFTER);
            args.add(after.distanceMetres());
            args.add(after.id());
        }
        sql.append(" ORDER BY metres, s.id LIMIT ?");
        args.add(limit);
    }

    private static ShopCard card(Shop s) {
        ShopDetails d = s.details();
        return new ShopCard(s.getId(), d.name(), d.addressLine(), d.area(), d.city(), d.pincode(), d.latitude(),
                d.longitude(), s.getStatus().name(), s.getType().name(), s.customerPhotoFileId(), null, null,
                s.salonCategory(), s.salonLevel(), null);
    }
}
