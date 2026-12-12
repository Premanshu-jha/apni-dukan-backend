package in.apnidukan.helpdesk.domain;

/**
 * Where a ticket came from: an email to the support address, "Need help" in the customer or partner app, or a WhatsApp
 * message to the support number (WhatsAppInbox).
 */
public enum TicketSource {
    EMAIL,
    CUSTOMER,
    PARTNER,
    WHATSAPP
}
