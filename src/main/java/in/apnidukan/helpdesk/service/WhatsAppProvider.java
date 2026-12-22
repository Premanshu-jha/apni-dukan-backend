package in.apnidukan.helpdesk.service;

import java.util.List;

/**
 * Sends WhatsApp messages and fetches the media people send, through whichever provider the owner chose (Meta's Cloud
 * API, or a BSP that speaks Meta's message format). Implemented by {@link CloudApiWhatsApp}; tests use a fake server
 * behind it. Never logs message texts, numbers or keys.
 */
public interface WhatsAppProvider {

    /** A free-form text (only inside Meta's 24-hour window). Returns the provider's message id (wamid). */
    String sendText(String to, String body);

    /**
     * An approved template (outside the window).
     * @param bodyParams   the template body's {{1}}, {{2}}... in order
     * @param quickReply   the payload of its first quick-reply button (button index 0), or null for none
     */
    String sendTemplate(String to, String name, String languageCode, List<String> bodyParams, String quickReply);

    /**
     * As {@link #sendTemplate(String, String, String, List, String)}, with our own id for the message, which a provider
     * that takes one (MSG91's CRQID) returns in its delivery reports. Meta's format has none: the id is not sent.
     */
    default String sendTemplate(String to, String name, String languageCode, List<String> bodyParams, String quickReply,
                                java.util.UUID requestId) {
        return sendTemplate(to, name, languageCode, bodyParams, quickReply);
    }

    /**
     * A photo, video or document by a link the provider fetches at once (our signed URL).
     * @param type     image, video or document
     * @param caption  null for none
     * @param filename a document's name shown to the person; null for photos and videos
     */
    String sendMedia(String to, String type, String link, String caption, String filename);

    /** Where a received media file is (a short-lived URL), its type and size, by its media id. */
    Media media(String mediaId);

    /**
     * Downloads a received media file from {@link Media#url}, at most {@code maxBytes} (more: ProviderException 413),
     * all of it within {@code deadline} (a slow trickle is cut off: ProviderException with no answer, retried later).
     */
    byte[] download(String url, long maxBytes, java.time.Duration deadline);

    /** Whether a failed send may still have gone. */
    enum Clarity {
        /** Judged by the HTTP status (no answer, a gateway's 502 or 504, or taken without an id: it may have). */
        BY_STATUS,
        /** It may have gone: never sent again (MSG91 took it but gave no request id). */
        MAY_HAVE_GONE,
        /** A clear answer that it didn't go (MSG91's 2xx with hasError). */
        DID_NOT_GO
    }

    /** @param sizeBytes as the provider says; 0 when it didn't say */
    record Media(String url, String mimeType, long sizeBytes) {
    }

    /**
     * The provider refused or couldn't be reached.
     * @param status    the HTTP status (0: no answer at all)
     * @param code      Meta's error code ("131047": outside the 24-hour window), or null
     * @param retryable worth trying again later (429, 5xx, no answer, Meta's rate and service codes)
     */
    final class ProviderException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;
        private final String code;
        private final boolean retryable;
        /** Our own reason code, when the provider's status and code don't say it (null: from them). */
        private final String ownReason;
        /** Whether the message may have gone, when the provider's answer itself says (else: judged by the status). */
        private final Clarity clarity;

        public ProviderException(int status, String code, boolean retryable) {
            this(status, code, retryable, null, Clarity.BY_STATUS);
        }

        /** @param ownReason our reason code (at most 20 characters), or null for the usual one */
        public ProviderException(int status, String code, boolean retryable, String ownReason, Clarity clarity) {
            super("WhatsApp provider: HTTP " + status + (code == null ? "" : ", code " + code));
            this.status = status;
            this.code = code;
            this.retryable = retryable;
            this.ownReason = ownReason;
            this.clarity = clarity;
        }

        public Clarity clarity() {
            return clarity;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }

        public boolean retryable() {
            return retryable;
        }

        /** Meta: the person hasn't written in 24 hours, so only a template may go. */
        public boolean windowClosed() {
            return "131047".equals(code);
        }

        /** What is saved on the message (never a text or a number). */
        public String reason() {
            if (ownReason != null) {
                return ownReason;
            }
            return code != null ? "META_" + code : status == 0 ? "NO_ANSWER" : "HTTP_" + status;
        }
    }
}
