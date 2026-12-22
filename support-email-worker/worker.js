// Cloudflare Email Worker for support@clozest.in (Email Routing → this worker).
//
// For every email:
//   1. a copy is forwarded to the support Gmail (GMAIL_COPY, a verified destination address), so nothing is ever
//      lost, even if the backend is down. If that fails, the rest still happens, the backend is told (X-Helpdesk-Copy-Failed:
//      1, so it alerts the super admins), and the worker ends with an error: Cloudflare then refuses the email for now, and
//      the sender's mail server tries again (the backend adds a reply it has already only once);
//   2. the raw email is posted to the backend (HELPDESK_URL), which adds a reply to one of our emails to its ticket,
//      with its photos, PDFs and videos. Any other email makes no ticket: the Gmail copy is the only one. Over 1 MB the whole email is first parked in R2 (the INBOX bucket binding) as
//      inbound/<uuid>.eml, and only its headers are posted, marked X-Helpdesk-Truncated: 1, with a line
//      X-Clozest-Raw: <that key> among them (so it is signed too): the backend reads the email from there and deletes
//      it. Without the binding, or if parking fails, only the headers go and the ticket says to read it in Gmail.
//
// The post is signed: X-Helpdesk-Timestamp (seconds) and X-Helpdesk-Signature = hex HMAC-SHA256 of
// "<timestamp>.<body>" under HELPDESK_SECRET (the backend's HELPDESK_INBOUND_SECRET). The backend refuses anything
// unsigned, wrongly signed or more than 5 minutes old.
//
// Behind Cloudflare's proxy the backend also wants X-Clozest-Edge, the secret Cloudflare's Transform Rule adds to
// every request (the backend's EDGE_SECRET). A Worker's own call to api.clozest.in may not pass through that rule, so
// the worker sends the header itself when EDGE_SECRET is set.
//
// Settings (Workers → this worker → Settings → Variables): HELPDESK_URL (plain text), GMAIL_COPY (plain text),
// HELPDESK_SECRET (secret), EDGE_SECRET (secret, the backend's EDGE_SECRET; optional until the backend sets it).
// Bindings: INBOX, the R2 bucket (the backend's R2_BUCKET).

export const MAX_RAW = 1024 * 1024;
export const PARKED_HEADER = 'X-Clozest-Raw';

export default {
  async email(message, env) {
    const truncated = message.rawSize > MAX_RAW;
    let body;
    if (truncated) {
      const key = await park(message, env);
      body = headersOnly(message.headers, key);
    } else {
      body = new Uint8Array(await new Response(message.raw).arrayBuffer());
    }

    let copyFailed = false;
    try {
      await message.forward(env.GMAIL_COPY);
    } catch (e) {
      copyFailed = true;
      console.error('Gmail copy failed', e && e.message);
    }
    await toBackend(env, body, truncated, copyFailed);
    if (copyFailed) {
      throw new Error('No copy in the support Gmail: the sender must try again');
    }
  },
};

/** Posts it to the backend, twice at most. Never throws: the copy in Gmail is what must not be lost. */
async function toBackend(env, body, truncated, copyFailed) {
  for (let attempt = 1; attempt <= 2; attempt++) {
    try {
      const res = await post(env, body, truncated, copyFailed);
      if (res.ok) {
        return;
      }
      console.error('Backend answered', res.status);
      if (res.status < 500) {
        return; // our request is wrong (signature, not an email): trying again won't help
      }
    } catch (e) {
      console.error('Backend not reachable', e && e.message);
    }
  }
}

export async function post(env, body, truncated, copyFailed = false) {
  const timestamp = String(Math.floor(Date.now() / 1000));
  const headers = {
    'Content-Type': 'message/rfc822',
    'X-Helpdesk-Timestamp': timestamp,
    'X-Helpdesk-Signature': await sign(env.HELPDESK_SECRET, timestamp, body),
  };
  if (truncated) {
    headers['X-Helpdesk-Truncated'] = '1';
  }
  if (copyFailed) {
    headers['X-Helpdesk-Copy-Failed'] = '1';
  }
  if (env.EDGE_SECRET) {
    headers['X-Clozest-Edge'] = env.EDGE_SECRET;
  }
  return fetch(env.HELPDESK_URL, { method: 'POST', headers, body });
}

/** hex HMAC-SHA256 of "<timestamp>." followed by the body's bytes. */
export async function sign(secret, timestamp, body) {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey('raw', enc.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false,
    ['sign']);
  const prefix = enc.encode(timestamp + '.');
  const data = new Uint8Array(prefix.length + body.length);
  data.set(prefix, 0);
  data.set(body, prefix.length);
  const mac = new Uint8Array(await crypto.subtle.sign('HMAC', key, data));
  return Array.from(mac, (b) => b.toString(16).padStart(2, '0')).join('');
}

/** Parks the whole email in R2 for the backend to read; its key, or null (no binding, or it failed). */
export async function park(message, env) {
  if (!env.INBOX) {
    return null;
  }
  try {
    const key = 'inbound/' + crypto.randomUUID() + '.eml';
    await env.INBOX.put(key, new Uint8Array(await new Response(message.raw).arrayBuffer()),
      { httpMetadata: { contentType: 'message/rfc822' } });
    return key;
  } catch (e) {
    console.error('Parking the email in R2 failed', e && e.message);
    return null;
  }
}

/**
 * The email's headers as a raw header block (for an email too large to send whole), with the key it was parked under
 * (any header of that name the sender wrote is left out: only ours counts).
 */
export function headersOnly(headers, parkedKey) {
  let out = '';
  for (const [name, value] of headers) {
    if (name.toLowerCase() === PARKED_HEADER.toLowerCase()) {
      continue;
    }
    out += name + ': ' + String(value).replace(/\r?\n/g, ' ') + '\r\n';
  }
  if (parkedKey) {
    out += PARKED_HEADER + ': ' + parkedKey + '\r\n';
  }
  return new TextEncoder().encode(out + '\r\n');
}
