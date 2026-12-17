# Pre-launch security audit (Play Store launch, December 2026)

Author: Imran (security). Date: 17 Dec 2026. This audit only looked; it changed nothing.

**Read from these commits** (each one equal to `git ls-remote origin main` when read):
backend `1ae0b1b`, partner `2ca86ba`, customer `8b18d9f` (`origin/main`, not the repo's default branch), admin `a1ff709`.
**Live systems read:** Railway (projects, services, domains, service settings and variable *names* only, monitors,
webhooks, TCP proxies, staged changes), Neon (project settings, branches, endpoints, roles, members, one read-only
query on roles and connections), Cloudflare (zone settings and the custom firewall rules; values hidden), GitHub
(repo visibility, branch protection, alert settings, the CI runs on each main), the live sites in a browser.
**No secret value was opened or printed.** No Railway variable values, no Cloudflare Transform rules, no `.env`.

## Summary

Nothing found that lets an outsider in today. The code is in good shape: no secrets in any repo's history, zero
High/Critical dependency advisories, strict security headers, short sign-in tokens with reuse detection, admin email
second step, and the edge secret is enforced (tested live). The gaps are around the code: who can change `main`, what
a leaked Railway variable would give, how far back we can restore, and whether anyone would notice an attack.

| # | Severity | Finding | Fix | Owner |
|---|---|---|---|---|
| 1 | HIGH | The live backend connects to Neon as `neondb_owner` (owner, BYPASSRLS, CREATEROLE). `clozest_app` exists but is NOLOGIN | Give `clozest_app` LOGIN and a password; point `DB_USER`/`DB_PASSWORD` at it; check every grant; keep the owner only for the Migrate workflow | Backend engineer (SQL and grants check), Premanshu pastes the password |
| 2 | HIGH | `main` is not protected in any of the four repos. A push to `main` deploys the backend to Railway and releases the apps to every phone (Capgo live update) | Protect `main`: PR required, CI checks required, no force-push or delete, admins included (lesson 9 setup) | Premanshu (GitHub settings, in Chrome) |
| 3 | HIGH | Neon keeps 6 hours of history (`history_retention_seconds` 21600). A breach or bad delete noticed next morning can't be undone | Raise the restore window (look up the current plan's maximum first) or schedule daily snapshots; then test one restore on a branch | Premanshu (plan), DevOps (restore drill) |
| 4 | HIGH | Nothing alerts us. No Railway monitors or webhooks; no uptime check; Cloudflare notifications not checked | Uptime monitor on `api.clozest.in/actuator/health` and the three sites; Railway monitors (CPU, memory, 5xx) to email; email alert on admin sign-in, admin added and refresh-token reuse from `security_events` | DevOps, backend engineer |
| 5 | MED | `DB_URL_DIRECT` is still defined on the backend service. Earlier audits recorded it as removed | Check what it is used for; delete it if unused | DevOps, with Premanshu's OK |
| 6 | MED | The partner, customer and admin apps answer on their `*.up.railway.app` addresses, skipping Cloudflare. Checked live: `apni-dukan-partner-production.up.railway.app` shows the partner app; the admin one shows the admin sign-in. The backend's Railway address correctly refuses (503 `SERVICE_BUSY`) | Remove the three Railway service domains once the custom domains are confirmed working through Cloudflare. They aren't needed and give phishers a real-looking second address | DevOps, with Premanshu's OK |
| 7 | MED | Cloudflare SSL mode is `full`, not `full (strict)`. "Always use HTTPS" is off. Edge HSTS is off. The apps send HSTS themselves (Caddy); the API probably doesn't | Switch to Full (strict) (Railway has valid certificates) and turn Always use HTTPS on | DevOps, with Premanshu's OK |
| 8 | MED | Neon: live data is on the branch named `dev`, which isn't protected. A copy of live data, `perf-dashboard-2026-12-17`, was made today with its own read-write endpoint. `read-copy-prod` is running on the old `production` branch | Delete the perf branch when that work ends; mark the live branch protected; rename or document which branch is live; stop the old read copy if `READ_DB_URL` doesn't use it | DevOps, with Premanshu's OK |
| 9 | MED | Dependabot security alerts are off in all four repos. The customer repo's default branch is still `feature/customer-app`, so its Dependabot PRs and the GitHub page target a stale branch | Turn on Dependabot alerts (free); set the customer default branch to `main` | Premanshu (GitHub settings) |
| 10 | MED | The servers are in Singapore (Railway `asia-southeast1`, Neon `ap-southeast-1`). CERT-In's 2022 directions ask for 180 days of logs kept in India. Railway's log retention wasn't checked | Ask a lawyer whether it applies to us at this size; if it does, ship logs (Railway log drain or Cloudflare Logpush) to storage in India for 180 days | Premanshu (legal question) |
| 11 | MED | Cloudflare: not verified, because reading DNS records and the rate-limit and other rulesets was blocked by this session's safety check. Not checked: proxy status of each name, rate-limit rules, R2 bucket public access and CORS, account members | Run the read in a session where it is allowed, or Premanshu checks in the dashboard (DNS page, Security › WAF, R2 › bucket settings, Manage account › Members) | DevOps / Premanshu |
| 12 | LOW | The Google Play notification endpoint takes its secret in the URL (`?secret=`). URLs land in proxy logs. Play isn't configured on Railway yet, so this is off today | When Play billing is set up, use Pub/Sub push authentication (OIDC token) or a header, not the query string | Backend engineer |
| 13 | LOW | Apps keep the refresh token in `localStorage`. Strict CSP (no inline scripts, `frame-ancestors 'none'`) makes XSS unlikely | Accept for launch; revisit if CSP is ever loosened | — |
| 14 | LOW | Any partner-repo branch build (not only `main`) decodes the Play upload key in CI. It is the upload key, which Play App Signing can reset, not the app signing key | Load the upload key only on `main` | Android engineer |
| 15 | LOW | DNSSEC off on `clozest.in`. No Neon IP allow-list (needs the Scale plan); public connections allowed; passwordless console access on endpoints means the Neon account is a way into the DB | Turn on DNSSEC (Cloudflare, then the DS record at GoDaddy); 2FA on the Neon login (see "Needs Premanshu") | Premanshu |
| 16 | LOW | 1 low advisory (`minimatch`, dev-only) in partner and customer. Admin clean. Production dependencies: 0 in all three | Next Dependabot round | Frontend |

## Must be done before launch
1. **#1 Backend on `clozest_app`, not the owner.** A Railway variable leak now gives full owner rights: dropping
   tables, making roles, reading past row security. Railway had a variable leak in October 2026.
2. **#2 Protect `main` in all four repos.** With OTA updates, a push to `main` reaches every installed app.
3. **#3 A restore window longer than a night**, and one restore tested.
4. **#4 At least an uptime monitor and an email on unusual admin and sign-in events,** so the answer to "if someone
   got in tonight, how would we know?" isn't "we wouldn't".
5. **#6 and #7:** remove the Railway addresses of the three apps; Cloudflare Full (strict) and Always HTTPS.
6. **#8:** delete today's copy of live data once the perf work is done.
7. **#11:** finish the Cloudflare read (rate-limit rule on `/api/v1/auth/*`, R2 bucket private, proxy on for every name).

## What was checked and found fine
- **Secrets in git:** every branch and every commit was scanned (backend 792, partner 604, customer 396, admin 307)
  for cloud keys, Razorpay live/test keys, Anthropic/OpenAI/Google/GitHub tokens, private keys, DB/Redis URLs with
  passwords, JWTs, service-account JSON, keystores and `.env` files. Nothing real found. Hits were placeholders in
  README text, fixed test values, and a javadoc naming a variable. Only `.env.example`/`.env.e2e` are committed, and
  they hold public values. CI runs gitleaks in all four repos.
- **Dependencies:** backend CI on `1ae0b1b` passed Trivy (pom.xml: 0 High/Critical; `.trivyignore` empty) and Semgrep
  (341 rules, 0 findings). npm audit is in each app's CI.
- **Edge secret:** `EDGE_ENFORCE` and `EDGE_SECRET` exist on Railway (names only). Live test: the backend's
  `railway.app` address answers 503 `SERVICE_BUSY`; `api.clozest.in` answers normally. Only the health check and CORS
  preflights skip the check.
- **Auth:** 15-minute access tokens, 30-day refresh tokens with rotation and reuse detection (all sessions ended),
  roles re-read from the database, admin website email second step, `security_events` log kept for a year. OTP test
  mode can't open real or admin accounts. Webhooks (Razorpay, RazorpayX, helpdesk, WhatsApp) are checked with HMAC and
  constant-time comparison.
- **Actuator:** only `health`, with no details.
- **Security headers (apps):** CSP with `script-src 'self'`, `frame-ancestors 'none'`, HSTS 2 years with
  includeSubDomains, nosniff, Referrer-Policy, Permissions-Policy all off. CI checks the headers.
- **Uploads:** R2 files are reached through presigned links (code). The bucket's own public setting wasn't checked
  (#11).
- **Android:** `allowBackup=false`; no keys in `capacitor.config.ts` or Gradle; live updates are signed (Capgo key in
  CI).
- **Railway:** nothing staged; no TCP proxy (no public DB port); one backend copy in Singapore.
- **Neon access:** one member (Premanshu, admin). `clozest_app` has a 5 s statement limit and no special rights. It
  just can't log in (#1).

## First-hour breach plan
This builds on `docs/privacy/breach-plan.md`, which stays the DPDP checklist. The order matters.

**Minute 0–10: write it down and call.**
- Write the time you found out (DPDP and CERT-In clocks start from "becoming aware" or "noticing").
- Call: Premanshu (owner; only he can rotate provider-issued secrets and change plans), Imran (security lead), the
  DevOps/backend engineer on duty. One person keeps the timeline note.

**Minute 10–30: cut access, most dangerous first.**
1. **Database:** rotate the Neon password of the role the backend uses (Neon › Roles › Reset password); Premanshu
   pastes it into Railway `DB_PASSWORD`. If data is still being taken, stop the backend service (Railway › service ›
   remove the active deployment) or suspend the compute.
2. **Sessions:** rotate `JWT_SECRET` with Railway's generator (the value never passes through anyone). Everyone is
   signed out and every stolen token dies.
3. **Money:** rotate the Razorpay key and webhook secret in the Razorpay dashboard and update Railway.
4. **Things that cost money or send messages:** MSG91, Resend, Anthropic, Google Geocoding, Mapbox, R2 keys
   (Cloudflare › R2 › API tokens: delete and recreate), Redis password, VAPID, Firebase service account (GCP › IAM ›
   service account keys), `EDGE_SECRET` (Cloudflare rule and Railway together), `HELPDESK_INBOUND_SECRET`,
   `APP_RELEASE_TOKEN_*` (GitHub secret and Railway together).
5. **Accounts:** if a person's account is the way in, sign that account out everywhere (GitHub, Railway, Neon,
   Cloudflare, Google) and check each one's security log for new tokens, SSH keys, OAuth apps and members.
6. **Code path:** if GitHub was the way in, stop releases. Pause the Capgo channel so no new bundle reaches phones,
   and check the last commits on every `main`.
`PRIVACY_VAULT_KEY`: rotate only if that key itself leaked, and keep the old one to read old locked copies.

**Minute 30–60: keep evidence, judge scope.**
- Export Railway logs for the window and query `security_events` from the start time. Make a Neon branch at the
  current point as a frozen copy; don't delete anything.
- Decide which data and whose, roughly, to start the notices.

**Notices (who, by when):**
| To | When | Source |
|---|---|---|
| CERT-In (incident@cert-in.org.in / its reporting form) | Within **6 hours** of noticing a cyber incident | CERT-In directions of 28 Apr 2022 ([summary](https://www.internetsociety.org/wp-content/uploads/2022/06/IIB-India-CERT-In-Directions-2022.pdf); [Linklaters](https://www.linklaters.com/en/insights/blogs/digilinks/2022/may/india-new-and-onerous-cyber-security-framework-and-breach-reporting-obligations)) |
| Razorpay | Immediately, and **no later than 24 hours**, for any actual or suspected breach or compromise of customer data | Razorpay Terms of Use, clause 12.3 ([razorpay.com/terms](https://razorpay.com/terms/)) |
| Affected people and the Data Protection Board | Without delay; the Board's detailed report **within 72 hours** | DPDP Act s.8(6) and DPDP Rules 2025 rule 7(1), 7(2) ([rule 7](https://www.dpdpa.com/dpdparules/rule7.html)). The Rules were notified on 13 Nov 2025, and rule 7 starts in the final phase, 18 months later (about May 2027; [Legal500](https://www.legal500.com/firms/237811-saga-legal/c-india/news-and-developments/the-privacy-timer-starts-now-analysing-the-dpdp-rules-and-its-18-month-countdown)). Follow it anyway: it is already our policy and the breach plan |
| Google (Play / Firebase) | No fixed deadline found in this audit (not verified). If the Play Console account or upload key is compromised: Play Console support for an upload-key reset; if the Firebase service account leaked: delete the key in GCP | To verify before launch |

## Needs Premanshu
- **2FA check:** confirm an authenticator app (not SMS) is on GitHub, Railway, Neon (Google login), Cloudflare,
  Razorpay, MSG91, Resend, Anthropic, Google Cloud/Play Console, GoDaddy, Redis Cloud and clozestnetwork@gmail.com. I
  can't see this from here.
- **GitHub:** protect `main` in four repos (#2), turn on Dependabot alerts, set the customer default branch to `main`
  (#9). These are settings only he can change.
- **Neon plan:** a longer restore window (#3). Look up the current price before deciding.
- **OKs for DevOps:** password for `clozest_app` (#1), delete `DB_URL_DIRECT` (#5), remove the three Railway app
  domains (#6), Cloudflare Full (strict) and Always HTTPS (#7), delete the perf branch (#8).
- **Legal question:** CERT-In 180-day logs in India (#10).
