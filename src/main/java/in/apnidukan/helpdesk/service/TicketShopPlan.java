package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.ShopDirectory;
import in.apnidukan.common.context.ShopMemberships;
import in.apnidukan.common.context.ShopPlanSummaries;
import in.apnidukan.common.context.TeamRole;
import in.apnidukan.common.context.UserDirectory;
import in.apnidukan.common.error.ApiException;
import in.apnidukan.helpdesk.domain.Ticket;
import in.apnidukan.helpdesk.repo.TicketStore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Deepak's 1: the plan and payments of the salon behind a ticket, so support can answer "am I paid up?" and "is my
 * AutoPay off?" without asking a super admin. Read only, and only what support needs (ShopPlanSummaries: the plan's
 * price, no other amounts, no ids). A support person sees it on the tickets they hold; super admins on any ticket.
 */
@Service
public class TicketShopPlan {

    /**
     * The answer: the salon's name and its summary (ShopPlanSummaries.PlanSummary's fields).
     * @param role the person's role at the salon (OWNER, HELPER, BARBER): a helper's or barber's word about money
     *             is second-hand
     */
    public record ShopPlan(String shopName, String role, String plan, int pricePerMonth, String state,
                           Instant trialEndsAt, Instant paidUntil, String autoPay, String paysWith,
                           String autoPayMethod, ShopPlanSummaries.PlanChange planChangeWaiting,
                           ShopPlanSummaries.LastPayment lastPayment, boolean autoPayFailed, String failedWith) {
    }

    private final TicketStore tickets;
    private final UserDirectory users;
    private final ShopMemberships memberships;
    private final ShopDirectory shops;
    private final ShopPlanSummaries summaries;

    public TicketShopPlan(TicketStore tickets, UserDirectory users, ShopMemberships memberships, ShopDirectory shops,
                          ShopPlanSummaries summaries) {
        this.tickets = tickets;
        this.users = users;
        this.memberships = memberships;
        this.shops = shops;
        this.summaries = summaries;
    }

    /**
     * The salon of the ticket's person. 404 for anyone not handling tickets and for a support person who doesn't
     * hold the ticket (as the ticket itself); 404 SALON_NOT_FOUND when the person works in no salon.
     */
    @Transactional(readOnly = true)
    public ShopPlan of(UUID adminId, UUID ticketId) {
        TeamRole role = users.teamRole(adminId);
        if (!role.handlesTickets()) {
            throw ApiException.notFound("Page");
        }
        Ticket t = tickets.find(ticketId).orElseThrow(() -> ApiException.notFound("Ticket"));
        if (role == TeamRole.SUPPORT && !adminId.equals(t.assigneeId())) {
            throw ApiException.notFound("Ticket");
        }
        ShopMemberships.Membership m = t.requesterId() == null ? null
                : memberships.find(t.requesterId()).filter(x -> "SALON".equals(x.shopType())).orElse(null);
        ShopPlanSummaries.PlanSummary s = m == null ? null : summaries.summary(m.shopId()).orElse(null);
        if (s == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "SALON_NOT_FOUND", "This person works in no salon.");
        }
        String name = shops.find(m.shopId()).map(ShopDirectory.ShopCard::name).orElse(null);
        return new ShopPlan(name, m.role(), s.plan(), s.pricePerMonth(), s.state(), s.trialEndsAt(), s.paidUntil(),
                s.autoPay(), s.paysWith(), s.autoPayMethod(), s.planChangeWaiting(), s.lastPayment(),
                s.autoPayFailed(), s.failedWith());
    }
}
