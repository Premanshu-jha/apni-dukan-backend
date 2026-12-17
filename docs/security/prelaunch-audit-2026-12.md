# Pre-launch security audit (Play Store launch, December 2026)

Author: Imran (security). Date: 17 Dec 2026, round 2 (round 1 was `57ce1d4`); **round 3 on 18 Dec 2026 for
release/2026-12-18, first section below**. This audit only looked; it changed nothing.

## Round 3 (18 Dec 2026): release/2026-12-18

**Read from** (each equal to `git ls-remote` when read, fetched with `+`): backend `release/2026-12-18` `ce4d76c`
(code as tested at `89b0053`; main `1ae0b1b`), partner `8d7fc1d` (main `2ca86ba`), customer `5bccf9b` (main
`8b18d9f`), admin `1cfc1f7` (main `a1ff709`), websites `faa9e45` (main `33c377d`). Every release branch is a
fast-forward of its main. CI on GitHub: green on backend `ce4d76c` and `89b0053` (build, semgrep, dependencies,
email-worker), partner, customer and admin; websites `check` red by design (checklist section 3, step 5).
**Live, names and settings only:** Railway `describe-service` for the four services (variable names, never
`list-variables`), monitors, webhooks; Neon branches, endpoints, roles, default privileges, project settings and
read-only `SELECT`s that return counts and dates; Cloudflare zone settings, the custom-rule phase (only each rule's
description and whether its expression names a path), R2 CORS origins, Pages projects; GitHub branch protection,
security settings and the Migrate job's last run. No secret value was opened or printed; no Transform rule was read.

### Verdict

**Go, once five things are done first** (the click list below, steps 1 to 5). The release code adds no new way in. It
closes most of H3 in code, and the Play review number is carefully fenced. But the checklist rests on two settings
that are not on today. Three of its steps would not work as written: the websites push, the app rollback and query
1.3. And one pre-deploy check is not green: 1.2 finds an enforcement row from 16 Nov.
No sign of compromise: in the last 2 days there were no security events, no refresh-token reuse and no team changes.
There is one super admin, with a verified email, so the new alert emails have someone to reach.

### What this release changes in the findings

| # | Now (18 Dec) | What changed |
|---|---|---|
| C1 | **Open.** `main` unprotected in backend, partner, customer, admin (GitHub API: `protected: false`). `checkSuites: false` on all four Railway services. Websites `main` **is** protected (PR, strict `check`, admins included, no force-push) | Nothing in the code. New: the partner and customer `android` job, which signs and sends the Capgo update, has **no `needs:`**. It sends even when `build`/`e2e` fail on that push. Harmless for this release if the exact tested commits are pushed. It should wait for the other jobs before the next round |
| H1 | **Open.** Live connections are `neondb_owner`; `clozest_app` is `no_login`. `MIGRATE_ON_START` is not on Railway (defaults to true), `DB_URL_DIRECT` is. The Migrate job on `1ae0b1b` skipped: "DB_MIGRATION_* not set: the server migrates itself" | The release brings **37 migrations (V122–V242)**. As things stand, the new jar runs them itself at startup as the owner. `clozest_app` is ready for them: default privileges give it `arwd` on new tables and `rwU` on new sequences, there is no `SECURITY DEFINER` in V122–V242, and nothing at runtime needs the owner. `AppDatabaseRoleIntegrationTest` exists |
| H2 | **Half done.** The Neon account is now on **Launch** (`launch_v3`), but `history_retention_seconds` is still **21600 (6 h)**. No snapshots and no schedule | Only one setting is left: history at 7 days. Then one restore drill |
| H3 | **Mostly fixed in code, nothing wired up live.** JSON logs (`JsonLogFormat`, `logging.structured.format.console`), a request id on every log line, and `SecurityAlerts` emails to super admins: admin sign-in, team changes, token reuse, walk-in lookups and deletes, support account deletion, Play review sign-in and guessing, stuck payments. Each kind is capped per hour, with no phone numbers and sent after commit. Live: **0 Railway monitors, 0 webhooks**, no uptime check | Railway monitors can now filter on level. Still needed: an uptime check, Railway monitors and an inbox filter on the subject `Clozest security: ` |
| M1 | Open: no rate-limit rule (`http_ratelimit` has no entrypoint) | — |
| M2 | Open: all three app services still have their `*.up.railway.app` domains. R2 CORS still allows them and `http://localhost:5173` | — |
| M3 | Open: SSL `full`, Always Use HTTPS off, HSTS off | — |
| M4 | Open: `perf-dashboard-2026-12-17` (`br-steep-shape-aoevjudv`, **415 MB**, read-write, created 17 Dec 06:52 UTC from `dev`) and `read-copy-prod` (`ep-quiet-firefly-ao30xa9a`, on the empty `production` branch, last active 17 Dec 06:52) both still exist. The live read copy is `read-copy` (`ep-odd-grass-aopy1gvy`) on `dev`, active today. `dev` is still not the default and not protected. Passwordless console access is on for every endpoint | — |
| M5 | Open: secret scanning and push protection are off on partner, customer and admin (on for backend and websites). Dependabot security updates are off everywhere. The customer default branch is still `feature/customer-app` | — |
| M6 | Still off: no `WHATSAPP_*` on Railway. The skip rule still covers `/api/v1/payments/` (Razorpay and Google Play) but **not** `/api/v1/helpdesk/whatsapp/webhook` | The release adds `WHATSAPP_WALK_IN_TEMPLATES`/`_LANGUAGES`, template names only (not secret), with no effect until WhatsApp is set up |
| M7 | **Better.** Walk-in lookups and deletes and support account deletions now email the super admins (`WALK_IN_LOOKUPS`, `WALK_IN_DELETES`, `SUPPORT_ACCOUNT_DELETION`). The undo still depends on H2 | — |
| M8 | Open (legal question) | JSON logs make shipping logs to India storage easier later |
| M9 | Open (DNS unread). Still double-attached: `clozest.in`/`www` on Pages `clozest` **and** Railway customer; `partner.clozest.in` on Pages `clozest-partner` **and** Railway partner. The checklist names both as "the website" for these hosts, so DNS decides which push actually changes what people see | — |
| L1 | Becomes live when Play billing is set up: `GOOGLE_PLAY_NOTIFICATION_SECRET` is the `?secret=` in the Pub/Sub push URL | Keep it out of anything that logs full URLs. Cloudflare and Railway HTTP logs carry the path only; check Pub/Sub's own logs |

### New infrastructure the release needs

| Setting | Secret? | Who sets it | Note |
|---|---|---|---|
| `RAZORPAY_PLAN_ID_START/GROW/PRO` | No (ids) | A teammate, staged | Same mode as the keys. When any one is set and the keys are set, `PaymentsReady` turns on hiding of unpaid salons (no switch any more). The enforcement row is from **16 Nov**, so salons past their trial by 3 days are hidden from the first deploy that has a plan id |
| `GOOGLE_PLAY_PRODUCT_ID_START/GROW/PRO` | No | A teammate | — |
| `GOOGLE_PLAY_SERVICE_ACCOUNT`, `GOOGLE_PLAY_NOTIFICATION_SECRET` | **Yes** | Premanshu pastes | The checklist says "as today", but **neither is on Railway today**. Both are new. The service-account key is a GCP key, so put it in the breach plan's rotation list (already there as Firebase) and give it the least Play Console role that works (view financial data, manage orders and subscriptions) |
| `GOOGLE_PLAY_ALLOW_TEST_PURCHASES` | No | Leave unset | Default false. Never true in production |
| `PLAY_REVIEW_PHONE`, `PLAY_REVIEW_CODE` | Code: **yes** | Premanshu pastes, and types the same code in Play Console › App access | Fenced well (`PlayReviewNumber`): 6 digits, not an easy one, refuses to start if the number is a real account's. Only a test account and test salons. 10 tries an hour (constant-time compare). Every sign-in is logged and emailed. **But:** (a) Google reviews **every** update, not only the first, so "take both off after approval" breaks the next review. Keep them while the app is in review; rotate the code if the guessing alert fires. (b) The 10-an-hour limit is global, so anyone can use it up and block the reviewer for an hour. Low risk; watch for the guessing email during a review. (c) Use a spare SIM of ours that nobody else uses |
| `WHATSAPP_WALK_IN_TEMPLATES`, `WHATSAPP_WALK_IN_LANGUAGES` | No | A teammate | No effect until WhatsApp is on (M6) |
| `RELEASE_DATE`, `POLICY_CUSTOMER_VERSION`, `POLICY_PARTNER_VERSION` | No | A teammate | **Leave unset for an 18 Dec go-live.** The defaults (2026-12-17) equal the apps' `policiesUpdated`, and a past date is allowed. Setting them to "the go-live day" without rebuilding the apps (checklist section 4) makes the backend and the apps disagree on the policy version |
| New alert emails | — | — | They go to every super admin with a verified email (today 1). Add an inbox filter on the subject `Clozest security: ` that never archives. Each email says what to do |
| Leftover names | — | A teammate, after go-live | `SUBSCRIPTIONS_ENFORCED` is no longer read. Delete it so the list matches the code |
| Customer app native level 4 → 5 | — | Premanshu (Play) | Install Referrer adds a native part. Like the partner app, customer phones on the old Play build keep their old screens until a native-5 customer AAB is published. The checklist only names the partner AAB |

### The go-live checklist (`docs/release/2026-12-18.md`), security and operations view

**Protects against a bad deploy?** Partly.
- Good: the exact tested commits go out (all fast-forwards). Backend first. Railway's health check
  (`/actuator/health`) keeps the old backend serving if the new jar fails to start. Native-4 phones are offered
  nothing new.
- **Wrong premise (section 0, "Who each push reaches"):** "`migrate.yml` runs Flyway… Railway waits for it". Today
  neither is true. The Migrate secrets are unset (its last run skipped) and `checkSuites` is false. So Railway
  deploys on the push, and the new jar migrates itself as `neondb_owner`. That works, but it is H1's risk. If the
  founder flips `MIGRATE_ON_START=false` without the three Migrate secrets, the Migrate job still "succeeds" (it only
  prints a notice). The new jar then starts on a V121 database, fails Hibernate's validate and never turns healthy. The
  old jar keeps serving, but the release stops. Fix: do H1 completely, and prove the secrets with a by-hand Migrate run
  on today's main before the push (click list step 3).
- **Websites step will be refused:** websites `main` is protected (PR required, `check` strict, admins included).
  `git push origin faa9e45:refs/heads/main` fails, and "close #47, don't merge" removes the only allowed way. For
  websites: mark #47 ready, rerun `check` after step 3, and merge it with a merge commit (its tree equals
  `faa9e45`). The same applies to the other four repos once C1 is on.
- **Query 1.3 is case-wrong:** `razorpay_status` is stored in upper case (`AUTHENTICATED`, `ACTIVE`, `CREATED`), but
  the query excludes lower-case words. As written it would count cancelled subscriptions as live. Today it returns
  **1**: one `CREATED` subscription from 16 Nov on a real salon, never approved, so no money moves. It is not a live
  ₹500 AutoPay. The checklist says "must be 0: stop". Vikram (release engineer) should fix the query (upper case, or
  `SubscriptionStore.AUTOPAY_RUNNING`), and Premanshu checks that the Razorpay dashboard agrees.
- **Check 1.2 is not green:** `subscription_enforcement` has a row with `started_at` 16 Nov 2026. Per the checklist,
  the plans-launch notice (F5) **never goes**. Premanshu decides before the deploy (accept, or a fix PR), as the
  checklist says.
- Checks 1.1 (Flyway at **121**) and 1.4 (**0** waiting plan changes) pass today. There are no staged Railway changes.

**Is the rollback safe?** Not as written, for the two Play apps.
- **Step 1 cannot ship the old screens.** Reverting or resetting partner/customer main to `2ca86ba`/`8b18d9f`
  lowers `android/native-level` from 5 to 4. `scripts/check-native-level.mjs` fails a push whose level goes down
  ("it may only go up"), in the same `android` job that sends the update. So nothing is sent. Pulling the release
  back in the admin website doesn't help either. The only native-5 phones are new Play installs, and their own
  bundled screens are the new ones (`AppUpdates`: none newer → "the screens the app came with").
- So for a backend rollback, which needs the old screens first (unknown fields → 400), the working path is a **new
  release that restores the old `src/` but keeps `android/` and the native level at 5**. It is built and sent by
  CI, and it must be LIVE in admin › App releases before the backend moves. Prefer a **roll-forward fix** for
  anything short of a data-loss or security problem.
- Step 2 ("redeploy `1ae0b1b`" in Railway) is fine. It only lasts until the next push to main, which redeploys the
  new code while auto-deploy is on.
- Step 3: Flyway 11 ignores applied future migrations by default, and V122–V242 drop no column or table. The checklist
  already says the new CHECK constraints are untested against the old jar's writes. That drill (the old jar on a
  branch at V242) is cheap in CI with Testcontainers. Do it before relying on step 3.
- The real undo for bad data is H2 (history). At 6 hours, a bad migration or a bad job noticed next morning can't be
  undone. Set 7 days **before** the push.

**Secrets in the steps?** Handled correctly where it matters: Premanshu pastes, and nobody reads back. Three points:
1. Step 1.5 ("no staged changes"): use Railway's staged-changes view or `get-staged-changes`, which show names.
   Never the Variables tab's eye icon or the Raw Editor.
2. The two Google Play secrets are new, not "as today". Treat them as a provider-issued paste.
3. The Play review code is the one secret that is meant to be shared (with Google). Don't put it in the repo, the
   store listing drafts or a project doc. It goes in Railway and in Play Console › App access only.

### Premanshu's clicks, in order

Before the backend push:
1. **Neon › project apni-dukan › Settings › Instant restore (history): 7 days.** Why: H2. An undo window for the
   37 migrations and new jobs. The plan is already Launch; this is the one setting. **2 min** (storage for 56 MB
   is a few rupees a month). Then a teammate runs a restore drill to a new branch and deletes it (10 min).
2. **Neon › Branches › delete `perf-dashboard-2026-12-17`**, then **Computes › delete `read-copy-prod`** (on
   the empty `production` branch, **not** `read-copy` on `dev`, which the live app uses). Why: M4. 415 MB copy of live
   personal data with its own read-write compute and passwordless console; a stray endpoint. **2 min.**
3. **H1, the database user (about 20 min, with a backend teammate):**
   a. GitHub › backend › Settings › Secrets › Actions: `DB_MIGRATION_URL` (direct JDBC URL of `dev`),
      `DB_MIGRATION_USER` (`neondb_owner`), `DB_MIGRATION_PASSWORD`: he pastes.
   b. Actions › Migrate › Run workflow on `main`. On `1ae0b1b` there is nothing to migrate, so this is a harmless
      check that the secrets work. Its "Run the migrations" step must **run** (not be skipped) and succeed.
   c. The teammate runs `ALTER ROLE clozest_app LOGIN;`. Premanshu sets its password in Neon › Roles (shown once)
      and pastes it into Railway `DB_PASSWORD`, with `DB_USER=clozest_app` and `MIGRATE_ON_START=false`. Deploy
      the **current** jar and check health. `1ae0b1b` already reads these settings, and the database stays at
      V121. The read copy (`READ_DB_URL`) signs in with the same user, which is fine: `read-copy` is a compute of
      `dev`. Unverified (values unread): `DB_URL` and `READ_DB_URL` must not carry a `user=`/`password=` of their
      own. Premanshu checks this while pasting.
   Why: H1. The release's 37 migrations then run from GitHub as the owner, and the live server can no longer change
   or drop tables. Delete `DB_URL_DIRECT` only after the release is healthy.
4. **Railway › each of the 4 services › Settings › Source › "Wait for CI": on.** Why: C1. The backend then waits
   for CI and Migrate. A failed migration means no deploy, and the old jar keeps serving. **4 min.** (Each backend
   deploy then starts after CI, about 10 to 15 minutes later.)
5. **Cloudflare › clozest.in:** SSL/TLS → **Full (strict)**; Edge Certificates → **Always Use HTTPS on**, **HSTS on**
   (max-age 6 months, no preload yet); Security › WAF › Rate limiting → one rule, path starts with `/api/v1/auth/`,
   about 20 requests per 10 s per IP, block 10 s. Why: M3 and M1. Sign-in codes cost SMS money. **10 min.** If any
   host shows a 526 error after the switch to strict, set SSL back to Full and tell Imran.

Go live (checklist section 3, with the websites change above). Then, the same evening:

6. **GitHub › backend, partner, customer, admin › Settings › Branches › protect `main`:** PR required (0 approvals),
   required checks (backend `build`, `semgrep`, `dependencies`; apps `build`, `e2e`, `headers`, `secrets`,
   `android` where present), up to date, admins included, no force-push or delete. Also **secret scanning and push
   protection on** for partner, customer and admin, and the customer default branch → `main`. Why: C1 and M5. It is
   done after the go-live because the checklist moves main by direct push. Leave no gap of more than a few hours.
   **15 min.**
7. **Monitors:** an uptime check every 5 minutes, emailing clozestnetwork@gmail.com (any free uptime service), on
   `https://api.clozest.in/actuator/health`, `https://clozest.in`, `https://partner.clozest.in` and
   `https://admin.clozest.in`. Railway › backend › Observability: monitors on CPU and memory, and a log alert on
   `@level:error` if the plan offers it. A Gmail filter on the subject `Clozest security: ` (never archive). Why:
   H3. "How would we know tonight?" **15 min.**

Later (not blocking): remove the three `*.up.railway.app` app domains and their R2 CORS origins and localhost (M2);
the DNS check (M9); make `dev` the default and protected branch (M4); add the WhatsApp webhook path to the Cloudflare
skip rule when WhatsApp goes on (M6).

---

## Round 2 (17 Dec 2026)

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
