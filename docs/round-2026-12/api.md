# Round 2026-12: the API contract

Status: **draft** (being written in parts). Base: main `4f15cf2`. Migrations start at V251, new files only.

Every endpoint needs a signed-in person unless it says otherwise. Errors have the usual shape
`{code, message, details}`. The backend refuses unknown JSON fields, so **the backend goes live first**, then the
apps; a rollback takes the app screens back first, then the backend. Every new request field is optional and every
answer only gains fields, so an app version already on phones keeps working unchanged.

| # | Plan item | State |
| --- | --- | --- |
| 1 | Support chat | contract below |
| 2 | Choose a barber, "Best at" | contract below |
| 3 | WhatsApp through MSG91 | to be written; contract only this round |
| 4 | Extra messages | to be written; contract only |
| 5 | Salon sign-up: category, staff number, level, photos | to be written |
| 6 | Continue with Google (customer email) | to be written |
| 7 | Salon names over the whole city | to be written |
| 8 | Yearly income | to be written |

## 1. Support chat

One conversation per person, the same in both apps. It is a view over the helpdesk's tickets: the messages of all their
requests, in order. Nobody picks or sees a "ticket" to write; the backend finds the right one.

### `GET /api/v1/helpdesk/chat?before=&after=`
- No parameter: the newest 30 messages. `before=<seq>`: the 30 before it. `after=<seq>`: the (at most 100) after it, for
  a screen that stays open. Not both (400 `VALIDATION_FAILED`).
- 200 `{messages: [...], hasMore, request}`; messages oldest first. Nobody wrote yet: `{messages: [], hasMore: false,
  request: null}`.
- A message: `{seq, fromSupport, supportName, body, at, files, requestNumber, topic, visit}`.
  - `files`: as today's `MessageFile` (`id, contentType, sizeBytes, name, url, downloadUrl, ...`); a voice message has
    `contentType` `audio/webm`, `audio/ogg` or `audio/mp4`.
  - `topic`: `BOOKING`, `SALON_PROBLEM`, `OTHER` or null. `visit`: `{bookingId, bookingNo, salonName, startsAt}` or null.
- `request`: the current one, `{id, number, status, dueBy, resolvedAt, writingReopens}`. `writingReopens`: resolved less
  than 7 days ago, so the next message opens it again; later the next message starts a new one.

### `POST /api/v1/helpdesk/chat/messages`
Body: `{app, clientMessageId, message?, fileIds?, topic?, bookingId?, about?}`
- `app`: `CUSTOMER` or `PARTNER`. `clientMessageId`: a new UUID per message, the same one when retrying.
- `message`: up to 5,000 characters; may be left out with at least one file. `fileIds`: at most 5.
- `topic`: the quick choice tapped. `bookingId`: one of the caller's own bookings, with `BOOKING` or `SALON_PROBLEM`, from
  the customer app only.
- 201 `{outcome, request, message}`; `outcome`: `STARTED`, `ADDED` or `REOPENED`. The same `clientMessageId` again answers
  200 with the message already saved, whatever else the body says.
- No email and no name are needed. With a verified email the acknowledgement is emailed as today.

| Status | Code | When |
| --- | --- | --- |
| 400 | `VALIDATION_FAILED` | nothing written and no file; too long; `bookingId` without a topic that takes one or from the partner app; a bad `about` |
| 400 | `FILE_NOT_FOUND` | a file not theirs, or deleted after a day unsent |
| 404 | `BOOKING_NOT_FOUND` | not the caller's booking (the same answer whether or not it exists) |
| 409 | `FILE_ALREADY_SENT` | a file that went with another message |
| 429 | `TOO_MANY_MESSAGES` | over 60 messages an hour; `Retry-After` |

**Which request a message goes to**, decided under the person's lock, so two phones or a double tap never start two: the
newest open request written in an app; else the newest resolved within 7 days, opened again; else a new one.

### `POST /api/v1/files/ticket/voice`
Multipart `file`. 201 with the same answer as `POST /files/ticket`, plus `durationSeconds`.
- At most 5 MB and 3 minutes. The type and the length are read from the file itself: WebM/Opus and Ogg/Opus (Android),
  MP4/AAC (iPhone). A file with a video track is refused.
- 400 `EMPTY_FILE`, `UNSUPPORTED_FILE_TYPE`; 413 `FILE_TOO_LARGE`, `VOICE_TOO_LONG`; 429 `TOO_MANY_UPLOADS` (the existing
  30 files a person a day, voice included).
- Not sent within a day: deleted, as every ticket file. Sent: kept as long as the request's other files.

### Email to support
A new email to support@clozest.in makes no ticket and gets no automatic answer: the team reads it in the mailbox. A proven
reply to one of our own emails about a request still goes into that request. "New ticket by hand" in admin stays.

### Older apps
`/helpdesk/tickets...` stays exactly as it is; what is written there shows in the chat and the other way round.

## 2. Choose a barber

### `GET /api/v1/salons/{id}/barbers?services=a,b`
200 `{choose, barbers: [{id, name, photoUrl, bestAt: [{serviceId, name}]}]}`: the working barbers who do **all** the chosen
services. `choose` is false with fewer than two working barbers in the salon: the app shows no choice. 404
`SALON_NOT_FOUND`; 400 `VALIDATION_FAILED`; 409 `NO_BARBER_FOR_SERVICES`; 429 `TOO_MANY_REQUESTS` (counted with the other salon reads, 60 a minute).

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
