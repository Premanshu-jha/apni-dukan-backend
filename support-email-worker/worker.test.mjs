// node --test support-email-worker/  (Node 20+: fetch, crypto.subtle and Response are built in)
import test from 'node:test';
import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import worker, { sign, headersOnly, MAX_RAW, post } from './worker.js';

const env = { HELPDESK_URL: 'https://api.test/api/v1/helpdesk/inbound', GMAIL_COPY: 'copy@gmail.com',
  HELPDESK_SECRET: 'test-helpdesk-secret-0123456789-abcdef' };

function message(raw, size = raw.length) {
  const forwarded = [];
  return {
    forwarded,
    rawSize: size,
    raw: new Response(raw).body,
    headers: new Map([['from', 'a@b.com'], ['subject', 'Hi\r\n there'], ['message-id', '<m@b>']]),
    forward: async (to) => forwarded.push(to),
  };
}

test('signs like the backend does (hex HMAC-SHA256 of "ts." + body)', async () => {
  const body = new TextEncoder().encode('From: a@b.com\r\n\r\nHello');
  const expected = createHmac('sha256', env.HELPDESK_SECRET).update('1700000000.').update(body).digest('hex');
  assert.equal(await sign(env.HELPDESK_SECRET, '1700000000', body), expected);
});

test('forwards a copy to Gmail and posts the raw email signed', async () => {
  const calls = [];
  globalThis.fetch = async (url, init) => { calls.push({ url, init }); return new Response('{}', { status: 200 }); };
  const m = message('From: a@b.com\r\n\r\nHello');
  await worker.email(m, env);
  assert.deepEqual(m.forwarded, ['copy@gmail.com']);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, env.HELPDESK_URL);
  assert.equal(calls[0].init.headers['Content-Type'], 'message/rfc822');
  assert.equal(new TextDecoder().decode(calls[0].init.body), 'From: a@b.com\r\n\r\nHello');
  assert.equal(calls[0].init.headers['X-Helpdesk-Truncated'], undefined);
  const ts = calls[0].init.headers['X-Helpdesk-Timestamp'];
  assert.equal(calls[0].init.headers['X-Helpdesk-Signature'], await sign(env.HELPDESK_SECRET, ts, calls[0].init.body));
});

test('an email over 1 MB sends only its headers, marked truncated', async () => {
  const calls = [];
  globalThis.fetch = async (url, init) => { calls.push(init); return new Response('{}', { status: 200 }); };
  await worker.email(message('x', MAX_RAW + 1), env);
  assert.equal(calls[0].headers['X-Helpdesk-Truncated'], '1');
  assert.equal(new TextDecoder().decode(calls[0].body), 'from: a@b.com\r\nsubject: Hi  there\r\nmessage-id: <m@b>\r\n\r\n');
});

test('a backend error is tried once more; a refusal is not', async () => {
  let n = 0;
  globalThis.fetch = async () => { n++; return new Response('', { status: 503 }); };
  await worker.email(message('From: a@b.com\r\n\r\nHi'), env);
  assert.equal(n, 2);
  n = 0;
  globalThis.fetch = async () => { n++; return new Response('', { status: 403 }); };
  await worker.email(message('From: a@b.com\r\n\r\nHi'), env);
  assert.equal(n, 1);
});

test('the Gmail copy failing still posts to the backend, says so, and has the sender try again', async () => {
  const calls = [];
  globalThis.fetch = async (url, init) => { calls.push(init); return new Response('{}'); };
  const m = message('From: a@b.com\r\n\r\nHi');
  m.forward = async () => { throw new Error('not verified'); };
  await assert.rejects(worker.email(m, env), /No copy in the support Gmail/);   // Cloudflare then answers "try later"
  assert.equal(calls.length, 1);
  assert.equal(calls[0].headers['X-Helpdesk-Copy-Failed'], '1');
  // With the backend down too
  globalThis.fetch = async () => { throw new Error('down'); };
  const again = message('From: a@b.com\r\n\r\nHi');
  again.forward = m.forward;
  await assert.rejects(worker.email(again, env), /No copy in the support Gmail/);
});

test('with the copy in Gmail nothing ever has the sender try again, whatever the backend does', async () => {
  const calls = [];
  globalThis.fetch = async (url, init) => { calls.push(init); throw new Error('down'); };
  await worker.email(message('From: a@b.com\r\n\r\nHi'), env);
  assert.equal(calls.length, 2);
  assert.equal(calls[0].headers['X-Helpdesk-Copy-Failed'], undefined);
});

test('headersOnly makes a header block', () => {
  assert.equal(new TextDecoder().decode(headersOnly(new Map([['a', 'b']]))), 'a: b\r\n\r\n');
});

test('an email over 1 MB is parked in R2 whole; the headers posted name its key', async () => {
  const calls = [];
  const parked = new Map();
  globalThis.fetch = async (url, init) => { calls.push(init); return new Response('{}', { status: 200 }); };
  const big = 'From: a@b.com\r\n\r\n' + 'x'.repeat(100);
  const m = message(big, MAX_RAW + 1);
  m.headers.set('x-clozest-raw', 'inbound/forged.eml');   // a sender's own header of that name never counts
  await worker.email(m, { ...env, INBOX: { put: async (key, value) => parked.set(key, value) } });
  assert.equal(parked.size, 1);
  const [key, value] = [...parked][0];
  assert.match(key, /^inbound\/[0-9a-f-]{36}\.eml$/);
  assert.equal(new TextDecoder().decode(value), big);
  const posted = new TextDecoder().decode(calls[0].body);
  assert.equal(calls[0].headers['X-Helpdesk-Truncated'], '1');
  assert.ok(posted.endsWith('X-Clozest-Raw: ' + key + '\r\n\r\n'));
  assert.ok(!posted.includes('forged'));
});

test('parking failing still posts the headers (read it in Gmail)', async () => {
  const calls = [];
  globalThis.fetch = async (url, init) => { calls.push(init); return new Response('{}', { status: 200 }); };
  await worker.email(message('x', MAX_RAW + 1), { ...env, INBOX: { put: async () => { throw new Error('down'); } } });
  assert.ok(!new TextDecoder().decode(calls[0].body).includes('X-Clozest-Raw'));
});

test('sends the edge secret only when EDGE_SECRET is set', async () => {
  const calls = [];
  globalThis.fetch = async (url, init) => { calls.push({ url, init }); return new Response('{}', { status: 200 }); };
  const body = new TextEncoder().encode('From: a@b.com\r\n\r\nHello');
  await post(env, body, false);
  await post({ ...env, EDGE_SECRET: 'edge-secret-xyz' }, body, false);
  assert.equal(calls[0].init.headers['X-Clozest-Edge'], undefined);
  assert.equal(calls[1].init.headers['X-Clozest-Edge'], 'edge-secret-xyz');
});
