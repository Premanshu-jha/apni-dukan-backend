package in.apnidukan.salon.api;

import in.apnidukan.common.context.CurrentUserProvider;
import in.apnidukan.salon.service.SalonSupportService;
import in.apnidukan.salon.service.SalonSupportService.CustomerStrikes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Apni Dukan support on the admin website. Strikes: super admins only (a field agent gets 403 SUPER_ADMIN_ONLY, a
 * support person 404). Walk-in numbers (M11, lookup and delete): support people and super admins only (anyone else,
 * field agents too, 403 SUPPORT_ONLY). Every phone number goes in a POST body, never in a URL, and is never logged.
 */
@RestController
@RequestMapping("/api/v1/admin/salon")
public class SalonSupportController {

    private final SalonSupportService support;
    private final CurrentUserProvider currentUser;

    public SalonSupportController(SalonSupportService support, CurrentUserProvider currentUser) {
        this.support = support;
        this.currentUser = currentUser;
    }

    /**
     * A customer's strikes (latest first) and until when online booking is blocked, by their phone. A POST so the
     * phone number stays out of URLs (and so out of proxy and access logs).
     */
    @PostMapping("/strikes/lookup")
    public CustomerStrikes strikes(@Valid @RequestBody Lookup body) {
        return support.strikes(currentUser.get().userId(), body.phone());
    }

    public record Lookup(@NotBlank @Size(max = 20) String phone) {
    }

    /** Take back the strike from this booking, with the reason (kept in the booking's history). 204. */
    @PostMapping("/strikes/{appointmentId}/remove")
    public ResponseEntity<Void> removeStrike(@PathVariable UUID appointmentId, @Valid @RequestBody RemoveStrike body) {
        support.removeStrike(currentUser.get().userId(), appointmentId, body.reason());
        return ResponseEntity.noContent().build();
    }

    /** One salon's walk-in number, for support's delete (M11). */
    public record WalkInNumber(@NotNull UUID shopId, @NotBlank @Size(max = 20) String phone) {
    }

    /**
     * M11: the salons holding one walk-in number (walk-in rows, a birthday or loyalty), so support can delete it where
     * the walk-in asks without knowing the salon: {@code [{shopId, shopCode, salonName, walkIns, birthday, loyalty}]},
     * by name, at
     * most 50; {@code []} when none. Support people and super admins (403 SUPPORT_ONLY); 400 INVALID_PHONE; 429
     * TOO_MANY_REQUESTS past 30 an hour per person; 503 SERVICE_BUSY while that count can't be checked.
     */
    @PostMapping("/walk-in-numbers/lookup")
    public java.util.List<SalonSupportService.SalonWithNumber> lookUpWalkInNumber(
            @Valid @RequestBody Lookup body) {
        return support.lookUpWalkInNumber(currentUser.get().userId(), body.phone());
    }

    /**
     * M11: deletes one walk-in number's rows at one salon (support and super admins; 403 SUPPORT_ONLY, 400
     * INVALID_PHONE, 404 SHOP_NOT_FOUND). See SalonSupportService.
     */
    @PostMapping("/walk-in-numbers/delete")
    public in.apnidukan.salon.service.SalonSupportService.NumberDeleted deleteWalkInNumber(
            @Valid @RequestBody WalkInNumber body) {
        return support.deleteWalkInNumber(currentUser.get().userId(), body.shopId(), body.phone());
    }

    /** @param reason why, e.g. "Customer was in the chair; barber pressed No-show by mistake" */
    public record RemoveStrike(@NotBlank @Size(max = 200) String reason) {
    }
}
