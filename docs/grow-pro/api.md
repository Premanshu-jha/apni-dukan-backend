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
- **Plans.** The salon's plan in effect is `plans.plan` in `GET /api/v1/shops/me/subscription` (the trial is Grow).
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
| `waWords` | string, optional | With `whatsappOk: true`: the version of the tick's words on screen; new screens send `"2026-12-17"`. Left out = `"V1"` (the first words: reminders only). Another value: 400 `VALIDATION_FAILED` (`waWords`). Sent without `whatsappOk: true` (left out or false): checked to be a known version (else the same 400), then ignored: nothing is stored from it. |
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
  `YES_OLD_WORDS` (W13: show the line and the normal tick), `STOPPED` (W05: no tick), `NO` (W01; a yes at another
  salon is `NO` here).
- `since`: when the yes (or the STOP) was given; null for `NO`.
- `available`: the plan has WhatsApp (Grow, Pro). False on Start: show no tick.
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
  Grow/Pro and only if they completed a visit here in the last 12 months). Null when none.
- `wishedOn`: this salon's last wish; null if never (show "Wished on" only when set).
- `canAddBirthday`: a walk-in with `YES` and no birthday, on Grow/Pro.

### 1.4 `PUT /api/v1/salon/customers/{id}/birthday`, `DELETE` the same (new)

Owner and helpers. PUT body `{"month": 7, "day": 14}`; answer: 1.3's rows. 400 `VALIDATION_FAILED` (a day the month
doesn't have), 409 `BIRTHDAY_NEEDS_YES` (not a walk-in number with `YES`), 409 `PLAN_FEATURE` (Start), 404
`CUSTOMER_NOT_FOUND`. DELETE removes it at once (any plan) and answers the rows.

### 1.5 `GET /api/v1/salon/whatsapp/month` (new)

Anyone in the salon. `{"used": 37, "cap": 150, "month": "2026-12-01"}`. `cap`: Grow and trial 150, Pro 300, Start 0.
Restarts at 00:00 India time on the 1st. Messages not sent (STOP, cap, not set up) don't count. Every plan's cap is
also in the Subscription view, `plans.whatsAppCaps`: `{"START": 0, "GROW": 150, "PRO": 300}` (the trial has Grow's),
so the app keeps no constant of its own.

### 1.6 Every salon appointment: `whatsAppReminderAt` (new field)

Every salon appointment view has it: the day screen (`GET /salon/day`, its columns and its `since` deltas), upcoming
(and its deltas), history, and the walk-in answers (`POST /salon/walk-ins` and the changes to it).
`"whatsAppReminderAt": "<instant>"` for a walk-in kept for later whose WhatsApp reminder will go then (W07's line);
`null` whenever none will: never queued (kept within 75 minutes, Start, no yes, the number sent STOP, this month's
messages used up), and once it went, was cancelled, or stopped being able to go (STOP, the month used up, the yes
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

## 2. Own-gap come-back reminders (Grow) — built (stream A)

No API change. On Grow/Pro a customer with 3+ visit days at the salon is reminded after their own usual gap (median
of the last up to 5 gaps, 7–180 days) instead of the services' days; a service with 0 days sends none to anyone.
Online customers in the app (`BOOKING_COME_BACK`, as today), walk-ins with a yes on WhatsApp (T2). *Open (stream C):*
the Dashboard's "Due this week" and the Customers "Due" filter still use the services' days.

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

- `GET /api/v1/salon/leave-requests/mine` — the barber's latest request (any plan), or the JSON `null` (200) before
  his first. One still waiting after its last day already says `LAPSED`.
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

## 4. Loyalty (Pro) — contract (stream C)

### 4.1 `GET /api/v1/salon/loyalty`, `PUT /api/v1/salon/loyalty`

GET: owner and helpers; PUT: owner, Pro only (409 `PLAN_FEATURE`). Not on Pro: GET answers `"available": false`.

```json
{
  "available": true,
  "every": 6,
  "percent": 50,
  "proFrom": "2026-12-01T00:00:00Z",
  "rewards": [{"name": "Venu", "percent": 50, "offPaise": 7500, "day": "2026-12-15", "barber": "Raju"}],
  "rewardsNext": null
}
```
PUT body `{"every": 8, "percent": 50}`: 400 `VALIDATION_FAILED` with `details.every` (4–10) or `details.percent`
(10–100). `rewards`: 30 a page, newest first; `rewardsNext` `{"afterAt": "…", "afterId": "…"}` or null; more with
`GET /api/v1/salon/loyalty/rewards?afterAt=…&afterId=…`.

### 4.2 `POST /api/v1/salon/loyalty/number`

Anyone who may add walk-ins. Body `{"phone": "…"}`. Answer
`{"available": true, "count": 4, "every": 6, "percent": 50, "reward": null}`; `reward` `{"percent": 50}` when earned.
`count`: counted visits since the last reward (W08). Not Pro (and over 30 days since Pro): `"available": false`, the
rest null; within those 30 days an earned `reward` still shows.

### 4.3 Pricing

The walk-in answer, the price check (`expectedPricePaise`) and the customer app's booking price use an earned reward
when it gives a lower price than the offer: that service line gets `"pricedAs": "LOYALTY"` (new; else `"OFFER"` or
`"LIST"`) and `"loyaltyPercent"`. When the offer is lower, the reward stays and the answer has `"loyaltyKept": true`
(W10). A reward visit cancelled or a no-show gives the reward back.

## 5. Pro insights — contract (stream C)

- **Did my offer work?** `GET /api/v1/salon/offers/{id}/result` (owner and helpers; Pro; ended offers only, else 409
  `WRONG_STATUS`): `{"visits": 23, "usual": 14}`; `usual` null when the salon wasn't on Clozest for the whole
  comparison period (O02). Counted for the hours the offer actually ran.
- **Monday summary.** `GET` and `PUT /api/v1/salon/summaries` gain `"weekly": true|false` (owner; null when not Pro).
  `SALON_WEEK_SUMMARY` goes Mondays 8:00 India time to Pro owners who left it on, opening `/salon/dashboard`, with the values
  `visits`, `before`, `income` (rupees), `newCustomers` for `notifications.weekSummaryBody`. Not sent when the salon had
  no visits last week.

## 6. Priority support (Pro) — contract (stream C)

- Tickets from someone of a Pro salon get `"pro": true` when made; admin lists show it and take `?pro=true`.
- `POST /api/v1/help/callback` — owner of a Pro salon, body `{}`. Answer 201
  `{"askedAt": "…", "phone": "98480 12345", "inCallHours": true}` (`inCallHours` false from 7 PM to 10 AM India time).
  409 `CALLBACK_WAITING` (`details` = the same body) while one waits; 409 `PLAN_FEATURE`.
- `GET /api/v1/help/callback` → the waiting request or `null`.
- Admin: `POST /api/v1/admin/tickets/{id}/called`.

## 7. Support deletes one walk-in number (M11) — stream A

`POST /api/v1/admin/salon/walk-in-numbers/delete` (support people and super admins only: 403 `SUPPORT_ONLY`; 400
`INVALID_PHONE`; 404 `SHOP_NOT_FOUND`). Body `{"shopId": "…", "phone": "…"}`. Deletes
that salon's walk-in rows for the number, its birthday, come-back rows and waiting messages:
`{"walkIns": 4, "birthday": true}`. The STOP list is kept (the number's own choice).

### 7a. Support finds the salons holding a walk-in number (M11)

`POST /api/v1/admin/salon/walk-in-numbers/lookup` (support people and super admins only). Body `{"phone": "…"}`
(as typed: `+91 98480 12345`, `098480-12345` and `9848012345` are the same). Answer 200, by salon name, at most 50:

```json
[
  {"shopId": "3f6c…", "shopCode": 1042, "salonName": "Sharma Hair", "walkIns": 2, "birthday": true},
  {"shopId": "9a21…", "shopCode": 1187, "salonName": "Anand Salon", "walkIns": 0, "birthday": true}
]
```

`walkIns`: that salon's walk-in rows for the number (0 when only a birthday is kept); `birthday`: a birthday kept for it
there. `[]` when no salon holds it. Then delete with §7 (`shopId` from here). Errors: 403 `SUPPORT_ONLY` (field
agents, anyone not support), 400 `INVALID_PHONE`, 400 `VALIDATION_FAILED` (missing, over 20 characters), 429
`TOO_MANY_REQUESTS` with `Retry-After` (30 an hour per person), 503 `SERVICE_BUSY` with `Retry-After` (the count
couldn't be checked). The number is never logged. Each lookup and each delete is written to the team's change log
(`admin_events`: who, when, how many; never the number or the salons).

## 8. Who sees what

| Feature | Start | Grow, trial | Pro | Owner | Helper | Barber |
|---|---|---|---|---|---|---|
| Tick, number state, birthdays | no tick | yes | yes | yes | yes | with walk-in access |
| Month count | cap 0 | 150 | 300 | yes | yes | yes |
| Barbers' week | no | yes | yes | yes | yes | no |
| Answer leave | no | yes | yes | yes | no | no |
| Ask for leave | no | yes | yes | — | — | yes |
| Loyalty settings | no | no | yes | edit | read | no |
| Offer result | no | no | yes | yes | yes | no |
| Monday summary | no | no | yes | yes | no | no |
| Call me back | no | no | yes | yes | no | no |
