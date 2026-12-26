package in.apnidukan.salon.service;

import in.apnidukan.common.context.SalonCategory;
import in.apnidukan.salon.api.SalonResponses.CatalogService;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The common services a salon ticks at registration (GET /salon/service-catalog), each with a suggested time,
 * come-back interval and whether its price is a "from" price. The owner sets each price and may change the rest;
 * anything else he types in as his own service. Suggestions only: nothing here is stored or checked against later.
 * The list is the same for every salon; its order follows the kind of salon.
 */
final class ServiceCatalog {

    static final List<CatalogService> SERVICES = List.of(
            service("Haircut", 30, 21),
            service("Beard trim", 15, 7),
            service("Haircut and beard", 45, 21),
            service("Clean shave", 20, 7),
            service("Kids haircut", 20, 30),
            service("Women's haircut", 45, 42),
            service("Hair wash", 15, 0),
            service("Head massage", 20, 14),
            service("Hair colour", 60, 30),
            service("Beard colour", 30, 21),
            service("Hair spa", 45, 30),
            service("Hair straightening", 120, 90),
            service("Facial", 45, 30),
            service("Face clean-up", 30, 21),
            service("Eyebrow threading", 15, 14),
            service("Waxing", 45, 28),
            service("Manicure", 30, 28),
            service("Pedicure", 45, 28),
            fromPrice("Make-up", 60),
            fromPrice("Bridal make-up", 180),
            fromPrice("Mehendi", 60),
            service("Saree draping", 30, 0),
            // To talk about the date and try a look: booked like any service, unlike the wedding day itself
            service("Bridal trial", 60, 0),
            // Its price decides a spa's price group (CommonService.MASSAGE)
            service("Body massage, 60 minutes", 60, 30));

    private static final Map<String, CatalogService> BY_NAME =
            SERVICES.stream().collect(Collectors.toMap(CatalogService::name, Function.identity()));

    private static final List<CatalogService> PARLOUR = ordered(
            "Eyebrow threading", "Facial", "Waxing", "Face clean-up", "Women's haircut", "Make-up", "Bridal make-up",
            "Bridal trial", "Mehendi", "Saree draping", "Hair spa", "Hair colour", "Hair straightening", "Hair wash", "Head massage",
            "Manicure", "Pedicure", "Kids haircut", "Haircut", "Haircut and beard", "Beard trim", "Clean shave",
            "Beard colour", "Body massage, 60 minutes");

    private static final List<CatalogService> MENS = ordered(
            "Haircut", "Beard trim", "Haircut and beard", "Clean shave", "Kids haircut", "Hair colour",
            "Beard colour", "Head massage", "Hair wash", "Facial", "Face clean-up", "Hair spa",
            "Hair straightening", "Pedicure", "Manicure", "Eyebrow threading", "Waxing", "Make-up", "Bridal make-up",
            "Bridal trial", "Mehendi", "Body massage, 60 minutes", "Women's haircut", "Saree draping");

    /** Unisex and "Other", and a salon that hasn't said its kind: what both men and women ask for comes first. */
    private static final List<CatalogService> UNISEX = ordered(
            "Haircut", "Women's haircut", "Beard trim", "Hair colour", "Hair spa", "Facial", "Eyebrow threading", "Waxing",
            "Haircut and beard", "Clean shave", "Kids haircut", "Beard colour", "Head massage", "Hair wash",
            "Face clean-up", "Hair straightening", "Pedicure", "Manicure", "Make-up", "Bridal make-up", "Bridal trial",
            "Mehendi", "Saree draping", "Body massage, 60 minutes");

    private static final List<CatalogService> SPA = ordered(
            "Body massage, 60 minutes", "Head massage", "Facial", "Hair spa", "Face clean-up", "Pedicure", "Manicure", "Waxing", "Eyebrow threading",
            "Women's haircut", "Make-up", "Bridal make-up", "Bridal trial", "Mehendi", "Saree draping", "Hair colour",
            "Hair straightening", "Hair wash", "Kids haircut", "Haircut", "Haircut and beard", "Beard trim",
            "Clean shave", "Beard colour");

    /** @param category the salon's kind; null when it hasn't said */
    static List<CatalogService> forKind(SalonCategory category) {
        if (category == null) {
            return UNISEX;
        }
        return switch (category) {
            case BEAUTY_PARLOUR -> PARLOUR;
            case MENS_SALON -> MENS;
            case SPA_WELLNESS -> SPA;
            case UNISEX_SALON, OTHER -> UNISEX;
        };
    }

    private static CatalogService service(String name, int minutes, int returnAfterDays) {
        return new CatalogService(name, minutes, returnAfterDays, false);
    }

    /** Priced "from": it can go up at the salon. No come-back reminder: it is for an occasion. */
    private static CatalogService fromPrice(String name, int minutes) {
        return new CatalogService(name, minutes, 0, true);
    }

    private static List<CatalogService> ordered(String... names) {
        return List.of(names).stream().map(BY_NAME::get).toList();
    }

    private ServiceCatalog() {
    }
}
