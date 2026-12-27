# What to do if personal data leaks (breach plan)

The DPDP Act (section 8(6)) and its Rules (rule 7) say: when personal data is breached, tell **every person affected**
and the **Data Protection Board of India**, without delay; the Board also gets a fuller report **within 72 hours** of
becoming aware of it. This page is the checklist. Keep it short and follow it in order. (This is not legal advice:
have a lawyer read the notices before they go, if there is time.)

**A breach is** any unauthorised access to, or use, change, sharing, loss or destruction of personal data that
Clozest holds, by anyone, including through one of our providers (Railway, Neon, Redis Cloud, Cloudflare, Resend,
MSG91, Google, Anthropic). Railway's October 2026 incident (server variables exposed) would have counted.

## In the first hour
0. **How did you find out?** Write it down first, it sets the clock and where to look:
   - an alert (docs/release/2026-12-18.md §5b): **A1** (a payment item needing a person: often not a breach, but
     check), **A3/A3b** (`Security alert` lines: sign-in abuse, admin changes, mass reads), **A4** (requests that
     skipped Cloudflare: the edge secret may be out);
   - an email from a provider (Railway, Neon, Cloudflare, Google, Razorpay, MSG91 and the others below);
   - a user or salon telling us (support, email, a ticket).
1. **Write down the time you found out.** The 72 hours count from then. Start a note: what happened, when, how you
   know, what you did (with times). Keep adding to it.
2. **Stop it getting worse.** Depending on what leaked:
   - Rotate the secret that leaked, **at its issuer first, then its new value in Railway → Variables** (every
     secret `application.properties` reads; nobody reads a value back):

     | Secret (Railway variable) | Rotated at |
     |---|---|
     | `JWT_SECRET` (signs everyone out) | Railway (its variable generator) |
     | `PRIVACY_VAULT_KEY` (only if the key itself leaked: keep the old one to read old locked copies, below) | Railway |
     | `DB_PASSWORD`, `DB_URL`, `READ_DB_URL` | Neon (reset the `clozest_app` role's password), then Railway |
     | `DB_MIGRATION_PASSWORD` (and `DB_MIGRATION_URL`, `DB_MIGRATION_USER`) | Neon (the owner role), then **GitHub** › Actions secrets |
     | `REDIS_URL` | Redis Cloud (the database's password), then Railway |
     | `R2_ACCESS_KEY`, `R2_SECRET_KEY` | Cloudflare › R2 › API tokens (revoke, make a new one) |
     | `EDGE_SECRET` | Railway **and** Cloudflare: the Transform rule that sets `X-Clozest-Edge`, and the Worker that carries it (same value, changed together) |
     | `TURNSTILE_SECRET_KEY` | Cloudflare › Turnstile (rotate the widget's secret) |
     | `RESEND_API_KEY`, `MAIL_PASSWORD` | Resend › API keys / the mail provider |
     | `MSG91_AUTH_KEY` | MSG91 › Authkey |
     | `RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET`, `RAZORPAY_WEBHOOK_SECRET` | Razorpay › Account & Settings › API keys / Webhooks |
     | `RAZORPAYX_KEY_ID`, `RAZORPAYX_KEY_SECRET`, `RAZORPAYX_WEBHOOK_SECRET` | RazorpayX › API keys / Webhooks |
     | `GOOGLE_PLAY_SERVICE_ACCOUNT` | **Google Cloud IAM** › the service account › Keys: revoke (delete) the leaked key, make a new one |
     | `GOOGLE_PLAY_NOTIFICATION_SECRET` | Railway, and the Pub/Sub push address's `?secret=` (or drop it: OIDC only) |
     | `FIREBASE_SERVICE_ACCOUNT` | Google Cloud IAM (the Firebase project's service account › Keys) |
     | `GOOGLE_GEOCODING_KEY`, `GOOGLE_ROUTES_KEY` | Google Cloud › APIs & Services › Credentials |
     | `ANTHROPIC_API_KEY`, `KIRANA_AI_KEY` | Anthropic Console › API keys |
     | `MAPBOX_TOKEN` | Mapbox › Access tokens |
     | `GS1_DATAKART_KEY` | GS1 India DataKart |
     | `HELPDESK_INBOUND_SECRET` | Railway **and** the email worker (Cloudflare) that sends it |
     | `WHATSAPP_APP_SECRET`, `WHATSAPP_DIALOG_SECRET`, `WHATSAPP_WEBHOOK_SECRET`, `WHATSAPP_SENDER_KEY_SECRET`, `WHATSAPP_VERIFY_TOKEN`, `WHATSAPP_AUTH_VALUE` | 360dialog / Meta (the app and webhook settings) |
     | `VAPID_PRIVATE_KEY` (with `VAPID_PUBLIC_KEY`: the apps must get the new public key) | Railway |
     | `APP_RELEASE_TOKEN_CUSTOMER`, `APP_RELEASE_TOKEN_PARTNER` | Railway and the apps' GitHub Actions secrets |
     | `PLAY_REVIEW_CODE` | Railway and Play Console › App access |
   - Sign everyone out if accounts may be taken: rotating `JWT_SECRET` does it.
   - Take the backend down (Railway → the service → stop) if data is still leaking and nothing else stops it.
3. **Keep the evidence.** Don't delete logs. Export Railway's logs for the period. The security log
   (`security_events`, a year of sign-ins, codes sent, account changes and admin changes) shows who did what:
   `SELECT * FROM security_events WHERE at > '<start>' ORDER BY at;` in Neon's SQL editor.

## Within 24 hours
4. **Find out what and who.** Which data (phones, names, emails, addresses, photos, licences, bookings), whose
   (customers, salon owners, barbers, leads), how many, from when to when. The security log and the provider's own
   incident report help.
5. **Tell the people affected** (rule 7(1)): by SMS and email, in plain words, and in the app's messages. Say: what
   happened and when, what data of theirs, what it may mean for them, what we did, what they can do (be careful with
   calls asking for codes; never share a code), and who to contact (the grievance contact on the Contact page).
6. **Tell the Data Protection Board** (rule 7(2)(a)): a first notice, without delay: what happened, when and where,
   what data, how many people, the likely effect. Use the Board's online form when it is live
   (https://www.dpb.gov.in); until then, email from the company's address and keep a copy.

## Within 72 hours
7. **The Board's full report** (rule 7(2)(b)): the facts and how it happened, what was done to limit it, who
   caused it (if known), what changed so it can't happen again, and a copy of what was sent to the people affected.
8. **Fix the cause** and note it in the repository (README, "Security") once it is safe to say.

## Afterwards
- Keep this note, the notices and the evidence with the company's records.
- Add what you learned to this page.

## Reading a locked copy (for the Board or a lawful request)
Personal data taken out of use is kept encrypted in `retained_personal_data` for a year (see the README, "Privacy
(DPDP)"). Only when the law asks for it: export the row from Neon (`SELECT id, subject_kind, subject_id, reason,
encode(payload, 'base64') FROM retained_personal_data WHERE subject_kind = 'USER' AND subject_id = '<id>';`) and run
`docs/tools/vault_read.py` on your own computer with the key (`PRIVACY_VAULT_KEY`). Never paste the key into chat,
email or a ticket.
