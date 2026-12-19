# Round 2026-12: the API contract

Status: **ready for review** by Siddharth (database) and Nikhil (security). Base: main `4f15cf2`. Migrations start at
V251, new files only. What each rule change touches, in all five repos: `trace.md`.

Every endpoint needs a signed-in person unless it says otherwise. Errors have the usual shape
`{code, message, details}`.

| # | Plan item | This round's backend |
| --- | --- | --- |
| 1 | Support chat | build |
| 2 | Choose a barber, "Best at" | build |
| 3 | WhatsApp through MSG91 | contract only: waits for a live test of the templates |
| 4 | Extra messages | contract only: not sold before Meta's 2,000 a day |
| 5 | Salon sign-up | category, staff number and the filter: build. Level, live camera, photos, licence: contract only |
| 6 | Continue with Google | build (off until its client ids are set) |
| 7 | Salon names over the whole city | build |
| 8 | Yearly income | build |

## 0. Old apps, rollout and rollback

- **Old apps keep working unchanged:** every new request field is optional, every answer only gains fields, and no
  endpoint goes. What an old app sends means what it meant before.
- **The backend refuses unknown JSON fields**, so a new app against the old backend gets 400. Order: 1. backend (its
  migrations run at start), health checked; 2. admin; 3. partner and customer apps; 4. websites and policy texts.
- **Rollback:** the app screens first, then the backend. The old backend runs on the new schema: every new column is
  nullable or has a default, and no old check gets narrower. Migrations are never undone.
  - Left behind by a rollback: a booking's request for a barber is kept but not shown; chat tickets show as ordinary
    app tickets; a ticket from someone without an email has no address for the old code's emails (it is answered in
    the app).
- **Migrations:** V251-V252 choose a barber; V253-V254 salon category and staff number; V255-V257 support chat and voice
  messages. Yearly income, city search and Google need none. No CHECK list is rewritten twice.

## 1. Support chat

One conversation per person, the same in both apps. It is a view over the helpdesk's tickets: the messages of all their
requests, in order. Nobody picks or sees a "ticket" to write; the backend finds the right one.

### `GET /api/v1/helpdesk/chat?before=&after=`
- No parameter: the newest 30 messages. `before=<seq>`: the 30 before it. `after=<seq>`: the (at most 100) after it, for
  a screen that stays open: a few already given can come again, so keep each `seq` once. Not both (400 `VALIDATION_FAILED`).
- 200 `{messages: [...], hasMore, request}`; messages oldest first. Nobody wrote yet: `{messages: [], hasMore: false,
  request: null}`.
- A message: `{seq, fromSupport, supportName, body, at, files, requestNumber, topic, visit}`.
  - `files`: as today's `MessageFile` (`id, contentType, sizeBytes, name, url, downloadUrl, removed`) with
    `durationSeconds`, set for a voice message only. Its `contentType` is `audio/webm`, `audio/ogg`, `audio/mp4` or
    `audio/aac`. A voice message alone has an empty `body`.
  - `topic`: `BOOKING`, `SALON_PROBLEM`, `OTHER` or null. `visit`: `{bookingId, bookingNo, salonId, salonName,
    startsAt}` or null.
- `request`: the current one, `{id, number, status, dueBy, resolvedAt, writingReopens}`. `writingReopens`: resolved less
  than 7 days ago, so the next message opens it again; later the next message starts a new one.

### `POST /api/v1/helpdesk/chat/messages`
Body: `{app, clientMessageId, message?, fileIds?, topic?, bookingId?, about?}`
- `app`: `CUSTOMER` or `PARTNER`. `clientMessageId`: a new UUID per message, the same one when retrying.
- `message`: up to 5,000 characters; may be left out with at least one file. `fileIds`: at most 5.
- `topic`: the quick choice tapped. `bookingId`: one of the caller's own bookings, with `BOOKING` or `SALON_PROBLEM`, from
  the customer app only.
- 201 `{outcome, request, message}`; `outcome`: `STARTED`, `ADDED` or `REOPENED`. The same `clientMessageId` again answers
  200 with the message already saved and `outcome: REPEATED`, whatever else the body says.
- No email and no name are needed. With a verified email the acknowledgement is emailed as today.

| Status | Code | When |
| --- | --- | --- |
| 400 | `VALIDATION_FAILED` | nothing written and no file; too long; `bookingId` without a topic for it, or from the partner app; a bad `about` |
| 400 | `FILE_NOT_FOUND` | a file not theirs, or deleted after a day unsent |
| 404 | `BOOKING_NOT_FOUND` | not the caller's booking (the same answer whether or not it exists) |
| 409 | `FILE_ALREADY_SENT` | a file that went with another message |
| 429 | `TOO_MANY_MESSAGES` | over 60 messages an hour; `Retry-After` |

**Which request a message goes to**, decided under the person's lock, so two phones or a double tap never start two: the
newest open request written in an app; else the newest resolved within 7 days, opened again; else a new one.

### `POST /api/v1/files/ticket/voice`
Multipart `file`. 201 with the same answer as `POST /files/ticket`, plus `durationSeconds`.
- At most 5 MB and 3 minutes. The type and the length are read from the file itself: WebM/Opus and Ogg/Opus (Android),
  MP4/AAC (iPhone) and bare AAC (some Android recorders). A file with a video track is refused.
- 400 `EMPTY_FILE`, `UNSUPPORTED_FILE_TYPE`; 413 `FILE_TOO_LARGE`, `VOICE_TOO_LONG`; 429 `TOO_MANY_UPLOADS` (the existing
  30 files a person a day, voice included).
- Not sent within a day: deleted, as every ticket file. Sent: kept as long as the request's other files.

### Email to support
A new email to support@clozest.in makes no ticket and gets no automatic answer: the team reads it in the mailbox. A
reply to one of our own emails (its `[CLZ-…]` in the subject, from the request's address) still goes into that request,
marked "sender not proven" as today when Cloudflare couldn't check it. `POST /helpdesk/inbound` answers the email worker
`IGNORED` for every other email; the worker needs no change. "New ticket by hand" in admin stays.

### Older apps
`/helpdesk/tickets...` stays exactly as it is; what is written there shows in the chat and the other way round.

## 2. Choose a barber

### `GET /api/v1/salons/{id}/barbers?services=a,b`
200 `{choose, barbers: [{id, name, photoUrl, bestAt: [{serviceId, name}]}]}`: the working barbers who do **all** the chosen
services. `choose` is false with fewer than two working barbers in the salon: the app shows no choice. 404
`SALON_NOT_FOUND`; 400 `VALIDATION_FAILED`; 409 `NO_BARBER_FOR_SERVICES`; 429 `TOO_MANY_REQUESTS`
(counted with the other salon reads, 60 a minute).

### `GET /api/v1/salons/{id}/availability?...&staffId=`
With `staffId`: only his free times, and `days` coloured for him. Without: any barber, as today. 409
`BARBER_NOT_AVAILABLE` when he no longer works there or doesn't do all the services.

### `POST /api/v1/bookings`
New optional `staffId`. Left out or null: any barber, as today.
- With it, only he is tried. Taken: 409 `SLOT_TAKEN`, `details.nearest` = his nearest free times, and
  `details.anyBarberFree` = whether another barber is free at the time asked ("Any barber" offer).
- 409 `BARBER_NOT_AVAILABLE`: switched off, or doesn't do the services any more. Nothing is booked.
- The same `Idempotency-Key` with another `staffId` is another booking: 409 `IDEMPOTENCY_KEY_REUSED`.

**Two people, one barber, one moment:** his row is locked, then the database's `ex_appointments_no_overlap` decides. One
booking is saved; the other gets `SLOT_TAKEN`. A requested barber is never silently swapped.

### `POST /api/v1/bookings/{id}/reschedule`
New optional `staffId`, with the same two 409s. Left out: the barber it is with now when free, else another (as today);
if it lands with someone else the request is dropped, because the customer chose the time over him.

### What bookings show
- Customer (`BookingView`): `barber {id, name, photoUrl}` (the one it is with now), `requestedBarber {id, name}` or null,
  and `barberChanged`: they asked for someone and it is now with another.
- Salon (`AppointmentView`): `requestedStaffId` (null: any barber) and `requestedStaffName`.
- `POST /salon/appointments/{id}/reassign` works as today; the request stays recorded. A customer who asked for a barber
  gets `BOOKING_YOUR_BARBER_CHANGED` ("You asked for Raju at …. Your booking on … is now with Suresh. You can keep it,
  move it or cancel it."); everyone else gets today's `BOOKING_BARBER_CHANGED`.
- A late cancel after the salon changed the requested barber gives no strike.

### "Best at"
`PUT /api/v1/salon/staff/{id}/best-at {version, serviceIds}`, owner only. 0 to 3 services, each active and done by him; the list
replaces the one before. 400 `VALIDATION_FAILED`, 403 `OWNER_ONLY`, 404
`STAFF_NOT_FOUND`, 409 `STAFF_CHANGED` (an old `version`). The barber answers gain `bestAt: [serviceId]`.
Switching a service off, removing it, or taking it from him removes it from his "Best at" in the same transaction.

## 3. WhatsApp to walk-ins, through MSG91 (contract only)

Starts after a live test message has worked. Built beside today's `WhatsAppProvider`, so `WalkInWhatsApp` and the send
queue stay.

### Sender: `Msg91WhatsApp implements WhatsAppProvider`
- `WHATSAPP_PROVIDER` = `cloud` (today's class, the default) or `msg91`. `WHATSAPP_INTEGRATED_NUMBER`,
  `WHATSAPP_AUTH_VALUE` (secret). Names only; values are set in Railway.
- Template: `POST https://control.msg91.com/api/v5/whatsapp/whatsapp-outbound-message/bulk/`, a JSON body, never a query
  string (numbers must not end up in web addresses or logs). One number per call, with our message id as `crqid`.
- 2xx with `hasError` is a refusal. No answer, 502, 504 or 2xx without `request_id`: `UNKNOWN`, never sent again.
  MSG91 accepting a message is not "sent": the status comes by webhook.

### Delivery webhook: `POST /api/v1/webhooks/msg91/whatsapp`
- No sign-in. The header `X-Clozest-Webhook-Secret` is compared in constant time; wrong or missing: 403 and nothing
  saved. Right: 200 at once, the event kept once (its id is the key) and handled afterwards. An unknown event or another
  number: 200, ignored. MSG91 pauses a webhook that answers 4xx, so a genuine event never gets one.
- A status moves a message forward only (`SENT`, `DELIVERED`, `READ`, or `FAILED` with a code). One that arrives before
  our own send is recorded waits for it.
- An incoming message is read for STOP and START only (today's word lists). Anything else is dropped, never stored and
  never a ticket: the team reads it in WhatsApp.

### The messages
| Kind | Template | Values | First message's links |
| --- | --- | --- | --- |
| Thank you, after the first completed visit | `clozest_thank_you` | salon, salon code | none: the link carries the code |
| Time for your next visit | `clozest_come_back_a` (b, c later) | service, salon, salon code | none |
| Birthday | to be named | name, salon | none |

Today's first-message forms with two extra links (`WalkInWhatsApp` lines 552-558) go, and so do the `_FIRST` templates. The
exact order of the values is taken from the approved templates when the code is written.

**The 1-hour reminder goes:** `queueKeptTime`, `remindersFor`, `Kind.REMINDER`; `whatsAppReminderAt` stays in the answers,
always null, so older partner apps show no line. Rows waiting at deploy end `SKIPPED`/`RETIRED`.

**The yes:** a new version of the tick's words that covers "a thank-you after a visit". Yeses under `V1` and `2026-12-17`
keep what they covered and never get a thank-you.

### Send to all
- `GET /api/v1/salon/whatsapp/due?after=`: who can be reminded: `{count, wordings: [{key, text}], items: [{id, name,
  service, lastVisitOn}], next}`, 50 a page. Only numbers without an account, with a yes, not stopped, not reminded for
  that visit. Owner only; Grow and Pro (409 `PLAN_FEATURE`).
- `POST /api/v1/salon/whatsapp/due/send {wording, requestId}`: 202 `{queued, skipped: [{reason, count}]}`. One batch per
  `requestId` (a double tap answers the first one's). One open batch per salon: 409 `SEND_IN_PROGRESS`. The list is
  worked out again under the salon's lock, never taken from the app.
- Every message is checked again as it goes (STOP, the yes, the plan, the salon's month). No free text anywhere.

### Limits
- Per salon and month as today: Grow and the trial 150, Pro 300.
- **One daily count for all salons:** `WHATSAPP_DAILY_PEOPLE` (250), one row per India day, counted with one conditional
  UPDATE in the transaction that claims the message, so two servers can't pass it together. It counts different people,
  as Meta does. Order when it is short: birthdays, thank-yous, then next-visit batches, oldest first. What doesn't fit
  waits for the next day, at most 3 days, then `SKIPPED`/`TOO_LATE`.

## 4. Extra messages (contract only, not sold yet)

- `GET /api/v1/salon/whatsapp/packs`: `{available, pack: {messages: 100, pricePaise: 14900}, left}`. `available` is false
  until we switch selling on at Meta's 2,000 a day, and on Start.
- Buying: a one-time Razorpay order, or Google Play in the Play Store app. Counted once per payment id, used after the
  month's own messages. Open: whether unused ones expire, and refunds (Neha and Pooja).

## 5. Salon sign-up

### Category and staff number (build)
On `POST /api/v1/shops` and `PATCH /api/v1/shops/me`, both optional, a salon only (ignored for a kirana):
- `category`: `MENS_SALON`, `BEAUTY_PARLOUR`, `UNISEX_SALON`, `SPA_WELLNESS`, `OTHER`.
- `staffCount`: `FROM_1_TO_2`, `FROM_3_TO_5`, `FROM_6_TO_10`, `OVER_10`.

`GET /shops/me`, the admin's shop, the customer's salon card and page gain `category`; the owner's and admin's answers
gain `staffCount` too (customers never see it). Changing either needs no code and no new check. An unknown value: 400.
**Filter:** `GET /api/v1/salons?category=MENS_SALON&category=UNISEX_SALON`. A salon without a category is left out while a
filter is on. Today's salons have none until their owners pick one.

### Level (contract only)
`level`, the same shape as `category`, owner-set, with `GET /salons?level=`. Its values wait for the names. Nullable.

### Photos, video and no licence (contract only, until the design is approved)
- `PUT /shops/me/photos`: `shopPhotoFileId` is the front photo; new `insidePhotoFileIds`, 2 to 6, in order, each shown to
  customers (`insidePhotoUrls` on the salon's page). The video stays for our team only.
- Live camera only is an app rule: the server can't prove where a photo came from. New photos and videos carry
  `capturedLive: true`; a person still looks at each. The on-phone dark and blur checks are guidance, not proof.
- Submit then needs the front photo, 2 inside photos and the video. Older partner apps, which can't send inside photos,
  get 409 `PHOTOS_REQUIRED`, so this rule starts only with the app update rule set.
- No licence: `registration-document` endpoints answer as today for old apps but nothing asks for it; `registered` is
  false and `licensedUntil` null on every salon, so an old customer app shows no badge. The check job and its alerts
  stop. Documents already stored are deleted after the policy text is approved. **A kirana's licences stay.**
- No field visits: `PENDING_VISIT` stays in the database (a rename would break old apps) and is worded "being checked".

## 6. Continue with Google (the customer's email)

It proves an email for the person already signed in with their phone. It never signs anyone in.
- `POST /api/v1/auth/email/google/start`: 200 `{nonce, expiresAt}`. One use, 10 minutes, for this person only. 503
  `GOOGLE_SIGN_IN_OFF` while `GOOGLE_SIGN_IN_CLIENT_IDS` isn't set.
- `POST /api/v1/auth/email/google {idToken, phoneCode?}`: 200 with the person, as `/auth/email/verify`.

Checked on the server: RS256 with one of Google's keys; `iss` Google; `aud` one of our client ids; `exp` ahead (60 s
skew); `nonce` the one given to this person, then used up; `email_verified` true; and Google is the authority for the
address (`@gmail.com`, or a Workspace `hd`). The address then goes through the same steps as an emailed code: an admin's
own-email rule, a phone code to replace a verified one, the security log, `EMAIL_ADDED` to the devices.

| Status | Code | When |
| --- | --- | --- |
| 400 | `GOOGLE_TOKEN_INVALID` | any check fails, or the nonce was used, ran out or is someone else's (one answer for all) |
| 400 | `GOOGLE_EMAIL_NOT_PROVEN` | a real Google account whose address isn't Google's to vouch for: use the emailed code |
| 403 | `PHONE_CODE_REQUIRED` | replacing a verified email without `phoneCode` |
| 409 | `EMAIL_IN_USE` | another account has it |
| 429 | `TOO_MANY_REQUESTS` | over 20 calls an hour, both endpoints together |
| 503 | `GOOGLE_SIGN_IN_OFF`, `SERVICE_BUSY` | not set up; Redis or Google's keys don't answer |

The typed email and code stay. The token and the address are never logged.

## 7. Salon names over the whole city

`GET /api/v1/salons?q=` as today, and no new field. A salon is found when it is within 2 km and its name **or** a service
matches, or when it is in the customer's **city** and its **name** matches. One list, nearest first, the same pages.
- **City:** the customer's point gives the nearest India Post pincode with a trusted position (within 50 km); that
  pincode's district gives the city (`india_city_districts`: Hyderabad is Hyderabad, Medchal Malkajgiri, Ranga Reddy and
  Sangareddy), or the district itself where no city is listed. A salon is in it by its own pincode. The city an owner
  typed is never used (spellings differ).
- No city found: 2 km only, as before. Without `q`: unchanged. The search limit (30 a minute) covers it.

## 8. Yearly income

`GET /api/v1/salon/dashboard/income-year?year=2026`, owner only, Pro only (409 `PLAN_FEATURE`, the trial included in Pro).
200 `{year, thisYear, earliestYear, totalPaise, months: [{month, paise, soFar, beforeApproval}], readAt}`: 12 months for a
past year, up to this month for this one.
- The monthly view's own rule: booked prices of completed visits, placed by their start, India time; the same query, so
  the two can't disagree.
- `year`: from the year of approval, at most 5 back, to this year; else 400. 403 `NOT_ALLOWED` for anyone but the owner.
  429 as the Dashboard (one count). 503 `SERVICE_BUSY` when the server's heavy reads are taken. Kept 5 minutes.
- A year is January to December.
