package in.apnidukan.salon.repo;

import in.apnidukan.salon.domain.CardContent;
import in.apnidukan.salon.domain.CardDid;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Whose ads a person saw and hid (salon_ad_seen, salon_ad_hides, V293). Every read and write by a person is of their own
 * rows; the owner gets totals.
 */
@Repository
public class SalonAdStore {

    private final JdbcTemplate jdbc;

    public SalonAdStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- the person ----------

    /**
     * When an ad of a salon was on their screen.
     * @param at     the first time on the last day they saw it
     * @param before the same of the day before that; null: none
     */
    public record Seen(Instant at, Instant before) {
        /** As it was at that moment (a day's first showing is the only one written); null: not seen by then. */
        public Instant by(Instant moment) {
            return !at.isAfter(moment) ? at : before;
        }
    }

    /**
     * @param not  salons whose ad they don't get: booked before, whatever came of it, saved, stopped, hidden, told us that
     *             a card of it isn't right to show, also one in their messages, or they work there
     * @param seen the ads they saw, by salon
     */
    public record Hers(Set<UUID> not, Map<UUID, Seen> seen) {
        public Hers {
            not = Set.copyOf(not);
            seen = Map.copyOf(seen);
        }
    }

    /** One statement, each part by an index that starts with the person. */
    public Hers hers(UUID userId, Instant seenSince) {
        Set<UUID> not = new HashSet<>();
        Map<UUID, Seen> seen = new HashMap<>();
        jdbc.query("""
                SELECT shop_id, NULL::timestamptz AS shown_at, NULL::timestamptz AS seen_before_at
                FROM appointments WHERE customer_id = ? AND kind = 'BOOKING'
                UNION SELECT shop_id, NULL, NULL FROM salon_saves WHERE user_id = ?
                UNION SELECT shop_id, NULL, NULL FROM salon_offer_mutes WHERE user_id = ? AND stopped_at IS NOT NULL
                UNION SELECT shop_id, NULL, NULL FROM salon_ad_hides WHERE user_id = ?
                UNION SELECT shop_id, NULL, NULL FROM shop_members WHERE user_id = ?
                UNION SELECT shop_id, NULL, NULL FROM salon_card_sends WHERE user_id = ? AND kind = 'NEW_PEOPLE'
                    AND report_reason = 'NOT_RIGHT'
                UNION ALL SELECT shop_id, shown_at, seen_before_at FROM salon_ad_seen WHERE user_id = ? AND shown_at >= ?
                """, rs -> {
                    UUID shopId = rs.getObject("shop_id", UUID.class);
                    OffsetDateTime at = rs.getObject("shown_at", OffsetDateTime.class);
                    OffsetDateTime before = rs.getObject("seen_before_at", OffsetDateTime.class);
                    if (at == null) {
                        not.add(shopId);
                    } else {
                        seen.put(shopId, new Seen(at.toInstant(), before == null ? null : before.toInstant()));
                    }
                }, userId, userId, userId, userId, userId, userId, userId, AppointmentStore.at(seenSince));
        return new Hers(not, seen);
    }

    /**
     * They did this with these ads (and so what comes before it, see CardDid). A salon has one row a person: the same again
     * on one day changes nothing, from whichever phone or server. Only ads that are on, or were a moment ago
     * ({@code replacedSince}: he changed it while they looked), and never the salon's own people.
     * @param today when the present day began (India's)
     */
    public void did(UUID userId, Collection<UUID> cardIds, CardDid did, Instant now, Instant today, Instant replacedSince) {
        boolean opened = did != CardDid.SHOWN;
        jdbc.update("""
                INSERT INTO salon_ad_seen AS d (user_id, shop_id, card_id, shown_at, opened_at, link_at, called_at)
                SELECT DISTINCT ON (c.shop_id) ?::uuid, c.shop_id, c.id, n.at, CASE WHEN ? THEN n.at END,
                    CASE WHEN ? THEN n.at END, CASE WHEN ? THEN n.at END
                FROM salon_cards c, (SELECT ?::timestamptz AS at) n
                WHERE c.id = ANY (?) AND c.kind = 'NEW_PEOPLE' AND c.check_state = 'OK' AND c.taken_off_at IS NULL
                    AND c.hidden_at IS NULL AND c.ended_at IS NULL AND (c.is_current AND c.is_on OR c.replaced_at >= ?)
                    AND NOT EXISTS (SELECT 1 FROM shop_members m WHERE m.shop_id = c.shop_id AND m.user_id = ?)
                ORDER BY c.shop_id, c.is_current DESC, c.created_at DESC
                ON CONFLICT (user_id, shop_id) DO UPDATE SET card_id = EXCLUDED.card_id,
                    seen_before_at = CASE WHEN d.shown_at < ? THEN d.shown_at ELSE d.seen_before_at END,
                    shown_at = CASE WHEN d.shown_at < ? THEN EXCLUDED.shown_at ELSE d.shown_at END,
                    opened_at = COALESCE(EXCLUDED.opened_at, d.opened_at),
                    link_at = COALESCE(EXCLUDED.link_at, d.link_at),
                    called_at = COALESCE(EXCLUDED.called_at, d.called_at),
                    opened_before_at = CASE WHEN EXCLUDED.opened_at IS NOT NULL AND d.opened_at < ? THEN d.opened_at
                        ELSE d.opened_before_at END,
                    link_before_at = CASE WHEN EXCLUDED.link_at IS NOT NULL AND d.link_at < ? THEN d.link_at
                        ELSE d.link_before_at END,
                    called_before_at = CASE WHEN EXCLUDED.called_at IS NOT NULL AND d.called_at < ? THEN d.called_at
                        ELSE d.called_before_at END
                WHERE d.shown_at < ? OR d.card_id <> EXCLUDED.card_id
                    OR EXCLUDED.opened_at IS NOT NULL AND (d.opened_at IS NULL OR d.opened_at < ?)
                    OR EXCLUDED.link_at IS NOT NULL AND (d.link_at IS NULL OR d.link_at < ?)
                    OR EXCLUDED.called_at IS NOT NULL AND (d.called_at IS NULL OR d.called_at < ?)
                """, ps -> {
                    ps.setObject(1, userId);
                    ps.setBoolean(2, opened);
                    ps.setBoolean(3, did == CardDid.LINK);
                    ps.setBoolean(4, did == CardDid.CALL);
                    ps.setObject(5, AppointmentStore.at(now));
                    ps.setArray(6, ps.getConnection().createArrayOf("uuid", cardIds.toArray()));
                    ps.setObject(7, AppointmentStore.at(replacedSince));
                    ps.setObject(8, userId);
                    for (int i = 9; i <= 17; i++) {
                        ps.setObject(i, AppointmentStore.at(today));
                    }
                });
    }

    /** Hidden already: nothing changes. */
    public void hide(UUID userId, UUID shopId, Instant now) {
        jdbc.update("INSERT INTO salon_ad_hides (user_id, shop_id, hidden_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                userId, shopId, AppointmentStore.at(now));
    }

    public void showAgain(UUID userId, UUID shopId) {
        jdbc.update("DELETE FROM salon_ad_hides WHERE user_id = ? AND shop_id = ?", userId, shopId);
    }

    // ---------- the owner ----------

    /**
     * People, each once. Exact: only for rounding (PrivateTotal) and for the two lines that depend on them.
     * @param thisShown of those, the ones who last saw the ad in the design it has now
     */
    public record Totals(int shown, int opened, int link, int called, int booked, int thisShown, int thisBooked) {
        public static final Totals NONE = new Totals(0, 0, 0, 0, 0, 0, 0);
    }

    /**
     * What came of this owner's ad in that time (ix_salon_ad_seen_shop), up to the last midnight and "booked" as for his other
     * cards (CardSendStore.totals): made after they last saw it before that, within 14 days, not cancelled. Without anybody who
     * owns or works at a salon: a rival's staff aren't new people. Whoever it is can still make up a showing: never a price, an
     * order or a promise by these numbers.
     */
    public Totals totals(UUID shopId, UUID ownerId, CardContent design, Instant since, Instant until) {
        return jdbc.queryForObject("""
                WITH f AS (SELECT ?::timestamptz AS since, ?::timestamptz AS until), booked AS MATERIALIZED (
                    SELECT a.customer_id, a.created_at FROM appointments a, f WHERE a.shop_id = ? AND a.kind = 'BOOKING'
                        AND a.starts_at >= f.since AND a.created_at < f.until AND (a.status NOT IN ('CANCELLED_BY_CUSTOMER',
                            'CANCELLED_BY_SALON') OR a.updated_at >= f.until)),
                people AS MATERIALIZED (
                    SELECT CASE WHEN d.opened_at < f.until THEN d.opened_at ELSE d.opened_before_at END AS opened_at,
                        CASE WHEN d.link_at < f.until THEN d.link_at ELSE d.link_before_at END AS link_at,
                        CASE WHEN d.called_at < f.until THEN d.called_at ELSE d.called_before_at END AS called_at,
                        c.design = ? AND c.photo_file_id IS NOT DISTINCT FROM ?::uuid
                            AS same, COALESCE(bool_or(b.created_at >= d.seen_at
                            AND b.created_at < d.seen_at + make_interval(days => ?)), false) AS booked
                    FROM f JOIN LATERAL (SELECT x.*, CASE WHEN x.shown_at < f.until THEN x.shown_at ELSE x.seen_before_at END
                            AS seen_at FROM salon_ad_seen x WHERE x.shop_id = ? AND x.shown_at >= f.since) d
                            ON d.seen_at >= f.since
                        JOIN salon_cards c ON c.id = d.card_id AND c.owner_id = ?
                        LEFT JOIN booked b ON b.customer_id = d.user_id
                    WHERE NOT EXISTS (SELECT 1 FROM shop_members m JOIN shops w ON w.id = m.shop_id AND w.type = 'SALON'
                        WHERE m.user_id = d.user_id)
                    GROUP BY d.user_id, d.opened_at, d.opened_before_at, d.link_at, d.link_before_at, d.called_at,
                        d.called_before_at, f.until, c.id)
                SELECT count(*) AS shown, count(*) FILTER (WHERE opened_at >= f.since) AS opened,
                    count(*) FILTER (WHERE link_at >= f.since) AS link, count(*) FILTER (WHERE called_at >= f.since) AS called,
                    count(*) FILTER (WHERE booked) AS booked, count(*) FILTER (WHERE same) AS this_shown,
                    count(*) FILTER (WHERE same AND booked) AS this_booked
                FROM people, f
                """, (rs, i) -> new Totals(rs.getInt("shown"), rs.getInt("opened"), rs.getInt("link"), rs.getInt("called"),
                        rs.getInt("booked"), rs.getInt("this_shown"), rs.getInt("this_booked")),
                AppointmentStore.at(since), AppointmentStore.at(until), shopId, design.design(), design.photoFileId(),
                (int) CardSendStore.THEN_BOOKED.toDays(), shopId, ownerId);
    }

    // ---------- clean-up ----------

    /** A deleted account: which ads it saw and hid. */
    public void forget(UUID userId) {
        jdbc.update("DELETE FROM salon_ad_seen WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM salon_ad_hides WHERE user_id = ?", userId);
    }

    /** Up to {@code max} rows last seen before then, or of a closed salon; salon by salon (ix_salon_ad_seen_shop). */
    public int purge(Instant before, int max) {
        return jdbc.update("""
                DELETE FROM salon_ad_seen d USING (SELECT x.user_id, x.shop_id, s.until
                    FROM (SELECT id, CASE WHEN status = 'CLOSED' THEN 'infinity' ELSE ? END::timestamptz AS until
                        FROM shops WHERE type = 'SALON') s
                    CROSS JOIN LATERAL (SELECT o.user_id, o.shop_id FROM salon_ad_seen o WHERE o.shop_id = s.id
                        AND o.shown_at < s.until LIMIT ?) x LIMIT ?) g
                WHERE d.user_id = g.user_id AND d.shop_id = g.shop_id AND d.shown_at < g.until
                """, AppointmentStore.at(before), max, max);
    }

    /** Up to {@code max} hides of closed salons. */
    public int purgeHides(int max) {
        return jdbc.update("DELETE FROM salon_ad_hides h USING (SELECT i.user_id, i.shop_id FROM salon_ad_hides i JOIN shops s "
                + "ON s.id = i.shop_id AND s.status = 'CLOSED' LIMIT ?) g WHERE h.user_id = g.user_id AND h.shop_id = g.shop_id",
                max);
    }
}
