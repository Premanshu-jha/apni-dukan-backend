package in.apnidukan.shops.service;

import in.apnidukan.common.context.PaymentsReady;
import org.springframework.stereotype.Component;

/**
 * {@link PaymentsReady}: Razorpay's keys and any of the three plans' Razorpay plans are set. Without payments set up
 * (a server missing its Razorpay settings) nobody is hidden for not paying.
 */
@Component
public class RazorpayPaymentsReady implements PaymentsReady {

    private final RazorpayGateway razorpay;
    private final PlanCatalog catalog;

    public RazorpayPaymentsReady(RazorpayGateway razorpay, PlanCatalog catalog) {
        this.razorpay = razorpay;
        this.catalog = catalog;
    }

    @Override
    public boolean ready() {
        return razorpay.keysSet() && catalog.anyOffered();
    }
}
