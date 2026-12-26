package in.apnidukan.shops.service;

import in.apnidukan.common.config.ReadCopy;
import in.apnidukan.common.context.CityList;
import in.apnidukan.common.context.NumberNeeded;
import in.apnidukan.common.context.PaymentsReady;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopDirectory.Cursor;
import in.apnidukan.common.context.ShopDirectory.Search;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link CityList} from salon_list (V299), on the read copy when there is one.
 *
 * <p>The walk: ORDER BY location {@code <->} the point follows the map index (city_id, location) outward and stops after a page.
 * Three things keep it so, and CityListIntegrationTest checks the plan: the point is a direct parameter, never a WITH row;
 * the order inside is by distance alone, with WITH TIES (by distance and id Postgres would sort the whole city; so several
 * salons in one building still come whole, and the outer ORDER BY puts them by id); and what is read live (paused, lapsed, test
 * salons) is asked about each salon it meets, not joined first.
 *
 * <p>Each statement may take {@code app.salon.list.seconds} (1), not a request's 5: a slow list gives way to bookings.
 */
@Service
public class CityListReads implements CityList {

    private static final String POINT = "ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography";
    private static final String METRES = "l.location <-> " + POINT;

    private static final String NOT_PAUSED = " AND NOT EXISTS (SELECT 1 FROM salon_pauses sp "
            + "WHERE sp.shop_id = l.shop_id AND sp.paused_until > ?)";
    /** As ShopDirectoryService: only while payments are set up. */
    private static final String NOT_LAPSED = " AND NOT EXISTS (SELECT 1 FROM salon_subscriptions ss "
            + "WHERE ss.shop_id = l.shop_id AND ss.bookable_until <= ?)";
    private static final String NUMBER = " AND (" + NumberNeeded.HAS + "l.shop_id)";
    private static final String LIVE_BEFORE = " OR " + NumberNeeded.LIVE_BEFORE + "l.shop_id)";
    private static final String NOT_TEST_SALON = " AND NOT EXISTS (SELECT 1 FROM shop_members o JOIN users ou "
            + "ON ou.id = o.user_id WHERE o.shop_id = l.shop_id AND o.role = 'OWNER' AND ou.test_account)";

    private static final String CARDS = "SELECT f.metres, f.price_group, f.by_name, s.id, s.name, s.address_line, s.area, s.city, "
            + "s.pincode, s.latitude, s.longitude, s.status, s.type, COALESCE(s.shown_photo_file_id, s.shop_photo_file_id) "
            + "AS photo_file_id, s.category, b.name AS brand, CASE WHEN f.brand_id IS NOT NULL THEN (SELECT count(*) FROM shops t "
            + "WHERE t.brand_id = f.brand_id AND t.status = 'APPROVED' AND t.level IN ('CITY_BRAND', 'BIG_BRAND')) END AS branches "
            + "FROM (SELECT * FROM (";
    private static final String OF_CARDS = ") both_parts ORDER BY metres, shop_id LIMIT ?) f JOIN shops s ON s.id = f.shop_id "
            + "LEFT JOIN brands b ON b.id = f.brand_id ORDER BY f.metres, f.shop_id";

    /** Words of the salons near this one, as Search.textMatches counts them: as long within so many letters, and similar. */
    private static final String NEAR_WORDS = "SELECT DISTINCT w.word FROM salon_list_words w WHERE w.word % ? "
            + "AND similarity(w.word, ?) >= " + Search.TYPO_SIMILARITY + " AND abs(char_length(w.word) - ?) <= ?";

    private static final RowMapper<Listed> LISTED = (rs, i) -> {
        double metres = rs.getDouble("metres");
        String category = rs.getString("category");
        String brand = rs.getString("brand");
        return new Listed(new ShopCard(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("address_line"),
                rs.getString("area"), rs.getString("city"), rs.getString("pincode"), rs.getBigDecimal("latitude"),
                rs.getBigDecimal("longitude"), rs.getString("status"), rs.getString("type"),
                rs.getObject("photo_file_id", UUID.class), Math.round(metres / 100.0) / 10.0, metres,
                category == null ? null : SalonCategory.valueOf(category), null, brand),
                group(rs.getObject("price_group")), brand == null ? null : new BrandTag(brand, rs.getInt("branches")),
                rs.getBoolean("by_name"));
    };

    private final ReadCopy reads;
    private final Clock clock;
    private final PaymentsReady payments;
    private final NumberNeeded numbers;
    private final int seconds;

    public CityListReads(ReadCopy reads, Clock clock, PaymentsReady payments, NumberNeeded numbers,
                         @Value("${app.salon.list.seconds:1}") int seconds) {
        this.reads = reads;
        this.clock = clock;
        this.payments = payments;
        this.numbers = numbers;
        this.seconds = Math.max(1, seconds);
    }

    /** A statement as it is put together, with its parameters in the same order. */
    private static final class Sql {
        private final StringBuilder text = new StringBuilder();
        private final List<Object> args = new ArrayList<>();

        Sql add(String fixed, Object... values) {
            text.append(fixed);
            args.addAll(Arrays.asList(values));
            return this;
        }
    }

    @Override
    public List<Listed> page(Ask ask, Cursor after, int limit) {
        return run(page(new Sql(), ask, after, limit), LISTED);
    }

    /** How Postgres would read this page, for the test that it walks the index. */
    List<String> plan(Ask ask, Cursor after, int limit) {
        return run(page(new Sql().add("EXPLAIN "), ask, after, limit), (rs, i) -> rs.getString(1));
    }

    private Sql page(Sql sql, Ask ask, Cursor after, int limit) {
        sql.add(CARDS);
        Words words = words(ask.search());
        part(sql, ask, words, false, after, limit);
        // Those across the border, until the pages are past them
        if (ask.cityId() != null && (after == null || after.distanceMetres() <= ACROSS_THE_BORDER)) {
            sql.add(" UNION ALL ");
            part(sql, ask, words, true, after, limit);
        }
        return sql.add(OF_CARDS, limit);
    }

    @Override
    public List<Match> matches(Ask ask) {
        Sql sql = new Sql().add("SELECT price_group, bool_or(by_name) AS by_name FROM (");
        bothParts(sql, ask, null);
        sql.add(") both_parts GROUP BY price_group");
        return run(sql, (rs, i) -> new Match(group(rs.getObject("price_group")), rs.getBoolean("by_name")));
    }

    @Override
    public int count(Ask ask, int most) {
        Sql sql = new Sql().add("SELECT count(*) FROM (SELECT 1 FROM (");
        bothParts(sql, ask, most);
        sql.add(") both_parts LIMIT ?) counted", most);
        return run(sql, (rs, i) -> rs.getInt(1)).get(0);
    }

    @Override
    public CityFacts facts(int cityId, boolean withTestSalons, int most) {
        Ask all = new Ask(cityId, 0, 0, null, java.util.Set.of(), false, null, withTestSalons);
        Sql sql = new Sql().add("SELECT (SELECT count(*) FROM (SELECT 1 FROM salon_list l WHERE l.city_id = ?", cityId);
        live(sql, all);
        sql.add(" LIMIT ?) counted) AS total", most);
        for (PriceGroup g : PriceGroup.values()) {
            sql.add(", EXISTS (SELECT 1 FROM salon_list l WHERE l.city_id = ? AND l.price_group = ?", cityId, g.number());
            live(sql, all);
            sql.add(")");
        }
        return run(sql, (rs, i) -> {
            List<PriceGroup> groups = new ArrayList<>();
            for (PriceGroup g : PriceGroup.values()) {
                if (rs.getBoolean(2 + g.ordinal())) {
                    groups.add(g);
                }
            }
            return new CityFacts(rs.getInt("total"), groups);
        }).get(0);
    }

    @Override
    public Map<UUID, BrandTag> brands(Collection<UUID> shopIds) {
        Map<UUID, BrandTag> out = new HashMap<>();
        if (!shopIds.isEmpty()) {
            run(new Sql().add("SELECT s.id, b.name, (SELECT count(*) FROM shops t WHERE t.brand_id = s.brand_id "
                    + "AND t.status = 'APPROVED' AND t.level IN ('CITY_BRAND', 'BIG_BRAND')) AS branches FROM shops s JOIN brands b "
                    + "ON b.id = s.brand_id WHERE s.id = ANY (string_to_array(?, ',')::uuid[]) AND s.status = 'APPROVED' "
                    + "AND s.level IN ('CITY_BRAND', 'BIG_BRAND')", shopIds.stream().map(UUID::toString).collect(Collectors.joining(","))),
                    (rs, i) -> out.put(rs.getObject("id", UUID.class), new BrandTag(rs.getString("name"), rs.getInt("branches"))));
        }
        return out;
    }

    private void bothParts(Sql sql, Ask ask, Integer most) {
        Words words = words(ask.search());
        part(sql, ask, words, false, null, most);
        if (ask.cityId() != null) {
            sql.add(" UNION ALL ");
            part(sql, ask, words, true, null, most);
        }
    }

    /**
     * The salons of the city, or ({@code border}) those near the customer that are of another one.
     * @param limit null: all of them, in no order
     */
    private void part(Sql sql, Ask ask, Words words, boolean border, Cursor after, Integer limit) {
        double lng = ask.longitude();
        double lat = ask.latitude();
        sql.add("(SELECT l.shop_id, " + METRES + " AS metres, l.price_group, l.brand_id, ", lng, lat);
        if (words == null) {
            sql.add("false");
        } else {
            sql.add(words.search().textMatches(Search.LIST_NAME), words.search().textArgs().toArray());
        }
        sql.add(" AS by_name FROM salon_list l WHERE ");
        if (ask.cityId() == null) {
            sql.add("true");
        } else if (border) {
            sql.add("l.city_id IS DISTINCT FROM ? AND ST_DWithin(l.location, " + POINT + ", " + ACROSS_THE_BORDER + ", false)",
                    ask.cityId(), lng, lat);
        } else {
            sql.add("l.city_id = ?", ask.cityId());
        }
        if (after != null) {
            sql.add(" AND (" + METRES + ", l.shop_id) > (?, ?)", lng, lat, after.distanceMetres(), after.id());
        }
        if (ask.group() != null) {
            sql.add(" AND l.price_group = ?", ask.group().number());
        }
        if (!ask.categories().isEmpty()) {
            sql.add(" AND l.category = ANY (string_to_array(?, ','))",
                    ask.categories().stream().map(Enum::name).sorted().collect(Collectors.joining(",")));
        }
        if (ask.womenStaff()) {
            sql.add(" AND l.women_staff");
        }
        live(sql, ask);
        if (words != null) {
            words.found(sql);
        }
        if (limit != null) {
            sql.add(" ORDER BY " + METRES + " FETCH FIRST (?) ROWS WITH TIES", lng, lat, limit);
        }
        sql.add(")");
    }

    /** What is read live, so that a pause works at once: salons paused, lapsed or without a number for customers, and test salons are left out. */
    private void live(Sql sql, Ask ask) {
        Timestamp now = Timestamp.from(Instant.now(clock));
        sql.add(NOT_PAUSED, now);
        if (payments.ready()) {
            sql.add(NOT_LAPSED, now);
        }
        NumberNeeded.Who who = numbers.who();
        if (who == NumberNeeded.Who.NEW_SALONS || who == NumberNeeded.Who.EVERYBODY) {
            sql.add(NUMBER, numbers.version()).add(who == NumberNeeded.Who.NEW_SALONS ? LIVE_BEFORE : "").add(")");
        }
        if (!ask.withTestSalons()) {
            sql.add(NOT_TEST_SALON);
        }
    }

    private Words words(Search search) {
        if (search == null) {
            return null;
        }
        List<Word> typed = new ArrayList<>();
        if (search.typoWords() != null) {
            for (String w : search.typoWords().split(" ")) {
                int letters = w.codePointCount(0, w.length());
                typed.add(new Word(w, letters < 4 ? List.of() : run(new Sql().add(NEAR_WORDS, w, w, letters,
                        letters >= 7 ? 2 : 1), (rs, i) -> rs.getString(1))));
            }
        }
        return new Words(search, typed);
    }

    /** @param near the words salons use that are a slip away from it */
    private record Word(String word, List<String> near) {
    }

    /**
     * A search against salon_list.words: the whole text in one line, or a picture it names; else, when slips are forgiven, a
     * rough look (each word or a near one is somewhere in it), and only for those it leaves the exact rule, line by line. So
     * exactly what Search.textMatches finds is found. Each line is asked the same rough question first: "haircut facial" is somewhere in
     * most salons and on one line of none, and the exact rule on every line of a whole city takes a second.
     */
    private record Words(Search search, List<Word> typed) {

        void found(Sql sql) {
            sql.add(" AND (l.words LIKE ? ESCAPE '\\' OR l.icons && string_to_array(?, ',')", search.likePattern(),
                    String.join(",", search.serviceIcons()));
            // One word that nobody spells nearly so: the first look said it all
            if (typed.size() > 1 || typed.stream().anyMatch(w -> !w.near().isEmpty())) {
                sql.add(" OR (");
                roughly(sql, "l.words");
                sql.add("EXISTS (SELECT 1 FROM unnest(string_to_array(l.words, chr(10))) AS line(name) WHERE line.name <> '' AND ");
                roughly(sql, Search.LIST_LINE);
                sql.add(search.textMatches(Search.LIST_LINE) + "))", search.textArgs().toArray());
            }
            sql.add(")");
        }

        /** Each word, or a near one, is somewhere in this column, then " AND ". */
        private void roughly(Sql sql, String column) {
            for (Word w : typed) {
                sql.add("(strpos(" + column + ", ?) > 0", w.word());
                if (!w.near().isEmpty()) {
                    sql.add(" OR " + column + " LIKE ANY (string_to_array(?, chr(10)))",
                            w.near().stream().map(n -> "%" + n + "%").collect(Collectors.joining("\n")));
                }
                sql.add(") AND ");
            }
        }
    }

    private <T> List<T> run(Sql sql, RowMapper<T> row) {
        String text = sql.text.toString();
        PreparedStatementSetter values = ps -> {
            ps.setQueryTimeout(seconds);
            for (int i = 0; i < sql.args.size(); i++) {
                ps.setObject(i + 1, sql.args.get(i));
            }
        };
        return reads.read(jdbc -> jdbc.query(text, values, row));
    }

    private static PriceGroup group(Object number) {
        return PriceGroup.of((Number) number);
    }
}
