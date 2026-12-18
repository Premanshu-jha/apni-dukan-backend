package in.apnidukan.salon.service;

import in.apnidukan.common.context.ProSalons;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** The helpdesk's question "is this salon on Pro?", answered by the salon's plan in effect (SalonFeatures). */
@Component
class SalonProSalons implements ProSalons {

    private final SalonFeatures features;

    SalonProSalons(SalonFeatures features) {
        this.features = features;
    }

    @Override
    public boolean pro(UUID shopId) {
        return features.pro(shopId);
    }
}
