# Pre-launch security audit (Play Store launch, December 2026)

Author: Imran (security). Date: 17 Dec 2026, round 2 (round 1 was `57ce1d4`). This audit only looked; it changed
nothing.

**Read from these commits** (each one equal to `git ls-remote origin <branch>` when read):
backend `main` `1ae0b1b` and `feat/grow-pro` `7a3cd1c`; partner `main` `2ca86ba` (and `feat/grow-pro-app` `2f111b2`
for npm audit); customer `main` `8b18d9f` (the repo's default branch is still `feature/customer-app`); admin `main`
`a1ff709`.
**Live systems read (names and settings only):** Railway (4 projects, every service's config and variable *names*,
domains, monitors, webhooks, TCP proxies, staged changes, the HTTP and log tables for 7 days), Neon (project, branches,
endpoints, roles, snapshots and schedule, read-only queries on roles, grants, connections and the security tables),
Cloudflare (zone settings, the custom firewall, rate-limit, managed and DDoS rule phases, DNSSEC, R2 bucket settings and
CORS, account members, API token names and scopes, notifications, the account audit log, Pages projects, Workers,
Access apps), GitHub (visibility, default branch, branch protection, secret scanning, Dependabot, CI runs).
**No secret value was opened or printed.** No Railway `list-variables` (it returns values), no Cloudflare Transform
rules, no `.env`. The secret scan prints only the kind, commit, file and length of a match.
**Not readable from this session:** Cloudflare DNS records (blocked twice by the session's safety check; not worked
around), GitHub Actions secrets (blocked by the proxy), Redis Cloud, MSG91, Resend, Razorpay and Google consoles, and
the live sites from the shell (outbound blocked; round 1 checked them in a browser).

## Summary

No sign that anyone has got in. In the last 14 days the security log has one admin sign-in and no refresh-token reuse.
Nobody else is in the Neon, Cloudflare or Railway accounts, and Cloudflare's audit log has only system events. The code
is in good shape. But three things stand between one stolen credential and every user, and they need fixing before
launch:
1. Any push to `main` goes live with no gate: backend, websites, and a signed live update to every installed app.
2. The backend runs as the database owner and migrates itself at startup.
3. Nothing would tell us, and after 6 hours (database) or 7 days (logs) the evidence and the undo are gone.

## Findings

| # | Sev | Finding (evidence) | Fix | Owner |
|---|---|---|---|---|
| C1 | **CRITICAL** | **A push to `main` goes live with no gate.** `main` is unprotected in all four repos. All four Railway services have `checkSuites: false`, so they deploy on push even if CI fails. Partner and customer CI sign and send a Capgo live update to every installed app on each push to `main` (partner `ci.yml`, "Send the screens as an update"). Many people and agent sessions hold push rights, so one leaked GitHub token ships code to the server and to every phone | Protect `main` in all four repos: PR required, `check` required on an up-to-date branch, no force-push or delete, admins included, approvals off (lesson 9). Turn on Railway's "Wait for CI" for the four services | Premanshu (GitHub settings in Chrome); DevOps (Railway setting, with his OK) |
| H1 | HIGH | **The backend runs as the owner, and it migrates itself.** The live backend's connections are `neondb_owner` (BYPASSRLS, CREATEROLE; pg_stat_activity shows the JDBC driver through pgbouncer). `clozest_app` is still NOLOGIN. `MIGRATE_ON_START` isn't on Railway, so it defaults to `true`: Flyway runs at startup as `DB_USER` over `DB_URL_DIRECT` (`application.properties` lines 80–83). Earlier audits recorded this as fixed. Good news: `clozest_app` already has full data rights on all 160 tables, and default privileges cover new tables and sequences | In this order, before the grow-pro release (it carries new migrations): (1) set the Migrate workflow's `DB_MIGRATION_URL/USER/PASSWORD` GitHub secrets (owner, direct URL); (2) give `clozest_app` LOGIN and a password; (3) on Railway set `MIGRATE_ON_START=false` and point `DB_USER`/`DB_PASSWORD` at `clozest_app`; (4) deploy, check health and the first migration run from CI; (5) only then delete `DB_URL_DIRECT` (round 1 #5 said delete it now: **don't**, Flyway uses it today) | Backend engineer (SQL); Premanshu pastes the password into Railway and the GitHub secrets |
| H2 | HIGH | **The restore window is 6 hours.** `history_retention_seconds` is 21600. No snapshots, and no snapshot schedule on `dev`. A breach or bad delete noticed next morning can't be undone. Neon's docs say Free allows at most 6 h, Launch up to 7 days, Scale up to 30, with history billed at $0.20/GB-month ([Neon history window](https://neon.com/docs/postgres/backup-restore/history-window)). The live branch is about 56 MB | Move to a plan with at least 7 days of history (check the [pricing page](https://neon.com/pricing) first), set 7 days, and test one restore to a new branch | Premanshu (plan); DevOps (restore drill) |
| H3 | HIGH | **Nothing would tell us.** No Railway monitors or webhooks. The only Cloudflare notification is the auto-created budget alert. Railway keeps logs for **7 days**, and all 17,944 backend lines in the last 7 days are tagged `info`, so an alert on errors or warnings can't work: the logs are plain text, not JSON. Refresh-token reuse goes only to a WARN log line and `refresh_tokens.revoke_reason`, not to `security_events`. An email channel to super admins already exists (`TeamEmails`, used only by `LicenceAiWatch`) | (a) An uptime check on `api.clozest.in/actuator/health` and the sites. (b) JSON logs (Spring Boot structured console logging), then Railway monitors for error rate, 5xx, CPU and memory, plus a webhook to email. (c) A small backend PR: email super admins, through `TeamEmails`, on admin sign-in, admin added or role changed, refresh-token reuse, and a support person going past N walk-in-number lookups in a day. (d) Cloudflare notifications for origin errors, DDoS and certificates | DevOps (a, b, d); backend engineer (c, through follow-process) |
| M1 | MED | **No Cloudflare rate limit and no managed WAF.** The `http_ratelimit` phase has no ruleset. The zone is on the Free plan (`waf: off`, security level medium). The only custom rule skips challenges for webhooks. The backend has its own Redis-based limits | Add the one rate-limit rule the Free plan allows, on `/api/v1/auth/` (sign-in codes cost SMS money) | DevOps, with his OK |
| M2 | MED | **The apps answer on their Railway addresses, skipping Cloudflare.** The partner, customer and admin `*.up.railway.app` domains are still on. In the last 7 days they got 18 (partner) and 12 (admin) requests. The R2 bucket's CORS also allows the three Railway origins and `http://localhost:5173`. The backend's Railway address correctly refuses (edge secret) | Remove the three Railway service domains, and the same origins plus localhost from R2 CORS | DevOps, with his OK |
| M3 | MED | **TLS settings:** Cloudflare SSL mode is `full`, not `full (strict)`. Always Use HTTPS is off and edge HSTS is off. The API sends no HSTS: Spring adds it only on secure requests, and `server.forward-headers-strategy=none`. Minimum TLS 1.2 and TLS 1.3 are fine | Full (strict), Always Use HTTPS on, edge HSTS for `api.clozest.in` | DevOps, with his OK |
| M4 | MED | **Neon branches.** Live data is on `dev`, which is unprotected and isn't the default branch. The default branch is `production`, which is empty (0 tables), so any tool or person who leaves out the branch reaches the empty one. A read-only endpoint, `read-copy-prod`, is attached to that empty branch. `perf-dashboard-2026-12-17` is a full read-write copy of live personal data made today, and its compute was active at 09:57 UTC. Every endpoint allows passwordless console access | Delete the perf branch when that work ends. Delete `read-copy-prod` (the live `READ_DB_URL` must use `read-copy` on `dev`; confirm by name only). Make `dev` the default and protected branch, or rename it so "live" is obvious | DevOps, with his OK |
| M5 | MED | **Repos are public, and secret scanning is off on three.** All four app repos and `clozest-websites` are public. Partner, customer and admin have secret scanning and push protection off; the backend has both on. Dependabot is off everywhere. The customer repo's default branch is stale | Turn on secret scanning, push protection and Dependabot alerts in all repos (free on public repos). Set the customer default branch to `main`. Make the backend private before launch, because it shows the fraud and licence checks and the rate-limit numbers. Look up the Actions minutes cost first | Premanshu (GitHub settings) |
| M6 | MED | **WhatsApp go-live (grow-pro), operations side.** The webhook is `/api/v1/helpdesk/whatsapp/webhook`. The Cloudflare skip rule covers only `/api/v1/payments/`, `/app-releases/` and `/helpdesk/inbound`, so Meta's or 360dialog's POSTs can be challenged. No `WHATSAPP_*` variables are on Railway yet, so WhatsApp is off today (`WHATSAPP_ENABLED` defaults to false). The send queue (`whatsapp_messages`) keeps phone numbers and send times | When it goes on: add the webhook path to the skip rule; set exactly one signing secret (`WHATSAPP_DIALOG_SECRET` for 360dialog); keep the provider key only in Railway; set a monthly spend alert at the provider; check the privacy policy names the provider | DevOps; Premanshu pastes provider secrets |
| M7 | MED | **Support's walk-in number lookup and delete (M11).** One support account can map any phone number to the salons it has visited (30 an hour per person) and delete rows for good. Every use is recorded in `admin_events`, but nobody is told. With a 6-hour restore window, a wrong or malicious delete can't be brought back the next day | The alert in H3 (c) and the restore window in H2. Keep the support team list short and review it monthly | Backend engineer; Premanshu (team list) |
| M8 | MED | **CERT-In logs.** The servers are in Singapore, and Railway keeps logs for 7 days (confirmed). CERT-In's directions ask for 180 days of logs kept in India | Ask a lawyer whether this applies to us; if it does, ship logs to storage in India | Premanshu (legal question) |
| M9 | MED | **Cloudflare DNS is still unread.** The session's safety check blocked it twice. The WAF rule names `api-test.clozest.in`, but no Railway service has that domain, so it may be a dangling record. `clozest.in`, `www` and `partner` are attached both to Cloudflare Pages and to the Railway customer and partner services, so DNS decides which one answers | Check the DNS page in the dashboard: proxy on for every name, delete `api-test` if nothing serves it, and drop the Railway custom-domain entries that DNS no longer points to | Premanshu or DevOps (dashboard) |
| L1 | LOW | The Google Play notification endpoint takes its secret in the URL. Play billing isn't set up, so this is off | Use Pub/Sub OIDC push authentication or a header | Backend engineer |
| L2 | LOW | Refresh tokens are kept in `localStorage`. The strict CSP makes XSS unlikely | Accept for launch | — |
| L3 | LOW | Partner CI decodes the Play upload key on any branch build (`main` and `kirana**` pushes, PRs) | Load it on `main` only | Android engineer |
| L4 | LOW | DNSSEC is off. Neon allows public connections with no IP allow-list (that needs Scale) | DNSSEC on (Cloudflare, then the DS record at GoDaddy) | Premanshu |
| L5 | LOW | Dependencies: backend `7a3cd1c` Trivy 0 High/Critical, but `ignore-unfixed: true` hides advisories with no fixed version. Partner and customer `main`, and partner `feat/grow-pro-app`: 1 low advisory (`minimatch`, dev-only). Admin: 0. Production dependencies: 0 everywhere | Next Dependabot round; once a month, read a Trivy run without `ignore-unfixed` | Frontend, backend |
| L6 | LOW | The account-level R2 token is scoped to the one bucket (item write) but shows never used. So the backend's R2 key may be a different, user-level token that this session can't list | Confirm the backend's R2 key is a bucket-scoped token; delete any unused tokens | Premanshu (dashboard) |
| L7 | LOW | `clozest-websites` is public with Pages preview deployments set to "all", so every one of its 50 branches has a public `*.pages.dev` preview | Previews only for PR branches, or protect previews with Access | DevOps |
| L8 | LOW | The same Railway workspace and Cloudflare account hold the Vidyavriti and OMR projects. The admin site isn't behind Cloudflare Access | Keep 2FA on both logins. Optional: Cloudflare Access on `admin.clozest.in` (free for up to 50 users) | Premanshu |

## Must be done before launch
1. **C1:** protect `main` in all four repos, and Railway "Wait for CI" on all four services.
2. **H1:** backend on `clozest_app`, with migrations moved to the CI Migrate job, in the order above, before or with
   the grow-pro release.
3. **H2:** a restore window of at least 7 days, and one restore tested.
4. **H3 (a) and (c):** an uptime check, and an email to super admins on admin sign-in, admin changes and token reuse.
   JSON logs and monitors can follow in the first week.
5. **M1, M2, M3:** the rate-limit rule on `/api/v1/auth/`, Railway app domains removed, Full (strict) and Always HTTPS.
6. **M4:** delete the perf copy of live data and `read-copy-prod`.
7. **M5:** secret scanning and push protection on all repos (two clicks each).
8. **M9:** the DNS check.

## What was checked and found fine
- **No sign of compromise.** Last 14 days: `security_events` shows 1 admin sign-in, 1 code sent and 1 sign-in;
  `refresh_tokens` show no `REUSE_DETECTED`; `admin_events` has no rows. One super admin, with a verified email.
  Cloudflare's audit log since 14 Dec has only system events (certificate checks for a Vidyavriti zone). The backend
  got 85 requests in 7 days through `api.clozest.in` and 3 to its Railway address, which were refused.
- **Who has access:** Neon has one member (admin). Cloudflare has one member, a Super Administrator **with 2FA on**.
  The Railway workspace is personal.
- **Secrets in git:** all branches of every repo scanned again (backend 855 commits, partner 662, customer 401, admin
  319). No new real match. The one new hit is on `feat/grow-pro` (`13a42f2`,
  `src/test/java/in/apnidukan/shops/PlanChangeIntegrationTest.java`): a test fixture named `app_billing_token`. The
  other hits are the ones from round 1 (README placeholder, test values, javadoc). CI runs gitleaks in all four
  repos.
- **Edge secret:** enforced in code (`EdgeSecretFilter`). Only the health check and CORS preflights skip it. The
  backend's Railway address refuses requests.
- **R2:** the bucket is private (r2.dev off, no custom domain), files are reached through presigned links, and
  lifecycle rules are on.
- **Auth, headers, actuator, Android, webhooks HMAC:** as in round 1, unchanged on `1ae0b1b`.
- **Grow-pro new surfaces (infra only; Nikhil reviewed the code):** the support lookup is POST-only (no phone numbers
  in URLs), SUPPORT_ONLY, 30 an hour, and audited. The WhatsApp webhook checks a signature. Sends check STOP, the plan
  and the monthly cap just before each one goes. Loyalty and the walk-in endpoints sit under the salon's own
  authorisation. CI on `7a3cd1c` is green (build, semgrep, dependencies, email-worker).
- **Railway:** nothing staged, no TCP proxy, one backend copy in Singapore. Partner and admin run in `sfo`; they are
  static, so this is only a latency point.

## First-hour breach plan
This builds on `docs/privacy/breach-plan.md`, which stays the DPDP checklist. The order matters.

**Minute 0–10: write it down and call.**
- Note the time you found out. The CERT-In and DPDP clocks start from noticing or becoming aware.
- Call Premanshu (the owner: only he can rotate provider-issued secrets, change plans and pause payments), Imran
  (security lead) and the DevOps/backend engineer on duty. Phone numbers come from the team roster in the project
  docs. One person keeps the timeline note.

**Minute 10–30: cut access, most dangerous first.**
1. **Database.** Reset the Neon password of the role the backend uses (today `neondb_owner`; after H1, `clozest_app`)
   in Neon › Roles. Premanshu pastes it into Railway `DB_PASSWORD` (and the GitHub Migrate secret if it was the owner).
   If data is still leaving, remove the backend's active deployment or suspend the `dev` compute.
2. **Sessions.** Rotate `JWT_SECRET` with Railway's generator, so the value never passes through anyone. Everyone is
   signed out, and every stolen token stops working.
3. **Code path.** If GitHub or a token was the way in, stop releases first. Pause the Capgo channel so no new bundle
   reaches phones, and turn off Railway auto-deploy. Check the last commits on every `main`.
4. **Money and messages.** Rotate the Razorpay key and webhook secret. Then rotate MSG91, Resend, Anthropic, Google
   Geocoding, Mapbox, the WhatsApp provider key and webhook secret (once on), the R2 token (delete and recreate),
   the Redis password, VAPID, the Firebase service-account key (GCP › IAM), `EDGE_SECRET` (Cloudflare rule and
   Railway together), `HELPDESK_INBOUND_SECRET`, and `APP_RELEASE_TOKEN_*` (GitHub and Railway together).
5. **Accounts.** If a person's account was the way in, sign it out everywhere (GitHub, Railway, Neon, Cloudflare,
   Google) and check each security log for new tokens, SSH keys, OAuth apps and members.
`PRIVACY_VAULT_KEY`: rotate it only if that key itself leaked, and keep the old one to read old locked copies.

**Minute 30–60: keep evidence, judge scope.**
- Export Railway logs for the window now: they are kept only 7 days. Query `security_events`, `admin_events` and
  `refresh_tokens` from the start time.
- Make a Neon branch at the current point as a frozen copy. It must happen within the 6-hour history window. Don't
  delete anything.
- Work out which data and whose, roughly, to start the notices.

**Notices (who, by when):**
| To | When | Source |
|---|---|---|
| CERT-In (incident@cert-in.org.in or its form) | Within **6 hours** of noticing | CERT-In directions of 28 Apr 2022 ([summary](https://www.internetsociety.org/wp-content/uploads/2022/06/IIB-India-CERT-In-Directions-2022.pdf)) |
| Razorpay | Immediately, and **no later than 24 hours** after becoming aware of any actual or suspected breach of customer data. Card details must never be stored (cl. 12.4) | Razorpay Terms, clause 12.3 ([razorpay.com/terms](https://razorpay.com/terms/), read 17 Dec 2026) |
| Each affected person | **Without delay**: what happened, likely effects, what we did, what they can do, and a contact | DPDP Rules 2025, rule 7(1) ([rule 7](https://www.dpdpa.com/dpdparules/rule7.html)) |
| Data Protection Board | A first notice **without delay**, then the detailed report **within 72 hours** of becoming aware | DPDP Act s.8(6); Rules rule 7(2)(a) and (b). Rule 7 comes into force in the final phase (about May 2027). Follow it now anyway: it is our policy |
| Google (Play/Firebase) | The Play User Data policy sets **no general breach-notice deadline** for developers. The one duty: for EU, UK or Swiss personal data, notify data-protection-office@google.com immediately if we can't meet its conditions. Also update the Data safety section if our data handling changes. A compromised upload key: ask Play Console support for an upload-key reset. A leaked Firebase key: delete it in GCP | [Play User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311) |

## Needs Premanshu
- **GitHub (C1, M5):** protect `main` in the four repos; turn on secret scanning, push protection and Dependabot; set
  the customer default branch to `main`; decide whether the backend goes private. Only he can change these settings.
- **Secrets (H1):** paste the `clozest_app` password into Railway and the three Migrate secrets into GitHub.
- **Neon plan (H2):** a restore window of at least 7 days. Check the price first.
- **OKs for DevOps:** Railway "Wait for CI", removing the Railway app domains and the R2 CORS origins, Full (strict),
  Always HTTPS and HSTS, the auth rate-limit rule, deleting the perf branch and `read-copy-prod`, the default/protected
  branch.
- **Dashboard checks this session can't do:** DNS (M9); which R2 token the backend uses (L6); 2FA with an
  authenticator app on GitHub, Railway, Neon (Google login), Razorpay, MSG91, Resend, Anthropic, Google Cloud/Play,
  GoDaddy, Redis Cloud and clozestnetwork@gmail.com. Cloudflare's 2FA is confirmed on.
- **Legal question (M8):** CERT-In's 180 days of logs in India.
