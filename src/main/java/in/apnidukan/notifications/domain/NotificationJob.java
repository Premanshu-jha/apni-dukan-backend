package in.apnidukan.notifications.domain;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A message waiting in notification_jobs, as the sender sees it after claiming it.
 * @param attempts     how many times sending has been tried, this time included
 * @param smsVariables SMS only: the template's variables
 * @param sentDevices  push only: the devices an earlier try reached (not sent to again)
 * @param toDevices    push only: exactly these devices (Nikhil's F2: the account-moved message, to the devices from
 *                     before the move, retired ones included); null: the person's devices when it is sent
 * @param refId        what it is about (Notice.refId); may be null
 */
public record NotificationJob(UUID id, UUID userId, Channel channel, String type, String title, String body,
                              String url, Map<String, String> smsVariables, int attempts, List<UUID> sentDevices,
                              List<UUID> toDevices, UUID refId) {

    public NotificationJob(UUID id, UUID userId, Channel channel, String type, String title, String body, String url,
                           Map<String, String> smsVariables, int attempts, List<UUID> sentDevices,
                           List<UUID> toDevices) {
        this(id, userId, channel, type, title, body, url, smsVariables, attempts, sentDevices, toDevices, null);
    }

    public NotificationJob(UUID id, UUID userId, Channel channel, String type, String title, String body, String url,
                           Map<String, String> smsVariables, int attempts, List<UUID> sentDevices) {
        this(id, userId, channel, type, title, body, url, smsVariables, attempts, sentDevices, null);
    }

    public NotificationJob(UUID id, UUID userId, Channel channel, String type, String title, String body, String url,
                           Map<String, String> smsVariables, int attempts) {
        this(id, userId, channel, type, title, body, url, smsVariables, attempts, List.of());
    }
}
