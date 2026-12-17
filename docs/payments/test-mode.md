# Payments in Test Mode: Razorpay and Google Play

Tanvi (integrations), 17 Dec 2026. The test server and the run sheet for the plans round, ready to run once
development is finished. Nothing here is run yet. Nothing real is charged: Razorpay test keys (`rzp_test_`) and
Google Play licence testers only.

**Read from:** backend `feat/grow-pro` 7a3cd1c (README "Plans", "Changing plan", "Google Play", "How the salon
subscription works", "Paying the subscription in the Play Store app", "Grow and Pro, stream C"; `PlanChanges`,
`PlanRules`, `PlaySubscriptions`, `PlayReports`, `SubscriptionService`, `SubscriptionController`, `PaymentLedger`,
V65, V90, V121, V122, V140, V150, `application.properties`); partner #85 `feat/plan-screens` 928d242
(`src/i18n/en/plans.json`, `planChange.ts`, `playBilling.ts`, `PlayBillingPlugin.java`, README); admin `main` a1ff709
(`SubscriptionSection.tsx`). Railway and Neon names were read live on 17 Dec 2026 (names only, no values).
Before the sitting, read them again on the release branch's head and update this page if anything moved.

**Who does what.** **[P]** = Premanshu clicks or pastes. **[C]** = Claude does it through the Railway, Neon or
Cloudflare connector, only after his OK in chat. Secrets from another company (Razorpay keys, the webhook secret,
database passwords, the R2 key) are pasted by him and never read back by Claude. Claude never opens a page that shows
a secret's value (Railway "Show value" or Raw Editor, Neon's connection string with the password).

**What changed this round (what the rows prove):**
- No switches: `PLANS_ENABLED`, `DASHBOARD_ENABLED`, `SUBSCRIPTIONS_ENFORCED`, `PLANS_UPI_UPFRONT`,
  `SUBSCRIPTION_PRICE_RUPEES` and `CUSTOMERS_SHOW_PHONES` are gone. There is no ₹500 plan: only Start ₹499, Grow ₹999
  and Pro ₹1999, from `RAZORPAY_PLAN_ID_START/_GROW/_PRO` and `GOOGLE_PLAY_PRODUCT_ID_START/_GROW/_PRO`.
- Upgrading on UPI or netbanking always takes two steps: step 1 pays the difference as a one-off order, step 2
  approves a new AutoPay. On a card it is one step: the difference is paid, then the card's AutoPay is changed in place.
- `plans` in `GET /shops/me/subscription` has new fields: `autoPayCard`, `dropped` (`KEPT`, `REFUNDING`, `REFUNDED`,
  including a REPLACED change's late payment), `upgradeBlocked`/`upgradesUntil`, `whatsAppCaps` (START 0, GROW 150,
  PRO 300) and `originalExternalTransactionId` (only with `?app=play`).
- Play user choice reporting: `POST /plan?app=play` takes `externalTransactionToken`. Reports are `s-<subscription>`
  (the first AutoPay), `d-<payment>` (a change's difference, with the change's token) and `p-<payment>` (each later
  charge, naming its first). A token already used is refused.
- Unpaid salons are hidden after the 3-day grace only while payments are set up (`PaymentsReady`: Razorpay keys and a
  plan id). The view's `enforced` says which.
- Loyalty rewards (Pro) are priced on customer-app bookings and on walk-ins (`pricedAs: LOYALTY`).

---

## 1. The test server

A separate copy of everything, so that no row can touch the live server, live money or a real person's phone.

### 1.1 Database: a Neon branch from `dev`
Neon project `apni-dukan` (`gentle-tooth-74863821`). The live branch is **`dev`** (`br-delicate-sky-ao81lpxw`). The
branch named **`production`** is an unused, empty copy: never use it, even though Neon marks it as the default.

1. **[C]** Create branch `payments-test` with parent **`dev`**, from its current state. Neon's branching page: a child
   is a copy-on-write clone of its parent, "changes on the child are independent of the parent", and making it adds
   no load to the parent (neon.com/docs/introduction/branching).
2. **[P]** In the Neon console, open Connect for `payments-test`, copy the pooled and the direct JDBC addresses, and
   paste them into the test environment's `DB_URL` and `DB_URL_DIRECT` (1.2). If the branch shows a different password
   for the app's role, paste `DB_PASSWORD` as well. If live runs with `MIGRATE_ON_START=false` (migrations run from
   GitHub's Migrate job), also paste the branch owner's user into `DB_MIGRATION_USER` and its password into
   `DB_MIGRATION_PASSWORD`, so that the release's migrations run on the test branch only.
3. Note: the branch holds a copy of real people's data, so the test server sends nothing to anyone (1.2). Claude
   reads only the test salons' rows (by shop id), never other people's.

### 1.2 Backend: a Railway environment `payments-test`
Railway project `skillful-hope`, service `apni-dukan-backend`; the live environment is `production`.

1. **[C]** Create a new environment `payments-test` with **Duplicate Environment** from `production`. Railway's
   environments page: duplicating copies "services, variables, and configuration", and the copied services are staged,
   so nothing deploys until the staged changes are approved (docs.railway.com/reference/environments). Secret values
   are copied without passing through Claude.
2. **[C]** Before anything deploys, change the staged variables in `payments-test` (by name only, never showing
   values):

| Variable | In `payments-test` | Why |
| --- | --- | --- |
| `APP_PRODUCTION` | `false` | allows the "log" senders below |
| `SMS_PROVIDER` | `log` | no SMS to real people; test numbers take any code |
| `MAIL_ENABLED` | `false`; delete `RESEND_API_KEY`, `MAIL_USERNAME`, `MAIL_PASSWORD` | no emails |
| `FIREBASE_SERVICE_ACCOUNT`, `VAPID_PUBLIC_KEY`, `VAPID_PRIVATE_KEY` | delete | the copied data has real phones' push tokens |
| `WHATSAPP_ENABLED` | `false`; delete the other `WHATSAPP_*` secrets | no WhatsApp |
| `MSG91_AUTH_KEY`, `ANTHROPIC_API_KEY`, `KIRANA_AI_KEY`, `GS1_DATAKART_KEY`, `RAZORPAYX_*`, `HELPDESK_INBOUND_SECRET` | delete | no paid calls, no payouts |
| `EDGE_SECRET` | delete (`EDGE_ENFORCE=false`) | the test server is not behind Cloudflare |
| `JWT_SECRET` | new value from Railway's Generator (with his OK) | a live sign-in never works on the test server, and the reverse |
| `PRIVACY_VAULT_KEY` | keep (copied) | needed to read the copied records |
| `REDIS_URL` | the test Redis (1.3) | own OTP codes, rate limits and caches |
| `R2_BUCKET`, `R2_ACCESS_KEY`, `R2_SECRET_KEY` | the test bucket (1.4) | test cleanups never delete a live file |
| `DB_URL`, `DB_URL_DIRECT` (and the passwords if needed) | the Neon branch (1.1) | **[P]** pastes |
| `RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET` | the **test** keys (1.5) | **[P]** pastes |
| `RAZORPAY_WEBHOOK_SECRET` | the test webhook's secret (1.5) | **[P]** pastes |
| `RAZORPAY_PLAN_ID_START`, `_GROW`, `_PRO` | the three **test** plan ids (1.5) | not secret: he gives the ids, **[C]** sets them |
| `RAZORPAY_PLAN_ID` | delete | the ₹500 plan of before; must not exist here |
| `PLANS_ENABLED`, `DASHBOARD_ENABLED`, `SUBSCRIPTIONS_ENFORCED`, `PLANS_UPI_UPFRONT`, `SUBSCRIPTION_PRICE_RUPEES`, `CUSTOMERS_SHOW_PHONES` | delete if present | the code no longer reads them; R0 checks |
| `GOOGLE_PLAY_ALLOW_TEST_PURCHASES` | `true` | the backend refuses licence testers' purchases without it (`PlaySubscriptions`) |
| `GOOGLE_PLAY_NOTIFICATION_SECRET` | new value (Generator) | its own Pub/Sub address (1.6) |
| `GOOGLE_PLAY_SERVICE_ACCOUNT`, `GOOGLE_PLAY_PRODUCT_ID_START/_GROW/_PRO` | keep (copied) | Google Play has no test products: licence testers buy the real ones free |
| `CORS_ALLOWED_ORIGINS` | the test apps' addresses (1.7) | |
| `MIGRATE_ON_START` | `true` | the release's migrations run on the test branch |

3. **[C]** Point the test service at the **release branch** (named at the sitting). Generate a Railway domain for
   it, for example `apni-dukan-backend-payments-test.up.railway.app`. This name is used below as `<test-api>`.
4. **[P]** OK the deploy in chat. **[C]** Deploy, then check the health endpoint and that the startup log has no
   `PlanCheck` refusal (each test plan must be monthly, every month, in rupees, at exactly its price, with three
   different ids; a wrong one is never offered).

### 1.3 Redis
**[C]** Add a Railway Redis to `payments-test` and set `REDIS_URL` as a reference to it. No outside secret is
involved. Without it the test server would share live OTP codes and rate-limit counters, because user ids are the same
on both copies.

### 1.4 Files: a test R2 bucket
**[C]** Create the R2 bucket `clozest-payments-test` (Cloudflare connector, with his OK). **[P]** In Cloudflare, go to
R2 › Manage API tokens, create a token for that bucket only (Object Read & Write), and paste its access key and
secret into `R2_ACCESS_KEY` and `R2_SECRET_KEY`. Pictures of copied salons won't load on the test server; that is
expected.

### 1.5 Razorpay Test Mode
1. **[P]** Turn on Test Mode with the Dashboard's toggle. Test and Live have separate keys, and what is made in Test
   Mode never shows in Live (razorpay.com/docs/payments/dashboard/test-live-modes).
2. **[P]** Account & Settings › API Keys › generate a **test** key. Paste the key id and secret into Railway
   `payments-test` (`RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET`).
3. **[P]** Subscriptions › Plans: create three plans in Test Mode, monthly, every 1 month, INR: **Clozest Start ₹499**,
   **Clozest Grow ₹999**, **Clozest Pro ₹1999**. Give Claude the three `plan_` ids in chat (they are not secret).
4. **[P]** Account & Settings › Website and app settings › Webhooks › **+ Add New Webhook** (Razorpay's webhook page:
   razorpay.com/docs/webhooks/setup-edit-payments):
   - URL: `https://<test-api>/api/v1/payments/razorpay/webhook`
   - Secret: a new long random value. Paste the same value into Railway `RAZORPAY_WEBHOOK_SECRET`. It must not be the
     API key secret (Razorpay's rule).
   - Alert email: clozestnetwork@gmail.com
   - Active events: every `subscription.*` event, plus `order.paid`, `payment.captured`, `payment.authorized`,
     `refund.processed` and `refund.failed`.
   - Razorpay asks for an OTP sent to his phone/email — he types it. (In Test Mode, Razorpay's webhook help page
     gives its own test code instead; he reads it there. The code is never written here.)
5. **[P]** Payment capture: set it to **automatic** for Test Mode (Account & Settings, payment capture; check the
   exact name on the Dashboard). The backend also captures a plan-change payment that arrives only `authorized`
   (`payment.authorized` → `captureIfOurs`), so the R10 proof shows which of the two captured it.
6. If Razorpay's checkout refuses the test apps' address, add it under the registered websites/apps. Tell Claude
   which, so that the live list is never touched.

**Test payment details (Razorpay's own pages; check them again at the sitting):**
- UPI: `success@razorpay` succeeds and `failure@razorpay` fails (razorpay.com/docs/payments/payments/test-upi-details).
  Razorpay notes that cancelling a payment in test mode counts as a success, so "closed without paying" is tested by
  closing the checkout before entering the UPI ID.
- Card, for the AutoPay's first payment: the Subscriptions test page lists the domestic Visa credit card
  **4718 6091 0820 4366**, with any CVV and any future expiry (razorpay.com/docs/payments/subscriptions/test). For a
  plain payment (a plan change's difference by card), the test-integration page lists Visa 4100 2800 0000 1007 and
  Mastercard 5500 6700 0000 1002.
- Netbanking: pick any bank. Razorpay opens a mock bank page with **Success** and **Failure**
  (razorpay.com/docs/payments/payment-gateway/web-integration/custom/test-integration).
- Charges after the first: in Test Mode the subscription's **Charge this now** button runs a charge without waiting for
  the date, and you choose Success or Failure. A failure counts toward the retries, and 4 failures in a row halt the
  subscription (subscriptions/test).
- **Limits that shape the order of the rows (subscriptions/test):**
  - Updating a subscription can't be tested "after any test charge beyond the authentication payment". So R16 and R18
    (a card changed in place) run before any **Charge this now** on that subscription.
  - A test card's token lasts 3 days, so a card salon's later charges happen within 3 days of its setup.
- UPI AutoPay in Test Mode (razorpay.com/docs/payments/recurring-payments/upi/test-mode): there are no automatic
  retries, customer actions (pause, revoke, approving changes) are not simulated, and pre-debit notices always
  succeed. Revoking a mandate from a UPI app can't be tested here.

### 1.6 Google Play (licence testers, internal testing, notifications)
Prerequisite: the Play app `com.clozest.partner` has the three subscription products, each with one monthly base plan
at ₹499, ₹999 and ₹1,999 and **no** free-trial offer, the service account invited with "View financial data" and
"Manage orders and subscriptions", and enrolment in alternative billing for India (backend README, "Setting it up").
**[P]** confirms these in Play Console at the sitting. If any is missing, the Play rows (R27–R38) wait.

1. **[P]** Add licence testers (Play Console › Settings › License testing; Google's support article 6062777). Google:
   licence testers aren't charged, and "Users incur actual charges for test track purchases unless the user is a
   license tester" (developer.android.com/google/play/billing/test/setup). Use only licence-tester Google accounts on
   the test phones.
2. Each tester's Google Play country must be India, or Google's choice screen doesn't appear: Google shows the user
   choice screen only where the user's Play country supports it
   (developer.android.com/google/play/billing/alternative/alternative-billing-with-user-choice-in-app).
3. **The test app build.** Google's choice screen appears only in a build installed from Play Console (internal testing
   is enough), never in a debug APK (partner README). The app's API address is set when the app is built, so:
   - **[P]** In GitHub › partner repo › Settings › Secrets and variables › Actions › Variables, set `VITE_API_URL` to
     `https://<test-api>`. Then run CI on the partner release branch (it needs native level 5, from
     `feat/plan-screens`), download `app-release.aab`, and **set `VITE_API_URL` back at once**. Nothing else may be
     merged or built in between.
   - **[P]** Play Console › Test and release › Testing › Internal testing: upload that bundle with the release note
     "TEST SERVER — never promote". Add the testers and open the opt-in link on each test phone. Google: a test track
     can take a few hours before testers see it (billing/test/setup). The bundle's versionCode is CI's run number, so
     the next real build is higher by itself.
   - After the sitting, upload a normal build to internal testing so that no tester keeps the test-server build.
4. **Notifications.** **[P]** Google Cloud console › Pub/Sub › the topic Play Console sends notifications to ›
   **Create subscription** (Push) with endpoint
   `https://<test-api>/api/v1/payments/google-play/notifications?secret=<the test GOOGLE_PLAY_NOTIFICATION_SECRET>`.
   The live push subscription stays as it is. The live server also gets the test notifications, but it ignores
   licence testers' purchases (`GOOGLE_PLAY_ALLOW_TEST_PURCHASES` is off there: `refresh` answers UNKNOWN). Delete the
   test subscription after the sitting.
5. Google's test clock (developer.android.com/google/play/billing/test/subscriptions): a monthly subscription renews
   **every 5 minutes**, at most **six times**; a cancelled test subscription "expires within minutes"; grace period is
   5 minutes and account hold 10. Test payment methods are "always approves" and "always declines" (Play Store ›
   Payments & subscriptions), or use Play Billing Lab.
6. Reporting Razorpay payments made in the app (user choice): Google wants each one reported "within 24 hours of
   purchase completion"; a renewal doesn't need the token; an upgrade or downgrade is reported with "the
   `externalTransactionToken` that was provided to the app for the upgrade or downgrade transaction", under a new
   external transaction id (developer.android.com/google/play/billing/alternative/backend). Licence testers'
   transactions are not invoiced (alternative-billing-with-user-choice-in-app). Google's pages say nothing about a
   test environment for these reports, so the proof is our `play_external_transactions` row reaching `DONE` (Google's
   answer was OK, or 409 = already there).

### 1.7 The apps against the test server
Railway project `romantic-nurturing` (services `apni-dukan-partner`, `apni-dukan-admin`, `apni-dukan-customer`).

1. **[C]** Create environment `payments-test` with Duplicate Environment from `production`. In it, set `VITE_API_URL`
   to `https://<test-api>` on all three, and delete `VITE_TURNSTILE_SITE_KEY` (the test server has no Turnstile
   secret). Point partner at its release branch, and admin and customer at theirs (or `main` if unchanged). Generate
   a domain for each.
2. **[C]** Set backend `CORS_ALLOWED_ORIGINS` in `payments-test` to those three addresses.
3. **[P]** OK the deploy. These web builds take the Razorpay rows (R1–R26, R39–R42). The Play internal-test build
   (1.6) takes the Play rows.

### 1.8 Test people and test salons
- **Owners:** OTP test numbers only (on the test server's admin build: super admin › Test mode, `POST
  /admin/test-mode/phones`). With test mode on, they sign in with any 6-digit code and nothing is sent. Only a test
  salon's trial can be ended.
- **Premanshu's admin sign-in on the test server:** his real number gets a real code, but `SMS_PROVIDER=log` prints
  it in the test service's log. **[P]** reads it there himself. Claude doesn't open the log around that minute.
- **Salons:** **[C]** lists the test salons already on the branch (owners with `users.test_account = true`). For more,
  **[P]** registers them in the partner test build with test numbers and approves them in the admin test build. Name
  them T1, T2, … in the sheet below.
- **Ending a trial:** admin test build › the salon › Subscription › **End trial now (test salon)** (super admin). Before
  that, the AutoPay is set up during the trial (the first charge on the trial's end). After it, the AutoPay charges at
  once.
- **Moving the clock:** some rows need "now" to be close to the next charge. **[C]** moves, on the test branch only,
  for that one salon, `salon_subscriptions.paid_until` together with `bookable_until` (midnight India time, ending the
  third day after, as `SubscriptionStore.bookableAfter`), and the waiting change's `salon_plan_changes.period_end` to
  the same moment. Razorpay's own charge date doesn't move: those rows check our screens and our refusals, not a
  Razorpay charge.
- **Customer:** one customer account (a test number) in the customer test build for R42.

### 1.9 After the sitting
**[C]** with his OK: stop the `payments-test` services, delete the Neon branch `payments-test`, and empty the R2 test
bucket. **[P]** deletes the Pub/Sub test subscription, revokes the R2 token, and puts a normal build back on internal
testing. The Razorpay test plans and the test webhook can stay (they only exist in Test Mode).

---

## 2. Run sheet

Each row lists: **Setup**, **Steps**, **App** (what the partner app shows: `plans.json` keys, English shown), **Backend**
(the view's fields, tables and log lines), **Dashboard** (Razorpay Test Mode or Play Console) and **Proof** (what Claude
saves in the row: a screenshot of the app, the API answer, the table rows read on the test branch, the dashboard
entry). A row passes only when all four of App, Backend, Dashboard and Proof match. Every app screen also shows "Test
mode: nothing real is charged." (`subscription.testMode`, from `testMode: true`).

Upgrade amount (`PlanQuote`): the monthly difference × days left ÷ the month's own days, **rounded down**. Today in
India counts as a day left. The quote is fixed when the change is made and reused for an hour (also across midnight).
Start→Grow and Grow→Pro differ by ₹500 a month, Start→Pro by ₹1500.

### R0. The server is set up as the code expects
- **Setup:** test server deployed (1.2), any test owner signed in.
- **Steps:** `GET /shops/me/subscription` from the partner test build (read in the browser's DevTools Network tab).
- **App:** Subscription lists Clozest Start ₹499, Grow ₹999, Pro ₹1999. Nothing at ₹500 on the payment screens
  (About, Terms and Refunds still say ₹500: his wording, not a failure).
- **Backend:** `paymentsReady: true`, `testMode: true`, `enforced: true`, `plans.prices = {START: 499, GROW: 999, PRO:
  1999}`, `plans.whatsAppCaps = {START: 0, GROW: 150, PRO: 300}`, `plans.inAppProducts` lists the three Play products.
  Railway `payments-test` has none of the six removed switches and no `RAZORPAY_PLAN_ID` (names only).
- **Dashboard:** the three test plans, monthly, at those prices.
- **Proof:** the JSON answer and the variable-name list.

### R1–R9. The first AutoPay on each plan, by each method
One fresh test salon each (T1–T9), trial ended with **End trial now (test salon)**, so the first charge is at once.

| Row | Salon | Plan | Method on Razorpay's checkout |
| --- | --- | --- | --- |
| R1 | T1 | Start | UPI `success@razorpay` |
| R2 | T2 | Start | card 4718 6091 0820 4366 |
| R3 | T3 | Start | netbanking, mock bank **Success** |
| R4 | T4 | Grow | UPI |
| R5 | T5 | Grow | card |
| R6 | T6 | Grow | netbanking |
| R7 | T7 | Pro | UPI |
| R8 | T8 | Pro | card |
| R9 | T9 | Pro | netbanking |

- **Steps:** Subscription › pick the plan in the radio group › **Set up AutoPay: ₹{price} a month** › pay on
  Razorpay's checkout.
- **App:** AutoPay on, the plan named ("Clozest Grow · …"); **Change plan** shown (owner only).
- **Backend:** state `AUTOPAY`, `plans.plan` = the plan, `plans.autoPayPlan` = the plan, `plans.autoPayCard` = `true`
  (R2/R5/R8) or `false` (UPI and netbanking), filled in from the subscription webhook's `payment_method`
  (`razorpay_payment_methods`). `subscription_payments` has one CHARGE, purpose CYCLE, at the plan's price. "Paid
  until" = Razorpay's `current_end`.
- **Dashboard:** Subscriptions: the subscription is active on the right plan. Payments: one captured payment at
  ₹499/₹999/₹1999. Webhooks `subscription.authenticated`, `subscription.activated` and `subscription.charged`
  delivered (2xx).
- **Proof:** a screenshot, the view JSON, the `salon_subscriptions` and `razorpay_payment_methods` rows, the dashboard
  subscription id.
- **Also, once on R3/R6:** if Test Mode's checkout doesn't offer netbanking AutoPay for a subscription, write down
  exactly what it offered. That is a finding to tell him, not a pass.

### R10. A UPI upgrade in two steps (the normal path)
- **Setup:** T1 (Start, UPI) from R1.
- **Steps:** Change plan › Grow › read the screen › **Upgrade: pay ₹{amount}** (`fallbackStep1` "Step 1 of 2: pay
  ₹{amount}") › pay with `success@razorpay` › **Step 2 of 2: set up AutoPay: ₹999 a month** › approve with
  `success@razorpay`.
- **App:** before the tap, `fallbackNote` ("Two steps: first pay the difference now, then approve the new AutoPay with
  your UPI PIN.") and `upNow`/`upMath` with the amount rounded down. After step 1: `fallbackPaid` ("₹{amount} paid:
  you're on Grow from today. One more step…") and `approveBy`. After step 2: first `changingTo`, then `upDone` ("Done:
  you're on Grow from today. … Your old AutoPay is stopped.").
- **Backend:** `POST /plan` gives step `PAY_DIFFERENCE` with `approveBy` = 25 hours before the next charge. After
  `/plan/difference` (or `order.paid`): the change is `PAID`, `paid_plan` = GROW, and a CHARGE of purpose DIFFERENCE is
  in the ledger. After `/plan/confirm`: the change is `APPROVED` only. On `subscription.authenticated` for the new
  subscription: the change is `DONE`, the salon's subscription is the new one, and the old one is cancelled after the
  commit. `plans.plan` = GROW and `plans.autoPayPlan` = GROW.
- **Dashboard:** an order with one captured payment for exactly the amount shown (captured automatically, or by our
  `payment.authorized` capture: note which). The new subscription on Grow is authenticated, its first charge on the old
  next payment date. The old subscription is **cancelled**.
- **Proof:** the amount on screen = the order's amount = `salon_plan_changes.amount_paise`/100. The change row's
  status history. Both subscriptions' statuses.

### R11. Step 2 never approved: dropped at the cutoff, money KEPT (and the 48-hour reminder)
- **Setup:** T4 (Grow, UPI). Change plan › Pro › step 1 paid. Step 2 not done.
- **Steps:** **[C]** moves the clock (1.8) to 47 hours before the next charge; wait ≤ 5 minutes for the job. Then moves
  it to 24 h 59 min before; wait ≤ 5 minutes.
- **App:** after the first move, `step2Waiting` with `approveBy`. After the second, `dropped` with money KEPT: Pro runs
  to the end of the month, then the old plan (`fallbackLater` wording: "your old AutoPay goes on at ₹999 a month, and
  you're back on Grow from {day}").
- **Backend:** first a `PLAN_CHANGE_REMIND` notice, once (the job's `reminded_at` set). Then the change is `DROPPED`, a
  `PLAN_CHANGE_DROPPED` notice, and `plans.dropped = {plan: PRO, paidRupees, money: KEPT, until}`. The old AutoPay
  stays the salon's. Nothing is refunded (no `subscription_refunds_due` row).
- **Dashboard:** the step-1 payment captured, no refund. The old subscription active. If step 2's subscription was
  created, it is cancelled.
- **Proof:** the notice rows, the change row, `plans.dropped`.

### R12. Step 2 approved after the deadline: CHANGE_TOO_LATE
- **Setup:** a UPI salon as R1 (new, or T1 again after R10 if Grow→Pro is possible). Change plan › a higher plan ›
  step 1 paid › open step 2's checkout but don't pay yet.
- **Steps:** **[C]** moves the clock to 24 hours before the next charge. Then approve step 2 with `success@razorpay`.
- **App:** `approvedTooLate` ("Your AutoPay approval came after {time} on {deadline}, too close to the next payment, so
  we cancelled it: it won't take any payment. …").
- **Backend:** on `subscription.authenticated`, `onSubscriptionEvent` returns `CHANGE_TOO_LATE`. The change is
  `DROPPED`, the new subscription is cancelled after the commit, a `PLAN_CHANGE_DROPPED` notice is sent, and the log
  says "plan change was approved within 25 hours of its next charge: cancelled". `plans.dropped.money = KEPT`.
- **Dashboard:** the new subscription is **cancelled** with no charge. The old one is active.
- **Proof:** the log line, both subscriptions' statuses.

### R13. Step 2 approved on another phone
- **Setup:** a UPI salon as R1. The owner is signed in on two browsers, A and B.
- **Steps:** on A, Change plan › higher plan › step 1 paid. On B, open Subscription. On B, finish step 2. On A, open
  Subscription again, then try step 2 again.
- **App:** B shows `paidOtherPhone` ("₹{amount} was paid for {plan} at {time} on another phone. Finish step 2…")
  before step 2. After B approves, A shows `changingTo` and then done. A second step 2 on A, while Razorpay is still
  confirming, gives `changeWaiting` ("…made at {time} on another phone, and Razorpay is still confirming it…").
- **Backend:** one change only (unique index). It is promoted by B's approval through the webhook, even if A never
  sends `/plan/confirm`. A gets 409 `PLAN_CHANGE_WAITING` (`plan`, `startedAt`) or `PAYMENT_STARTING`.
- **Dashboard:** one order, one new subscription, the old one cancelled. No second AutoPay.
- **Proof:** the A and B screenshots, the 409 answer, the single change row.

### R14. The waiting-change rules
- **Setup:** a UPI salon as R1.
- **Steps:** (a) Change plan › Grow, close the checkout without paying, then pick Grow again. (b) Pick Pro instead.
  (c) Pay step 1 for Pro, then try to pick Grow.
- **App:** (a) the same amount and the same order again. (b) the new pick replaces it. (c) refused, with the waiting
  change named.
- **Backend:** (a) the same change is reused (amount fixed, reused for an hour). (b) the old change is `REPLACED`.
  (c) 409 `PLAN_CHANGE_WAITING`.
- **Dashboard:** (a) one order. (b) a second order; the first was never paid.
- **Proof:** the change rows with their statuses.

### R15. A netbanking upgrade is also two steps
- **Setup:** T3 (Start, netbanking).
- **Steps:** as R10, paying step 1 and approving step 2 on the mock bank page with **Success**.
- **App / Backend / Dashboard:** as R10. `plans.autoPayCard = false` before the first tap, so the two-step words show
  from the start (`fallbackNote`).
- **Proof:** as R10.

### R16. A card upgrade in one step
- **Setup:** T2 (Start, card) from R2, with **no** Charge this now since its setup (1.5 limits).
- **Steps:** Change plan › Pro › **Upgrade: pay ₹{amount}** › pay with a test card.
- **App:** `cardUpgrade` before the tap ("…Then your card's AutoPay changes to the new price by itself: nothing new to
  set up."). After: `upDoneCard` ("Done: you're on Pro from today. ₹{amount} paid now; your card's AutoPay now takes
  ₹1999 from {day}."). No step 2.
- **Backend:** the change mode is `CARD`. After the difference: `paid_plan` = PRO, and `PATCH
  /subscriptions/{id}` with `schedule_change_at: cycle_end` to the Pro plan. The same subscription stays the salon's.
- **Dashboard:** one order payment. The same subscription id, with a pending update to the Pro plan from the cycle's
  end. No new subscription.
- **Proof:** the subscription id before and after, the dashboard's scheduled change.

### R17. A UPI downgrade
- **Setup:** T7 (Pro, UPI).
- **Steps:** Change plan › Grow › **Change from {day}** › approve the new AutoPay (`success@razorpay`).
- **App:** `downTitle`, `downKeep` ("Until then you keep everything in Pro. Nothing is refunded."), `downThen`
  ("Nothing is taken today. From {day}: ₹999 a month by AutoPay."). After: `downDone`. Subscription shows
  `summaryDownWaiting` and a "From {day}" row.
- **Backend:** kind `DOWNGRADE`, amount 0, no order. The new subscription on Grow from the next payment date is
  promoted on `subscription.authenticated`, and the old one is cancelled. `plans.plan` = PRO until the date,
  `scheduledPlan` = GROW, `scheduledFrom` = that date.
- **Dashboard:** no payment today. The new Grow subscription with its first charge on that date. The old one
  cancelled.
- **Proof:** the view, both subscriptions.

### R18. A card downgrade in place
- **Setup:** T8 (Pro, card), no Charge this now since its setup.
- **Steps:** Change plan › Start › **Change from {day}**.
- **App:** `cardUpdate`, then `downDoneCard`.
- **Backend:** step `DONE`. The card's subscription is patched to Start from the cycle's end. No new subscription.
- **Dashboard:** the same subscription, with a scheduled change to Start.
- **Proof:** as R16.

### R19. The cutoff: no change within 25 hours of the next charge
- **Setup:** T5 (Grow, card) and T6 (Grow, netbanking). **[C]** moves the clock to 24 hours before the next charge.
- **Steps:** on each salon, open Change plan and try an upgrade and a downgrade.
- **App:** `tooClose` ("Your next ₹999 is taken on {day}, so a plan change can't start now. You can change your plan
  after that payment, from {after}.") before any tap.
- **Backend:** `plans.changeBlocked = PLAN_CHANGE_TOO_CLOSE`, `changesFrom` set; a `POST /plan` sent anyway gives 409
  `PLAN_CHANGE_TOO_CLOSE` with `chargeOn` and `changesFrom`.
- **Dashboard:** nothing created.
- **Proof:** the view and the 409.

### R20. The cutoff hour: two-step upgrades close an hour earlier
- **Setup:** **[C]** moves the clock to 25 h 30 min before the next charge on a UPI salon and on a card salon.
- **Steps:** on each salon, try an upgrade, then a downgrade.
- **App:** UPI: `upgradeTooClose` for the upgrade, but a downgrade can still start. Card: the upgrade can still start.
- **Backend:** UPI: `upgradeBlocked = PLAN_CHANGE_TOO_CLOSE` while `changeBlocked` is null; `upgradesUntil` = the
  cutoff less an hour (already past). Card: `upgradeBlocked` null; `upgradesUntil` = the cutoff itself (30 min ahead).
  `upgradesUntil` is null in the trial and on Pro.
- **Dashboard:** only what the allowed taps create.
- **Proof:** both views.

### R21. A change in the free trial
- **Setup:** a salon still in its trial, with AutoPay set up on the website for Grow (first charge at the trial's end).
- **Steps:** Change plan › Pro.
- **App:** `trialSwitchTitle`/`trialSwitch` ("Your free trial goes on as now until {day}. Nothing is taken today; then
  ₹1999 a month by AutoPay.").
- **Backend:** kind `TRIAL`, amount 0, a new subscription on Pro from the trial's end. `upgradesUntil` null.
- **Dashboard:** no payment. For a future start, Razorpay's authentication is a small token amount that it refunds at
  once (Subscriptions test page).
- **Proof:** the view and the subscription.

### R22. A difference paid after its change was replaced: REFUNDING, then REFUNDED
- **Setup:** a UPI salon as R1. Browser A: Change plan › Grow; Razorpay's checkout for the order is open, not paid.
- **Steps:** on browser B, pick Pro (this replaces the unpaid Grow change). Back on A, pay the open Grow order.
- **App:** `droppedRefunding` ("₹{amount} paid for Grow came after the change had ended, so all of it is being
  refunded. You stay on {current}."), then `droppedRefunded` once Razorpay has refunded it.
- **Backend:** `applyDifference` returns `REFUNDING`. A `subscription_refunds_due` row with reason `LATE_DIFFERENCE`
  and an ERROR log line ("paid … paise it shouldn't have (LATE_DIFFERENCE)"). On `refund.processed`, `refunded_at` is
  set and `plans.dropped.money` goes REFUNDING → REFUNDED. The Grow change is `REPLACED`.
- **Dashboard:** the payment, then a full refund of it. The receipt is the payment id.
- **Proof:** the refund row before and after, the dashboard refund, both screenshots.
- **Variant b:** pay a step-1 order after its change was dropped at the cutoff (as R11's clock): the same result.

### R23. Two charges for one month: the second is refunded at once (SAME_MONTH)
The backend never leaves two AutoPays live, so the second subscription is made by hand in Test Mode.
- **Setup:** T5 (Grow, card), charged today (R5).
- **Steps:** **[P]** creates a second test subscription on the Grow test plan with `notes.shop_id` = T5's shop id,
  starting now, from the Dashboard (Subscriptions › Create) if it has a Notes field. Otherwise from his own Windows cmd
  with his **test** key (Claude gives the exact `curl` line, which he fills in himself). Then pay its link with the
  test card.
- **App:** nothing changes for the owner (still Grow, paid until the same date).
- **Backend:** `subscription.charged` for the second subscription: `otherChargeForMonth` finds T5's charge for the
  same month (within a day), so the charge that is **not** the salon's subscription's is refunded in full
  (`subscription_refunds_due` reason `SAME_MONTH`, ERROR log). The second subscription, which no salon has, is
  cancelled at Razorpay.
- **Dashboard:** the second payment fully refunded, and the second subscription cancelled. T5's own payment is
  untouched.
- **Proof:** the refund row, the dashboard refund, the log line.
- If Razorpay sends the second subscription's `authenticated` before its charge and our cancel stops it from charging,
  write that down. Nothing was charged twice, which is also correct.

### R24. A refund that fails
- Razorpay's test pages give no way to make a refund fail on purpose (none found on 17 Dec 2026). This row is proven
  by the backend's test `PlanChangeIntegrationTest` "aRefundWhoseAnswerWasLostIsFoundByItsReceiptAndAFailedOneGoesAgain
  WithANewKey" (line 633 at 7a3cd1c), green in the release CI.
- **On the test server, after R22:** **[C]** checks that the refund job sent it once (`attempts`, `tried_at`) and that
  nothing is left due. If Razorpay's Test Mode ever shows a failed refund, `refund.failed` must put the row back to due
  with an ERROR ("Razorpay's refund of payment … failed: it is tried again").
- **Proof:** the CI run link and the refund row.

### R25. Rate limits
- **Steps:** (a) on one owner, pick a plan 11 times within an hour (open and close Change plan's checkout). (b) send
  21 answers to `/plan/difference` or `/plan/confirm` within an hour. **[C]** does (b) with the test owner's session,
  replaying a real answer (with his OK).
- **App:** (a) the 11th shows `errTooMany` ("You've picked a plan many times in the last hour…").
- **Backend:** 429 `TOO_MANY_REQUESTS` with `Retry-After` (the seconds left): plan picks at most 10 an hour, answers at
  most 20 an hour, per owner (test Redis).
- **Dashboard:** at most 10 orders from (a).
- **Proof:** the 429 answers with their headers.

### R26. An unpaid salon is hidden after the grace, while payments are set up
- **Setup:** a test salon with no AutoPay. **[C]** moves `trial_ends_at` (and `bookable_until`) so that the grace ended
  yesterday.
- **Steps:** open Subscription in the partner build. Search for the salon in the customer test build.
- **App:** the partner build shows hidden. The customer build: not in search; its page says `notTakingBookings: true`.
  Bookings already made stay and can still be moved.
- **Backend:** state `HIDDEN`, `enforced: true`, plan in effect = Start.
- **Proof:** both screenshots, the view.

### R27–R29. A Google Play purchase on each plan
One test salon each (T10 Start, T11 Grow, T12 Pro) with its trial ended, on the Play internal-test build, signed in as
a licence tester.
- **Steps:** Subscription › Pay › Google's choice screen › **Google Play** › test instrument "always approves".
- **App:** AutoPay "through Google Play" with **Manage in Play Store**.
- **Backend:** `POST /google-play` OK. `play_purchase_token` stored, acknowledged, `play_plan` = the plan, state
  `AUTOPAY`, `googlePlay: true`. A Google Play CHARGE in the ledger at Google's own order total (`orders.get`). Every 5
  minutes a renewal adds a new order, at most 6 (Google's test clock).
- **Dashboard:** Play Console › Order management: a test order for the product.
- **Proof:** the view, the ledger rows after two renewals, the order id.

### R30. A Google Play upgrade (CHARGE_PRORATED_PRICE)
- **Setup:** T11 (Grow on Play).
- **Steps:** Change plan › Pro: Google Play's own sheet opens (`changePlan`, upgrade) › confirm.
- **App:** our screen shows no amount; `playChange` ("Google Play shows the new price, and anything to pay today,
  before you confirm.").
- **Backend:** a new purchase token whose `linkedPurchaseToken` names the old one. The old token is retired, never
  cancelled at Google. `play_plan` = PRO at once. A DIFFERENCE charge at Google's own order total.
- **Dashboard:** Order management: the prorated order.
- **Proof:** both tokens' rows, the ledger.

### R31. A Google Play downgrade (DEFERRED)
- **Setup:** T12 (Pro on Play).
- **Steps:** Change plan › Start › Google Play's sheet › confirm.
- **App:** both plans shown until the renewal (Pro now, Start from {day}).
- **Backend:** two line items read: `play_plan` = PRO, `play_next_plan` = START, `scheduledPlan` = START. After the
  next test renewal (≤ 5 minutes): `play_plan` = START.
- **Dashboard:** the next order at Start's price.
- **Proof:** the view before and after the renewal.

### R32. Google Play cancelled and expired
- **Setup:** T10 (Start on Play).
- **Steps:** Play Store › Payments & subscriptions › Subscriptions › cancel. Wait for it to expire (minutes on the test
  clock).
- **App:** not renewing; after the end, GRACE (pay by {day}).
- **Backend:** `play_auto_renewing` false; then state EXPIRED. Paid until = the purchase's end (not taken back: it
  was paid). State `GRACE` until `bookable_until`.
- **Proof:** the view and the `play_*` columns.

### R33. Google Play refunded and revoked
- **Setup:** T11 after R30.
- **Steps:** **[P]** Play Console › Order management › the order › Refund, with **revoke** ticked.
- **Backend:** a notification (voided, or `SUBSCRIPTION_REVOKED`) makes us ask Google again. The paid time Google Play
  gave is taken back (log: "Google Play took back salon …'s payment"), and a REFUND appears in the ledger. A refund
  **without** revoke leaves the paid time (README "Not covered").
- **Proof:** the log line, the ledger refund, the view.

### R34. Google Play subscriber on the website
- **Setup:** T12 signed in on the partner **web** test build.
- **App:** `playOnWeb` ("Your AutoPay is through Google Play. To change your plan, open the Clozest Partner app…").
- **Backend:** `changeBlocked = PLAN_CHANGE_IN_GOOGLE_PLAY`.

### R35. Razorpay chosen inside the Play app (user choice): the first report
- **Setup:** T13, trial ended, Play internal-test build, licence tester.
- **Steps:** Subscription › Pay › choice screen › **Razorpay** › UPI `success@razorpay`.
- **Backend:** the checkout carried `externalTransactionToken` (kept in `salon_subscriptions.app_billing_token`,
  `app_billing_subscription_id`). On `subscription.charged`: a `play_external_transactions` row
  `s-<subscription>` (token set, `initial_id` null), sent by `PlayReports` within about a minute. It reaches `DONE`.
  `GET …?app=play` gives `plans.originalExternalTransactionId = s-<subscription>`.
- **Dashboard:** Razorpay: the subscription and its payment. Google: no Console screen is relied on; the row's `DONE`
  is the proof.
- **Proof:** the report row(s), the view with `?app=play`.

### R36. A plan change inside the Play app with Razorpay: the change's token
- **Setup:** T13 from R35.
- **Steps:** Change plan › a higher plan. The app calls `changeExternal` with `originalExternalTransactionId`. Google
  doesn't show the choice screen again (Google keeps the first choice) and gives a new token. Then step 1 and step 2
  as R10.
- **Backend:** `POST /plan?app=play` with `externalTransactionToken`, kept in `salon_plan_changes.app_billing_token`.
  The difference is reported as a new purchase: `d-<payment>` with that token. Once the new AutoPay is the salon's, a
  **Charge this now** on it gives `p-<payment>` with `initial_id = d-<payment>`. The view's
  `originalExternalTransactionId` becomes `d-<payment>`.
- **Proof:** the three report rows (`s-`, `d-`, `p-`) with their `initial_id` and status `DONE`.

### R37. A used token is refused
- **Setup:** after R36. **[C]** reads R36's token from the test branch (test data only).
- **Steps:** **[C]** with T13's owner session (with his OK): (a) `POST /plan?app=play` with R36's token on a new change;
  (b) the same token on R36's own change again (a second tap); (c) a token sent without `?app=play`.
- **Backend:** (a) 400 `VALIDATION_FAILED` with `details.externalTransactionToken` "was used already". (b) kept, no
  error. (c) ignored. While Google Play isn't set up, a token is 503 `IN_APP_PAYMENTS_OFF` (not testable here: Play is
  set up).
- **Proof:** the three answers.

### R38. Google refuses a first report
- Not producible on demand. Proof: the backend's tests at 7a3cd1c. If one happens during R35–R37 (`REFUSED`, ERROR),
  the salon's app billing token must be cleared, and no later charge queued against it.

### R39. Loyalty reward priced on a booking (Pro)
- **Setup:** T7 or another salon on Pro. The owner sets loyalty to every 4th visit, 50% (`PUT /salon/loyalty`). The
  test customer from 1.8. **[C]** adds two counted visits for that customer on the two previous India days
  (`loyalty_visits`, `who = 'U' + user id`, with his OK).
- **Steps:** the customer books a priced service today. The barber marks it done. Wait ≤ 1 minute (`LoyaltyJob`). The
  customer books again for tomorrow.
- **App (customer):** the second booking's price is the list price less 50%, to the nearest rupee (half up), never
  below ₹1. If an offer is cheaper, the offer price shows (`loyaltyKept`).
- **Backend:** the reward is `EARNED` after the third counted visit, then `HELD` by the new booking. Its service line
  has `pricedAs: LOYALTY` and `loyaltyPercent: 50`. The reward is `USED` when that visit is done, and put back to
  `EARNED` if it is cancelled (try once).
- **Proof:** the booking answer, the `loyalty_rewards` row through its states.
- **Also at the counter:** a walk-in by number in the partner build (`POST /salon/walk-ins/prices`) prices the same way.

### R40–R42. Spare rows for what the sitting finds
Any new finding gets a row here, with the same fields.

**Rows: 40** (R0–R39; R1–R9 and R27–R29 count one each), plus 3 spare slots (R40–R42). Pass/fail and the proof links
are written against each row during the sitting, in this file, on a new commit.

---

## 3. Premanshu's clicks, in one sitting (about 60–90 minutes)

Before the sitting, Claude has prepared Neon, Railway, Redis, the R2 bucket and the app environments as far as they go
without him (staged, not deployed), and has the list below checked live first.

1. **Say OK in chat** to: the Neon branch from `dev`; the two Railway `payments-test` environments and their variable
   changes; the new `JWT_SECRET` and `GOOGLE_PLAY_NOTIFICATION_SECRET` generated in Railway; the R2 bucket; the clock
   moves and SQL on the test branch (rows R11–R14, R19–R22, R26, R39); Claude's API calls as test owners (R25, R37);
   and the deploys.
2. **Neon:** copy the `payments-test` connection addresses (and passwords if needed) into Railway (1.1).
3. **Cloudflare:** an R2 token for `clozest-payments-test` only; paste its two keys (1.4).
4. **Razorpay (Test Mode on):** generate the test key and paste it; create the three test plans and send Claude their
   ids; add the test webhook (URL, a new secret pasted in both places, the events list, the OTP he types); automatic capture
   (1.5).
5. **Play Console:** confirm the three products, the service account's permissions and the user-choice enrolment;
   add licence testers; upload the test-server bundle to internal testing ("never promote") and open the opt-in link
   on the test phones (1.6).
6. **GitHub (partner):** set `VITE_API_URL` to the test server, run CI on the release branch, download the bundle, and
   set it back (1.6).
7. **Google Cloud:** add the Pub/Sub push subscription to the test server, with its secret (1.6).
8. **Test admin build:** sign in (the code is in the test server's log), add the test numbers, approve new test
   salons, and End trial now on each (1.8).
9. **During the rows:** the payments on Razorpay's checkout and Google's sheet (R1–R39). Create the second subscription
   for R23. Refund with revoke in Play Console (R33). Cancel in the Play Store (R32). Claude does everything else and
   writes the proof.
10. **After:** say OK to tear down (1.9). Delete the Pub/Sub test subscription, revoke the R2 token, and put a normal
    build back on internal testing.

## Sources (the providers' own pages, read 17 Dec 2026)
- Razorpay: payments/payments/test-upi-details; payments/subscriptions/test (and its `.md`, fetched 26 Oct 2026 copy);
  payments/recurring-payments/upi/test-mode; payments/payment-gateway/web-integration/custom/test-integration;
  payments/dashboard/test-live-modes; webhooks/setup-edit-payments.
- Google: developer.android.com/google/play/billing/test, /test/setup, /test/subscriptions,
  /alternative/alternative-billing-with-user-choice-in-app, /alternative/backend; Play Console help 6062777.
- Railway: docs.railway.com/reference/environments. Neon: neon.com/docs/introduction/branching.
