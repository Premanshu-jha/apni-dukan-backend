package in.apnidukan.notifications.service;

import in.apnidukan.notifications.domain.PushSubscription;

/** Delivers one message to one device. Replaced by a recording fake in tests. */
public interface PushSender {

    Result send(PushSubscription device, String jsonPayload);

    /**
     * As above, kept by the push service up to {@code ttl} for a device that is offline (Nikhil's F2: 28 days for the
     * account-moved message). A sender without a TTL of its own sends as above.
     */
    default Result send(PushSubscription device, String jsonPayload, java.time.Duration ttl) {
        return send(device, jsonPayload);
    }

    enum Result {
        /** The push service accepted it. */
        SENT,
        /** The device unsubscribed or the address expired (404 or 410): delete the subscription. */
        GONE,
        /** Anything else (network, 429, 5xx, a bad key): try again later. */
        FAILED
    }
}
