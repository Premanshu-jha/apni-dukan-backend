package in.apnidukan.helpdesk.service;

import in.apnidukan.common.context.WhatsAppReplies;

import in.apnidukan.common.files.EmailedFiles;
import in.apnidukan.helpdesk.repo.WhatsAppStore;
import in.apnidukan.helpdesk.repo.WhatsAppStore.Claimed;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Handles what the WhatsApp webhook saved in the inbox, after the webhook has answered (Meta gets its 200 at once and
 * a burst never waits on us). A few workers per copy of the backend ({@value #WORKERS}, a bounded pool: a burst queues
 * in the database, not in memory), woken by each webhook and every few seconds by the job; each claims one event at
 * a time (one sender's events in order, different senders side by side, see WhatsAppStore.claim).
 * <ul>
 *   <li>A message: its photo, video, document or voice note is downloaded from the provider first, outside any
 *       transaction and at most {@value #MEDIA_AT_ONCE} at a time per copy, and kept like a support email's files
 *       (EmailedFiles: the same type checks from the bytes, photos cleaned, sizes, anything else download-only); then
 *       TicketService.receiveWhatsApp makes or adds to the ticket, and the event is marked handled, in one
 *       transaction (its words and number wiped from the inbox).</li>
 *   <li>A tap on the template's "Show reply" button: what was held for them is sent.</li>
 *   <li>An echo (the owner typed in the WhatsApp Business app): recorded on their open ticket as support's reply.</li>
 *   <li>A status: sent, delivered, read or failed on our message.</li>
 * </ul>
 * A failure is tried again after 10 s, 30 s, 2, 10 and 30 minutes, then given up (logged; the message is still in the
 * WhatsApp Business app). A file that can't be downloaded after a few tries never loses the message: it is saved
 * with a note in its place. Never logs words, numbers or media URLs.
 */
@Service
public class WhatsAppInbox {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppInbox.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Workers per copy of the backend. */
    static final int WORKERS = 4;
    /** Media downloads at once per copy (each holds up to {@link #MEDIA_MAX} in memory while it is kept). */
    static final int MEDIA_AT_ONCE = 3;
    /** The biggest media file kept: as a support email's (25 MB); WhatsApp documents can be 100 MB. */
    static final long MEDIA_MAX = 25L * 1024 * 1024;
    /** An event is claimed for this long: longer than a download may take, so no other worker takes it meanwhile. */
    static final Duration CLAIM = Duration.ofMinutes(3);
    /** Events claimed at a time per worker: one (each sender's are handled one after the other anyway). */
    static final int PER_CLAIM = 1;
    /** A media file's whole download (the answer and every byte) within this, well inside the claim. */
    static final Duration DOWNLOAD_DEADLINE = Duration.ofSeconds(90);
    /** Wait before the 2nd to 6th try; after the 6th it is given up. */
    static final List<Duration> BACKOFF = List.of(Duration.ofSeconds(10), Duration.ofSeconds(30),
            Duration.ofMinutes(2), Duration.ofMinutes(10), Duration.ofMinutes(30));
    /**
     * Claims at most this many times: the 6 counted tries above, and 2 more for handling cut off without an outcome
     * (the copy stopped mid-way; a wait for a free download slot doesn't count). Past it, an event that kept stopping
     * the worker is FAILED, logged, and kept with its payload for a super admin to look at and queue again.
     */
    public static final int MAX_ATTEMPTS = BACKOFF.size() + 3;
    /** After this many tries a file that won't download is left out (with a note) and the message saved. */
    static final int MEDIA_TRIES = 3;
    /** Handled events are kept this long (no personal data), so Meta's late retries are recognised. */
    static final Duration KEPT = Duration.ofDays(8);

    private final WhatsAppStore store;
    private final TicketService tickets;
    private final WhatsAppProvider provider;
    private final EmailedFiles files;
    private final WhatsAppSettings settings;
    private final TransactionOperations transactions;
    private final Clock clock;
    private final boolean jobs;
    private final Semaphore media = new Semaphore(MEDIA_AT_ONCE, true);
    private final AtomicInteger running = new AtomicInteger();
    /** STOP and START go to these (the salon module's walk-in WhatsApp). */
    private final List<WhatsAppReplies> replies;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(WORKERS, WORKERS, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(WORKERS), r -> {
                Thread t = new Thread(r, "whatsapp-inbox");
                t.setDaemon(true);
                return t;
            });

    public WhatsAppInbox(WhatsAppStore store, TicketService tickets, WhatsAppProvider provider, EmailedFiles files,
                         WhatsAppSettings settings, TransactionOperations transactions, Clock clock,
                         @Value("${app.jobs.enabled:true}") boolean jobs, List<WhatsAppReplies> replies) {
        this.replies = List.copyOf(replies);
        this.store = store;
        this.tickets = tickets;
        this.provider = provider;
        this.files = files;
        this.settings = settings;
        this.transactions = transactions;
        this.clock = clock;
        this.jobs = jobs;
    }

    /**
     * Wakes the workers (up to {@value #WORKERS} at once); a full pool means they are all at it already. Not on a copy
     * with JOBS_ENABLED=false (and not in tests, which call {@link #drain} themselves): another copy's job takes the
     * events within seconds.
     */
    public void nudge() {
        if (!jobs) {
            return;
        }
        while (running.get() < WORKERS) {
            running.incrementAndGet();
            try {
                pool.execute(this::drainSafely);
            } catch (RejectedExecutionException full) {
                running.decrementAndGet();
                return;
            }
        }
    }

    /** Every few seconds: anything the webhook's wake-up missed (a restart, a retry that came due). */
    @Scheduled(fixedDelay = 5_000, initialDelay = 20_000)
    public void scheduled() {
        if (settings.enabled() && jobs) {
            nudge();
        }
    }

    /** Hourly: handled events older than 8 days go (they hold no personal data, only ids). */
    @Scheduled(cron = "0 17 * * * *")
    public void purge() {
        if (!jobs) {
            return;
        }
        int gone;
        do {
            gone = store.purgeInbox(clock.instant().minus(KEPT), 1000);
        } while (gone == 1000);
    }

    @PreDestroy
    void stop() {
        pool.shutdown();
    }

    private void drainSafely() {
        try {
            drain();
        } catch (RuntimeException e) {
            log.warn("WhatsApp inbox worker stopped: {}", e.getClass().getSimpleName());
        } finally {
            running.decrementAndGet();
        }
    }

    /** Handles events until none is due (tests call it directly). Returns how many were handled. */
    public int drain() {
        int handled = 0;
        while (true) {
            Instant now = clock.instant();
            List<Claimed> claimed = transactions.execute(status -> {
                // First, in the same transaction: so a sender's later event never goes before one being given up
                int gaveUp = store.inboxGiveUp(MAX_ATTEMPTS, now);
                if (gaveUp > 0) {
                    log.error("{} WhatsApp events given up after {} claims without an outcome (kept for a super "
                            + "admin to queue again)", gaveUp, MAX_ATTEMPTS);
                }
                return store.claim(now, CLAIM, PER_CLAIM, MAX_ATTEMPTS);
            });
            if (claimed == null || claimed.isEmpty()) {
                return handled;
            }
            handled += handleAll(claimed);
        }
    }

    /**
     * Handles every event claimed: one left would hold up its sender until its claim ran out. A database error on one
     * (recording that it failed or is tried later) is logged and the rest are still handled; that one keeps its claim
     * and is taken again when the claim runs out. If the worker stops anyway (an Error), the ones not reached are
     * given back at once.
     */
    int handleAll(List<Claimed> claimed) {
        int handled = 0;
        int next = 0;
        try {
            while (next < claimed.size()) {
                Claimed c = claimed.get(next++);
                try {
                    handle(c);
                    handled++;
                } catch (RuntimeException e) {
                    log.error("A WhatsApp event couldn't be recorded (taken again when its claim runs out): {}",
                            e.getClass().getSimpleName());
                }
            }
        } finally {
            if (next < claimed.size()) {
                store.releaseInbox(claimed.subList(next, claimed.size()).stream().map(Claimed::id).toList());
            }
        }
        return handled;
    }

    private void handle(Claimed c) {
        try {
            JsonNode p = JSON.readTree(c.payload() == null ? "{}" : c.payload());
            switch (c.kind()) {
                case "MESSAGE" -> message(c, p);
                case "ECHO" -> transactions.executeWithoutResult(s -> {
                    tickets.whatsAppEcho(p.path("phone").asString(""), p.path("id").asString(""),
                            p.path("text").asString(""), p.path("type").asString(""));
                    store.inboxDone(c.id(), clock.instant());
                });
                case "STATUS" -> status(c, p);
                case "ACCOUNT" -> transactions.executeWithoutResult(s -> {
                    tickets.whatsAppAccount(p.path("event").asString(""), c.sentAt());
                    store.inboxDone(c.id(), clock.instant());
                });
                default -> store.inboxDone(c.id(), clock.instant());
            }
        } catch (JacksonException e) {
            store.inboxFailed(c.id(), clock.instant());
            log.error("A WhatsApp event couldn't be read; given up");
        } catch (Later later) {
            store.inboxRetryAt(c.id(), clock.instant().plus(later.after), later.counted);
        } catch (RuntimeException e) {
            if (c.attempts() > BACKOFF.size()) {
                store.inboxFailed(c.id(), clock.instant());
                log.error("A WhatsApp event was given up after {} tries: {}", c.attempts(),
                        e.getClass().getSimpleName());
            } else {
                store.inboxRetryAt(c.id(), clock.instant().plus(BACKOFF.get(c.attempts() - 1)), true);
                log.warn("A WhatsApp event failed (try {}), trying again later: {}", c.attempts(),
                        e.getClass().getSimpleName());
            }
        }
    }

    /**
     * A status of a message we sent. One that came before the send was recorded (the id isn't ours yet) is tried again
     * a few times, then dropped (most often a message the owner sent from the phone).
     */
    private void status(Claimed c, JsonNode p) {
        Boolean known = transactions.execute(s -> {
            boolean ours = tickets.whatsAppStatus(p.path("id").asString(""), p.path("status").asString(""),
                    p.hasNonNull("code") ? p.path("code").asString() : null);
            if (ours || c.attempts() >= STATUS_TRIES) {
                store.inboxDone(c.id(), clock.instant());
            }
            return ours;
        });
        if (!Boolean.TRUE.equals(known) && c.attempts() < STATUS_TRIES) {
            throw new Later(Duration.ofSeconds(10), true);
        }
    }

    /** Tries for a status whose message isn't recorded as ours yet. */
    static final int STATUS_TRIES = 4;

    private void message(Claimed c, JsonNode p) {
        String phone = p.path("phone").asString("");
        String id = p.path("id").asString("");
        String button = p.path("button").asString("");
        if (!button.isEmpty() && button.equals(settings.showReplyPayload())) {
            transactions.executeWithoutResult(s -> {
                tickets.whatsAppTapped(phone, c.sentAt());
                store.inboxDone(c.id(), clock.instant());
            });
            return;
        }
        String type = p.path("type").asString("");
        if ("reaction".equals(type)) {
            store.inboxDone(c.id(), clock.instant());   // an emoji on a message: not a question
            return;
        }
        // STOP and START (the walk-ins' messages from salons): kept for every salon, never a support question
        java.util.Optional<String> word = optWord(type, p.path("text").asString(""));
        String mobile = mobile(phone);
        if (word.isPresent() && mobile != null && !replies.isEmpty()) {
            transactions.executeWithoutResult(s -> {
                for (WhatsAppReplies r : replies) {
                    if ("STOP".equals(word.get())) {
                        r.stopped(mobile, c.sentAt());
                    } else {
                        r.started(mobile, c.sentAt());
                    }
                }
                store.inboxDone(c.id(), clock.instant());
            });
            return;
        }
        if (tickets.hasWhatsApp(id)) {
            store.inboxDone(c.id(), clock.instant());   // saved before (handled, then the inbox row reset)
            return;
        }
        if (tickets.overLimit(phone)) {
            store.inboxDone(c.id(), clock.instant());   // a flood: dropped before anything is downloaded
            return;
        }
        StringBuilder text = new StringBuilder(MessageText.clean("text", p.path("text").asString(""), 0,
                Integer.MAX_VALUE));
        List<TicketService.Emailed> kept = new ArrayList<>();
        String mediaId = p.path("mediaId").asString("");
        boolean opens = !"sticker".equals(type);
        if ("sticker".equals(type)) {
            text.setLength(0);
            text.append("[A sticker]");   // not downloaded: it says nothing support needs to open
        } else if ("unsupported".equals(type) || p.hasNonNull("error")) {
            text.append(text.length() == 0 ? "" : "\n\n").append("[A message WhatsApp couldn't pass on to us "
                    + "(a poll, a view-once photo, or something new; code " + p.path("error").asString("none")
                    + "). Ask them to send it another way.]");
        } else if (!mediaId.isEmpty()) {
            Optional<String> note = keep(c, mediaId, p.path("mime").asString(""),
                    p.hasNonNull("filename") ? p.path("filename").asString() : null, type, kept);
            note.ifPresent(n -> text.append(text.length() == 0 ? "" : "\n\n").append(n));
        } else if (text.length() == 0) {
            text.append(placeholder(type));
        }
        TicketService.WhatsAppIn in = new TicketService.WhatsAppIn(phone,
                p.hasNonNull("name") ? p.path("name").asString() : null, id, c.sentAt(), text.toString(), opens);
        transactions.executeWithoutResult(s -> {
            tickets.receiveWhatsApp(in, kept, c.id());
            store.inboxDone(c.id(), clock.instant());
        });
    }

    /** "STOP" or "START" when the message is just that word (any case, spaces and a full stop around it). */
    static java.util.Optional<String> optWord(String type, String text) {
        if (!"text".equals(type) && !"button".equals(type)) {
            return java.util.Optional.empty();
        }
        String w = text.strip().replaceAll("[.!]+$", "").strip().toUpperCase(java.util.Locale.ROOT);
        return "STOP".equals(w) || "START".equals(w) ? java.util.Optional.of(w) : java.util.Optional.empty();
    }

    /** The 10-digit Indian mobile of a WhatsApp number (91 and the 10 digits), or null (M6: one format). */
    static String mobile(String waNumber) {
        String d = waNumber == null ? "" : waNumber.replaceAll("[^0-9]", "");
        if (d.length() == 12 && d.startsWith("91")) {
            d = d.substring(2);
        }
        return d.matches("[6-9][0-9]{9}") ? d : null;
    }

    /**
     * Downloads and keeps one media file; empty when it was kept (it goes in {@code kept}), else the note that takes
     * its place in the message. Throws {@link Later} to try the whole message again later (busy, or the provider is
     * down and tries are left).
     */
    private Optional<String> keep(Claimed c, String mediaId, String mime, String filename, String type,
                                  List<TicketService.Emailed> kept) {
        String what = what(type, filename);
        if (!acquire()) {
            throw new Later(Duration.ofSeconds(15), false);   // waiting for a slot isn't a failure
        }
        try {
            WhatsAppProvider.Media m = provider.media(mediaId);
            if (m.sizeBytes() > MEDIA_MAX) {
                return Optional.of("[" + what + " not kept: " + mb(m.sizeBytes()) + " is over 25 MB. Ask them to "
                        + "send a smaller one, or a screenshot.]");
            }
            byte[] bytes = provider.download(m.url(), MEDIA_MAX, DOWNLOAD_DEADLINE);
            String contentType = m.mimeType().isEmpty() ? mime : m.mimeType();
            Optional<UUID> id = files.store(bytes, filename == null ? null : filename,
                    contentType.toLowerCase(Locale.ROOT).split(";")[0].strip());
            if (id.isEmpty()) {
                return Optional.of("[" + what + " not kept: not a kind or size we keep. Ask them to send it another "
                        + "way.]");
            }
            kept.add(new TicketService.Emailed(id.get(), sha256(bytes)));
            return Optional.empty();
        } catch (WhatsAppProvider.ProviderException e) {
            if (e.status() == 413) {
                return Optional.of("[" + what + " not kept: over 25 MB. Ask them to send a smaller one.]");
            }
            if (e.retryable() && c.attempts() < MEDIA_TRIES) {
                throw new Later(BACKOFF.get(c.attempts() - 1), true);
            }
            log.warn("A WhatsApp file couldn't be downloaded ({}); the message is kept without it", e.reason());
            return Optional.of("[" + what + " couldn't be downloaded from WhatsApp. Ask them to send it again.]");
        } catch (RuntimeException e) {   // storage down, a photo that won't clean: the message is never lost
            if (c.attempts() < MEDIA_TRIES) {
                throw new Later(BACKOFF.get(c.attempts() - 1), true);
            }
            log.warn("A WhatsApp file couldn't be kept: {}", e.getClass().getSimpleName());
            return Optional.of("[" + what + " couldn't be kept. Ask them to send it again.]");
        } finally {
            media.release();
        }
    }

    private boolean acquire() {
        try {
            return media.tryAcquire(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** "A photo", "A video", "A document (bill.pdf)", "A voice message", "A sticker" (support reads these). */
    private static String what(String type, String filename) {
        return switch (type) {
            case "image" -> "A photo";
            case "video" -> "A video";
            case "audio" -> "A voice message";
            case "sticker" -> "A sticker";
            default -> "A document" + (filename == null || filename.isBlank() ? "" : " (" + filename + ")");
        };
    }

    /** The words for a message with no words (a contact card, something WhatsApp can't show us). */
    private static String placeholder(String type) {
        return switch (type) {
            case "contacts" -> "[They sent a contact card]";
            case "button", "interactive" -> "[They tapped a button]";
            case "location" -> "[A location]";
            default -> "[A WhatsApp message of a kind we can't show (" + type + "): see the WhatsApp Business app]";
        };
    }

    private static String mb(long bytes) {
        return (bytes + 1024 * 1024 - 1) / (1024 * 1024) + " MB";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available in Java", e);
        }
    }

    /**
     * Try the whole event again after a while (not logged as a failure).
     * @param counted false: the try doesn't count towards giving up (it only waited for a download slot)
     */
    private static final class Later extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final Duration after;
        private final boolean counted;

        Later(Duration after, boolean counted) {
            super(null, null, false, false);
            this.after = after;
            this.counted = counted;
        }
    }
}
