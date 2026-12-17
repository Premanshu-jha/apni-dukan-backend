package in.apnidukan.common.context;

import java.util.UUID;

/**
 * Whether a salon is on Clozest Pro now (its plan in effect: the salon module's SalonFeatures), for the helpdesk's
 * priority support, so the helpdesk never reads the salon or shops modules' tables.
 */
public interface ProSalons {

    boolean pro(UUID shopId);
}
