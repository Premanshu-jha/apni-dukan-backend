package in.apnidukan.salon.service;

import in.apnidukan.common.context.CityList.Listed;
import in.apnidukan.common.context.ShopDirectory.ShopCard;
import in.apnidukan.common.files.FileRefs;
import in.apnidukan.salon.api.BookingResponses.PriceLine;
import in.apnidukan.salon.api.BookingResponses.SalonSummary;
import in.apnidukan.salon.api.SalonListResponses.KnownFor;
import in.apnidukan.salon.api.SalonListResponses.ListedSalon;
import in.apnidukan.salon.domain.BookedService;
import in.apnidukan.salon.domain.CommonService;
import in.apnidukan.salon.domain.SalonTime;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A salon's card, the same in the list of the city (CitySalons) and among the saved ones (MySalons). One read for all of them,
 * the small photos; everything else is in memory already.
 */
@Component
class ListCards {

    private static final int PRICES = 2;

    private final SalonLoads loads;
    private final FileRefs files;

    ListCards(SalonLoads loads, FileRefs files) {
        this.loads = loads;
        this.files = files;
    }

    /**
     * @param summaries of the same salons, in the same order
     * @param currents  of them; the caller has read how busy those are that take bookings now (SalonLoads.forCards)
     * @param searched  a service was looked for: each summary names what was found first
     */
    List<ListedSalon> of(List<Listed> page, List<SalonSummary> summaries, Map<UUID, SalonSetups.Current> currents,
                         boolean searched, Instant now) {
        Map<UUID, String> small = files.smallLinks(page.stream().map(Listed::card).map(ShopCard::shopPhotoFileId)
                .filter(Objects::nonNull).toList());
        List<ListedSalon> out = new ArrayList<>();
        for (int i = 0; i < page.size(); i++) {
            UUID photo = page.get(i).card().shopPhotoFileId();
            SalonSummary s = summaries.get(i);
            SalonSetups.Current current = currents.get(s.id());
            out.add(ListedSalon.of(s, page.get(i), photo == null ? null : small.get(photo), prices(s, current, searched),
                    offerFreeToday(s, current, now).orElse(null), knownFor(current)));
        }
        return out;
    }

    /** What it is known for, from its setup in memory: no read. */
    static List<KnownFor> knownFor(SalonSetups.Current current) {
        return current == null ? List.of() : current.setup().knownFor().stream()
                .map(k -> new KnownFor(k.name(), current.setup().icon(k.serviceId()))).toList();
    }

    /**
     * The card's two prices: the service that was searched (the summary has those first), then the most common one for this
     * kind of salon, the first it is known for, the next common ones, then the salon's own order. From its setup in memory.
     */
    static List<PriceLine> prices(SalonSummary s, SalonSetups.Current current, boolean searched) {
        Map<String, PriceLine> out = new LinkedHashMap<>();
        if (searched && !s.topServices().isEmpty()) {
            PriceLine found = s.topServices().get(0);
            out.put(found.name(), found);
        }
        if (current != null) {
            List<BookedService> bookable = current.setup().bookable();
            List<BookedService> usual = new ArrayList<>();
            for (CommonService common : CommonService.of(s.category())) {
                bookable.stream().filter(b -> CommonService.recognise(b.name(), b.durationMin(), s.category())
                        .filter(common::equals).isPresent()).findFirst().ifPresent(usual::add);
            }
            current.setup().knownFor().stream().findFirst().ifPresent(k -> usual.add(Math.min(1, usual.size()), k));
            usual.forEach(b -> out.putIfAbsent(b.name(), new PriceLine(b.name(), b.pricePaise(), b.priceIsFrom())));
        }
        s.topServices().forEach(p -> out.putIfAbsent(p.name(), p));
        return out.values().stream().limit(PRICES).toList();
    }

    /**
     * Whether something in the card's offer can still be booked today inside its hours; empty when it doesn't run today, or the
     * salon takes no bookings now. No
     * read: today's busy times are in memory already, for how busy the salon is (SalonLoads.forCards).
     */
    private Optional<Boolean> offerFreeToday(SalonSummary s, SalonSetups.Current current, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, SalonTime.ZONE);
        if (s.offer() == null || !s.offer().lower() || current == null || current.closedAt(now) || today.isBefore(s.offer().startsOn())
                || today.isAfter(s.offer().endsOn())) {
            return Optional.empty();
        }
        return current.setup().offersFrom(today).stream().filter(o -> o.id().equals(s.offer().id())).findFirst()
                .map(o -> loads.part(current, current.setup().bookable().stream().filter(b -> o.priced(b) != null)
                        .map(BookedService::serviceId).collect(Collectors.toSet()), today, o.fromMin(), o.toMin(), now)
                        .filter(r -> r.firstFree() != null).isPresent());
    }
}
