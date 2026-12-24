package in.apnidukan.salon.api;

import in.apnidukan.salon.api.SalonWebPageViews.WebPage;
import in.apnidukan.salon.service.SalonWebPage;
import in.apnidukan.salon.service.WebPageDoor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** What the page behind a salon's shared link (clozest.in/salons/{id}, clozest.in/s/{code}) shows. Read by our website's server only. */
@RestController
public class SalonWebPageController {

    private final SalonWebPage pages;

    public SalonWebPageController(SalonWebPage pages) {
        this.pages = pages;
    }

    /**
     * One live salon by its long id or its short link's code (never by its shop number, which could be counted through); with {@code day}, that
     * day's free times for the {@code service} named, or for its first; a service without a day: today's. 503 WEB_PAGE_OFF, 403 BAD_SECRET, 429
     * TOO_MANY_REQUESTS, 503 SERVICE_BUSY: the website then shows its general page. 404 SALON_NOT_FOUND: not on Clozest
     * now.
     */
    @GetMapping("/api/v1/web/salons/{id}")
    public WebPage page(@RequestHeader(value = WebPageDoor.HEADER, required = false) String secret, @PathVariable String id,
                        @RequestParam(required = false) String day, @RequestParam(required = false) String service) {
        return pages.page(secret, id, day, service);
    }
}
