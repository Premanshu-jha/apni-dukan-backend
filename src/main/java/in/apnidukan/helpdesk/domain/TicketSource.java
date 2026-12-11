package in.apnidukan.helpdesk.domain;

/**
 * Where a ticket came from: an email to the support address (EMAIL: the Email Worker posts it to
 * /api/v1/helpdesk/inbound), "Need help" in the customer or partner app, a WhatsApp message to the support number
 * (WhatsAppInbox), or a ticket support made by hand on the admin website (EMAIL_MANUAL).
 */
public enum TicketSource {
    EMAIL,
    CUSTOMER,
    PARTNER,
    WHATSAPP,
    EMAIL_MANUAL
}
