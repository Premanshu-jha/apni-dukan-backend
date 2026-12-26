# Round 2026-12: the API contract

Status: **ready for review** by Siddharth (database) and Nikhil (security). Base: main `4f15cf2`. Migrations start at
V251, new files only. What each rule change touches, in all five repos: `trace.md`.

Every endpoint needs a signed-in person unless it says otherwise. Errors have the usual shape
`{code, message, details}`.

| # | Plan item | This round's backend |
| --- | --- | --- |
| 1 | Support chat | build |
| 2 | Choose a barber, "Best at" | build |
| 3 | WhatsApp through MSG91 | build: the thank-you only (`clozest_thank_you` sent live from MSG91's dashboard on 21 Dec) |
| 4 | Extra messages | contract only: not sold before Meta's 2,000 a day |
| 5 | Salon sign-up | category, staff number, level and brand, photos one by one, no licence, filters and their count: build |
| 6 | Continue with Google | build (off until its client ids are set) |
| 7 | Salon names over the whole city | build |
| 8 | Yearly income | build |
| 9 | Notifications on the admin website | build |

## 0. Old apps, rollout and rollback

- **Old apps keep working unchanged:** every new request field is optional, every answer only gains fields, and no
  endpoint goes. What an old app sends means what it meant before.
- **The backend refuses unknown JSON fields**, so a new app against the old backend gets 400. Order: 1. backend (its
  migrations run at start), health checked; 2. admin; 3. partner and customer apps; 4. websites and policy texts.
- **Rollback:** the backend alone (with the admin website first, see below). Apps already installed on phones can't be
  rolled back, so these are the known costs while the old backend runs, until it comes forward again:
  - **The partner app's number lookup** (`POST /salon/walk-ins/number`) sends `waWords`, which the old backend refuses (400):
    every lookup shows an error line and no WhatsApp tick. The walk-in can still be added, without the tick (no thank-you).
  - **The in-app support chat** (`/helpdesk/chat/...`) answers 404 on the old backend: no chat in either app until the new
    backend is back (what each app shows then is the apps' own handling of a 404). Email and WhatsApp to support make
    tickets again meanwhile (below).
  - Anything else a new app sends to a new field is refused the same way (400): roll back only for a fault the backend
    can't be fixed forward for.

  The old backend runs on the new schema: every new column is nullable or has a default, and no old check gets narrower.
  Migrations are never undone.
  - While an old server runs (during the deploy, or after a rollback) it doesn't know `requested_staff_id`: when the customer
    moves such a booking and it lands with another barber, the old request stays on it. Afterwards that booking shows "asked
    for Raju, with Suresh" though the salon gave nothing away, and its cancel isn't counted as late. Nothing is lost and
    nobody is charged; it ends with the visit. An old server also sends the usual "Your barber changed" message.
  - Left behind by a rollback: a booking's request for a barber is kept but not shown; chat tickets show as ordinary
    app tickets; a ticket from someone without an email has no address for the old code's emails (it is answered in
    the app).
  - **Before a rollback, cancel the team's waiting notifications** (the old code doesn't know the admin website's browsers, and
    would send them to the same person's own customer app): `UPDATE notification_jobs SET status = 'CANCELLED', finished_at = now() WHERE type
    LIKE 'TEAM!_%' ESCAPE '!' AND status = 'PENDING';`. Run it **twice**: just
    before the rollback (an old server may start while a new one still runs), and again once the new servers have stopped (they
    may have added more).
  - Left behind by a rollback of the sign-up part: levels, brands and photo states stay in their tables, unseen. The old code shows
    a salon's front photo as the shop's own column says, which is the newest one the owner sent, even if our team hasn't looked at
    it yet; and it asks a new salon for a trade licence again (optional there, as before). **Order for a rollback: the admin website
    first, then the backend**, as the old admin can't send `sameOwner`.
  - "Best at" ticks stay in the database, unseen. The old code doesn't know the rule that a service switched off leaves the
    list, so after coming back an owner may find a tick on a service he switched off and on meanwhile; he unticks it.
  - The worker's new `X-Helpdesk-Copy-Failed` header is ignored by the old backend: no alert, the sender still tries again.
- **Email and WhatsApp to support, from the moment the backend is live:** neither makes a ticket and nobody gets an
  acknowledgement, so **a named person reads the support mailbox and the WhatsApp number every day** (who, and the words the
  apps and websites use about it, is being settled with Deepak and Pooja). Only a reply to one of our own emails still reaches
  its ticket. After a rollback both make tickets and get acknowledgements again, from then on: what came in between is only in
  the mailbox and on the phone.
- **Complaints are resolved within 7 days, not 15** (settled 19 Dec; the IT Rules since 20 Feb 2026). The day is worked out when a
  ticket is read, so from go-live every ticket not resolved gets the new day, older ones too. What the admin sees that day:
  - tickets 5 to 7 days old move into **Due soon**, those over 7 days into **Overdue**, and the counts jump. Nothing else about
    them changes; a person goes through Overdue first;
  - whoever turned notifications on gets "A ticket is due" for each of theirs past day 5 (over three: one notification);
  - a customer told "by 3 January" in an earlier email sees the earlier day in the app. No new email is sent about it.
  - Dates already written in a ticket's history stay as they were. A rollback brings the 15 days back.
  - "Delete without the app" stays 15 days: that is our promise about deletions, not complaints.
- **Migrations:** V251-V254 choose a barber (the column, its key and the checks apart, so none waits for a booking being made);
  V255-V256 salon category and staff number; V257-V259 support chat and voice messages; V260 the team's notifications; V261-V262
  how far the chat was read, and an index for its lines; V263-V266 level and brands, the photos one by one (the shop's columns, the
  two tables, then their keys and checks validated, then two indexes built `CONCURRENTLY`); V267-V269 the walk-in queue's new
  kinds and status and the walk-in rating columns (checks NOT VALID, then validated, then indexes `CONCURRENTLY`); V270 ends the
  waiting reminders, come-backs and birthdays on WhatsApp (SKIPPED, RETIRED) and erases walk-ins' birthdays; V271 the salons'
  own lines; V272-V274 WhatsApp through MSG91 (the day's people, delivery reports, webhook events, words, user ids, pauses; the
  new check NOT VALID then validated, the index `CONCURRENTLY`). Yearly income, city search and Google need none.
  The whatsapp_messages status list is rewritten twice, on this one branch: V267 (UNKNOWN, IN_APP) and V278 (READY); V278's
  list (`WAITING, READY, SENDING, SENT, SKIPPED, FAILED, CANCELLED, UNKNOWN, IN_APP`) is the current one, and every value of
  V267's stays. No other CHECK list is rewritten twice.
  - Rollback after V270: the old code would queue WhatsApp reminders, come-backs and birthdays again (none goes while WhatsApp
    isn't live), and shows the 150/300 caps. The erased birthdays don't come back. Roll back only before WhatsApp is live.

- **The walk-in queue during the switch and after a rollback (V278):** this code writes waiting messages as `READY`, which a
  server from before this round never claims (it claims only `WAITING`, and would skip this round's kinds, `THANK_YOU`,
  `APP_WISH` and in-app `COME_BACK`, for good). This code takes both. After a rollback, the old code leaves `READY` rows alone;
  rolling forward again sends them, or drops them by their own rules (a thank-you 3 days after it was queued). Walk-in
  birthdays an old server writes meanwhile are erased by the hourly retention (V270 erased the rest).
- **After a rollback, once the new servers have stopped:** a claim one of them held but hadn't sent would be moved to
  WAITING by the old code (which doesn't know READY) and skipped for good. Put it back first:
  `UPDATE whatsapp_messages SET status = 'READY', claimed_at = NULL WHERE status = 'SENDING' AND asked_at IS NULL AND kind IN
  ('THANK_YOU', 'APP_WISH', 'COME_BACK');` (at most one message per server).
- **Older partner apps:** `POST /salon/walk-ins/number` offers the tick (`available: true`) only when the request carries
  `waWords: "2026-12-21"`; the live app sends none and so shows no tick (its words promise reminders that no longer go).
  **The partner app must send `waWords` with this request.**
- **V275-V281:** the thank-you's lasting mark, the safety brake's holds and its index, the `READY` status (NOT VALID, then
  validated, then an index `CONCURRENTLY`), and the day slots of deleted numbers.

## 1. Support chat

One conversation per person, the same in both apps. It is a view over the helpdesk's tickets: the messages of all their
requests, in order. Nobody picks or sees a "ticket" to write; the backend finds the right one.

### `GET /api/v1/helpdesk/chat?before=&after=`
- No parameter: the newest 30 messages. `before=<seq>`: the 30 before it. `after=<seq>`: the (at most 100) after it, for
  a screen that stays open: a few already given can come again, so keep each `seq` once. Not both (400 `VALIDATION_FAILED`).
- 200 `{messages: [...], hasMore, request, events: [...]}`; messages oldest first. Nobody wrote yet: `{messages: [], hasMore: false,
  request: null, events: []}`.
- A message: `{seq, fromSupport, supportName, body, at, files, requestNumber, topic, visit, seen}`.
  - `seen`: on their own messages, true once support has opened the request after it was written (the read mark there is
    today). Only yes or no, never who or when. False on ours.
  - `files`: as today's `MessageFile` (`id, contentType, sizeBytes, name, url, downloadUrl, removed`) with
    `durationSeconds`, set for a voice message only. Its `contentType` is `audio/webm`, `audio/ogg`, `audio/mp4` or
    `audio/aac`. A voice message alone has an empty `body`.
  - `topic`: `BOOKING`, `SALON_PROBLEM`, `MY_SALON`, `OTHER` or null. `visit`: `{bookingId, bookingNo, salonId, salonName,
    startsAt, status, barberName, bookedAt, startedAt, finishedAt}` or null; `startedAt` null until it was started, `finishedAt`
    until it was completed. The admin's ticket shows the same, **and `salonPhone`** (the salon owner's phone, for support to call; null
    if he deleted his account). The customer's own messages never have it (null).
- `request`: the current one, `{id, number, status, dueBy, resolvedAt, writingReopens}`. `writingReopens`: resolved less
  than 7 days ago, so the next message opens it again; later the next message starts a new one.

- `events`: the lines between these messages, oldest first: `{id, type, number, at, beforeSeq}`. `type`: `SOLVED`, `REOPENED` or
  `NEW_REQUEST` (the very first request has none); `number`: "CLZ-1042"; `beforeSeq`: the message it stands above, null: below
  the newest. With `after=` one can come again, then with its new place: the same `id` replaces the earlier. Because both
  apps show one conversation, `number` is all a line needs to say which request it means.

### `GET /api/v1/helpdesk/chat/state` and `PUT /api/v1/helpdesk/chat/read`
- `GET`: the chat in short, for the home page: `{unread, readSeq, lastReply, request}`. `unread`: our answers they haven't read,
  counted to 100 (show "99+"). `readSeq`: the "New" line stands above our first answer after it. `lastReply`: `{seq, supportName,
  preview, at, hasFiles}` or null; `preview` is at most 120 characters, empty for files alone.
- `PUT {seq}`: they have seen everything up to this message. Answers the same. It never moves back, and never past their newest
  message. Writing a message counts as having read what came before it. The same on all their phones, and in both apps.
- Someone who never said it: only answers of the last 7 days after their own last message count.
- Both count in the 120 calls a minute. Ask when the app opens or comes back, not on a timer.

### `POST /api/v1/helpdesk/chat/messages`
Body: `{app, clientMessageId, message?, fileIds?, topic?, bookingId?, about?}`
- `app`: `CUSTOMER` or `PARTNER`. `clientMessageId`: a new UUID per message, the same one when retrying.
- `message`: up to 5,000 characters; may be left out with at least one file. `fileIds`: at most 5.
- `topic`: the quick choice tapped. Customer app: `BOOKING` ("My booking"), `SALON_PROBLEM`, `OTHER`. Partner app: `BOOKING`
  ("A booking"), `MY_SALON` ("My salon or plan"), `OTHER`. The other app's own choice: 400. `bookingId`: one of the caller's own bookings, with `BOOKING` or `SALON_PROBLEM`, from
  the customer app only; or a walk-in visit the caller's account was asked to rate (`walk_in_follow_ups.prompt_to`, as
  "How was your visit?" below), for that account only. Such a visit's `visit` has `bookingNo: null` (walk-ins have none); the
  rest as a booking's.
- 201 `{outcome, request, message}`; `outcome`: `STARTED`, `ADDED` or `REOPENED`. The same `clientMessageId` again answers
  200 with the message already saved and `outcome: REPEATED`, whatever else the body says.
- No email and no name are needed. With a verified email the acknowledgement is emailed as today.

| Status | Code | When |
| --- | --- | --- |
| 400 | `VALIDATION_FAILED` | nothing written and no file; too long; the other app's `topic`; `bookingId` without a topic for it, or from the partner app; a bad `about` |
| 400 | `FILE_NOT_FOUND` | a file not theirs, or deleted after a day unsent |
| 404 | `BOOKING_NOT_FOUND` | not the caller's booking, nor a walk-in visit their account was asked to rate (the same answer whether or not it exists) |
| 409 | `FILE_ALREADY_SENT` | a file that went with another message |
| 503 | `SERVICE_BUSY` | the database is too busy to take it now; `Retry-After` (the apps' outboxes try again) |
| 429 | `TOO_MANY_MESSAGES` | over 60 messages an hour, or 150 in 24 hours (100 without a verified email); `Retry-After` |
| 429 | `TOO_MANY_REQUESTS` | over 120 calls a minute, reading and writing together; `Retry-After`. While Redis doesn't answer nobody is refused (the messages' limits are the database's) |

**Which request a message goes to**, decided under the person's lock, so two phones or a double tap never start two: the
newest open request written in an app; else the newest resolved within 7 days, opened again; else a new one.

### `POST /api/v1/files/ticket/voice`
Multipart `file`. 201 with the same answer as `POST /files/ticket`, plus `durationSeconds`.
- At most 5 MB and 3 minutes. The type and the length are read from the file itself: WebM/Opus and Ogg/Opus (Android),
  MP4/AAC (iPhone) and bare AAC (some Android recorders). A file with a video track is refused.
- 400 `EMPTY_FILE`, `UNSUPPORTED_FILE_TYPE`; 413 `FILE_TOO_LARGE`, `VOICE_TOO_LONG`; 429 `TOO_MANY_UPLOADS` (the existing
  30 files a person a day, voice included).
- The file must be whole, with nothing after the recording's own end. That isn't proof that nothing else is inside it: a
  container may hold parts every player skips. So we never open it, and serve it only as the sound type we read. What a phone writes beside the sound (an MP4's
  place and phone name) is blanked before it is stored.
- 409 `FILES_FULL`, on every ticket upload (files, voice, video): one person has 500 MB stored with us, 150 MB without a
  verified email. Older apps show our sentence.
- File names lose hidden characters and those that turn the direction of the text.
- Not sent within a day: deleted, as every ticket file. Sent: kept as long as the request's other files.

### Email to support
**Changed on 26 Dec 2026 (V316):** a person's new email makes a ticket and gets one automatic reply again; see "Support chat" in the README. What follows is how it
was in this round.

A new email to support@clozest.in makes no ticket and gets no automatic answer: the team reads it in the mailbox. A
reply to one of our own emails still goes into that request: its `[CLZ-…]` in the subject, its sender proven by Cloudflare,
and the request's own account by its verified email (on a request with no account: its address). This is checked before any
file is stored. A message to our WhatsApp number makes no ticket either (STOP and START as today). `POST /helpdesk/inbound` answers the email worker
`IGNORED` for every other email. "New ticket by hand" in admin stays.
- **The mailbox is the only place most emails are, so none may be lost there.** Before: when the copy to the mailbox failed the
  worker wrote a line in its log and let the email go. Now it still hands it to the backend, then fails on purpose: Cloudflare
  answers "try again later" and the sender's mail server does, usually for a few days, and tells the sender if it never works. A
  reply that reached its ticket the first time is not added twice. The backend is told (`X-Helpdesk-Copy-Failed: 1`) and alerts
  the super admins by email and on the admin website, at most once an hour: that one email's copy failed. From 3 different
  emails within an hour, also once, the stronger words: support emails aren't reaching the inbox. The same email tried again
  counts once.
- **The worker is put live by hand** in Cloudflare (`support-email-worker/`), after the backend. Until then it loses as before.
- An email over 1 MB that names a ticket is read whole before its sender is known, so at most 10 an hour are read for one
  ticket. Past that it isn't read and goes on no ticket: it is in the mailbox.

### The admin's ticket
`GET /api/v1/admin/tickets/{id}` now gives the **newest 100** messages and `olderMessages` (true: there are more); `GET
/api/v1/admin/tickets/{id}/messages?before=<the first one's seq>` gives 100 older ones: `{messages, olderMessages}`. Until the
admin website has its "Show older messages" button, it shows the newest 100. "My requests" in older apps shows the newest 500.

### Older apps
`/helpdesk/tickets...` stays as it is; what is written there shows in the chat and the other way round. Two limits are shared
with the chat, with codes the live apps know: a day's messages (429 `TOO_MANY_MESSAGES`, `Retry-After`; their own 20 an hour
stays), and the 120 calls a minute when one request is opened (429 `TOO_MANY_REQUESTS`).

## 2. Choose a barber

### `GET /api/v1/salons/{id}/barbers?services=a,b&date=2026-12-20`
200 `{choose, barbers: [{id, name, photoUrl, bestAt: [{serviceId, name}], freeThatDay}]}`. `date` is optional: with it
`freeThatDay` says whether he has any free time for these services that day (400 `OUTSIDE_WINDOW` for a day that can't be
booked); without it, null. In `barbers`: the working barbers who do **all** the chosen
services. `choose` is false with fewer than two working barbers in the salon: the app shows no choice. 404
`SALON_NOT_FOUND`; 400 `VALIDATION_FAILED`; 409 `NO_BARBER_FOR_SERVICES`; 429 `TOO_MANY_REQUESTS`
(counted with the other salon reads, 60 a minute; and 200 lists of barbers a day per person: they are people's names and
faces).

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

### `POST /api/v1/bookings/{id}/keep-barber {barberId}`
"Keep it", after the salon gave the booking to another barber; `barberId` is the one shown. 200 with the booking,
`barberChanged` false. Again: the same. 409 `BARBER_CHANGED` when it is with yet another one by now: read it again. Given on
once more, they are asked once more. A "Keep" ends as soon as the booking goes to another barber or they ask for
another, also when it later comes back to the one they kept. After "Keep" the ordinary rule for a late cancel counts again
(decided).

### "Tell me if an earlier slot opens"
A booking that asked for a barber (or kept the one it was given) is told of **his** freed times only, also when another barber
was free then. Moving to it, the app sends his `staffId`. Any other booking: as today.

### What bookings show
- Customer (`BookingView`): `barber {id, name, photoUrl}` (the one it is with now), `requestedBarber {id, name}` or null,
  and `barberChanged`: they asked for someone, it is now with another, and they haven't said they keep it. `salonPhotoUrl`: the
  salon's photo or null.
- Salon (`AppointmentView`): `requestedStaffId` (null: any barber) and `requestedStaffName`.
- `POST /salon/appointments/{id}/reassign` works as today; the request stays recorded. A customer who asked for a barber
  gets `BOOKING_YOUR_BARBER_CHANGED` ("You asked for Raju at …. Your booking on … is now with Suresh. You can keep it,
  move it or cancel it."); everyone else gets today's `BOOKING_BARBER_CHANGED`.
- A late cancel after the salon changed the requested barber gives no strike.

### "Best at"
`PUT /api/v1/salon/staff/{id}/best-at {version, serviceIds}`, owner only. 0 to 3 services, each active and done by him; the list
replaces the one before. 400 `VALIDATION_FAILED`, 403 `OWNER_ONLY`, 404
`STAFF_NOT_FOUND`, 409 `STAFF_CHANGED` (an old `version`: the app reads him again and shows the list as it is now). The barber answers gain `bestAt: [serviceId]`.
Switching a service off, removing it, or taking it from him removes it from his "Best at" in the same transaction.

## 3. WhatsApp to walk-ins: the thank-you only (built), through MSG91

Decided 21 Dec 2026 (Premanshu): **the only WhatsApp message to walk-ins is one thank-you**, to bring them into the app.
Come-back reminders and birthday wishes go **only in the app**, to app customers (a walk-in whose number has a Clozest account
included). No feature is removed; the channel changes. `WalkInWhatsApp`, its queue (`whatsapp_messages`, one message per
`(kind, ref_id)`), its checks just before each send, and STOP/START stay.

### The thank-you (`THANK_YOU`, built)
- **Every plan**, Start and the trial included. Template `clozest_thank_you`: {1} salon, {2} the salon's link code (`shops.link_code`, in
  `https://clozest.in/?from={{2}}`; our website takes it to `/s/<link code>`. Its number, `shops.shop_code`, for a code without a
  letter, and in messages sent before 25 Dec 2026: the home page). It carries
  the notice line ("You get this because you said yes at the salon. Privacy: https://clozest.in/privacy") and "Reply STOP to
  stop", so it has no first-message form.
- Queued when a walk-in with a number is added under a yes in **the words of 21 Dec 2026** (`waWords: "2026-12-21"`). It goes
  **when the services end**: the start plus the services' total length; a kept walk-in started late or early follows its real
  start; Finish (`POST /salon/appointments/{id}/finish`) sends it at once. The job looks every 30 seconds.
- Not sent: a cancelled or no-show visit (`CHANGED`), a number with a Clozest account (`HAS_APP`: that account is asked "How
  was your visit?" instead), a number this salon thanked before, ever (`ALREADY_THANKED`), a STOP (`STOPPED`), older words
  (`OLD_WORDS`). Between 10:00 and 21:00 India time; outside them, at the next 10:00. Dropped 3 days after it was queued
  (`TOO_LATE`). One a salon and number at most, under the number's lock.
- **No monthly count**: the 150 and 300 are gone. `GET /salon/whatsapp/month` still answers `{used, cap: 0, month, live}`; the
  plans view's `whatsAppCaps`, `trialWhatsAppCap` and `whatsAppCap` answer 0 for older apps.

### The tick (walk-in form)
- `waWords`: today's words (`CustomerStore.WORDS_CURRENT`, the day they went live: "with a link to this salon's page") or
  `"2026-12-21"` ("a link to book in the Clozest app", an older partner app): the thank-you, under both. A yes keeps the version it
  was given under. An older server refuses today's words (400), so the backend goes live first and the partner app goes back first. `"2026-12-17"` (today's live partner app) is still accepted and
  kept, but covers nothing that goes on WhatsApp now; none or `"V1"` with a new yes: 400.
- `POST /salon/walk-ins/number`: `available` is true on every plan once WhatsApp is set up; `capUsedUp` and `birthday` always
  null. `whatsApp`: `YES` under either of those words, `YES_OLD_WORDS` under older ones.
- **Walk-ins' birthdays aren't kept** (V270 erased them, DPDP s. 8(7)): `birthdayMonth`/`birthdayDay` on the walk-in are ignored;
  `PUT /salon/customers/{id}/birthday` answers 409 `BIRTHDAY_NOT_KEPT`; the customer's page shows none for a walk-in. App
  customers' own birthdays stay.
- The kept time's 1-hour reminder is gone: `whatsAppReminderAt` is always null.

### In the app: come-back reminders and birthday wishes (built; Grow and Pro)
- A walk-in's come-back goes **in the app** to the account its number has (`COME_BACK`, status `IN_APP`); a number without an
  account gets none. The account must have come-back reminders on (`/me/salon-preferences`), have been made before the
  number's latest walk-in there, and not work in that salon (the rating's guards); the Dashboard's "Clozest reminds" counts the
  same people. Birthday wishes come also from Grow/Pro salons where the account's number had a completed walk-in added after
  the account was made (Premanshu, 21 Dec 2026), in the same day order (2 hours apart, at most 6, latest visited first).
  Such a salon sends the wish but never sees the account's birthday (Customers list, customer page): only salons the account
  booked in the app see it, as before. App customers' own come-backs (`VisitFollowUpJob`) and birthday wishes (`APP_WISH`, `BirthdayJob`) are
  unchanged in what they say.
- **Online customers' come-backs too** (Premanshu, 21 Dec 2026: "reminders and birthdays aren't in Start"): the follow-up job
  queues them in the same queue as in-app `COME_BACK` rows (by the booking), sent under the same rules below. **Grow and Pro
  only, checked when each goes**: a Start salon's (and a trial that ended on Start) end `SKIPPED`/`PLAN`, where before they
  went on every plan by the services' days. The account must still be live, not work there and have come-back reminders on;
  the link opens the salon with that booking's services.
- **One person's day**: come-backs and wishes from several salons go **2 hours apart** (`app.whatsapp.walk-in.gap-hours`), in
  one order, **the salon they visited last first** (walk-ins of the number and bookings of the account; ties: the one queued
  first). Each goes no earlier than its salon's opening that day nor 08:00 India time, before 21:00.
- **Birthday wishes**: only on the day; none from a salon closed that day (`SALON_CLOSED`); at most 6 a day
  (`app.whatsapp.walk-in.wishes-a-day`): the salons visited longest ago are left out (`TOO_MANY_TODAY`); a gap past 21:00 leaves
  it out (`LATE`).
- **Come-back reminders**: on a closed day, or past the day's most (`app.whatsapp.walk-in.come-backs-a-day`, 6) or 21:00, they move
  to the salon's next open day; dropped 7 days after they were due.
- A WhatsApp STOP doesn't stop in-app messages.

### The salon's own line (built)
`GET /api/v1/salon/message-lines` (owner and helpers): `{comeBack, birthday, plan}`, each a string or null; `plan`: the salon's
plan has these messages (Grow, Pro). `PUT /api/v1/salon/message-lines {comeBack?, birthday?}` (owner): a field left out stays,
`""` removes it (on any plan; setting one is Grow and Pro). The line is added only on Grow and Pro, also to online
customers' come-backs. One line, at most 100 characters, any language; 400 `VALIDATION_FAILED` naming the field for a line break, a
hidden or direction-changing character, a link or web or email address, or 6 or more digits; 403 `NOT_ALLOWED`; 409
`PLAN_FEATURE` on Start. It is added after the message's text when **each message goes**, so a change counts for every message
not sent yet. The WhatsApp thank-you stays fixed (Meta's template).

### "How was your visit?" at once (built)
- Online bookings: when the visit ends (its planned end, or Finish), no longer 10 minutes later. 09:00 to 21:00 India time; a
  visit ending later is asked about at 09:00.
- A walk-in whose number has a Clozest account is asked the same, once per visit, and **only that account** may see
  (`GET /bookings/{id}`) and rate it; never move or cancel it. Asked only when the account was made before the walk-in was added,
  doesn't work in the salon, and hasn't rated this salon in the last 30 days, so a salon can't gather ratings by typing numbers
  or asking the same few people again and again. Also not while another request of that account about this salon is open,
  and `POST /bookings/{id}/rating` on a walk-in visit answers 409 `RATED_RECENTLY` when that account rated another visit of
  this salon in the last 30 days (changing the same rating is fine). It counts for the salon like an online booking's rating.

- **The walk-in visit as that account sees it** (`GET /bookings/{id}`, and the answer of `POST /bookings/{id}/rating`): a
  booking's fields, with `bookingNo: null`, `startCode: null`, `canChange` and `canMove` false. `rateUntil`: 14 days after the
  visit ended, **null when that account now works in the salon** (owner, helper or barber), exactly when `POST .../rating`
  answers 409 `OWN_SALON` (worked out from the account looking, as the walk-in has no customer)**, and null when it would
  answer 409 `RATED_RECENTLY`** (that account rated another visit of this salon in the last 30 days). Anyone else: 404 for both;
  `/cancel` and `/reschedule`: 404 for that account too. The support chat may name the visit (`bookingId`, part 1).
- **In that account's own past list** (`GET /me/bookings?when=past`, Ananya's FC7): the walk-in visits it was asked to rate
  are among its past bookings, latest first in the same pages, read-only and with the same answers as above; in nobody
  else's list.

### 250 people in any 24 hours, all salons together (built)
`WHATSAPP_DAILY_PEOPLE` (250), as Meta counts: different people, rolling, not a calendar day. Every template sent outside a
person's 24-hour window shares it. Through MSG91 only the thank-you is a template outside the window (support's WhatsApp and
the STOP/START replies don't go through MSG91), so the thank-yous are what is counted (`WalkInWhatsApp.countPerson`).
- `whatsapp_day_people`: **one row per phone**, `counted_at` and the message that counted it. A phone counted in the last 24
  hours costs nothing more.
- `counted_at` moves forward on **every** message sent to that phone, so a person counts until 24 hours after the last one.
- It is counted in the transaction there is today that decides and marks a message as being asked, not when it is claimed:
  one advisory lock for all servers, count the last 24 hours (by an index on `counted_at`), write this phone's row. **The lock
  is gone before MSG91 is called.**
- A clear refusal gives back the day's: the message keeps the `counted_at` it replaced, and that earlier time
  is put back (none: the row goes), but only if no later message moved it since. `UNKNOWN` keeps both.
- **Salons take turns**, one message each a round, the one that waited longest first (only thank-yous go on WhatsApp now).
- **No room:** the waiting rows move in one statement to when room next opens: the oldest `counted_at` in the window + 24 hours, or
  the next 10:00 if that is outside the sending hours. So nothing is claimed again and again, and no day with room is wasted. Dropped as
  `SKIPPED`/`TOO_LATE`: a thank-you 3 days after it was queued.

### Numbers kept for WhatsApp, and when they go
The day counts (`whatsapp_day_people`), the newest STOP/START of a number (`whatsapp_words`) and Meta's user ids
(`whatsapp_user_ids`) hold numbers. They go:
- by time: day counts 25 hours after their last message, words after 8 days, user ids 90 days after last seen; handled webhook
  events lose phone and user id at once;
- **support's "delete number"**, when no other salon holds the number any more (as its first-notice record); a salon closed or
  handed over, for each of its numbers no other salon holds;
- **account deletion**: the account's number, at once;
- **the walk-in retention job** (hourly): what no salon holds, as a safety net (words only once a day old, so a late STOP or
  START is still ordered right).
The opt-out list (`whatsapp_opt_outs`) stays on "delete number": a STOP is the person's own choice (as before).

### What may stand in a message (built)
- The salon's name is the one our team **approved** (its last approved version; the in-app come-back too): a changed name
  waits until a person has checked it; until then the approved one goes. The service is Clozest's own name for its kind,
  never the owner's text.
- A value with a link, a run of 6 or more digits (also written apart by spaces or `().+-/,x`), a line break or a
  direction-changing character is refused: `SKIPPED`/`BAD_VALUE`.

### Thank-you guards added on review (built)
- **Once per salon and number, ever**, by a lasting mark (`whatsapp_thanked`, V275) that outlives the 90-day message clean-up;
  it goes with the number at that salon (support's delete, closing, 12-month retention). A clear refusal takes it back.
- **Only a visit in the chair or done** is thanked: a kept walk-in not started at its planned end waits (`NOT_STARTED`).
- **Not for a salon hidden for not paying** (`bookable_until` passed, payments live): `SKIPPED`/`UNPAID`.
- **The safety brake** (not a plan cap): more than `WHATSAPP_YESES_A_DAY` (50) new yeses at one salon in one India day (by the day
  each yes was given; numbers with an earlier yes there, regulars ticked again, don't count) hold all its thank-yous
  (`READY`/`HELD`, looked at every 30 minutes) until a super admin releases them, whatever day it is, and email the super
  admins once. `GET /api/v1/admin/whatsapp/holds`
  lists them; `POST /api/v1/admin/whatsapp/holds/{shopId}/release` (super admins; 403 `SUPER_ADMIN_ONLY`) answers
  `{released: n}`: n is the number of held thank-yous let go, which go at once (the next round, not the next 30-minute
  look); 0 when none was waiting, even if a hold ended. It is not the number of holds. Unreleased ones are dropped 3 days
  after they were queued.
- A deleted number's day count keeps its slot, without the number, until its 24 hours end (`whatsapp_day_slots`, V281).

### Sender: `Msg91WhatsApp implements WhatsAppProvider` (built)
- `WHATSAPP_PROVIDER` = `cloud` (today's class, the default) or `msg91`. `WHATSAPP_INTEGRATED_NUMBER`,
  `WHATSAPP_AUTH_VALUE` (secret; in Railway it references `MSG91_AUTH_KEY`), sent in the `authkey` header. Names only; values
  are set in Railway. With `msg91` the server refuses to start without the number or the key, over plain http, or with
  `WHATSAPP_ENABLED` on (the support number's webhook is in Meta's format, which MSG91 doesn't send).
- Template: `POST <WHATSAPP_MSG91_URL>`, by default `https://api.msg91.com/api/v5/whatsapp/whatsapp-outbound-message/bulk/`
  (MSG91's help page; this contract first said `control.msg91.com`, which MSG91's CRQID page uses: either can be set). A JSON
  body, never a query string (numbers must not end up in web addresses or logs). One number per call, with our message id as
  `CRQID` (the key's case as MSG91's help writes it; at the top and on the one number). The template's values are named in its
  components: `body_1` the salon's name, `body_2` its code (as MSG91's send dialog showed for `clozest_thank_you` on 21 Dec).
- Only `THANK_YOU` goes through MSG91: every other kind and every plain text is "not set up" in the queue, and the provider
  refuses media and texts without a call (`NOT_WITH_MSG91`).
- 2xx with `hasError` is a refusal (`FAILED`/`MSG91_REFUSED`, the day's person given back). No answer, 502, 504 or 2xx without
  `request_id` (also an empty or non-JSON 2xx): `UNKNOWN` (`MSG91_NO_REQUEST_ID`), never sent again. 429 and other 5xx: tried
  again later; other 4xx: `FAILED`.
  MSG91 accepting a message is not "sent": the status comes by webhook. MSG91's answers are never logged, only our own
  reason code.

### Delivery webhook: `POST /api/v1/webhooks/msg91/whatsapp` (built)
- 404 unless `WHATSAPP_PROVIDER=msg91`. No sign-in; the secret is checked before the body is read. A body over 64 KB is refused **before** anything reads it. The header `X-Clozest-Webhook-Secret` is compared in
  constant time; wrong or missing: 403 and nothing saved. **With no secret set, everything is refused.**
  `WHATSAPP_WEBHOOK_SECRET` and `WHATSAPP_WEBHOOK_SECRET_PREVIOUS`: both are accepted while the secret is being changed.
- Right: 200 `{"received": n}` at once, the event kept once (`whatsapp_events`) and handled afterwards on any server
  (`Msg91Events`). Its key is **message id + status + event type**: MSG91's `uuid` (the WAMID; else its `requestId`) + the
  status or word + out/in. One body may be one event or a list (100 at most). An unknown event, another integrated number, an
  event older than 7 days, or a body that isn't JSON: 200, nothing kept.
- **What is matched on:** our message id in `crqid` (a UUID we made) and the 10-digit number in `customerNumber`. Meta's
  business-scoped user id (BSUID) is read from `bsuid`, `businessScopedUserId`, `business_scoped_user_id`, `userId` or `user_id`
  (MSG91's sample doesn't name it yet). A report naming both: the number must match, and the user id is learned for that phone
  (`whatsapp_user_ids`, 90 days). A report naming only the user id: our id alone decides. A STOP or START naming only a user
  id: its learned phone; one never learned is logged and not acted on (an open point: see the README).
- A status counts only for a message **we** sent (our `crqid` and number must match); it moves forward only (`SENT`,
  `DELIVERED`, `READ`, or `FAILED` with a code). One that arrives before our own send is recorded waits for it.
- An incoming message (`direction` 0, an inbound event) is read for STOP and START only (today's word lists), by **the event's
  own time** (`ts`, else `requestedAt`; India time when it has no zone; never later than now; `whatsapp_words` keeps the newest): an older START never
  undoes a newer STOP, and START only undoes a STOP, it is never a yes. Anything else is dropped. Kept: the phone, the word
  and the time, nothing else.
- We are alerted when wrong secrets keep coming (10 in an hour: `WHATSAPP_WEBHOOK`) and when messages went but no status came
  for 6 hours (`WHATSAPP_REPORTS`, hourly, each message once).
- In MSG91's webhook settings (Premanshu, once): the URL above, JSON, events Sent/Delivered/Read/Failed and Inbound, the header
  `X-Clozest-Webhook-Secret` with `WHATSAPP_WEBHOOK_SECRET`, and the fields `crqid`, `customerNumber`, `uuid`, `requestId`,
  `eventName`, `direction`, `integratedNumber`, `reason`, `text`, `ts` (and the BSUID field if MSG91 offers it). A 4xx answer
  pauses MSG91's webhook: switch it on again there after fixing the secret.

- MSG91 on with no `WHATSAPP_WEBHOOK_SECRET`: the real server refuses to start (`ProductionSafetyCheck`).

- **Review lows not changed in code (Nikhil, 21 Dec), and why:**
  - L1 ("I wasn't there" on the rating prompt and in-app messages): a new step in the customer app, which needs its own
    design and texts. The backend limits what a salon can do by typing numbers: the account must predate the walk-in, staff
    are left out, one open request and one rating a salon in 30 days, the account's own off switches, the safety brake.
  - L2 (staff of a sister branch rating it): unverified that one person works in two branches' teams; branch links are now
    set by super admins only, so a chain's branches are known. To revisit if multi-branch staff accounts come.
  - L4 (the webhook's only proof is a shared secret): MSG91 doesn't sign its webhooks. The defences are outside the code: a
    Cloudflare rule allowing that path only from MSG91's addresses (if MSG91 publishes them), and rotating the secret
    (`WHATSAPP_WEBHOOK_SECRET_PREVIOUS` keeps both working meanwhile) whenever someone with dashboard access leaves.
  - L3 (the salon's line filter) is now fixed: the line takes the WhatsApp values' checks (6+ digits however written).

### One stop for our team (built)
`POST /api/v1/admin/whatsapp/pause {reason}` and `/resume`: super admins (403 `SUPER_ADMIN_ONLY`; 400 `VALIDATION_FAILED`
without a reason or over 200 characters), logged in `whatsapp_pauses` (who, why, when). Both answer `{paused, reason, since}`;
`GET /admin/system/whatsapp` gains `paused`. While stopped nothing is sent on WhatsApp, on every server; what waits keeps its
dates and is dropped by the rule above. In-app messages go on.

Later if needed: an alert when many people send STOP in one day, a daily share per salon, a limit per number over all salons, a limit on new yeses, an automatic pause, and
lists for the owner (who is next, who came back).

### Texts changed (21 Dec 2026)
- Error messages, keyed in the apps' `server.json` by their English (the apps add the new keys with Lakshmi's translations,
  `LAKSHMI-ROUND-2026-12-21-B.md` section G):
  - 409 `ADDRESS_LOCKED`: "Your address was checked by our team, so only we can change it. Ask us with Request address change."
    (was "...verified by our field team, so only they can change it. Ask them with...").
  - 409 `SUBSCRIPTION_NOT_STARTED`: "Your salon's free trial starts when our team approves it. Nothing to pay until then."
    (was "...when our field team approves it...").
  - 409 `SUBSCRIPTION_NOT_STARTED` from Google Play's purchase (`POST /shops/me/subscription/google-play`): "Your salon's free
    trial starts once our team approves it." (was "...once our field team approves it.").
- Notices (`notices/*.properties`, Lakshmi's backend corrections): Hindi and Marathi come-back bodies say "{ago} पहले आप ...
  आए थे" / "{ago} आधी तुम्ही ... आला होतात" (no "एक महीना हो गए"); Telugu and Kannada come-back bodies with services say "{services} చేయించుకుని" / "{services} ಮಾಡಿಸಿಕೊಂಡು" (as the partner
  app's preview); Kannada's birthday title is ಹುಟ್ಟುಹಬ್ಬದ ಶುಭಾಶಯಗಳು!; every
  Telugu value followed by a case ending has a ZWNJ (U+200C) between them (`{salon}‌లో`). A come-back with no service name to
  say uses `BOOKING_COME_BACK_VISIT`: its own words in te, kn and mr (Option 2), the same words with "visit" in hi and ta
  (Option 1), English unchanged. The partner app's `lines.json` preview of the come-back should take the same hi/mr wording.

## 4. Extra messages: dropped

Dropped on 21 Dec 2026 with the monthly counts: there is nothing to buy more of.

## 5. Salon sign-up

### Category and staff number (build)
On `POST /api/v1/shops` and `PATCH /api/v1/shops/me`, both optional, a salon only (ignored for a kirana):
- `category`: `MENS_SALON`, `BEAUTY_PARLOUR`, `UNISEX_SALON`, `SPA_WELLNESS`, `OTHER`.
- `staffCount`: `FROM_1_TO_2`, `FROM_3_TO_5`, `FROM_6_TO_10`, `OVER_10`.

`GET /shops/me`, the admin's shop, the customer's salon card and page gain `category`; the owner's and admin's answers
gain `staffCount` too (customers never see it). Changing either needs no code and no new check. An unknown value: 400.
**Filter:** `GET /api/v1/salons?category=MENS_SALON&category=UNISEX_SALON`. A salon without a category is left out while a
filter is on. Today's salons have none until their owners pick one.

### Level and brand (build)
- **Super admins only** (Nikhil's M2): a brand level (City Brand, Big Brand), linking or unlinking a branch, and a new brand;
  anyone else on the team: 403 `SUPER_ADMIN_ONLY`. Ordinary levels stay as before.

Four levels: `NEIGHBOURHOOD`, `PREMIUM`, `CITY_BRAND`, `BIG_BRAND` (shown as Neighbourhood, Premium, City Brand, Big Brand).
- `POST /api/v1/shops` and `PATCH /api/v1/shops/me` take `level`, and for the two brand levels also `brandName` and `branchName`
  (2 to 60 characters each). A salon only; ignored for a kirana. A brand level without both names: 400 naming them. With an
  ordinary level both names are cleared. No code is asked for.
- The owner's answers gain `level`, `levelRequested`, `brandName`, `branchName`.
  - An ordinary level is the salon's at once: `level` is set, `levelRequested` null.
  - **A brand level waits for our team:** `levelRequested` is what he asked for; `level` stays as it was (null on a new salon).
    On a live salon the ask starts a re-check. Picking an ordinary level takes a waiting ask back.
- Each branch signs up as its own salon with its own number. **Our team links the branches of one brand**; the owner can't claim a
  brand by typing its name.
- When our team corrects the level the owner is told (`SHOP_LEVEL_CHANGED`, push and list, `/setup`), with the old one and the
  new one.

### Photos and video (build)
**What "live camera only" means here:** the apps open only their own camera. The server can't prove where a picture came from (a
changed app can send anything), so `fromCamera` is what the app says. Nothing is approved, skipped or refused because of it; our
team sees it as a claim, and **a person looks at every photo before a customer does.**

`GET /api/v1/shops/me/photos` (everyone who works there; the owner's photo only for the owner):
`{photos: [{id, kind, url, state, reasons}], waiting, sentBack}`
- `kind`: `OWNER`, `FRONT`, `INSIDE`; inside ones in order. `id` is the uploaded file's id. `url` is valid for at least 15 minutes.
- `state`: `CHECKING`, `OK`, `SENT_BACK`; `reasons` only when sent back. `waiting`: some are being checked. `sentBack`: how many to
  take again.

`PUT /api/v1/shops/me/photos {version, ownerPhotoFileId?, shopPhotoFileId?, insidePhotoFileIds?, fromCamera?}`, the owner only:
- As today, a field left out stays. Files are uploaded first (`POST /files`): `OWNER_PHOTO` for the owner's, `SHOP_PHOTO` for the
  front and the inside.
- `insidePhotoFileIds`: the whole list in order, each once, at most 3 (6 until the round of 26 Dec 2026: a salon that has more keeps them, in any order,
  retaken or fewer, but adds none until it is below 3); a salon only. A live salon keeps at least 1. Else 400 naming the field.
- `fromCamera`: the ids among these the app took with its own camera.
- A new photo is `CHECKING`. On a live salon it needs the edit code and starts a re-check, as a new front photo does today. Only a
  new order, or fewer: neither.

`PUT /api/v1/shops/me/video {version, fileId, fromCamera?}`: as today. The video is for our team only.

**What customers see:** only photos a person approved, the front one too. A replaced photo stays up until the new one is approved.
(Until now a live salon's new front photo showed at once; a kirana's still does.)

**Sent back photo by photo.** Reasons a photo, 1 to 3: `BOARD_NOT_VISIBLE` (front), `OWNER_PHOTO_UNCLEAR` (owner), `TOO_DARK`,
`SHAKY`, `SHOWS_A_FACE` and `NOT_THIS_SALON` (front and inside). The others of that check become `OK`, and the owner takes only the
wrong ones again. The app has the words, in six languages, with how to fix each.
- For older apps `statusReasonCodes` also gets the general code of each (`SHOP_FRONT_PHOTO`, `BOARD_NOT_VISIBLE`, `INSIDE_PHOTOS`, and
  the new `OWNER_PHOTO_UNCLEAR`). An app that shows the photos leaves those four out.

**`POST /api/v1/shops/me/submit`**: 409 `PHOTOS_REQUIRED` while one is `SENT_BACK` (`details.photoIds`). **A salon that said what
kind it is** (`category`) also needs at least 1 inside photo (`details.insidePhotoFileIds`) and a level (409
`REGISTRATION_INCOMPLETE`, `details.level`). Only the new app asks for the kind, so today's app signs up as before; our team then
sees there are no inside photos.

### The admin's checks (build)
`GET /api/v1/admin/shops/{id}` gains `photos: [{id, kind, url, state, reasons, fromCamera}]` (`fromCamera` true, false or null: not
said), `videoFromCamera`, and `level {now, requested, brandName, branchName, brand}`; `brand {id, name, branches}` or null.
- `POST .../approve` gains `sameOwner`. **For a salon whose owner's photo wasn't approved yet it must be true**: "The same person as
  on our call or video", else 409 `OWNER_NOT_CHECKED`. It is written on the timeline (`ownerChecked`). The photo is asked for
  only for this, so it is really used. Sending a salon back or asking for a fix never turns the owner's own photo `OK`: only an
  approval does.
- Approving makes every photo `OK`, and a requested level the salon's. 409 `PHOTOS_NOT_CHECKED` while one is `SENT_BACK` (the owner
  hasn't taken it again); 409 `BRAND_NOT_LINKED` for a requested brand level without its brand: link it, or set another level.
- `POST .../reject` and `.../ask-to-fix` gain `photos: [{photoId, reasons}]`; with it, `reasonCodes` and `reason` may be left out.
  400 for a photo that isn't this salon's now, or a reason that doesn't fit it.
- `PUT /api/v1/admin/shops/{id}/level {version, level}`: sets it, any status but closed. 409 `BRAND_NOT_LINKED`, `SHOP_CHANGED`.
- `GET /api/v1/admin/brands?q=` (2 letters or more): up to 20 `{id, name, branches}`. `POST /api/v1/admin/brands {name}`: 201; 409
  `BRAND_EXISTS` with `details.id` (capitals and spaces don't count).
- `PUT /api/v1/admin/shops/{id}/brand {version, brandId}`: links it; null unlinks (409 `BRAND_NEEDED` while its level is a brand's).

**Order:** the admin website right after the backend. Until then the old one can't approve a new salon (`OWNER_NOT_CHECKED` says
what is missing).

### What customers get (build)
- `GET /salons`: each salon gains `level` and `brandName` (both null when there is none). Filter: `level=`, one or more, beside
  `category=`.
- `GET /api/v1/salons/{id}` gains `level`, `brand {name, branchName, branches}` or null, and `insidePhotoUrls` (approved ones, in
  order). `branches`: how many live salons of that brand are on Clozest, this one included.
- `GET /api/v1/salons/count?lat=&lng=&category=&level=&q=`: `{count, more}`, the same salons the list would give with these
  filters. It counts to 500 (`more: true` past it). For the button "Show 12 salons"; counted with the salon reads, 60 a minute.

### No trade licence for salons (build)
- New: `PUT /shops/me/registration-document` answers a salon 409 `LICENCE_NOT_NEEDED` ("You don't need a trade licence on Clozest any
  more."). In today's app that step is optional, so signing up goes on without it.
- **Nobody is checked or badged:** `registered` is false and `licensedUntil` null on every salon, so today's customer app shows no
  badge. No AI reads a salon's document, no expiry or "not accepted" message goes to a salon, and a changed name or address checks
  nothing again. The follow-up list in admin has kiranas only.
- Documents already stored stay until the new policy text is approved (the policy says we hold them); the owner can still
  remove his, and the admin too. Then one job deletes them: to be built with that approval.
- **A kirana's licences stay exactly as they are.**
- No field visits: `PENDING_VISIT` stays in the database and the answers (a rename would break today's apps) and is worded "being
  checked".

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

`GET /api/v1/salons?q=` as today, with one new field: `farInCity` is the city's name ("Hyderabad") on a salon found beyond the
2 km, null on the near ones, so the app can put a heading above the first of them. `GET /api/v1/salons/city?lat=&lng=`: `{name}`,
for the words in the search box; null when no city is known there. A salon is found when it is within 2 km and its name **or** a service
matches, or when it is in the customer's **city** and its **name** matches. One list, nearest first (so the near ones always
come before the rest of the city), the same pages.
- **City:** the customer's point gives the nearest India Post pincode with a trusted position (within 50 km); that
  pincode's district gives the city (`india_city_districts`: Hyderabad is Hyderabad, Medchal Malkajgiri, Ranga Reddy and
  Sangareddy), or the district itself where no city is listed. A salon is in it by its own pincode. The city an owner
  typed is never used (spellings differ).
- **At the edges of a city** (checked in `india-cities.csv`):
  - Delhi and Gurugram are two cities: from Delhi a Gurugram salon is found by name only within 2 km, and the other way
    round. The wider "Delhi NCR" in the list isn't used for this.
  - Bibinagar is in Yadadri Bhuvanagiri district, so not in Hyderabad's four: someone there searches that district.
  - Hosur is in Krishnagiri district, Tamil Nadu: not in Bengaluru, and the other way round.
  - Someone near a border belongs to the city of the nearest pincode, which can be the neighbour's.
- No city found: 2 km only, as before. Without `q`: unchanged. The search limit (30 a minute) covers it.

## 8. Yearly income

`GET /api/v1/salon/dashboard/income-year?year=2026`, owner only, Pro only (409 `PLAN_FEATURE`, the trial included in Pro).
200 `{year, thisYear, earliestYear, totalPaise, months: [{month, paise, soFar, beforeApproval}], readAt, comparedWithYearBefore}`: 12 months
for a past year, up to this month for this one.
- `months[].month`: "2026-01" (year and month, text). `comparedWithYearBefore`: `{fromMonth, toMonth, paise, yearBeforePaise,
  differencePaise}`, where `fromMonth` and `toMonth` are numbers 1 to 12 (months of `year`, both included) and the rest whole
  paise: the months that are over, beside the
  same months a year before, both whole months with us. The app writes it as it is and never adds up itself. Null when there
  are none (the first year, January, the oldest year shown).
- The monthly view's own rule: booked prices of completed visits, placed by their start, India time; the same query, so
  the two can't disagree.
- `year`: from the year of approval, at most 5 back, to this year; else 400. 403 `NOT_ALLOWED` for anyone but the owner.
  429 as the Dashboard (one count). 503 `SERVICE_BUSY` when the server's heavy reads are taken. Kept 5 minutes.
- A year is January to December.

## 9. Notifications on the admin website

Web push with the keys we have (VAPID) and the queue we have (`notification_jobs`); no new provider. They come with the page
closed too. On an iPhone only after the website is added to the Home Screen.

### Turning it on, per browser
- `GET /api/v1/admin/push-key`: `{publicKey}`, empty while web push isn't set up.
- `POST /api/v1/admin/push-subscriptions`: the browser's `PushSubscription` as JSON. 204. Again for the same browser: the same.
  `DELETE` with `{endpoint}`: off. 204.
- The team only (404 for anyone else). 400 for an address that isn't a browser's push service. 429 past 10 an hour. At most 10
  browsers a person.
- **It belongs to the sign-in.** Signed out there, signed out everywhere, or off the team: nothing more goes to it, even a
  message already waiting. The page calls `DELETE` before signing out too.
- Kept apart from the same person's customer and partner apps: a ticket never shows there.

### What is told, and to whom
| Type | To | When | Words |
| --- | --- | --- | --- |
| `TEAM_TICKET` | who holds the ticket; Unassigned: super admins | the person wrote; or it was given to them (by a super admin, or by the helpdesk when the one before is away) and they haven't opened it | "Anil wrote in ticket CLZ-1042" / "Ticket CLZ-1042 was given to you." |
| `TEAM_CALL_BACK` | the same | a Pro owner asks "Call me back" | "Anil wants a call by 20 Dec, 10:00 AM, ticket CLZ-1042." |
| `TEAM_ACKNOWLEDGE` | the same | 4 hours before the 24 hours run out, not acknowledged yet | "Ticket CLZ-1042 must be acknowledged by ..." |
| `TEAM_TICKET_DUE` | the same | from day 5 of the 7 | "Ticket CLZ-1042 was promised by 26 December." |
| `TEAM_SHOP_CHECK` | who it is assigned to; nobody: super admins | sent for approval, or a live one sent photos or details again | "Royal Cuts waits for approval." |
| `TEAM_REFUNDS` | super admins | a refund or AutoPay cancel isn't going through; again only when there are more | "2 refunds or cancels aren't going through." |
| `TEAM_BY_HAND` | super admins | something on the By hand list; again only when there is more | "1 payment needs a person." |
| `TEAM_SECURITY` | super admins | with each security email, except the two below | "A copied sign-in was used. ... Details are in the email." |

- **Once per thing until it is read.** Several messages in a row are one notification; opening the ticket, and a new message
  after that, makes the next. More than 3 new things of one kind at once are one: "12 tickets need you."
- A "Call me back" stays one thing; what the person writes on that request afterwards is told as a message too.
- Read before notifications were turned on: not told.
- **Never** what someone wrote, a phone number, an email or a surname: at most a first name (30 characters) or the salon's
  name (40). A name with a link or a long number is left out: "Someone", "A new business".
- **Left out as noise (my choice, change it in a word):** an admin signing in, which is every day's work and already emailed;
  the six-hourly payments email, which `TEAM_REFUNDS` and `TEAM_BY_HAND` replace.
- **At night too:** the team has no quiet hours rule today, so none is made up here.
- **Payload** to the page's service worker: `{type, title, body, url}`; `url` is the admin page to open (`/tickets/{id}`,
  `/tickets`, `/tickets/callbacks`, `/shops/{id}`, `/shops`, `/payments/refunds`, `/payments/by-hand`) or null.

### How
Every 15 seconds one server asks each module what waits (`TeamWork`) and compares it with what each person was told
(`team_told`). It only reads saved work: nothing is sent, and nothing waits, inside a ticket's own transaction. What was told
and what is queued are written together, so a restart neither loses one nor sends it twice. Nobody has it on: nothing is read.
