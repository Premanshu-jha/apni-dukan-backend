# Grow and Pro features: the API contract

Backend contract for the partner app, the customer app and the admin website. Design: partner `design/plan-features`
`7479d12`, `design/features/spec.md` (unchanged since `b89c8e0`). Backend branch: `feat/grow-pro`, stacked on
`feat/remove-switches` `8507a98`. Arjun (backend lead), 17 Dec 2026.

Status per section: **built** (code on `feat/grow-pro`; tests still to come) or **contract** (fixed here, built by
stream B or C: see `split.md`). Names and codes below are final unless marked *open*.

## 0. Rules for every endpoint

- Paths under `https://api.clozest.in`, signed in (`Authorization: Bearer ...`), JSON in and out. Times are ISO-8601
  instants in UTC (`"2026-12-17T04:30:00Z"`); days are `"YYYY-MM-DD"` (India time); clock times `"HH:MM"` (24 h, India
  time). Money in paise unless the name ends in `Rupees`.
- The backend refuses unknown JSON fields (400 `UNKNOWN_FIELD`): send only the fields listed.
- Errors: `{"code": "...", "message": "...", "details": {...}}`. The app shows its own words by `code`; `message` is
  English for logs. 429 and 503 carry `Retry-After` (seconds).
- Phone numbers go in request bodies, never in a URL.
- **Plans.** The salon's plan in effect is `plans.plan` in `GET /api/v1/shops/me/subscription` (the 30-day free trial is Pro, with Grow's
  150 WhatsApp messages a month: Premanshu, 18 Dec 2026).
  A write that needs a higher plan answers **409 `PLAN_FEATURE`** (`details: {}`); reads leave the higher plan's
  fields null or say `"available": false`, as listed. The app hides what the plan doesn't have (spec §2): no pop-ups.
- **Roles.** Owner; helper; barber (own sign-in). As today: `403 OWNER_ONLY`, `403 NOT_ALLOWED`,
  `403 WALK_INS_NOT_ALLOWED`.

## 1. Walk-in WhatsApp tick, number state, birthdays (Grow) — built (stream A)

### 1.1 `POST /api/v1/salon/walk-ins` (changed: new optional fields)

Who: anyone who may add walk-ins (as today). New optional fields (the rest as today):

| Field | Type | Meaning |
|---|---|---|
| `whatsappOk` | boolean, optional | `true`: the customer said yes now (needs `phone`). `false`: they said no (the salon's yes for this number ends). **Left out**: the number keeps what it had at this salon (its latest row is copied: a yes under the first words stays a reminders-only yes). Send `true` when the tick is ticked (W01, W13), `false` only when the person unticks a yes they had (the salon's yes ends); leave it out on W01 left unticked, on W13 left unticked (the old reminders-only yes stays, as the design says), on W12/W14 and on Start. |
| `waWords` | string, optional | With `whatsappOk: true`: required, `"2026-12-17"` (the current words). Left out, `"V1"` or another value with `whatsappOk: true`: 400 `VALIDATION_FAILED` (`waWords`), nothing added (P5: a new yes is only given under the current words). Yeses kept earlier under `V1` keep working (reminders only), also carried by a later walk-in that leaves `whatsappOk` out. Sent without `whatsappOk: true` (left out or false): checked to be a known version (else the same 400), then ignored: nothing is stored from it. |
| `birthdayMonth`, `birthdayDay` | int, optional, both or neither | 1–12 and 1–31 (29 Feb allowed). Only with `phone` and a yes under `"2026-12-17"` (ticked now, or the number's yes: W14). Else 400 `VALIDATION_FAILED` (`birthdayMonth` / `birthdayDay`). |

The messages' language is the saved app language of whoever ticked, stored with the yes. A kept time (`startAt` later
today) with a number that has a yes, on Grow/Pro, kept more than 75 minutes ahead: a WhatsApp reminder is queued for
1 hour before (T1); see 1.6.

### 1.2 `POST /api/v1/salon/walk-ins/number` (new)

Who: anyone who may add walk-ins. Body `{"phone": "98480 12345"}` (as typed; 400 `INVALID_PHONE`). Answer:

```json
{
  "whatsApp": "YES",
  "since": "2026-11-02T06:30:00Z",
  "birthday": {"month": 2, "day": 29},
  "available": true,
  "capUsedUp": false
}
```
- `whatsApp`: `YES` (yes under the current words at this salon: W12, or W14 when `birthday` is null),
  `YES_OLD_WORDS` (W13: show the line and the normal tick), `STOPPED` (W05: no tick; only at a salon where the
  number has a completed walk-in, elsewhere a STOP is `NO` with `since` null, also after a walk-in with the number was
  added and cancelled), `NO` (W01; a yes at another salon is `NO` here).
- `since`: when the yes (or the STOP) was given; null for `NO`.
- At most 120 **distinct** numbers an hour per person, this call, `POST /salon/loyalty/number` and `POST
  /salon/walk-ins/prices` together (one count; looking at a number already counted this hour, on any of them, is free,
  so the prices' minute refresh costs nothing): 429 `TOO_MANY_REQUESTS` with `Retry-After` for the 121st number; while that count can't be checked (Redis down), 503 `SERVICE_BUSY` with
  `Retry-After` (the screen waits and tries again), never let through.
- Messages (T1–T3) go only to a number with a completed walk-in at this salon: a first-time walk-in kept for later
  gets no reminder (`whatsAppReminderAt` null), and a wish's `{name}` is the latest name of a completed visit, letters
  and spaces only (no digits or signs), at most 30 characters.
- `available`: the plan has WhatsApp (Grow, Pro) and WhatsApp is set up (Deepak 3: the provider and the reminder's
  templates). False on Start, or before it is set up: show no tick and none of its WhatsApp lines.
- `capUsedUp`: this month's messages are used up (W04); null on Start.

### 1.3 `GET /api/v1/salon/customers/{id}/whatsapp` (new)

Who: owner and helpers; `{id}` as in the Customers list; 404 `CUSTOMER_NOT_FOUND`. Answer:

```json
{
  "whatsApp": "YES",
  "since": "2026-11-02T06:30:00Z",
  "birthday": {"month": 7, "day": 14},
  "online": false,
  "wishedOn": "2026-07-14T04:30:00Z",
  "canAddBirthday": false
}
```
- `whatsApp`, `since`: as 1.2 for a walk-in with a number; null for an online customer or a walk-in without one.
- `birthday`: the walk-in's at this salon, or an online customer's own (`online: true`, read-only, C07; shown only on
  Grow/Pro, only if they completed a visit here in the last 12 months, and to the owner only: helpers get null, as
  for the online customer's number). Null when none.
- `wishedOn`: this salon's last wish; null if never (show "Wished on" only when set).
- `canAddBirthday`: a walk-in with `YES` and no birthday, on Grow/Pro, while WhatsApp is set up (the wish goes on
  WhatsApp).

### 1.4 `PUT /api/v1/salon/customers/{id}/birthday`, `DELETE` the same (new)

Owner and helpers. PUT body `{"month": 7, "day": 14}`; answer: 1.3's rows. 400 `VALIDATION_FAILED` (a day the month
doesn't have), 409 `BIRTHDAY_NEEDS_YES` (not a walk-in number with `YES`), 409 `PLAN_FEATURE` (Start), 404
`CUSTOMER_NOT_FOUND`. DELETE removes it at once (any plan) and answers the rows.

### 1.5 `GET /api/v1/salon/whatsapp/month` (new)

Anyone in the salon. `{"used": 37, "cap": 150, "month": "2026-12-01", "live": true}`. `cap`: Grow and the trial 150, a paid Pro month
300, Start 0. `live: false` (Deepak 3): WhatsApp isn't set up yet: say messages aren't on yet, never that they go.
Restarts at 00:00 India time on the 1st. Messages not sent (STOP, cap, not set up) don't count. Every plan's cap is
also in the Subscription view, `plans.whatsAppCaps`: `{"START": 0, "GROW": 150, "PRO": 300}` (each paid plan's), with
`plans.trialWhatsAppCap` (150: the trial is Pro but keeps Grow's cap) and `plans.whatsAppCap` (this salon's now: 150 in
the trial, else its plan's), so the app keeps no constant of its own and never shows 300 in the trial.

### 1.6 Every salon appointment: `whatsAppReminderAt` (new field)

Every salon appointment view has it: the day screen (`GET /salon/day`, its columns and its `since` deltas), upcoming
(and its deltas), history, and the walk-in answers (`POST /salon/walk-ins` and the changes to it).
`"whatsAppReminderAt": "<instant>"` for a walk-in kept for later whose WhatsApp reminder will go then (W07's line);
`null` whenever none will: never queued (kept within 75 minutes, Start, no yes, the number sent STOP, this month's
messages used up, WhatsApp not set up: Deepak 3), and once it went, was cancelled, or stopped being able to go (STOP, the month used up, the yes
ended). When it stops being able to go, the walk-in's row is written again, so the day screen's ETag and deltas bring
the change.

### 1.7 Customer app: own birthday (new)

`GET /api/v1/me/birthday` → `{"month": 7, "day": 14}` or `null`. `PUT /api/v1/me/birthday` body `{"month": 7,
"day": 14}` → the same. `DELETE /api/v1/me/birthday` → 204. 400 `VALIDATION_FAILED` for a day the month doesn't have.
Deleted with the account. Wishes arrive as type `BOOKING_BIRTHDAY` (title "Happy birthday!", body "Wishes from
{salon}, on Clozest.", opens `/salons/{shopId}`) at 10:00 India time, from each Grow/Pro salon with a completed visit of
theirs in the last 12 months.

### 1.8 Behaviour, no endpoint

- One number, +91 63016 47629. STOP (any case) stops WhatsApp to that number from every salon and deletes its walk-in
  birthdays; START brings back every salon's earlier yes and gets one reply (T4). Never SMS instead.
- Not set up yet (360dialog comes at the end of development): nothing is sent, nothing fails, every screen works.
- Old words (`V1`) cover the kept-time and come-back reminders, never birthday wishes.
- Review panel (Arjun's department, `fix/panel-kiran`):
  - N4: a send that got no clear answer (no answer in time, or taken without an id; or a claim that ran out after the
    provider was asked) is `UNKNOWN`: never sent again, and it stays in the month's count. A clear refusal (busy, an
    error code) is tried again as before and isn't counted.
  - S1: messages are claimed one at a time, just before each is sent (a round at most 4 minutes), so a slow provider
    never lets another server take a message being sent; a claim from a stopped server that never asked the provider
    goes once after 10 minutes.
  - F3: from one salon to one number, T1 to T3 together: at most 1 an India day and 4 an India month; more are
    skipped (`LIMIT`), not counted. The STOP check comes first, always.
  - N5: at most one T4 (the START answer) per number per India day; A6: in the language of the number's latest yes
    (any salon), English without one.
  - A3: their own STOP gets one plain reply (Pooja's T5): "Done. You won't get WhatsApp messages from Clozest any
    more. To get them again, send START to this number." Once per STOP, at most one an India day, never counted
    against any salon's month, not sent if they wrote START since. STOP and START are handled before the hourly
    limit on messages from one number.
  - P10: support's "Don't WhatsApp" on a ticket does what STOP does for the salons (waiting messages cancelled,
    birthdays deleted, reminder lines dropped), without the STOP reply.
  - A1: the first message to a number (its template's `_FIRST` form) gets two more values, after its own:
    `clozest.in/?from=<salon code>` and `clozest.in/privacy?lang=<lang>#walk-in`. The salon code is
    `shops.shop_code` (the `shopCode` the APIs give, 1001 and up; there is no `shops.code` column), the code the
    customer site reads from `?from=`; `<lang>` the yes's language (`en`, `hi`, `te`, ...). The `_FIRST` templates
    need these two extra variables when they are registered. A salon's message whose salon row is gone is skipped
    (`NO_SALON`), never sent: a first message never carries `?from=0`.

## 2. Own-gap come-back reminders (Grow) — built (stream A)

No API change. On Grow/Pro a customer with 3+ visit days at the salon is reminded after their own usual gap (median
of the last up to 5 gaps, 7–180 days) instead of the services' days; a service with 0 days sends none to anyone.
Online customers in the app (`BOOKING_COME_BACK`, as today), walk-ins with a yes on WhatsApp (T2). The Dashboard's "Due this week" and the Customers "Due" filter use the same rule on Grow/Pro (stream C); Due's
`auto` ("Clozest reminds N of them") counts online customers whose reminder is still to go and walk-ins whose number's
latest row at the salon has a WhatsApp yes, not STOPPED, with that visit's reminder still to go.

## 3. Barbers' week and leave requests (Grow) — contract (stream B)

Errors have the usual body `{"code": "…", "message": "…", "details": {…}}`. `PLAN_FEATURE` is 409
`{"code": "PLAN_FEATURE", "message": "This is part of Clozest Grow and Pro."}` with no details, here and in §1 (Pro
features, §4–§6: "This is part of Clozest Pro."). Apps go by the code, never the message.

### 3.1 `GET /api/v1/salon/week?monday=YYYY-MM-DD`

Owner and helpers (barbers: 403 `NOT_ALLOWED`). Grow/Pro (else 409 `PLAN_FEATURE`). `monday` optional (this week,
from Monday 00:00 India time); a Monday from 12 weeks back to 90 days ahead, else 400 `VALIDATION_FAILED` (`monday`).

```json
{
  "monday": "2026-12-14",
  "sunday": "2026-12-20",
  "earliestMonday": "2026-09-21",
  "latestMonday": "2027-03-15",
  "past": false,
  "days": [
    {
      "day": "2026-12-14",
      "closed": false,
      "closedReason": null,
      "barbers": [
        {"staffId": "6f…", "name": "Raju", "hours": [{"from": "10:00", "to": "14:00"}, {"from": "15:00", "to": "20:00"}],
         "off": false, "leave": false, "breaks": 1}
      ]
    }
  ],
  "busy": {"day": "SATURDAY", "from": "17:00", "to": "19:00", "working": 1, "total": 3},
  "requests": []
}
```
- `closedReason`: `WEEKLY_OFF` or `HOLIDAY` when `closed`.
- `hours`: `[]` when off; `null` in a past week.
- A past week (`past: true`): weekly hours keep no history, so only what was recorded shows: `leave` and `breaks`
  (dated blocks) and holidays. `hours` and `off` are `null` (not known: never worked out from today's weekly hours),
  and the weekly closed day isn't put on it (decided 17 Dec 2026). The days of this week before today use today's
  weekly hours.
- `busy`: the Dashboard's busiest 2-hour window (counted exactly as the Dashboard's busy hours, from the weeks before
  this one, once those are ready), on its weekday in the week shown: `working` = listed barbers whose hours cover all
  of it with no leave in it, `total` = barbers listed. Null unless fewer than all of them work then, the salon is open
  that day and the week isn't past.
- `requests`: the waiting leave requests (3.2's shape), oldest first; sent to helpers too (read-only: only the owner
  approves or declines, so the app may show the card to the owner only).
- A leave day: `leave: true`, and `hours` is still sent (his weekly hours that day; the app shows Leave first).
- Barbers who switched off "Working here" aren't listed; no barbers: every `barbers` is `[]`.

### 3.2 Leave requests

`POST /api/v1/salon/leave-requests` — the barber himself. Body `{"from": "2026-12-24", "to": "2026-12-26"}`. Errors:
400 `VALIDATION_FAILED` (`to` before `from`, `from` in the past, `to` more than 90 days ahead), 409 `LEAVE_TOO_LONG`
(more than 30 days, as today's leave), 409 `LEAVE_REQUEST_WAITING` (one at a time; `details: {"id": "…"}`), 409
`PLAN_FEATURE`; 403 `NOT_ALLOWED` for the owner, helpers, and a barber without his own sign-in (the same for
`GET …/mine`). A `reason` (or any
unknown field): 400. `LEAVE_TOO_LONG` has `details: {"days": 30}`. Answer 201:

```json
{"id": "…", "staffId": "…", "name": "Raju", "from": "2026-12-24", "to": "2026-12-26", "days": 3,
 "status": "WAITING", "askedAt": "2026-12-17T05:00:00Z", "decidedAt": null}
```
`status`: `WAITING`, `APPROVED`, `DECLINED`, `TAKEN_BACK`, `LAPSED` (its last day ended while waiting), `CLOSED` (the
salon dropped to Start while it waited).

- `GET /api/v1/salon/leave-requests/mine` — the barber's own latest request (any plan), or the JSON `null` (200) before
  his first; never one of whoever had his profile before (theirs is `CLOSED` when the profile becomes somebody else's). One still waiting after its last day already says `LAPSED`.
- `DELETE /api/v1/salon/leave-requests/{id}` — the barber takes it back while waiting: 204; else 409 `WRONG_STATUS`
  (`details: {"status": "APPROVED"}`); another barber's: 404 `NOT_FOUND`.
- `POST /api/v1/salon/leave-requests/{id}/approve` — whoever may add leave today (the owner): the same leave block as
  today, whole days (`from` 00:00 to the day after `to` 00:00, India time). 409 `BLOCK_CONFLICTS` with
  `details.appointments` exactly as today's leave (R03); 409 `WRONG_STATUS` (`details.status`, e.g. `TAKEN_BACK`:
  R06); 403 `OWNER_ONLY`; 404 `NOT_FOUND` (another salon's); 404 `STAFF_NOT_FOUND` (the barber isn't active any
  more). Answer: the request.
- `POST /api/v1/salon/leave-requests/{id}/decline` — the same people, the same errors (no `BLOCK_CONFLICTS`). Answer:
  the request.
- Lapsing: a request still waiting when its last day has ended (India time) is `LAPSED` at once: approve, decline and
  take back answer 409 `WRONG_STATUS` with `details.status: "LAPSED"`, the week leaves it out, and `mine` says
  `LAPSED`; the job (every 5 minutes) records it and tells the barber.

Messages (inbox and push, no SMS), with the link each opens: `SALON_LEAVE_REQUESTED` (owner) opens `/salon/week`;
`SALON_LEAVE_APPROVED`, `SALON_LEAVE_DECLINED`, `SALON_LEAVE_LAPSED` ("Your leave request wasn't answered in time. Ask
the owner.": never "got a no", decided 17 Dec 2026) and `SALON_LEAVE_CLOSED` (barber) open `/salon/leave`. The partner app shows only `SALON_`, `SHOP_`, `PARTNERHELP_` types, so its keys become
`notifications.typeSALON_LEAVE_…`.

## 4. Loyalty (Pro) — built (stream C, `feat/grow-pro-c`)

**Since V325 the owner can switch it off and on, and every reward that has a last day says it:** README, "Loyalty off and
on" (`PUT /salon/loyalty/switch`, `lastDay`, `loyaltyEnded`, `rewardLastDay`). "30 days after Pro" below is 30 whole days after
loyalty ended, whichever way.

Rule (Premanshu): every 6th visit 50% off by default; the owner changes the two numbers (4–10 visits, 10–100%). A
visit counts once it is done (completed, with a priced service), one a day per customer (the India date of its start),
online customers by their account, walk-ins only by their number, only while the salon is on Pro, from the day it is
on Pro (`proFrom`). After `every − 1` counted visits the reward is earned; the next visit is the reward visit. Visits
count for 12 months after the customer's last one. Leaving Pro: nothing new counts; an earned reward is still given for
30 days. The backend works every price out; the app never computes money. The free trial is Pro (18 Dec 2026):
loyalty counts from its first day; when the trial ends (or a downgrade or lapse takes effect) the salon leaves Pro:
rewards already earned stay usable for 30 days from then (the free times keep their struck `rewardTotalPaise`, a
booking or walk-in still takes the lower of offer and reward), then they're no longer given; nothing new is earned
and visits stop counting.

### 4.1 `GET /api/v1/salon/loyalty`, `PUT /api/v1/salon/loyalty`

GET: owner and helpers (barbers 403 `NOT_ALLOWED`); PUT: owner (helpers 403 `OWNER_ONLY`), Pro only (409
`PLAN_FEATURE`), not while switched off (409 `LOYALTY_OFF`). Not on Pro: GET answers `"available": false` and every other field null.

```json
{
  "available": true,
  "every": 6,
  "percent": 50,
  "proFrom": "2026-12-01T00:00:00Z",
  "rewards": [{"name": "Venu", "percent": 50, "offPaise": 7500, "day": "2026-12-15", "barber": "Raju",
               "customerId": "5b1e…"}],
  "rewardsNext": null
}
```
PUT body `{"every": 8, "percent": 50}` (both required): 400 `VALIDATION_FAILED` with `details.every` (4–10) and/or
`details.percent` (10–100); answers as GET. A change counts for new visits: visits already counted stay, an earned
reward keeps its percent; a customer who already has `every − 1` under the new rule gets the reward at once — made in
the same save (N2), so the customer app's free times show it at once and the booking charges it.
`rewards` (rewards given): 30 a page, newest first; `rewardsNext` `{"afterAt": "…", "afterId": "…"}` or null; more with
`GET /api/v1/salon/loyalty/rewards?afterAt=…&afterId=…` → `{"rewards": […], "rewardsNext": …}` (not on Pro: `[]`).
`offPaise`: what the reward took off the list prices; `day`: the visit's India date; `name`: an online customer's name,
a walk-in's typed name (null if none); `customerId` (optional, Kavya): opens that customer as on Customers
(`GET /salon/customers/{customerId}…`; it is the visit the reward was used on, which the customer page takes like any of
their visits' ids), null once the walk-in's number was deleted or the salon retired.

### 4.2 `POST /api/v1/salon/loyalty/number`

Anyone who may add walk-ins. Body `{"phone": "…"}` (400 `INVALID_PHONE`; 429 `TOO_MANY_REQUESTS` and 503
`SERVICE_BUSY` on the one count it shares with §1.2). Answer
`{"available": true, "count": 4, "every": 6, "percent": 50, "reward": null, "countedSince": "2026-12-01"}`.

- `countedSince` (optional, Kavya): the India day (`YYYY-MM-DD`) this number's count started at the salon, the later
  of the salon's Pro start and its last reward (of any status), as on the customer side's free times; null whenever
  `count` is null.

- `count`: the visits **already counted** for this number since its last reward, **not this visit** (done visits only,
  one a day). So this visit is number `count + 1` of `every`: the counter shows "this is visit {count+1} of {every}".
  It is never more than `every − 2` while `reward` is null.
- `reward`: `{"percent": 50}` when a reward is earned and waiting: this visit is the reward visit ("Loyalty reward:
  {percent}% off this visit"); `count` is then 0 (the visits that earned it are behind the reward). Null otherwise
  (also while a reward is held by another visit of this number not done yet).
- Not on Pro and more than 30 days after Pro: `"available": false`, the rest null. Within those 30 days:
  `"available": false`, `count`/`every`/`percent` null, `reward` still shown (and used).

### 4.3 Pricing (the backend works it out)

The reward's price of a service: its list price less the reward's percent, to the nearest rupee (half a rupee up),
never below ₹1 — as `SalonOffer.priceOf` — except 100% = ₹0 (and a ₹0 service stays ₹0). Not with an offer on the same
service: **each service takes the lower of the offer price and the reward price** (equal: the offer). The reward is
used on a visit when it makes at least one chosen service cheaper; when it makes none cheaper it stays for the next
visit.

- **Walk-in form**: `POST /api/v1/salon/walk-ins/prices` (anyone who may add walk-ins), body `{"phone": "…", "at":
  "<instant>"}` (`at` optional, as GET's `?at=`; the number in the body, never the URL; 400 `INVALID_PHONE`). Answer
  `{"prices": [{"serviceId", "pricePaise", "priceIsFrom", "listPricePaise", "offerUntil", "pricedAs"}], "reward":
  {"percent": 50} | null}`: every active service priced for this number, `pricedAs` `OFFER`, `LOYALTY` or `LIST`. The
  sum of the chosen services is exactly the total `POST /salon/walk-ins` checks (`expectedPricePaise`). The screen
  reads it when a number is typed (and again with the minute's refresh); without a number, `GET /walk-ins/prices`
  as today (its items now also carry `pricedAs`). With a number it counts on the person's one count of 120 distinct
  numbers an hour (with §1.2 and §4.2: Nikhil's R2): a number already counted is free (its minute refresh too); 429
  `TOO_MANY_REQUESTS` with `Retry-After` for the 121st number, 503 `SERVICE_BUSY` while the count can't be checked;
  the GET without a number doesn't count. On a 429 the screen keeps its last prices.
- **The walk-in** (`POST /salon/walk-ins`) and **the customer app's booking** (`POST /bookings`) price the same way;
  each service line has `"pricedAs"` (`OFFER` / `LOYALTY` / `LIST`) and, on its `LOYALTY` lines, `"loyaltyPercent"`
  (on every read of the visit: the day, upcoming, history, my bookings), and the answer of the walk-in or booking
  just made has `"loyaltyKept": true` when there was an earned reward that made no service cheaper (W10). A booking's
  `totalListPricePaise` is set when an offer or the reward lowered a line. A different `expectedPricePaise`: 409
  `PRICE_CHANGED`, `details.pricePaise` the total now.
- A reward priced into a visit is held by it (two walk-ins at once never share one): used when the visit is done,
  given back when it is cancelled or a no-show — in the same transaction as the cancel or no-show, by every path
  (customer, salon, support, the automatic no-show), so a booking made again at once uses it (N1). A booking moved to
  another time is priced again (the reward stays where it is still lower, else it is given back).
- **A booking holding a reward** (every read of it: the answer, `GET /bookings/{id}`, my bookings) has
  `"rewardEnds"` (optional, Kavya): when that reward stops being valid, 30 days after the salon left Pro (or already
  past, the salon having come back after those 30 days), so the cancel sheet can warn "your reward doesn't come back";
  `null` when no end is set (the salon on Pro) or the booking holds no reward.
- **The salon's page** (`GET /api/v1/salons/{id}`, signed in) has `"myReward": {"percent": 50}` (optional, Kavya): the
  customer's earned reward there, as the free times' `reward` (the same one read, the same rule), before any service
  is picked; `null` without one. Only on this page, never in lists.
- `POST /bookings` takes an optional `expectedPricePaise` (the total the app showed: `rewardTotalPaise` when set, else
  `pricePaise`); a different total is 409 `PRICE_CHANGED` with `details.pricePaise` (N3). Leaving it out books at the
  price of now, as before.
- **The customer app's free times** (`GET /api/v1/salons/{id}/availability`, signed in): `"reward": {"percent": 50}`
  when the customer has a reward earned at this salon (on Pro, or within the 30 days after), else `null`; each start
  gets `"rewardTotalPaise"`: what the booking will cost there with the reward (priced exactly as the booking: each
  service the lower of offer and reward), `null` when there's no reward or it lowers nothing at that start (the reward
  is then kept). Show `pricePaise` struck and `rewardTotalPaise` beside it. Nothing is held by looking. While moving a
  booking (`moving=`) they show the reward that booking holds, priced at each start as the move charges it (N2c).
  Shown is charged (N2): both read the same earned reward. A salon back on Pro within the 30 days after it left shows
  and charges a reward earned before; after them, every earned reward has expired and never comes back (not even
  when a booking priced with it is cancelled). A visit completed in the last minute or two is counted by LoyaltyJob for both at
  once (it reads completions about a minute late, `LAG`): neither the free times nor the booking use it before then.
- **The salon's loyalty rule in the customer app** (Pooja's H2; optional, older apps ignore it): the same free times
  carry `"loyalty": {"every": 6, "percent": 50, "count": 4, "countedSince": "2026-12-01"}` while the salon's loyalty
  counts (on Pro), else `null`; `countedSince` (optional, Kavya): the India day this customer's count started there,
  the later of the salon's start on Pro and their last reward; null when visits from before that start count on
  (also in the 30 days after Pro, when nothing new counts, while moving a booking, and at a Pro salon where loyalty
  hasn't run yet: its first booking or walk-in priced starts it). Read in the same one read as `reward`. `every` and `percent` are the
  salon's rule (`PUT /salon/loyalty`), for "Every {every}th visit: {percent}% off"; `count` is this customer's visits
  already counted there since their last reward, not the next one (done visits only, as `count` on
  `POST /salon/loyalty/number`). `reward` is unchanged. Read only.

### 4.4 `GET /api/v1/salon/customers/{id}/loyalty` (the customer's page, C08/C09)

Owner and helpers (barbers 403 `NOT_ALLOWED`), `{id}` as in the Customers list (404 `CUSTOMER_NOT_FOUND`), Pro only
(409 `PLAN_FEATURE`, also within the 30 days after Pro). Online and walk-in customers:

```json
{"countsForLoyalty": true, "count": 4, "every": 6, "percent": 50, "reward": null, "given": 2,
 "countedSince": "2026-12-01"}
```
`countedSince` (optional, Kavya): as §4.2.
`count` and `reward` as §4.2 ("{count} of {every} visits", "Next visit is {percent}% off"); `given`: rewards given to
them at this salon ("{given} rewards given"). A regular's visits before their latest reward are deleted after a week
(nothing reads them); `count` and `given` are unchanged by that. A walk-in known only by name: `{"countsForLoyalty": false}` and the rest
null ("Walk-ins count for loyalty only with their number").

## 5. Pro insights — built (stream C)

- **Did my offer work?** `GET /api/v1/salon/offers/{id}/result` (not used by the apps: they ask the batch below for
  the offers on screen; kept for one offer at a time; owner and helpers; Pro, else 409 `PLAN_FEATURE`;
  ended offers only — ended early, or its last day over — else 409 `WRONG_STATUS`; 404 `OFFER_NOT_FOUND`):
  `{"visits": 23, "usual": 14}`. `visits`: completed visits (by their start) in the hours the offer actually ran (each
  day from its first to its last or the day it was ended, within its hours, from when it was published, until it was
  ended). `usual`: the same windows moved back by the number of days it ran. `usual` null when the salon wasn't
  approved for the whole comparison period (O02).
- **Batch, for the offers list** (no call per offer): `GET /api/v1/salon/offers/results?ids=<id>,<id>,…` (1–30 ids,
  else 400 `VALIDATION_FAILED` `details.ids`; same access and plan rule) → `{"results": [{"offerId", "visits",
  "usual"}]}` in the order asked; offers still running or not this salon's are left out. The app sends the ids of the
  ended offers on the page it shows. Three reads however many ids (the offers, the first approval, all their windows'
  visits grouped), D3.
- **Monday summary.** `GET` and `PUT /api/v1/salon/summaries` gain `"weekly": true|false` (a Pro salon's owner; null
  for helpers, barbers and below Pro). PUT with `weekly` by a helper or barber: 403 `OWNER_ONLY`; by the owner of a
  salon not on Pro: 409 `PLAN_FEATURE` (the morning and evening choices stay anyone's). `SALON_WEEK_SUMMARY` goes
  Mondays from 8:00 India time to Pro owners who left it on, opening `/salon/dashboard`, title "Last week", with the
  values `visits`, `before`, `income` (rupees), `newCustomers` for `notifications.weekSummaryBody`. Not sent when the
  salon had no visits last week (Monday 00:00 to Sunday 23:59 India time).

## 6. Priority support (Pro) — built (stream C)

- Tickets from someone (owner, helper, barber) of a Pro salon get `"pro": true` when made (kept if the salon drops
  later); admin list items (and a ticket's own page) have `pro`, `callbackAt`, `callbackDoneAt` and `callbackDueAt`
  (when the call-back is due: the stored due time, the next 10 AM after asking; an older call-back without one: its
  `callbackAt`, so due at once; null for other tickets); `GET /api/v1/admin/tickets?pro=true`.
  `GET /api/v1/admin/tickets/counts` adds `callbacksWaiting` (call-backs not marked called, on tickets not resolved)
  and `callbacksOverdue` (those due by now, by `callbackDueAt`), for the same people as its other counts (a support
  person's own tickets, a super admin's everyone's). Use these, not the admin's own copy of the 10 AM rule. Due soon
  and Overdue (views and counts) take an older call-back without a stored due time as due at once too.
- "We reply to Pro salons first": `GET /api/v1/admin/tickets` (every view but `TO_TELL`) lists Pro tickets first on
  every page, then newest activity. The next page: `before`, `beforeId` and `beforePro` — the last item's
  `lastMessageAt`, `id` and `pro` (`beforePro` may be left out: read from that ticket). Read in index order, one
  branch per status and Pro group (V182, V183; F3).
- **Call-backs waiting** (the admin view): `GET /api/v1/admin/tickets/callbacks` → `[{"ticketId", "number"
  ("CLZ-1042"), "status", "askedAt", "dueAt", "overdue", "shopId", "salonName", "phone" ("98480 12345", the owner's
  sign-in number), "requester", "assigneeId", "assigneeName", "attempts", "lastAttemptAt"}]`: asked and not called yet, oldest due first, 200 a
  page. The next page (L7): `?afterDue=<the last row's dueAt>&afterId=<its ticketId>` (both or neither, else 400
  `VALIDATION_FAILED` `details.afterId`); a page of fewer than 200 is the last. Support people see the ones they hold,
  super admins all; 404 for anyone else. `shopId`/`salonName` null when
  they no longer own a salon; `phone` null for a deleted account. Mark one called with `POST …/{id}/called`.
  `attempts` / `lastAttemptAt`: the tries nobody answered (0 / null), each recorded with **No answer** (Deepak's 6):
  `POST /api/v1/admin/tickets/{id}/no-answer`, no body → the ticket (as `…/called`); the call-back stays waiting (a
  `CALLBACK_NO_ANSWER` event on its timeline); a second within 60 seconds on the same ticket is the same try (a double
  tap) and is ignored, the ticket answered unchanged; 409 `WRONG_STATUS` when it isn't one waiting; 404 for a ticket
  the person can't open. Asking again starts the count from 0.
- **The salon's plan and payments, for support** (Deepak's 1): `GET /api/v1/admin/tickets/{id}/shop-plan` → 200
  `{"shopName", "role" (the ticket person's: OWNER / HELPER / BARBER), "plan" ("START" | "GROW" | "PRO", in effect
  now), "pricePerMonth" (that plan's, rupees; in the free trial the price its AutoPay will charge when "autoPay" is
  "ON", else 0: the free trial), "state" ("NONE" | "TRIAL" | "PAID" | "AUTOPAY" | "GRACE" | "HIDDEN",
  as the owner's screen), "trialEndsAt", "paidUntil", "autoPay" ("ON" | "STOP_PENDING" | "OFF"), "paysWith"
  ("RAZORPAY" | "GOOGLE_PLAY" | null), "autoPayMethod" ("CARD" | "UPI" | "NETBANKING" | "GOOGLE_PLAY" | null),
  "planChangeWaiting": {"to" ("START" | "GROW" | "PRO"), "from" (when it starts, or null)} | null, "lastPayment":
  {"paidAt", "status" ("PAID" | "REFUNDING" | "REFUNDED"), "test"} | null, "autoPayFailed" (boolean), "failedWith" ("GOOGLE_PLAY" | "RAZORPAY_UPI" | "RAZORPAY_CARD" |
  "RAZORPAY_NETBANKING" | null: only with autoPayFailed, section 11)}`.
  `autoPayFailed` is the owner's screen's own `autoPayFailed`: the salon's AutoPay couldn't take a payment (Razorpay
  retrying a failed charge or given up, a charge more than a day overdue, or Google Play retrying a failed renewal in
  its grace period or account hold). Such an AutoPay isn't running, so `autoPay` is then `OFF` (or `STOP_PENDING`):
  with `autoPayFailed` true, say "AutoPay payment failed", not "AutoPay off". `autoPay` is `ON` whenever the method in
  use still renews (B3), `STOP_PENDING` only when none does and a stop waits for Razorpay or Google, and `paysWith`
  then names the method whose stop waits. `autoPayMethod` says how that AutoPay is paid, which decides how the owner
  stops it (a card in the bank's app, UPI in the UPI app, Google Play in the Play Store), from what is stored (the
  method Razorpay's webhooks reported; no call to Razorpay or Google): null when not known or no AutoPay. Read only; no other amounts, no payment, subscription or shop ids. A support person on the tickets
  they hold, super admins on any (404 otherwise, as the ticket); 404 `SALON_NOT_FOUND` when the person works in no
  salon.
- `POST /api/v1/help/callback` — owner of a Pro salon, body `{}`. Answer 201
  `{"askedAt": "…", "phone": "98480 12345", "inCallHours": true}` (`inCallHours`: asked from 10:00 to 18:59 India time;
  false from 19:00 to 09:59). 409 `CALLBACK_WAITING` (`details` = the waiting one's body) while one waits; 403
  `OWNER_ONLY` (helpers, barbers); 409 `PLAN_FEATURE` (not Pro, no salon). Made as Need help makes a ticket, so also
  403 `PROFILE_INCOMPLETE` (no verified email) and 429 `TOO_MANY_TICKETS`.
- `GET /api/v1/help/callback` → the waiting request, or JSON `null` (200, `application/json`) when none.
- Admin: `POST /api/v1/admin/tickets/{id}/called` → the ticket; 409 `WRONG_STATUS` when it isn't a call-back waiting.
- A call-back is **due** the next call-hours morning: 10:00 India time after it was asked (asked before 10:00: that
  day's 10:00). There is no separate field: a waiting call-back's admin list item carries that time as its usual
  `dueBy` (instead of the ticket's 15-day due day: TicketService.DUE_DAYS, the grievance promise), so the Due-soon /
  Overdue views and their counts include it then; the
  Call-backs waiting view's rows have it as `dueAt` (with `overdue`). Resolving the ticket, or its auto-close,
  sets `callbackDoneAt` when it wasn't set (D2).

## 6a. Super admins' payment tools — built (panel D5–D7, D6)

All super admin only: 403 `SUPER_ADMIN_ONLY` for others on the team, 404 for anyone not on the team. Each change is a
`NOTE` on the salon's timeline.

- **Stop AutoPay** (D5): `POST /api/v1/admin/shops/{id}/subscription/stop-autopay`, body `{"reason": "…"}` (3–300
  characters, else 400 `VALIDATION_FAILED` `details.reason`) → 200, the subscription as `GET
  /api/v1/admin/shops/{id}/subscription` answers it. Razorpay's subscription (and a Google Play renewal) is cancelled
  right after the commit, retried by the hourly job until Razorpay confirms; paid time stays, nothing more is charged;
  the owner can set AutoPay up again. 409 `SUBSCRIPTION_NOT_STARTED` (no subscription yet), 409 `NO_AUTOPAY` (none to
  stop). Timeline: "AutoPay stopped by a super admin: {reason}". The subscription (here, and the owner's and the
  admin's `GET …/subscription`) has `"autoPayStopPending": true` until Razorpay confirms the cancel (M3; also after a
  closing, M13), and `"googlePlayStopPending": true` until Google confirms a Google Play stop, and only while no
  Google Play purchase of the salon still renews (A2, B3; the M13 delete answer has both). Google's stop counts as
  done on its 2xx or 410, or on a 400 after which Google's record of the purchase no longer renews (B4); any other
  answer is tried again. A Razorpay charge made after the subscription's cancel was asked (by when the payment was
  made, not when its webhook came) is refunded in full: reason `AFTER_STOP`, webhook result `REFUNDING_AFTER_STOP`
  (B2), so "nothing more is charged" holds. The owner gets `SUBSCRIPTION_STOPPED_CLOZEST` in the app ("AutoPay stopped by Clozest":
  nothing more is charged, until which day customers still find the salon (3 days after its paid time ends) or that it is hidden already, AutoPay can be set up again; Deepak's 4). Only Razorpay's own "not cancellable in cancelled/expired/completed status" counts as cancelled; any
  other refusal is tried again.
- **Check a payment again** (D7): `POST /api/v1/admin/shops/{id}/subscription/check-payment`, no body → 200
  `{"paidInvoices": 2, "applied": [{"paymentId": "pay_…", "periodEnd": "…", "result": "CREDITED"}], "subscription":
  {…as above}, "notAtRazorpay": []}`. Reads the paid invoices of the salon's subscription, and of the newest 20 stopped before it, back from Razorpay (the latest 100 of each); each whose payment isn't
  in the payments ledger (M2: whatever month it paid for, so a lost second charge for a month paid already is found
  and refunded in full as a same-month double charge) is applied exactly as its `subscription.charged` webhook would
  have been (paid time, the owner's message, the ledger), with the plan its amount paid for, not the subscription's
  plan of now (L2), once (`applied` empty when nothing was missed; a late webhook then changes nothing).
  `result` is what the charge did (A1): `CREDITED` (it pays its month; another charge of that month going back, if
  any), `REFUNDING_DOUBLE` (a second charge for a month paid: going back in full), `REFUNDING_CLOSED` (the shop is
  closed or its owner deleted before the payment was made: going back in full), `REFUNDING_AFTER_STOP` (made after
  the AutoPay stop was asked: going back in full) or `NOTHING` (nothing changed for the salon). 409 `SUBSCRIPTION_NOT_STARTED`, 409
  `NO_AUTOPAY` (never a Razorpay subscription), 503 `PAYMENTS_UNAVAILABLE` (Razorpay didn't answer, or took over 10 seconds to list them; nothing applied).
  `notAtRazorpay`: the subscriptions Razorpay doesn't know (made with other keys).
- **Refunds that don't go through** (D6): `GET /api/v1/admin/subscriptions/refunds/failing` → `[{"paymentId",
  "shopId", "shopName", "amountPaise", "reason" ("SAME_MONTH" | "LATE_DIFFERENCE" | "SHOP_CLOSED" | "AFTER_STOP"), "attempts", "failures",
  "createdAt", "lastTriedAt", "paidElsewherePaise", "remainingPaise", "todo"}]`, newest first, at most 200: not
  refunded yet, and Razorpay failed it at least once, it was tried 3 times, or it is part-paid. `lastTriedAt` null
  when never tried; `paidElsewherePaise` (V247) null unless a refund made in Razorpay's dashboard covers only part of
  it (then the row stays here until Razorpay's refunds cover it all); `remainingPaise` = `amountPaise` less it;
  `todo` the step for support ("Part-paid: … Refund the remaining ₹… in Razorpay's dashboard…").
  `GET /api/v1/admin/subscriptions/waiting` → `{"failingRefunds": 2, "cancelsStuck": 1, "byHand": 3}` for
  the menu's alert (`cancelsStuck`, M3: AutoPay cancels Razorpay hasn't confirmed after 3 tries or an hour: they may
  still charge). The server also logs an ERROR on each try from then ("see Admin > Payments"), as kirana's, and while
  either count is above 0 the super admins get one security-alert email ("Clozest security: payments need a look":
  how many of each, pointing to More → Payments; no phone, email or id) at most once every 6 hours (Deepak's 2).
  A charge made after the shop closed, or after its owner deleted their account, is refunded in full by itself
  (reason `SHOP_CLOSED`, its webhook result `REFUNDING_CLOSED`; Deepak's 5). Only one MADE after (the payment's
  `created_at` against the closing's or deletion's moment, never the webhook's arrival, B1): a charge made before and
  reported late paid for time the shop had, and is kept.
  `POST /api/v1/admin/subscriptions/refunds/{paymentId}/settled`, body `{"note": "…"}` (3–200 characters, else 400
  `VALIDATION_FAILED` `details.note`) → 204: paid back by hand, never tried again (a `refund.failed` arriving later
  changes nothing), off the list, and a minus row in the payments ledger marked by hand (M1). 409 `NOT_FAILING` when
  it isn't a refund still to make; 409 `REFUND_IN_PROGRESS` while a try may be on its way to Razorpay (taken in the
  last 10 minutes: check again then); 409 `REFUND_AT_RAZORPAY` (`details.refundId`, `details.status`) when Razorpay
  has a refund of the payment processed, pending or created (H1): "Razorpay already has a refund of this payment
  (…): nothing more to do, it leaves this list by itself." (the next try after Razorpay has **processed** it clears
  it; Siddharth's J2: while it is pending or created the row is left alone, and if it then fails the row stays due
  and on the list, our own refund asked again); for a part refund there, the
  message names the amounts ("…of ₹500 of this payment's ₹999 (…): don't pay it back by hand. Refund the remaining
  ₹499 in Razorpay's dashboard…") and `details` adds `paidElsewherePaise` and `remainingPaise`.
- **By hand** (Deepak's 1 and 2, V246): every payment item only a person can finish, in one list.
  - `GET /api/v1/admin/subscriptions/by-hand` → 200, oldest first, at most 500:
    ```json
    [{"kind": "PLAY_REPORT", "refId": "s-sub_N1x", "shopId": "3f6c…", "shopName": "Sharma Hair",
      "status": "NO_STATE", "since": "2026-12-18T05:00:00Z", "detail": "pay_N1x",
      "todo": "The salon's PIN code has no known state, so … send the report again (developer: Resend).",
      "actions": ["RESEND", "DONE"]}]
    ```
    | `kind` | Kept where | `refId` | `status` | `detail` |
    |---|---|---|---|---|
    | `CAPTURE_FAILED` | a plan change's capture after 30 tries | the payment (`pay_…`) | `FAILED` | its order |
    | `PLAY_ORDER_REFUND_FAILED` | a Google order of a dropped purchase, not refunded after 30 tries | the order (`GPA.…`) | `FAILED` | null |
    | `PLAY_REFUND_REPORT` | a refund's report to Google | the report (`r-…`) | `FAILED` or `REFUSED` | the payment report it refunds |
    | `PLAY_REPORT` | an in-app payment's report to Google | the report (`s-…`, `p-…`, `d-…`, `z-…`) | `REFUSED`, `NO_STATE` (the PIN code has no state), `LATE` (pending over 20 h) | the payment |
    | `CHARGE_NO_SALON` | Razorpay charged a subscription no salon has | the payment, else the subscription | `OPEN` | "subscription sub_…" |
    | `CHARGE_GONE_SHOP_UNKNOWN` | a closed shop's charge kept (its time unknown) | the payment, else `shop:<id>` | `OPEN` | null |
    | `CHARGE_CLOSED_NO_PAYMENT` | a closed shop's charge with no usable payment | `shop:<id>:<event time>` | `OPEN` | "payment …" or null |
    | `PLAY_DROP_NO_REASON` | Google charged a purchase dropped before V245 | the order | `OPEN` | null |

    Nullable: `shopId` and `shopName` (not known: a charge no salon has, a capture whose change is gone), `detail`.
    `todo` is never null. `actions`: `["DONE"]`, or `["RESEND", "DONE"]` for `PLAY_REPORT` and
    `PLAY_REFUND_REPORT`.
  - `POST /api/v1/admin/subscriptions/by-hand/{kind}/{refId}/done`, body `{"note": "…"}` → 204: off the list (the
    row where it is kept is unchanged), a `NOTE` on the salon's timeline when the salon is known ("Payment item done
    by hand by a super admin ({kind} {refId}): {note}"). 400 `VALIDATION_FAILED` `details.note` (3–200 characters);
    404 `NOT_WAITING` (not on the list, or done already).
  - `POST /api/v1/admin/subscriptions/by-hand/{kind}/{refId}/resend`, no body → 204: the Play report sent again
    (PENDING, due now, its tries from 0; a payment report with the state of the salon's PIN code now; a refund
    report's 24-hour wait from now), off the list (back on it if it fails again), a `NOTE` on the timeline. Google
    offers no form for these in Play Console: fix the cause first (e.g. the salon's PIN code). 404 `NOT_WAITING`;
    409 `NOT_RESENDABLE` (any kind but `PLAY_REPORT` and `PLAY_REFUND_REPORT`: mark those done); 409
    `PIN_HAS_NO_STATE` (fix the salon's PIN code first).
  - `byHand` in `GET /api/v1/admin/subscriptions/waiting`: how many items the list holds (0 when none), also in the
    6-hourly email ("N other payment items need a person").

## 7. Support deletes one walk-in number (M11) — stream A

`POST /api/v1/admin/salon/walk-in-numbers/delete` (support people and super admins only: 403 `SUPPORT_ONLY`; 400
`INVALID_PHONE`; 404 `SHOP_NOT_FOUND`). Body `{"shopId": "…", "phone": "…"}`. Deletes
that salon's walk-in rows for the number and the walk-in's name on those visits, its birthday and when it was wished,
come-back rows, every message for it there (any status; one being sent at that moment is kept as CANCELLED with its
values emptied), the first-notice record once no salon holds the number, and its loyalty there
(counted visits and unused rewards; rewards given stay in the salon's list without the number):
`{"walkIns": 4, "birthday": true}`. At most 30 deletes an hour per person (429 `TOO_MANY_REQUESTS`; 503
`SERVICE_BUSY` when that can't be counted). The audit row names the salon, never the number. The STOP list is kept
(the number's own choice). A closed salon's loyalty goes the
same way (M10), and the 12-month delete (M5) covers loyalty rows too (LoyaltyJob, nightly).

### 7a. Support finds the salons holding a walk-in number (M11)

`POST /api/v1/admin/salon/walk-in-numbers/lookup` (support people and super admins only). Body `{"phone": "…"}`
(as typed: `+91 98480 12345`, `098480-12345` and `9848012345` are the same). Answer 200, by salon name, at most 50:

```json
[
  {"shopId": "9a21…", "shopCode": 1187, "salonName": "Anand Salon", "walkIns": 0, "birthday": true, "loyalty": false},
  {"shopId": "3f6c…", "shopCode": 1042, "salonName": "Sharma Hair", "walkIns": 2, "birthday": true, "loyalty": false},
  {"shopId": "7d05…", "shopCode": 1203, "salonName": "Zed Barbers", "walkIns": 0, "birthday": false, "loyalty": true}
]
```

`walkIns`: that salon's walk-in rows for the number (0 when only a birthday or loyalty is kept); `birthday`: a birthday
kept for it there; `loyalty`: Pro loyalty visits or rewards kept for it there (the delete takes them; a salon holding
only those is listed too). `[]` when no salon holds it. Then delete with §7 (`shopId` from here). Errors: 403 `SUPPORT_ONLY` (field
agents, anyone not support), 400 `INVALID_PHONE`, 400 `VALIDATION_FAILED` (missing, over 20 characters), 429
`TOO_MANY_REQUESTS` with `Retry-After` (30 an hour per person), 503 `SERVICE_BUSY` with `Retry-After` (the count
couldn't be checked). The number is never logged. Each lookup and each delete is written to the team's change log
(`admin_events`: who, when, how many; never the number or the salons).

### 7b. Support deletes an account on a verified request (M13: Google Play's delete without the app)

Support people (on tickets given to them) and super admins only. Two steps from the ticket, as M11:

1. `POST /api/v1/admin/tickets/{ticketId}/account-deletion/check` (no body) → 200

```json
{"userId": "5b1e…", "kind": "SHOP_OWNER", "name": "Sharma", "deleted": false,
 "shop": {"shopId": "3f6c…", "shopCode": 1042, "name": "Sharma Hair", "type": "SALON", "status": "APPROVED",
          "autoPay": true, "googlePlay": false}}
```

   `kind`: `CUSTOMER` (a helper's or barber's membership ends with the account) or `SHOP_OWNER` (the shop is closed
   first: bookings ahead cancelled, everyone's membership ended, its Razorpay AutoPay cancelled, its Google Play
   subscription stopped renewing). `shop` null for a customer; `autoPay`/`googlePlay`: what closing will stop.
   `deleted: true` (with `kind` CUSTOMER, `shop` null): deleted by support already (from this ticket or another).
2. `POST /api/v1/admin/tickets/{ticketId}/account-deletion` `{"userId": "<the userId step 1 gave>"}` → 200

```json
{"userId": "5b1e…", "shopClosed": "3f6c…", "autoPayStopped": true, "autoPayStopPending": true,
 "googlePlayStopped": false, "alreadyDeleted": false}
```

   The app's own deletion and close (one path). A second tap, two people at once, or the same person's other ticket:
   200 with `"alreadyDeleted": true`, nothing more done. `autoPayStopPending: true` (with `autoPayStopped`): the
   cancel was asked of Razorpay and it hasn't confirmed yet (it is tried again until it does): show "AutoPay stop
   pending", not "stopped". Nothing is refunded in either case.

**A ticket made by hand from an email (`EMAIL_MANUAL`)** is verified only by a one-time code (N1): support's tick
"I've confirmed this is their own number" is never enough. Steps 1 and 2 answer 409 `CODE_NEEDED` until:

- `POST /api/v1/admin/tickets/{ticketId}/account-deletion/send-code` (no body) → 202
  `{"userId": "5b1e…", "sentTo": "ending 45"}`: an SMS code to the phone of the account the ticket names (never the
  number in the answer). Then ask the person to read it out. Errors: 409 `CODE_NOT_NEEDED` (not a ticket made by hand),
  404 `ACCOUNT_NOT_FOUND`, 409 `TEAM_MEMBER` / the app's own refusals, 429 `TOO_MANY_CODES` (the login code's
  limits: 3 codes to a phone in 10 minutes), 429 `TOO_MANY_REQUESTS` with `Retry-After` (codes sent from this network
  in the hour, and step 1's 30 an hour per person), 503 `SMS_PAUSED` (the SMS budget: no code goes now), 503
  `SMS_FAILED` (the SMS provider didn't take it: try again), 503 `SERVICE_BUSY` (the counts can't be checked).
- `POST /api/v1/admin/tickets/{ticketId}/account-deletion/verify-code` `{"userId": "<send-code's userId>",
  "code": "123456"}` → 200 `{"userId": "5b1e…", "verifiedUntil": "2026-12-17T07:00:00Z"}`. Then steps 1 and 2 work on
  this ticket for this account for 30 minutes. Errors: 400 `WRONG_CODE` (with attempts left), 429
  `TOO_MANY_ATTEMPTS` (the 5th wrong: send a new code), 429 `TRY_LATER` with `Retry-After` (a wait after wrong codes
  is running), 429 `LOCKED_FOR_TODAY` (10 wrong codes from this network today), 429 `TOO_MANY_REQUESTS` (checks from
  this network in the hour), 400 `CODE_EXPIRED` (10 minutes, or used), 400
  `VALIDATION_FAILED` (not 6 digits), 409 `ACCOUNT_CHANGED` (the ticket now names another account), 409
  `CODE_NOT_NEEDED`.

Every deletion emails the super admins ("Clozest security: an account was deleted by support": the ticket's number,
the team member's, account's and shop's ids, how the request came; no phone, email or name).

Which account: the one the ticket came from; else the WhatsApp number's account (Meta confirms the number), or the
proven email's. Errors: 403 `SUPPORT_ONLY` (field agents; anyone off the team never reaches /admin), 404 `NOT_FOUND`
(no such ticket, or a support person's ticket given to someone else), 409 `REQUEST_NOT_VERIFIED` (an email whose sender
wasn't proven), 409 `CODE_NEEDED` (a ticket made by hand, no code read back in the last 30 minutes), 404 `ACCOUNT_NOT_FOUND` (the ticket names no
live account), 409 `TEAM_MEMBER` (take them off the team first), 409 `ACCOUNT_CHANGED` (step 2's `userId` isn't the
ticket's account any more: check again), the app's own refusals (409, e.g. a booking about to start), 400
`VALIDATION_FAILED` (`userId` missing), 429 `TOO_MANY_REQUESTS` with `Retry-After` (30 checks and deletions an hour per
person), 503 `SERVICE_BUSY` with `Retry-After` (that count can't be checked). Each check and each deletion goes in the
team's change log (`admin_events` `ACCOUNT_DELETION_CHECKED` / `ACCOUNT_DELETED_BY_SUPPORT`: who, when, the ticket, the
account, the shop; never a phone or an email), and the deletion in the ticket's history (`ACCOUNT_DELETED`).

## 8. Who sees what

| Feature | Start | Grow | Pro, trial | Owner | Helper | Barber |
|---|---|---|---|---|---|---|
| Tick, number state, birthdays | no tick | yes | yes | yes | yes | with walk-in access |
| Month count | cap 0 | 150 | 300 (the trial: 150) | yes | yes | yes |
| Barbers' week | no | yes | yes | yes | yes | no |
| Answer leave | no | yes | yes | yes | no | no |
| Ask for leave | no | yes | yes | — | — | yes |
| Loyalty settings | no | no | yes | edit | read | no |
| Offer result | no | no | yes | yes | yes | no |
| Monday summary | no | no | yes | yes | no | no |
| Call me back | no | no | yes | yes | no | no |

## 9. Customer app: a salon by its number (for clozest.in/?from=; new WhatsApp messages carry the link code instead) — built (Rahul, `fix/panel-rahul`)

`GET /api/v1/salons/by-code/{code}` — signed in (any customer; 401 without). `{code}` is the salon's link code
(`shops.link_code`, as in the WhatsApp thank-you, clozest.in/?from=87v5vig; capitals too) or its number
(`shops.shop_code`, as in messages sent before 25 Dec 2026, clozest.in/?from=1001), with the same answers for both. Answer 200:

```json
{"id": "6f1c…"}
```
- 400 `VALIDATION_FAILED` (`details.code`): not a link code (7 letters and digits without 0, o, 1, l, at least one a letter) and not 1 to 12 digits
  0-9 from 1001. An older server refuses every link code so. Refused before anything is counted.
- 404 `SALON_NOT_FOUND`: no shop with that number, a shop that isn't a salon, not approved (draft, waiting for the
  visit, suspended), or hidden for not paying (the salon list leaves it out too; while payments aren't set up nothing
  is hidden for it).
- Counts as a salon read, with the salon page: 429 `TOO_MANY_REQUESTS` with `Retry-After` past 60 a minute per person.
- Then open the salon's page with `GET /api/v1/salons/{id}` as usual.

## 10. App-side panel round (Kiran, `fix/panel2-kiran`)

- **`GET /api/v1/admin/system/whatsapp`** (anyone on the team; others 403) → 200 `{"live": false}`. `live`: walk-ins'
  WhatsApp is set up (the provider, and the reminder's templates in both forms: `REMINDER` and `REMINDER_FIRST` in
  `WHATSAPP_WALK_IN_TEMPLATES`). While false the apps get no WhatsApp promise: `whatsAppReminderAt` null and nothing
  queued, `available: false` on the number state (no tick), `canAddBirthday: false`, the dashboard's Due counts no
  walk-in as reminded, and `GET /salon/whatsapp/month` says `live: false`.
- **Test salons** (any salon whose owner is a test account, as the Play review salon): real customers never see them
  in the list or search (`GET /salons`), and get 404 `SALON_NOT_FOUND` for the page, by-code, services, free times
  and booking. Test accounts (the review account's included) see and book them as usual.
- **START** is understood in the same six languages as STOP (the words are drafts until Lakshmi checks them). The
  STOP reply goes as template T5 (`STOPPED` in `WHATSAPP_WALK_IN_TEMPLATES`) in the number's saved yes language when
  it is approved there; otherwise the plain English reply, as before.
- **M13 delete answer** gains `googlePlayStopPending` (the same name as Divya's M3): the Google Play renewal was asked
  to stop and Google hasn't confirmed it yet. Nothing is refunded.

## 11. Legal round (Pooja, `fix/legal-review`, 18 Dec 2026; V244)

- **Stop AutoPay by the owner** (M2): `POST /api/v1/shops/me/subscription/stop-autopay`, no body, owner only → 200
  the subscription (as `GET /shops/me/subscription`). The salon's Razorpay AutoPay (UPI, card or netbanking) is
  cancelled right after the commit and retried until Razorpay confirms (`autoPayStopPending` meanwhile); a plan
  change waiting is dropped; the month paid is kept; a charge Razorpay still makes after the stop is refunded in full
  (`AFTER_STOP`), as a stop by support. Idempotent under the salon's row lock: a second tap, two servers, or nothing
  (left) to stop answer 200 with the same view. 403 `OWNER_ONLY`, 409 `SUBSCRIPTION_NOT_STARTED`, 409
  `STOP_IN_GOOGLE_PLAY` when Google Play renews the salon (or is retrying its renewal): nothing is changed; open
  Play's page `https://play.google.com/store/account/subscriptions?sku={inAppProductId}&package={the app's package}`.
- **`playRetrying`** (boolean) on the subscription (`GET /shops/me/subscription` and every answer that returns it):
  true while Google Play is retrying a failed renewal (its grace period or account hold). With `autoPayFailed` true:
  Google's failure when `playRetrying`, Razorpay's otherwise.
- **A plan change while Google retries:** `POST /shops/me/subscription/plan` → 409 `PLAN_CHANGE_NEEDS_PAYMENT`
  ("Pay for this month another way first…"), and `plans.changeBlocked` / `plans.upgradeBlocked` say
  `PLAN_CHANGE_NEEDS_PAYMENT`. The checkout (which drops the Play purchase once its AutoPay is approved) still works.
- **A checkout naming no plan** (M6): `POST /shops/me/subscription/checkout` without `plan` → 409 `PLAN_NEEDED`
  ("Update the app to pick your plan.") unless the owner picked a plan before (that pick is reopened) or Google Play
  is retrying the salon's renewal (the Play purchase's plan, Grow if Google gave none). Never Grow by default.
- **Account moved** (`ACCOUNT_MOVED`, every account move: recovery, phone change, the team's change of the phone):
  in the bell, and pushed to the devices from before the move. Title "Your account moved to a new number", body
  "Your Clozest account was moved to a new phone number ending {last4}. If this wasn't you, contact us at once:
  +91 63016 47629."; no `url`. In all six languages (notices key `ACCOUNT_MOVED`, Lakshmi's #161).
- **The notice before the first AutoPay charge** (M3): `SUBSCRIPTION_FIRST_CHARGE`, once per Razorpay subscription,
  from 3 days before an approved AutoPay's first charge, between 9 AM and 9 PM India time: "Your free trial ends on
  {day}: {plan}, ₹{price}, is taken by AutoPay then. To stop it, open Subscription in the app." ("Your paid month ends
  on {day}: …" after a paid month). Opens the Subscription page. English only for now.
- **Support's code SMS** (M1): `…/account-deletion/send-code` sends the code on its own template
  (`MSG91_SUPPORT_CODE_TEMPLATE_ID`); without it, 503 `SUPPORT_CODE_SMS_OFF` and no code is made or sent (never the
  sign-in code's SMS).
- **`failedWith`** on support's shop-plan (`GET /api/v1/admin/tickets/{id}/shop-plan`): set only while
  `autoPayFailed` is true: `GOOGLE_PLAY` (Google retrying its renewal), `RAZORPAY_UPI`, `RAZORPAY_CARD` or
  `RAZORPAY_NETBANKING` (the method Razorpay's webhooks reported for the subscription); `null` otherwise, and when
  Razorpay's method isn't known.

## 12. Account moves (Nikhil's F1–F3, `fix/account-move-hardening`; V249)

- **`POST /api/v1/auth/me/phone/send-code` and `POST /api/v1/auth/me/phone`** (both apps): a number changes at once
  when the account's email was verified 24 hours ago or more (the second code goes there); otherwise only once both
  this sign-in and the email (if any) are at least 24 hours old (Nikhil's F1, F4 and final round: an email added or
  replaced a moment ago doesn't skip the wait). Otherwise 409:
  ```json
  {"code": "PHONE_CHANGE_TOO_SOON",
   "message": "For your safety, you can change your number after 19 Dec 2026, 3:45 PM.",
   "details": {"retryAt": "2026-12-19T10:15:00Z"}}
  ```
  with a `Retry-After` header (seconds). `retryAt` is the later of sign-in start + 24 h and email verified + 24 h
  (ISO instant); the message's time is the same moment in India time. Show the message as it is (no "add email"
  action: a new email doesn't help). Account recovery through an email verified under 24 hours ago is answered as if
  no account had it.
- **`POST /api/v1/me/push-devices` and `POST /api/v1/me/push-subscriptions`:** at most 5 new devices an hour per
  account, both together (sending one the account has already, as after every sign-in, doesn't count). The 6th: 429
  `TOO_MANY_REQUESTS` with `Retry-After`; the app tries again later, nothing to show.
- **The account-moved message** (`ACCOUNT_MOVED`, no `url`): a push to every device the account had before the move
  (those pushed off in the last 90 days or signed out in the last 30 too; at most 50 from before the moving sign-in
  and 20 after), kept 28 days for a phone that is off. It is in the account's bell as well, which after the move
  belongs to the new number.
- **The email-added message** (`EMAIL_ADDED`, no `url`): when an email is added to the account or replaced (verified),
  the same push and bell message to the account's devices: title "Email added to your account", body
  "pr•••@gmail.com was added to your Clozest account. If this wasn't you, contact us at once: +91 63016 47629." (the
  email masked: its first 2 letters, "•••", the domain; a local part of 3 letters or fewer shows 1 and masks the
  domain's first label too: "a•••@g•••.com"). In all six languages (Lakshmi's #165). Verifying the same address
  again sends nothing and keeps when it was first verified.
- **Devices:** with ten devices from before this sign-in, the device registering now still stays on (eleven); a
  later new one from the same sign-in replaces it. At most 15 live devices: past that the one registered longest ago
  goes, never the one registering. Ordinary messages go to the ten registered most recently.
