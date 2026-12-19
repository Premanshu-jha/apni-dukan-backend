package in.apnidukan.files.service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * A voice message's type and length, read from the file itself, never from what the phone claims. What phones and
 * browsers record: WebM with Opus (Chrome, Android), Ogg with Opus (Firefox), MP4 with AAC (iPhone, whole or in
 * fragments) and bare AAC (Android recorders). A file with a picture track, with no sound, or cut off is none of them.
 * It doesn't prove that nothing else is in the file: parts a container lets a reader skip (an unknown WebM element, an MP4
 * "free" box) can hold anything. So it is never opened by us, and is served as the sound type read here and nothing else. It only walks the containers' own structure (sizes are checked against what is there, every step
 * goes forward), and never decodes the sound.
 */
public enum VoiceFormat {
    WEBM("audio/webm", "webm"),
    OGG("audio/ogg", "ogg"),
    MP4("audio/mp4", "m4a"),
    AAC("audio/aac", "aac");

    private final String contentType;
    private final String extension;

    VoiceFormat(String contentType, String extension) {
        this.contentType = contentType;
        this.extension = extension;
    }

    public String contentType() { return contentType; }
    public String extension() { return extension; }

    /** What the file is and how long it plays. */
    public record Voice(VoiceFormat format, Duration length) {
    }

    /** Empty when it isn't a sound recording of a kind we take. */
    public static Optional<Voice> read(byte[] file) {
        VoiceFormat format;
        long millis;
        if (file.length < 16) {
            return Optional.empty();
        } else if (u8(file, 0) == 0x1A && u8(file, 1) == 0x45 && u8(file, 2) == 0xDF && u8(file, 3) == 0xA3) {
            format = WEBM;
            millis = webm(file);
        } else if (ascii(file, 0, "OggS")) {
            format = OGG;
            millis = ogg(file);
        } else if (ascii(file, 4, "ftyp")) {
            format = MP4;
            millis = new Mp4(file).millis();
        } else if (adts(file, 0)) {
            format = AAC;
            millis = aac(file);
        } else {
            return Optional.empty();
        }
        return millis <= 0 ? Optional.empty() : Optional.of(new Voice(format, Duration.ofMillis(millis)));
    }

    /**
     * The recording without what a phone may write beside the sound (an MP4's "udta", "meta" and "uuid" boxes: the place
     * it was recorded, the phone's name) or hide in its unused space: those are blanked where they are, so nothing
     * else moves. The other kinds hold no such thing from a recorder.
     */
    public static byte[] withoutNotes(byte[] file) {
        byte[] out = file.clone();
        if (ascii(out, 4, "ftyp")) {
            new Mp4(out).blankNotes();
        }
        return out;
    }

    // ---------- WebM ----------

    private static final long SEGMENT = 0x18538067L;
    private static final long INFO = 0x1549A966L;
    private static final long TIMECODE_SCALE = 0x2AD7B1L;
    private static final long TRACKS = 0x1654AE6BL;
    private static final long TRACK_ENTRY = 0xAEL;
    private static final long TRACK_TYPE = 0x83L;
    private static final long CLUSTER = 0x1F43B675L;
    private static final long CLUSTER_TIME = 0xE7L;
    private static final long BLOCK_GROUP = 0xA0L;
    private static final long SIMPLE_BLOCK = 0xA3L;
    private static final long BLOCK = 0xA1L;
    private static final long ATTACHMENTS = 0x1941A469L;

    /**
     * The time of the last piece of sound: a browser writes no length in the header while it records. The elements that
     * hold others are stepped into, the rest stepped over, so one written with "size unknown" needs nothing special.
     */
    private static long webm(byte[] b) {
        long scale = 1_000_000;   // nanoseconds a tick
        long cluster = 0;
        long last = -1;
        boolean sound = false;
        int at = 0;
        while (at < b.length) {
            int idLength = Integer.numberOfLeadingZeros(u8(b, at)) - 23;
            if (idLength > 4 || at + idLength >= b.length) {
                return -1;   // cut off, or something else after the recording
            }
            long id = number(b, at, idLength);
            at += idLength;
            int sizeLength = Integer.numberOfLeadingZeros(u8(b, at)) - 23;
            if (sizeLength > 8 || at + sizeLength > b.length || id == ATTACHMENTS) {
                return -1;
            }
            long size = number(b, at, sizeLength) & ((1L << (7 * sizeLength)) - 1);
            boolean unknown = size == (1L << (7 * sizeLength)) - 1;
            at += sizeLength;
            if (id == SEGMENT || id == INFO || id == TRACKS || id == TRACK_ENTRY || id == CLUSTER
                    || id == BLOCK_GROUP) {
                continue;   // step into it
            }
            if (unknown || size > b.length - at) {
                return -1;   // cut off here
            }
            int length = (int) size;
            if (id == TIMECODE_SCALE && length >= 1 && length <= 8) {
                scale = number(b, at, length);
            } else if (id == TRACK_TYPE && length >= 1 && length <= 8) {
                if (number(b, at, length) != 2) {
                    return -1;   // a picture track (or anything else but sound)
                }
                sound = true;
            } else if (id == CLUSTER_TIME && length >= 1 && length <= 8) {
                cluster = number(b, at, length);
            } else if ((id == SIMPLE_BLOCK || id == BLOCK) && length >= 4) {
                int track = Integer.numberOfLeadingZeros(u8(b, at)) - 23;
                if (track <= 8 && track + 2 <= length) {
                    last = Math.max(last, cluster + (short) number(b, at + track, 2));
                }
            }
            at += length;
        }
        if (!sound || last < 0 || scale <= 0 || scale > 1_000_000_000L || last > 1_000_000_000L) {
            return -1;
        }
        return last * scale / 1_000_000 + 1;   // the last piece itself is a few milliseconds
    }

    // ---------- Ogg ----------

    private static long ogg(byte[] b) {
        long samples = -1;
        int skipped = 0;
        boolean sound = false;
        int at = 0;
        while (at + 27 <= b.length && ascii(b, at, "OggS")) {
            int segments = u8(b, at + 26);
            int body = at + 27 + segments;
            if (body > b.length) {
                break;
            }
            int length = 0;
            for (int i = 0; i < segments; i++) {
                length += u8(b, at + 27 + i);
            }
            if ((u8(b, at + 5) & 2) != 0) {   // the first page of a stream says what it is
                if (length < 12 || body + 12 > b.length || !ascii(b, body, "OpusHead")) {
                    return -1;
                }
                skipped = u8(b, body + 10) | u8(b, body + 11) << 8;
                sound = true;
            }
            long position = 0;
            for (int i = 7; i >= 0; i--) {
                position = position << 8 | u8(b, at + 6 + i);
            }
            if (position >= 0) {   // -1: nothing ends on this page
                samples = Math.max(samples, position);
            }
            at = body + length;
        }
        if (at != b.length) {
            return -1;   // cut off, or something else after the recording
        }
        return !sound || samples <= skipped ? -1 : (samples - skipped) / 48;   // Opus always counts 48,000 a second
    }

    // ---------- bare AAC ----------

    private static final int[] AAC_RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000,
            11025, 8000, 7350};

    private static boolean adts(byte[] b, int at) {
        return at + 7 <= b.length && u8(b, at) == 0xFF && (u8(b, at + 1) & 0xF6) == 0xF0
                && (u8(b, at + 2) >> 2 & 0xF) < AAC_RATES.length;
    }

    private static long aac(byte[] b) {
        int rate = AAC_RATES[u8(b, 2) >> 2 & 0xF];
        long samples = 0;
        int at = 0;
        int frames = 0;
        while (adts(b, at)) {
            int length = (u8(b, at + 3) & 3) << 11 | u8(b, at + 4) << 3 | u8(b, at + 5) >> 5;
            if (length < 7 || at + length > b.length) {
                break;
            }
            samples += 1024L * ((u8(b, at + 6) & 3) + 1);
            frames++;
            at += length;
        }
        // A few bytes that only look like one frame aren't a recording, and nothing else may follow the sound
        return frames < 3 || at != b.length ? -1 : samples * 1000 / rate;
    }

    // ---------- MP4 ----------

    /** The boxes of one file; the lengths of a recording written whole, or of its fragments added up. */
    private static final class Mp4 {
        private final byte[] b;
        private boolean sound;
        private boolean other;
        private long timescale;
        private long whole;
        private long defaultLength;
        private long fragments;
        private boolean complete;
        private final List<int[]> notes = new ArrayList<>();

        Mp4(byte[] b) {
            this.b = b;
        }

        long millis() {
            boxes(0, b.length, 0);
            long units = Math.max(whole, fragments);
            if (!complete || !sound || other || timescale <= 0 || units <= 0 || units > Long.MAX_VALUE / 1000) {
                return -1;
            }
            return units * 1000 / timescale;
        }

        /** Each note becomes unused space of the same size, filled with zeros. */
        void blankNotes() {
            boxes(0, b.length, 0);
            for (int[] note : notes) {
                System.arraycopy("free".getBytes(StandardCharsets.ISO_8859_1), 0, b, note[0] + 4, 4);
                Arrays.fill(b, note[1], note[2], (byte) 0);
            }
        }

        private void boxes(int from, int to, int depth) {
            int at = from;
            while (at + 8 <= to) {
                long size = number(b, at, 4);
                int head = 8;
                if (size == 1 && at + 16 <= to) {
                    size = number(b, at + 8, 8);
                    head = 16;
                } else if (size == 0) {
                    size = to - at;   // to the end of the file
                }
                if (size < head || size > to - at) {
                    return;   // cut off here
                }
                int body = at + head;
                int end = at + (int) size;
                String type = new String(b, at + 4, 4, StandardCharsets.ISO_8859_1);
                switch (type) {
                    case "moov", "trak", "mdia", "mvex", "moof", "traf" -> {
                        if (depth < 6) {
                            boxes(body, end, depth + 1);
                        }
                    }
                    case "hdlr" -> handler(body, end);
                    case "mdhd" -> header(body, end);
                    case "trex" -> {
                        if (body + 16 <= end) {
                            defaultLength = number(b, body + 12, 4);
                        }
                    }
                    case "tfhd" -> fragmentHeader(body, end);
                    case "trun" -> run(body, end);
                    case "udta", "meta", "uuid", "free", "skip" -> notes.add(new int[] {at, body, end});
                    case "ftyp", "styp", "mdat", "sidx", "mfra", "wide", "prft" -> { }
                    default -> {
                        if (depth == 0) {
                            other = true;   // not a part of a recording
                        }
                    }
                }
                at = end;
            }
            if (depth == 0) {
                complete = at == to;
            }
        }

        private void handler(int body, int end) {
            if (body + 12 <= end) {
                if (ascii(b, body + 8, "soun")) {
                    sound = true;
                } else {
                    other = true;   // a picture track, or anything else but sound
                }
            }
        }

        private void header(int body, int end) {
            boolean big = body < end && u8(b, body) == 1;
            int times = big ? 16 : 8;
            if (body + 4 + times + 4 + (big ? 8 : 4) <= end) {
                timescale = number(b, body + 4 + times, 4);
                long length = number(b, body + 8 + times, big ? 8 : 4);
                whole = length == (big ? -1L : 0xFFFFFFFFL) ? 0 : length;   // all ones: not known
            }
        }

        private void fragmentHeader(int body, int end) {
            if (body + 8 > end) {
                return;
            }
            long flags = number(b, body + 1, 3);
            int at = body + 8 + ((flags & 1) != 0 ? 8 : 0) + ((flags & 2) != 0 ? 4 : 0);
            if ((flags & 8) != 0 && at + 4 <= end) {
                defaultLength = number(b, at, 4);
            }
        }

        private void run(int body, int end) {
            if (body + 8 > end) {
                return;
            }
            long flags = number(b, body + 1, 3);
            long count = number(b, body + 4, 4);
            if ((flags & 0x100) == 0) {
                // Each is at least a byte of the file, so a made-up count can't run past what is there
                fragments += Math.min(count, b.length) * defaultLength;
                return;
            }
            int each = 4 * Long.bitCount(flags & 0xF00);
            int at = body + 8 + ((flags & 1) != 0 ? 4 : 0) + ((flags & 4) != 0 ? 4 : 0);
            for (long i = 0; i < count && at + each <= end; i++, at += each) {
                fragments += number(b, at, 4);
            }
        }
    }

    // ---------- bytes ----------

    private static int u8(byte[] b, int at) {
        return b[at] & 0xFF;
    }

    /** Big-endian, 1 to 8 bytes; the caller has checked they are there. */
    private static long number(byte[] b, int at, int length) {
        long n = 0;
        for (int i = 0; i < length; i++) {
            n = n << 8 | u8(b, at + i);
        }
        return n;
    }

    private static boolean ascii(byte[] b, int at, String text) {
        if (at + text.length() > b.length) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (b[at + i] != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
