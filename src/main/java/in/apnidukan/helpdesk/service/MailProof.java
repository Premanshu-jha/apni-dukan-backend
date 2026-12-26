package in.apnidukan.helpdesk.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the line in which Cloudflare's mail servers say what they checked of an email (Authentication-Results, RFC 8601):
 * <pre>i=1; mx.cloudflare.net; dkim=pass header.d=x.in; dmarc=pass header.from=x.in policy.dmarc=none; spf=pass (free text) smtp.mailfrom=a@x.in</pre>
 * The line also repeats what the sender chose, such as the envelope's address, so finding "dmarc=pass" somewhere in it proves nothing. It is
 * read part by part, and only a line of exactly the shape we know proves a sender: anything else is "not proven", which costs a person
 * an automatic copy and never lets a forged email in.
 */
final class MailProof {

    private static final Logger log = LoggerFactory.getLogger(MailProof.class);

    /** Who adds the results we trust: Cloudflare's inbound mail servers. */
    static final String OUR_MX = "mx.cloudflare.net";
    /** Far longer than a real one. */
    private static final int LONGEST = 8_000;

    private static final Pattern OURS = Pattern.compile("(?:i=[0-9]{1,2} ?; ?)?" + Pattern.quote(OUR_MX) + " ?;.*");
    private static final Pattern INSTANCE = Pattern.compile("i=[0-9]{1,2}");
    private static final Pattern RESULT = Pattern.compile("([a-z][a-z0-9-]{0,30})=[a-z]+(?: .*)?");
    private static final String PASS = "dmarc=pass ";
    /** What may follow it, one by one: no comment, no space around "=". */
    private static final Pattern PROPERTY = Pattern.compile("[a-z0-9.-]{1,60}=[a-z0-9._:/-]{1,255}");
    private static final Pattern FAIL = Pattern.compile("\\bdmarc ?= ?fail");

    private MailProof() {
    }

    /**
     * @param line   the topmost results line; null: none
     * @param domain of the address in From
     */
    static boolean proves(String line, String domain) {
        String l = plain(line);
        if (l == null || domain.isEmpty()) {
            return false;
        }
        List<String> parts = parts(l);
        boolean proven = parts != null && !FAIL.matcher(l).find() && passes(parts, domain.toLowerCase(Locale.ROOT));
        if (!proven && l.contains("dmarc=pass")) {
            // Forged, or Cloudflare writes it in another way now: the shape says which, without a word of anybody's
            log.warn("Support email not proven although its results name a DMARC pass. Shape: {}", shape(parts));
        }
        return proven;
    }

    /** Cloudflare says somewhere that the check failed. Read loosely: a forged email gains nothing by it. */
    static boolean fails(String line) {
        String l = plain(line);
        return l != null && FAIL.matcher(l).find();
    }

    /** On one line, in small letters; null when it isn't Cloudflare's. */
    private static String plain(String line) {
        if (line == null || line.length() > LONGEST) {
            return null;
        }
        String l = line.replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
        return OURS.matcher(l).matches() ? l : null;
    }

    /**
     * Exactly one DMARC result, a pass for this domain, before any part with a comment: comments and what follows them are where the
     * sender's own words stand.
     */
    private static boolean passes(List<String> parts, String domain) {
        int dmarc = -1;
        int comment = parts.size();
        for (int i = 0; i < parts.size(); i++) {
            String p = parts.get(i);
            Matcher r = RESULT.matcher(p);
            if (!r.matches()) {
                return false;
            }
            if (r.group(1).equals("dmarc")) {
                if (dmarc >= 0) {
                    return false;
                }
                dmarc = i;
            }
            if (p.indexOf('(') >= 0) {
                comment = Math.min(comment, i);
            }
        }
        if (dmarc < 0 || dmarc > comment) {
            return false;
        }
        String pass = parts.get(dmarc);
        if (!pass.startsWith(PASS)) {
            return false;
        }
        int named = 0;
        boolean his = false;
        for (String property : pass.substring(PASS.length()).split(" ")) {
            if (!PROPERTY.matcher(property).matches()) {
                return false;
            }
            if (property.startsWith("header.from=")) {
                named++;
                his = property.substring("header.from=".length()).equals(domain);
            }
        }
        return named == 1 && his;
    }

    /**
     * The results after the server's name, cut at each ";" outside brackets. Null for a line we don't know how to read: a quote or a backslash
     * in it (the sender's address may bring them, to look like the end of something), brackets that don't match, or an empty part.
     */
    private static List<String> parts(String line) {
        if (line.indexOf('"') >= 0 || line.indexOf('\\') >= 0) {
            return null;
        }
        List<String> out = new ArrayList<>();
        int depth = 0;
        int from = 0;
        for (int i = 0; i <= line.length(); i++) {
            char c = i == line.length() ? ';' : line.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth < 0) {
                return null;
            } else if (c == ';' && depth == 0) {
                out.add(line.substring(from, i).strip());
                from = i + 1;
            }
        }
        if (depth != 0) {
            return null;
        }
        if (out.get(out.size() - 1).isEmpty()) {
            out.remove(out.size() - 1);   // the line ended with ";"
        }
        int first = INSTANCE.matcher(out.get(0)).matches() ? 2 : 1;   // the server's name, as plain() saw it
        List<String> results = new ArrayList<>(out.subList(Math.min(first, out.size()), out.size()));
        return results.contains("") ? null : results;
    }

    /** "dkim, dmarc, spf()": the names of the checks, with () where there is a comment. */
    private static String shape(List<String> parts) {
        if (parts == null) {
            return "can't be read";
        }
        return String.join(", ", parts.stream().limit(10).map(p -> {
            Matcher r = RESULT.matcher(p);
            return (r.matches() ? r.group(1) : "?") + (p.indexOf('(') >= 0 ? "()" : "");
        }).toList());
    }
}
