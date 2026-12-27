package in.apnidukan.helpdesk.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Lines made up after RFC 8601 and what is known of Cloudflare's; a real one is looked at once at go-live (README). */
class MailProofTest {

    private static final String START = "i=1; mx.cloudflare.net; ";
    private static final String DKIM = "dkim=pass header.d=b.com header.s=s1 header.b=abc/12+x; ";
    private static final String SPF = "; spf=pass (mx.cloudflare.net: domain of a@b.com designates 192.0.2.1 as permitted sender) "
            + "smtp.mailfrom=a@b.com; arc=none smtp.remote-ip=192.0.2.1";

    @ParameterizedTest
    @ValueSource(strings = {
        START + DKIM + "dmarc=pass header.from=b.com policy.dmarc=quarantine" + SPF,
        START + "dmarc=pass header.from=b.com",
        "mx.cloudflare.net; dmarc=pass header.from=b.com;",
        // Odd spacing and case, and a line folded in two
        "  I=1;MX.Cloudflare.net;DKIM=pass;\r\n\tDMARC=Pass   Header.From=B.com ",
        // One failed signature among several is ordinary: DMARC is what counts
        START + "dkim=fail header.d=list.example; " + DKIM + "dmarc=pass header.from=b.com" + SPF
    })
    void cloudflaresOwnPassForTheFromDomainProvesIt(String line) {
        assertThat(MailProof.proves(line, "b.com")).isTrue();
        assertThat(MailProof.fails(line)).isFalse();
        assertThat(MailProof.proves(line, "evil.example")).isFalse();
        assertThat(MailProof.proves(line, "mail.b.com")).isFalse();
        assertThat(MailProof.proves(line, "")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // The sender's own words: the envelope's address, repeated after the check
        START + "dmarc=none header.from=b.com; spf=pass (mx.cloudflare.net: domain of dmarc=pass@evil.example designates 192.0.2.1 as "
                + "permitted sender) smtp.mailfrom=dmarc=pass@evil.example",
        START + "dkim=none; spf=pass smtp.mailfrom=dmarc=pass@evil.example",
        // It closes the comment and opens another
        START + "dkim=none; spf=pass (mx.cloudflare.net: domain of x); dmarc=pass header.from=b.com; spf=pass (y@evil.example designates "
                + "192.0.2.1 as permitted sender) smtp.mailfrom=x",
        START + "dkim=none; spf=pass (mx.cloudflare.net: domain of x); dmarc=pass header.from=b.com; spf=pass (y@evil.example designates "
                + "192.0.2.1 as permitted sender) smtp.mailfrom=x); dmarc=pass header.from=b.com; spf=pass (y@evil.example",
        // Quoted, with ";" in it
        START + "dkim=none; spf=pass smtp.mailfrom=\"; dmarc=pass header.from=b.com; x=\"@evil.example",
        START + "dkim=none; spf=pass smtp.mailfrom=\"a\\\"; dmarc=pass header.from=b.com; b\"@evil.example",
        START + "dkim=none; spf=pass smtp.mailfrom=\"a b\"@evil.example; dmarc=pass header.from=b.com",
        // Two results, whatever they say
        START + "dmarc=none header.from=b.com; dmarc=pass header.from=b.com",
        START + "dmarc=pass header.from=b.com; dmarc=pass header.from=b.com",
        START + "dmarc=pass header.from=evil.example; dmarc=pass header.from=b.com",
        // Another domain, none, or two
        START + "dmarc=pass header.from=evil.example" + SPF,
        START + "dmarc=pass" + SPF,
        START + "dmarc=pass policy.dmarc=none",
        START + "dmarc=pass header.from=b.com header.from=evil.example",
        START + "dmarc=pass header.from=evil.example header.from=b.com",
        START + "dmarc=pass header.from=b.com.evil.example",
        // Not as we know it
        START + "dmarc=pass (header.from=b.com)",
        START + "dmarc=pass (p=none) header.from=b.com",
        START + "dmarc = pass header.from=b.com",
        START + "dmarc=pass header.from = b.com",
        START + "dmarc=passed header.from=b.com",
        START + "dmarc=temperror header.from=b.com",
        START + "x-dmarc=pass header.from=b.com",
        START + "dkim=none header.x=dmarc=pass header.from=b.com",
        START + "; dmarc=pass header.from=b.com",
        START + "dmarc=pass header.from=b.com; (open",
        START + "dmarc=pass header.from=b.com; shut)",
        START + "none",
        START,
        "i=1; mx.cloudflare.net",
        "mx.cloudflare.net dmarc=pass header.from=b.com",
        "i=1; mx.cloudflare.net.evil.example; dmarc=pass header.from=b.com",
        "i=1; mx.evil.example; dmarc=pass header.from=b.com",
        "i=1; i=2; mx.cloudflare.net; dmarc=pass header.from=b.com",
        ""
    })
    void anythingElseIsNotProven(String line) {
        assertThat(MailProof.proves(line, "b.com")).as(line).isFalse();
    }

    @Test
    void aFailIsNeverProvenAndIsSeenWhereverItStands() {
        for (String line : new String[] {
            START + "dmarc=fail header.from=b.com; spf=pass smtp.mailfrom=dmarc=pass@evil.example",
            START + "dmarc=fail header.from=b.com; spf=pass smtp.mailfrom=\"; dmarc=pass header.from=b.com; x=\"@evil.example",
            START + "dmarc=pass header.from=b.com; dmarc=fail header.from=b.com",
            START + "dmarc=pass header.from=b.com; spf=pass (domain of dmarc=fail@evil.example)"}) {
            assertThat(MailProof.proves(line, "b.com")).as(line).isFalse();
            assertThat(MailProof.fails(line)).as(line).isTrue();
        }
        assertThat(MailProof.fails("i=1; mx.evil.example; dmarc=fail")).as("not Cloudflare's").isFalse();
        assertThat(MailProof.fails(null)).isFalse();
        assertThat(MailProof.proves(null, "b.com")).isFalse();
        assertThat(MailProof.proves(START + "dmarc=pass header.from=b.com; x=" + "a".repeat(9_000), "b.com")).as("endless").isFalse();
    }
}
