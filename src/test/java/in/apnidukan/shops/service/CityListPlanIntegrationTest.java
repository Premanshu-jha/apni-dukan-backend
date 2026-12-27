package in.apnidukan.shops.service;

import in.apnidukan.common.context.CityList.Ask;
import in.apnidukan.common.context.PriceGroup;
import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.common.context.ShopDirectory.Cursor;
import in.apnidukan.common.context.ShopDirectory.Search;
import in.apnidukan.support.CapturingSenders;
import in.apnidukan.support.TestContainers;
import in.apnidukan.support.TestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The city list walks its map index outward and never reads or sorts a whole city, whatever is asked for: the plan Postgres makes
 * with 6,000 salons in one city and 6,000 elsewhere. Somebody who puts the point into a WITH row, or the id into the inner order, makes
 * this fail.
 */
@EnabledIf("in.apnidukan.support.TestContainers#dockerAvailable")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(CapturingSenders.class)
class CityListPlanIntegrationTest {

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        TestContainers.register(registry);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired CityListReads reads;

    @Test
    void everyPageWalksTheIndex() {
        TestData.clean(jdbc);
        int city = jdbc.queryForObject("SELECT city_id FROM city_pincodes WHERE pincode = '500084'", Integer.class);
        int town = jdbc.queryForObject("SELECT city_id FROM city_pincodes WHERE pincode = '506002'", Integer.class);
        for (int id : new int[] {city, town}) {
            jdbc.update("INSERT INTO salon_list (shop_id, city_id, location, price_group, category, words, icons) SELECT "
                    + "gen_random_uuid(), ?, ST_SetSRID(ST_MakePoint(? + random() * 0.4, ? + random() * 0.4), 4326)::geography, "
                    + "1 + n % 3, (ARRAY['MENS_SALON', 'BEAUTY_PARLOUR'])[1 + n % 2], chr(10) || 'salon ' || n || chr(10) || 'haircut' "
                    + "|| chr(10), ARRAY['HAIRCUT'] FROM generate_series(1, 6000) n", id, id == city ? 78.2 : 79.4,
                    id == city ? 17.2 : 17.8);
        }
        jdbc.execute("ANALYZE salon_list");
        try {
            Ask all = new Ask(city, 17.4, 78.4, null, Set.of(), false, null, false);
            for (Ask ask : List.of(all, all.ofGroup(PriceGroup.MID), new Ask(city, 17.4, 78.4, PriceGroup.HIGHER,
                    Set.of(SalonCategory.MENS_SALON), false, null, false))) {
                walks(ask, null, "ix_salon_list_city_location");
                walks(ask, new Cursor(9_000, UUID.randomUUID()), "ix_salon_list_city_location");
            }
            walks(all.everywhere(), null, "ix_salon_list_location");
            walks(all.everywhere(), new Cursor(9_000, UUID.randomUUID()), "ix_salon_list_location");
        } finally {
            TestData.clean(jdbc);
            jdbc.execute("ANALYZE salon_list");
        }
    }

    /**
     * Each word is in every salon here and no line has both: every line is asked the cheap question before the exact rule, which on a whole
     * city took a second (Siddharth's S1: 20,000 salons, 617 to 115 ms and 1,084 to 230 ms).
     */
    @Test
    void twoServicesInOneSearchAskEachLineTheCheapQuestionFirst() {
        Ask ask = new Ask(null, 17.4, 78.4, null, Set.of(), false, new Search("%haircut facial%", "haircut facial", List.of()), false);
        String plan = String.join("\n", reads.plan(ask, null, 31));
        assertThat(plan).containsPattern("strpos\\((\\w+\\.)?name, 'haircut'").containsPattern("strpos\\((\\w+\\.)?name, 'facial'");
    }

    private void walks(Ask ask, Cursor after, String index) {
        String plan = String.join("\n", reads.plan(ask, after, 31));
        assertThat(plan).contains("using " + index + " on salon_list").contains("Order By: (location <-> ")
                .doesNotContain("Seq Scan on salon_list")
                // Those across the border may be read this way: only what is within 2 km
                .doesNotContain("Bitmap Index Scan on ix_salon_list_city_location");
        if (ask.cityId() == null) {
            assertThat(plan).doesNotContain("Bitmap Heap Scan on salon_list");
        }
    }
}
