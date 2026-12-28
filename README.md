# Clozest – backend

All the backend functionality of Clozest: Spring Boot 4.1 · Java 21 · Neon Postgres · Flyway · Cloudflare R2 · Redis Cloud

Design: see the "Apni Dukan – Low-Level Design (Shop App MVP)" doc.

## What's built so far

| Module | Status |
| --- | --- |
| `common` | Error format, security (JWT check, CORS), current user/shop, clock |
| `auth` | Sign-in with phone OTP, tokens (refresh, sign-out), email verification, account recovery; admin roles (one super admin, admins), the admin website's email step, and OTP test mode |
| `files` | Upload photos and PDFs to R2, duplicate detection, 5-minute signed links, delete (Neon + R2) |
| `shops` | Registration (details, GPS pin, a kirana's GSTIN/Udyam, kirana or salon, owner and shop photos, a salon's video and trade licence (checked automatically with AI), Submit for visit), field-team pages (dashboard, lists, what changed since approval, decisions with a checklist and notes, timeline), My shop, owner/helper/barber roles, closing a shop for good or handing it over to someone else, history of every change |
| `salon` | Salon setup (services from a catalog with a come-back reminder each, the salon's opening hours, barbers with optional sign-in and photo, weekly hours inside the salon's, booking settings), online booking, walk-ins, start code, no-show and strikes, earlier-slot alerts, breaks, leave, closed days, pause, the automatic end, ratings, the salon list's cards, the rating request and come-back reminder after a visit |
| `kirana` | The kirana's own counter (on `main` with the salons, switched off on the server until kirana launches: see "Kirana switch"): products and stock with a reason for every change, walk-in bills paid in cash, to the shop's own UPI QR or on its khata, the khata book of regular customers, cancelling a bill, the day's totals, and the shop's UPI ID (needed before Submit for visit); stock from photos of distributors' bills and scans, unknown barcodes linked in one tap, counter suggestions and paper bills (round 3) |
| `places` | A customer's saved places (Home, Work, others, up to 10) and their address search: where the customer app looks for salons besides the phone's GPS point |
| `leads` | The admin website's Leads page: India's districts and pincodes (India Post's directory), a live search of an area's salon and beauty businesses on Mapbox, their match to Clozest salons, and the field team's work on each lead (status, notes, follow-ups, WhatsApp consent, who signed up whom) |
| `privacy` | DPDP: the locked copy of personal data taken out of use (encrypted, a year, then erased), the security log (a year), and the log of every change on the admin website; consent to each app's privacy policy lives in `auth` (see "Privacy (DPDP)") |
| `notifications` | Messages queued with the change they report, written in each reader's language (`users.language`; English for none), sent by a job with retries as Web Push (browser notifications) and Firebase Cloud Messaging (the Android apps), and as SMS for each message type whose template id is set; an in-app message list per app with unread counts |

## How file handling works

Photos and PDFs live in **Cloudflare R2**. **Neon Postgres** keeps one small row per file (`files` table).
The phone never gets the R2 keys: it receives short-lived signed links instead.

### Where things live

```mermaid
flowchart LR
    App["Shop app<br/>(phone)"] -- "POST /api/v1/files<br/>GET /api/v1/files/{id}/link" --> API["FileController"]
    API --> SVC["FileService<br/>type check · sha256 · duplicates"]
    SVC --> REPO["StoredFileRepository"]
    REPO --> DB[("Neon Postgres<br/>files table")]
    SVC --> STORE["FileStorage interface"]
    STORE --> R2IMPL["R2FileStorage<br/>(AWS S3 library)"]
    R2IMPL --> R2[("Cloudflare R2<br/>bucket apnidukan-files")]
    App -. "opens signed link<br/>(downloads directly)" .-> R2
```

### Upload: `POST /api/v1/files`

```mermaid
flowchart TD
    A["Phone sends photo/PDF<br/>+ purpose (SHOP_PHOTO, OWNER_PHOTO, STAFF_PHOTO, BILL, RECEIPT)"] --> B{"Empty or over 10 MB?"}
    B -- yes --> E1["400 EMPTY_FILE / 413 FILE_TOO_LARGE"]
    B -- no --> C["Pass 1: read the file once<br/>first 12 bytes + SHA-256 fingerprint"]
    C --> D{"Real type from bytes:<br/>JPEG, PNG, WEBP or PDF?"}
    D -- no --> E2["400 UNSUPPORTED_FILE_TYPE"]
    D -- yes --> F{"Same shop + purpose + SHA-256<br/>already in files table?"}
    F -- yes --> G["200, duplicate: true<br/>returns the earlier file, nothing stored"]
    F -- no --> H["Pass 2: stream bytes to R2<br/>key: shops/{shopId}/{folder}/{uuid}.{ext}"]
    H --> I["Insert row in files table"]
    I -- saved --> J["201 with fileId"]
    I -- "same file saved at the same moment<br/>(unique index)" --> K["Delete our copy from R2<br/>200, duplicate: true"]
    I -- "database error" --> L["Delete our copy from R2<br/>500 INTERNAL_ERROR"]
```

### View or download: `GET /api/v1/files/{id}/link`

```mermaid
sequenceDiagram
    participant P as Phone
    participant B as Backend
    participant D as Neon (files)
    participant R as Cloudflare R2
    P->>B: GET /files/{id}/link (shop from the sign-in token)
    B->>D: find file by id AND shop
    alt another shop's file or unknown id
        D-->>B: nothing
        B-->>P: 404 NOT_FOUND
    else this shop's file
        D-->>B: storage key
        Note over B: builds a signed link in memory<br/>(valid 5 minutes, nothing stored)
        B-->>P: { url, expiresAt }
        P->>R: GET url
        R-->>P: the photo, streamed directly
    end
```

### Delete: `DELETE /api/v1/files/{id}`

```mermaid
flowchart TD
    A["DELETE /files/{id}"] --> B{"File belongs to this shop?"}
    B -- no --> E1["404 NOT_FOUND"]
    B -- yes --> C{"Attached to a bill, payment<br/>or shop record?"}
    C -- yes --> E2["409 FILE_IN_USE<br/>nothing deleted"]
    C -- no --> D["In one transaction: delete the row from Neon<br/>and queue its key in file_deletions, due a year later (DPDP) · commit"]
    D --> G["204 No Content (the row is gone, nothing links to the bytes)"]
    G --> J["FileDeletionJob, every 5 minutes:<br/>deletes the bytes once due, waiting longer after each failure"]
```

No object is ever left behind for good: its key is queued (`file_deletions`, V19) in the same transaction as its row
goes, and taken off only when R2 confirms. Bytes stored for an upload whose row then couldn't be saved are queued the
same way. `FileDeletionJob` (one server at a time) retries queued keys 100 at a time, at most 2,000 a run, waiting 1,
2, 4 ... minutes after each failure (at most 6 hours) and never giving up; from the 5th failure each one is logged as an
ERROR "R2 still refuses to delete ..." with its key (point an alert at it). Every R2 call is bounded: 5 s per try
(`R2_ATTEMPT_TIMEOUT`), 15 s in all with the library's retries (`R2_CALL_TIMEOUT`); an upload (up to 10 MB) has its
own limit, 60 s per try and 120 s in all (`R2_UPLOAD_TIMEOUT`).

### The salon video: `POST /api/v1/files/video-uploads`

Salon registration needs a short video of the salon (15–45 s, up to 100 MB) for the field team; customers never see
it. A kirana needs none (and can't send one: 409 `NOT_A_SALON`). It is far too big to pass through the backend, so the
phone sends it **straight to R2**, to a staging key that is never the kept video:

```mermaid
sequenceDiagram
    participant P as Partner app (owner)
    participant B as Backend
    participant R as R2
    P->>B: POST /files/video-uploads {sizeBytes, contentType, durationSeconds (or null)}
    B->>B: salon owner only · 15–45 s (±1; null: not checked) · ≤ 100 MB · MP4/MOV/WebM · 5 a day (one at a time per shop)
    B->>B: video_uploads row · staging key queued in file_deletions, due 60 min after the link (45 min after it runs out), never taken off
    B-->>P: 201 {uploadId, uploadUrl (15 min, staging key), expiresAt, expiresInSeconds}
    P->>R: PUT uploadUrl (Content-Type as given) with a progress bar
    P->>B: POST /files/video-uploads/{id}/complete (within 45 min of the link)
    B->>R: HEAD staging (size must match)
    B->>R: copy staging → a new key of its own (queued first, due in 24 h)
    B->>R: HEAD + first 64 bytes of the copy (size; video ftyp brand / EBML)
    B->>B: files row (SHOP_VIDEO)
    B-->>P: 201 {id, purpose: SHOP_VIDEO, ...} (200 the same file again)
    P->>B: PUT /shops/me/video {version, fileId} · the copy is taken off the deletion queue
```

- **Answers:** `start`: 201; 400 `VALIDATION_FAILED` (`durationSeconds`), 400 `UNSUPPORTED_FILE_TYPE`, 413
  `FILE_TOO_LARGE`, 403 `OWNER_ONLY` (helpers, barbers), 409 `NOT_A_SALON`, 429 `TOO_MANY_UPLOADS` (5 links a shop a
  day; starts at the same moment are counted one after the other under an advisory lock). `complete`: 404
  `UPLOAD_NOT_FOUND`, 409 `UPLOAD_NOT_FINISHED` (nothing stored yet: send it again), 409 `UPLOAD_EXPIRED` (more than
  45 minutes after the link: start again), 409 `UPLOAD_GONE` (completed, then replaced, or purged unused after a day), 400
  `UPLOAD_SIZE_MISMATCH` or `UNSUPPORTED_FILE_TYPE` (a photo or sound file in the same box family, e.g. HEIC, AVIF,
  M4A, is refused). `PUT /shops/me/video`: 400 `fileId` unless it is this shop's SHOP_VIDEO, 409 `UPLOAD_GONE` once it was purged; a salon's owner only;
  like a new photo, a new video on a live salon sends it back to the field team ("Salon video" in its changes).
- **What is kept is what was checked:** the link writes only the staging key; the kept video is a copy made inside R2
  and checked after copying, under a key no link can write. A PUT to the same link after "complete" changes nothing
  kept and is deleted with the staging key. **R2's check of the signed Content-Length isn't relied on**: the size is
  checked on the staging object and on the copy.
- **Nothing is left behind:** the staging key is deleted 60 minutes after the link was given (45 minutes after the
  link ran out, so after the 45-minute window to complete); a completed video not set on the shop within 24 hours is
  deleted together with its files row (then setting it, or completing its upload again, answers 409 `UPLOAD_GONE`
  "This video expired. Upload it again."); a video replaced by a new one loses its row in the same transaction and its bytes
  are queued for deletion a year later (DPDP, see "Privacy (DPDP)"; a refused save, e.g. 409 `SHOP_CHANGED`, changes nothing). All by
  `FileDeletionJob`, which also forgets upload rows older than 7 days. It claims due keys with `FOR UPDATE SKIP
  LOCKED` (pushed later while it works on them), and `PUT /shops/me/video` locks the video's queue row before taking
  it off: a save and a purge at the same moment never both win (the save waits, then answers `UPLOAD_GONE`; or the
  job skips the row the save holds). A key whose files row is still used is taken off the queue, never deleted. A `POST /files` with purpose `SHOP_VIDEO` is
  refused (videos only come through the link).
- **Who sees it:** the owner (`GET /files/{id}/link`, `shopVideoFileId` in `GET /shops/me`; a helper gets 403
  `OWNER_ONLY` for the video's link and delete) and the field team (`videoUrl` on `GET /admin/shops/{id}` only, not in
  lists). Never in the customer app's answers.
- **Submit:** `POST /shops/me/submit` for a salon answers 409 `PHOTOS_REQUIRED` with `shopVideoFileId: "add a short
  video of the salon"` until it is set. Shops already approved before this version aren't asked for one.
- **Approval doesn't check for a video (intended):** `POST /admin/shops/{id}/approve` and `/reinstate` don't require
  it, so a salon submitted before this version (already `PENDING_VISIT`), or suspended and reinstated, is approved
  without one; the field team sees "No video yet". Only submitting needs it.
- **Migrations:** V26 (table and column, its foreign key `NOT VALID`), V27 (index, built concurrently), V28 (validates
  the foreign key, as V23 did).

**One-time setup in Cloudflare (needed before the video step works):** the phone's browser PUTs to R2 from the partner
app's address, so the bucket needs a CORS rule. Cloudflare dashboard → R2 → the bucket (`R2_BUCKET`) → Settings →
CORS Policy → Add, with the partner app's addresses (the same as in `CORS_ALLOWED_ORIGINS`; the admin website only
plays videos, which needs no CORS):

```json
[
  {
    "AllowedOrigins": ["https://partner.example.com"],
    "AllowedMethods": ["PUT", "GET", "HEAD"],
    "AllowedHeaders": ["Content-Type", "Content-Length"],
    "ExposeHeaders": ["ETag"],
    "MaxAgeSeconds": 3600
  }
]
```

The apps' Content-Security-Policy must also allow the R2 address: `connect-src` (partner, the PUT) and `media-src`
(partner preview and admin player), as `img-src` already does for photos.

## How sign-in works

No passwords and no Google sign-in. The phone number is the account; an email is optional and only used for recovery.
One-time codes live in **Redis Cloud** (never in Postgres); accounts and refresh tokens live in **Neon**.

### Sign in with phone OTP

```mermaid
sequenceDiagram
    participant P as Phone
    participant B as Backend
    participant R as Redis Cloud
    participant D as Neon
    P->>B: POST /auth/otp/send { phone }
    B->>R: count sends (max 3 per 10 min)
    B->>R: save keyed hash of a 6-digit code (5 min)
    B-->>P: 202 (code goes by SMS)
    P->>B: POST /auth/otp/verify { phone, code }
    B->>R: compare hash
    alt wrong code (1st-4th)
        B-->>P: 400 WRONG_CODE, attemptsLeft
    else 5th wrong code
        B->>R: delete the code
        B-->>P: 429 TOO_MANY_ATTEMPTS (ask for a new code)
    else correct
        B->>R: delete the code (works once)
        B->>D: find or create the user, store refresh token hash
        B-->>P: accessToken (15 min) + refreshToken (30 days) + newUser
    end
```

### Staying signed in

"Sign out everywhere" and account recovery also forget every browser registered for notifications, so a lost
phone stops getting booking messages (with their start codes) too. If Redis is down: new tokens are still issued
(signing in and refreshing keep working), and a sign-out everywhere still answers 204 (done in the database;
access tokens in use run out within 15 minutes).

Every signed-in request checks whether its person signed out everywhere after the token was made (a number per
person in Redis, `SessionRevocations`). Each copy of the backend remembers that number up to 5 s
(`SIGN_OUT_CHECK_CACHE_SECONDS`, 0 to 60; 0 = ask Redis every time), for at most 100,000 people, so a busy person's
requests don't each ask Redis. Redis keeps the real number, so with any number of copies: the copy that signed
the person out refuses the old tokens at once, every other copy within those 5 s. A remembered number only rises.

Codes: when SMS is paused (daily cap), asking for a new code is refused before anything changes, so the code
already sent keeps working. Recovery checks both codes before using either up, so a typo in one keeps the other.

```mermaid
flowchart TD
    A["Every API call:<br/>Authorization: Bearer accessToken"] --> B{"Token valid?"}
    B -- "missing" --> E1["401 NOT_SIGNED_IN"]
    B -- "expired (after 15 min)" --> C["Phone calls POST /auth/refresh<br/>with its refreshToken"]
    B -- "yes" --> OK["Request runs as this user and shop"]
    C --> D{"Refresh token active?"}
    D -- yes --> F["Old one is used up,<br/>new pair returned"]
    D -- "already used before<br/>(probably copied)" --> G["Every session of this person ends<br/>401 REFRESH_TOKEN_REUSED"]
    D -- "unknown / expired / signed out" --> H["401 INVALID_REFRESH_TOKEN<br/>sign in again"]
```

`POST /auth/logout` ends one session. Admin pages (`/api/v1/admin/**`) need an admin account.

### Limits (against guessing and SMS abuse)

| What | Limit |
| --- | --- |
| Tries per code | 5 (the 5th wrong one destroys the code). Every try is counted before checking, so parallel guesses don't get extra tries |
| Codes per phone or email, per network | 3 per 10 minutes, 10 per day |
| Wrong codes per phone or email, per network | 10 per day, then that network gets `429 LOCKED_FOR_TODAY` (the guesser's own network only) |
| Over all networks together (per phone or email) | Past 20 codes or 50 wrong codes in a day, a network that never gave a right code for that number waits between tries: 1 minute, then 2, 4 … up to 60 (`429 TRY_LATER` with `Retry-After`). No 24-hour lock for everyone any more. A network that gave a right code within 30 days (the owner's home or phone network) keeps its own allowance. Guessing stays bounded: about 70 wrong codes a day over every network |
| Per network (IP; IPv6 counted per /64) | IPv4 address: 200 code requests and 600 code checks per hour (`IP_SENDS_PER_HOUR`, `IP_VERIFIES_PER_HOUR`); high, because mobile operators put thousands of phones behind one IPv4 address. IPv6 /64 (one phone or home): 20 and 60 (`IPV6_SENDS_PER_HOUR`, `IPV6_VERIFIES_PER_HOUR`). The IP is the caller's real one, from the header set in `CLIENT_IP_HEADER` (see the checklist); a header value that is not an IP address is ignored and the connection's own address used |
| Robot check | Sign-in and recovery codes need a Cloudflare Turnstile token (`captchaToken`) once `TURNSTILE_SECRET_KEY` is set (400 `CAPTCHA_REQUIRED` / `CAPTCHA_FAILED`). If Cloudflare doesn't answer, the code is sent anyway; the limits still hold |
| Email codes per account | 10 per day |
| All code SMS together (the SMS budget) | `SMS_DAILY_LIMIT` per day (default 50,000) and `SMS_HOURLY_LIMIT` per hour (default 10,000). From 80% of the day's budget, or once the hour's cap is reached, only people who signed in within the last 30 days (and signed-in people asking for a delete or email-change code) still get codes; a number without a recent sign-in gets `503 SMS_PAUSED` with `Retry-After`. Everyone stops only when the whole daily budget is used. Alerts: a WARN "80% of the daily SMS limit used" (once a day), an ERROR "SMS for new numbers paused" (once an hour while it lasts), an ERROR "Daily SMS limit ... reached" (once a day). Only SMS that go out count, so refused numbers never use the budget up. See "SMS budget" below |
| JSON request body | 64 KB (only `POST /api/v1/files` may be larger, up to 10 MB) |

Limits count per phone **and** network, so a stranger guessing your number from their own network locks only
themselves; over many networks they only slow their own next tries down, never yours. Every 429 carries a `Retry-After` header (seconds to wait).

**SMS budget (why it scales).** One global daily number used to stop sign-in for everyone the day real traffic grew
past it. Now the daily budget is a setting to raise with growth, an hourly cap stops a burst from eating the day in an
hour, and near either limit the people already using the app (an account that signed in within 30 days: a refresh
token made then) keep getting codes while new or made-up numbers wait. Recovery codes go to a new phone and never
look this up. The trade-off: only while the budget is nearly used, whether a code is sent tells the caller whether that
number signed in within 30 days; the per-network and per-phone limits still apply. Point alerts at the three log lines
above; when they fire on real traffic, raise `SMS_DAILY_LIMIT` / `SMS_HOURLY_LIMIT`.

"Signed out everywhere" (recovery, or a copied refresh token) takes effect at once: every access token carries a
session number, and older numbers are refused on their next call.

**Refresh grace.** A swapped refresh token coming back within 30 seconds of its swap
(`app.auth.refresh-grace-seconds` / `REFRESH_GRACE_SECONDS`; 0 = off), while the token it was swapped for has never
been used, gets a new pair, and that unused token stops working ("sign in again" if it ever turns up, never an
alarm): the app reloaded or lost the reply while its refresh was on the way and never saved the new pair. Otherwise
the rule is as before: a swapped token coming back within 60 seconds (after its successor was used, or 30 to 60 s
after the swap) counts as the app retrying and gets 401 `INVALID_REFRESH_TOKEN` ("sign in again" on that device only);
later than 60 seconds it counts as copied: every session ends (401 `REFRESH_TOKEN_REUSED`). An expired token, or a
test account whose test mode ended, never gets a grace pair. The grace may be set from 0 to 60 seconds (the app
refuses to start otherwise), and swap times are the database's clock, so servers with different clocks agree.

The trade-off, precisely: someone who stole the old token can swap it for a pair of their own only within those 30
seconds after the real phone's swap, and only while the real phone hasn't used its new token since. The token they
replace is marked `GRACE_REPLACED`: a phone that really reloaded never saved it, so it never sends it; if the real
phone sends it after the grace (it did save it, so the old token was someone else's), every session is signed out,
the thief's too (once per token, like any copy). Within the grace it is only "sign in again". Two refreshes
with the same token at the same moment (from two devices, or two tabs without the apps' shared lock) run one after
the other on the person's row: the first gets the pair, the second 409 `TRY_AGAIN` (the apps keep the session and use
the token saved by the first); the chain never forks into two live tokens. The apps need no change: they already
refresh one at a time across tabs, save the new pair, sign out only on 401/403/400, and keep the session on 409.
Swapped tokens are kept 30 days (the refresh lifetime), so a copy is caught even if a thief kept refreshing along a
chain of tokens and the owner's phone comes back days later (see Housekeeping). Session numbers in Redis
(`session-gen:{user}`) expire 31 days after their last change, so Redis doesn't keep one key per person forever.
They never go back: ending all sessions sets the number to the larger of "current + 1" and Redis's clock in
milliseconds, so a key that expired and starts again can't leave an older token alive.
Only a refresh token that was already swapped
coming back counts as copied; an old device retrying a signed-out token just gets "sign in again".

### Endpoints (`/api/v1/auth`)

| Call | What it does |
| --- | --- |
| `POST /otp/send` `{phone, captchaToken, app}` | Sends a code. `+91` and a leading `0` are fine. 429 after 3 codes in 10 minutes. `app` is optional: `CUSTOMER` or `PARTNER` (any case), the app asking, so the SMS carries that app's hash for SMS Retriever; missing or any other value gets the plain code SMS, never an error |
| `POST /otp/verify` `{phone, code}` | Signs in (creates the account the first time) |
| `POST /refresh` `{refreshToken}` | New token pair |
| `POST /logout` `{refreshToken}` | Ends this session, 204 |
| `POST /logout-all` | Signs out every device at once, this one too (204) |
| `GET /me` · `PATCH /me {name?, language?}` | The signed-in person (with `language`: `"hi"` or null) · set your name (salons see it on bookings) and/or the language your messages are written in (see "Messages in the reader's language") |
| `POST /me/delete-code` · `POST /me/delete {code}` | Delete your account: a code to your own phone, then 204. 409 `SHOP_OWNER` for a shop owner: close the shop (`POST /shops/me/close`) or hand it over (`POST /shops/me/handover`) first. See below |
| `POST /email/send-code` `{email, phoneCode?}` | Sends a 6-digit code to the email (10 min). Replacing an already verified email also needs `phoneCode` |
| `POST /email/change-phone-code` | Sends a code to your own phone, needed to replace a verified email. The old email is told after the change |
| `POST /email/verify` `{email, code}` | Marks the email verified |
| `POST /email/google/start`, `POST /email/google` `{idToken, phoneCode?}` | The same, proven by a Google account instead of a code (see "Continue with Google") |
| `POST /recover/start` `{email, newPhone, captchaToken}` | Lost phone: a code to the verified email and one to the new phone |
| `POST /recover/complete` | Both codes right: moves the account to the new phone and ends every old session |
| `POST /admin-code/send` | Admins only (the admin website's second step): a 6-digit code to your verified email, for this device's sign-in (10 min). 202; 403 `NOT_AN_ADMIN`; 409 `EMAIL_REQUIRED`; 401 `SIGN_IN_AGAIN`; 429 past 20 a day; 503 `EMAIL_FAILED`. See "The admin website's email step" |
| `POST /admin-code/verify` `{code}` | That code right: this device's sign-in gets admin access for 12 hours, across refreshes. 200 `{accessToken, accessExpiresAt, user}` (keep your refresh token). 400 `WRONG_CODE` / `CODE_EXPIRED`, 429, 403 `NOT_AN_ADMIN` |
| `POST /me/phone/send-code` `{newPhone}` | Signed in, changing the number: a code to the new number and a second code, to the verified email or (without one) to the number the account has now. 200 `{secondCodeTo: EMAIL\|PHONE, sentTo}` (masked). 400 `INVALID_PHONE`, `SAME_PHONE`; 403 `ADMIN_PHONE`; 409 `PHONE_IN_USE`, `TEST_ACCOUNT`, `TEST_PHONE`; 409 `PHONE_CHANGE_TOO_SOON` (no verified email and this sign-in is under 24 hours old: `details.retryAt`, Retry-After; Nikhil's F1); 429 `TOO_MANY_CODES` after 5 tries a day per account |
| `POST /me/phone` `{newPhone, phoneCode, secondCode, device}` | Both codes right: the same account moves to the new number, every other device is signed out, this one gets new tokens (200 as `otp/verify`). 400 `SEND_CODES_AGAIN` (the account's email changed since), the code errors, 409 `PHONE_IN_USE` (taken meanwhile) |

### The admin website's email step

An admin's phone number alone used to open the admin website: whoever got their SIM (a SIM swap, a stolen phone) got
everything a field agent or super admin can do. Now an admin who signs in with the phone code is signed in to their
own account as usual, but **has no admin access** (`/api/v1/admin/**` answers 403) until they also type a code sent to
their **verified email**, on that device:

```mermaid
sequenceDiagram
    participant W as Admin website
    participant B as Backend
    participant E as Admin's email
    W->>B: POST /auth/otp/verify (phone code)
    B-->>W: tokens, user.adminCodeNeeded = true (no admin access yet)
    W->>B: POST /auth/admin-code/send
    B->>E: "Your Clozest admin sign-in code is 123456"
    W->>B: POST /auth/admin-code/verify {code}
    B-->>W: new access token with admin access, adminCodeNeeded = false
    Note over W,B: every refresh on this device keeps it for 12 hours (ADMIN_CODE_HOURS), then the step is asked again
```

- **Per device:** the code is tied to the device's sign-in (the session in the token, `sid`), and admin access is kept
  per sign-in in `admin_sessions` (V86). A code asked for on the owner's laptop doesn't work on a thief's phone, and
  passing the step on one device gives nothing to another.
- **12 hours** (`app.auth.admin-code-hours`, `ADMIN_CODE_HOURS`, 1 to 24): from the moment the code was typed. After
  that, the next refresh gives a token without admin access and `adminCodeNeeded: true`, and the website asks again.
- **Who:** only admins (`admin_role` ADMIN or SUPER_ADMIN, read from the database at every sign-in and refresh).
  Removed from the team: no admin access at the next refresh, as before. Customers, salon owners and staff never see it.
- **No verified email:** 409 `EMAIL_REQUIRED` (the admin website already asks for the email at the first sign-in).
- **An admin's email is the team's:** an admin can confirm the email a super admin put on the Team page, never swap in
  another themselves (`/auth/email/send-code` and `/verify` answer 403 `ADMIN_EMAIL`). Otherwise a stolen SIM alone
  would pass the step: change the email with a code sent to the phone, then receive the admin code there. A super
  admin changes an admin's email on the Team page (which signs them out everywhere, as before).
- **Taken off the team and added back:** a pass from before they rejoined (`users.admin_since`) no longer counts.
- **A device that signed out** can't use a leftover access token to pass the step (401 `SIGN_IN_AGAIN`).
- **Limits:** 20 codes a day per admin, the usual per-network limits, 5 tries per code.
- `adminCodeNeeded` is in `user` of every token answer and in `GET /auth/me`. The partner and customer apps ignore it.

### Changing the phone number (signed in)

The customer and partner apps both have it (Profile / More → Mobile → Change). It works like recovery, but signed in:

1. `POST /me/phone/send-code`. Refused first: the same number; an admin (changed on the Team page, whose edits carry
   a version); a test account (it can't become someone's real account this way); a number on the test list. Then
   the try is counted (5 a day per account, `tryHit`, so parallel calls can't pass it), and only then a number that
   already has an account is refused: at most 5 numbers a day can be asked about. The code to the new number and the
   second code are each bound to this account and that new number (another account's code, or the code sent for
   another number, doesn't work). The second code goes to the verified email, or, without one, by SMS to the
   account's current number, so a borrowed phone with the app open can't move the account alone. A SIM swap would
   have the number's code, and could add its own email: so the change is allowed at once only when the email was
   verified 24 hours ago or more (its inbox gets the second code), otherwise only once both this sign-in and the
   email (if any) are at least 24 hours old, max(sign-in start, email verified) + 24 hours
   (`AuthService.requireSettled`: the sign-in's start is the oldest kept token of it; both steps; 409
   `PHONE_CHANGE_TOO_SOON` "For your safety, you can change your number after {time}." with `details.retryAt`;
   Nikhil's F1 and F4). Recovery through an email verified under 24 hours ago is answered as if no account had it.
2. `POST /me/phone`: both codes are checked first. Then, under the user row's lock, everything is checked again (the
   refusals above, the number still free, the second code still the right kind: an email verified meanwhile answers
   `SEND_CODES_AGAIN`). The number is set; shop invitations and hand-over requests waiting for the old number are
   cancelled, so its next holder never sees them and the shops never see the new number (they can ask again; also
   one from the person's own shop to the new number: `PhoneChangeListener`, `ShopPhoneChange`);
   every refresh token is revoked, access tokens stop at once (Redis) and devices stop getting messages
   (`SignOutEverywhereListener`; the app registers this device again); salons' screens showing the customer's number
   are told first (`PersonDetailsListener`). The codes are used up last, in the same transaction, so a refusal or a
   failure on the way keeps them for another try. It is the same account: bookings, a shop, ratings and history all
   stay. Afterwards the old number gets an SMS ("moved to a number ending …", not under the daily SMS cap, when
   `app.sms.account-moved.enabled` is on) and the email a notice. The old number can sign up again later as a new
   account.

### Finishing sign-up

The app asks, in this order: phone → OTP (`otp/verify`, `newUser: true` the first time) → email → its code
(`/email/send-code`, `/email/verify`; the email is how a lost phone number is recovered) → "What should we call you?"
(`PATCH /me {name}`). `GET /me` shows `emailVerified` and `name`, so the app can resume where the person stopped.
Until the email is verified and the name set, booking a salon and registering a shop answer
**403 `PROFILE_INCOMPLETE`** with `details.missing` (`["email", "name"]`, `["name"]`, ...); browsing works without
them. A barber linked by the owner needs nothing: his account is the owner's doing, and he signs in with the phone.

### Deleting an account

Refused with 409 when a booking starts within the hour or is in progress (`BOOKING_SOON`): deleting and signing up again with the same
phone must not be a way round a late-cancel strike.

**While online booking is paused (V332)** the account may go too (before: 409 `BOOKING_BLOCKED` until the pause ended). The pause stays on the number until it
ends, at most 30 days (`BookingPauses`, `booking_paused_numbers`): a new account with that number gets 403 `BOOKING_BLOCKED` until then, also after
deleting again. What is kept is a keyed hash (HMAC-SHA256 under `PRIVACY_VAULT_KEY`, `PrivacyVault.mark`) and the end: no number, no account, no reason; it
is deleted within an hour of the end. Whoever holds both the database and that key could test numbers against it. A paused account that moves to another
number leaves the pause on the old one as well. `GET /auth/me/delete` says before deleting until when it stays (`bookingPausedUntilDay`: the India date to show). Strikes that didn't lead to
a pause go with the account, as before. A new vault key ends these pauses early.

One account works across every part of the app (kirana, salon, ...), so deleting it never deletes rows other
records point at. Instead, in one transaction: each module closes what is still open for the person
(`AccountDeletionListener`: the salons they saved and those whose messages they stopped are deleted, upcoming salon bookings are cancelled with no strike and the salon is told "a customer
deleted their account", a barber's sign-in is unlinked, walk-in access goes,
waiting messages are cancelled and the text of all their messages emptied, devices forgotten), a helper or
barber leaves their shop, every device is signed out and its device label cleared, and the `users` row loses its
phone, name and email (`deleted_at` is set). Past bookings, strikes and shop records stay, showing no name. A
booking or move waiting behind the deletion, or a token from before it, is refused (401). Messages to a salon about earlier
bookings (sent, or still waiting to go out) keep the name the salon saw then. The same phone can later sign up as a new
account. A module added later (kirana orders) plugs in its own `AccountDeletionListener` to cancel its open items.

## How shops work

A person registers one shop (for now) and becomes its **OWNER**; the owner adds helpers by phone.
Every shop gets a plain number as its code (1001, 1002, ...), given out by the database.

```mermaid
sequenceDiagram
    participant P as Phone
    participant B as Backend
    participant D as Neon
    P->>B: POST /shops {name, owner, address, pincode, lat/lng, GSTIN?, Udyam?}
    B->>D: shop (DRAFT, next code) + membership (OWNER)
    B-->>P: 201 shop
    P->>B: POST /auth/refresh
    B-->>P: new access token carrying shop + role
    P->>B: PATCH /shops/me {version, changed fields}
    alt version matches
        B->>D: save; Envers adds this new version to shops_aud, with who changed it
        B-->>P: 200 shop (version + 1)
    else someone saved in between
        B-->>P: 409 SHOP_CHANGED (reload and retry)
    end
```

| Call | What it does |
| --- | --- |
| `POST /api/v1/shops` | Registers your shop as `DRAFT`, you as owner. 409 `ALREADY_HAS_SHOP` if you have one. Then refresh your token |
| `POST /api/v1/shops/geocode` | Someone without a shop (registration comes before the shop exists) or a shop's owner; a helper or barber gets 403 `OWNER_ONLY`. `{addressLine, area, city, pincode}` (the same limits as `POST /shops`) → 200 `{latitude, longitude, precision: EXACT\|STREET\|AREA, formattedAddress}` for the pin the owner then drags onto the door. 404 `ADDRESS_NOT_FOUND`, 429 `TRY_LATER` (20 searches an hour, 10 new addresses a day, each), 503 `GEOCODING_OFF` (no `GOOGLE_GEOCODING_KEY`), 503 `GEOCODING_UNAVAILABLE`. See "Finding the salon from its address" |
| `POST /api/v1/shops/reverse-geocode` | The same people and limits as `/geocode` (one budget for both). `{latitude, longitude}` (inside India, else 400 `VALIDATION_FAILED`) → 200 `{addressLine, area, city, pincode, formattedAddress}`, `""` for any part Google didn't give, so the app can fill the form's empty fields from the GPS point. 404 `ADDRESS_NOT_FOUND`; 403, 429 and 503 as for `/geocode` |
| `GET /api/v1/shops/me` | Your shop, its status and your role (`myRole`). 404 `NO_SHOP` if none |
| `PATCH /api/v1/shops/me` | Owner only (403 `OWNER_ONLY`). Send `version` and only the fields to change; `""` removes a kirana's GSTIN/Udyam (a salon has none: they are ignored). A salon's new name, owner, address, area or pincode checks its trade licence again (`licenceCheck` PENDING) |
| `PUT /api/v1/shops/me/photos` | Owner. `{version, ownerPhotoFileId?, shopPhotoFileId?}`: ids of photos uploaded to `POST /files` with purpose `OWNER_PHOTO` / `SHOP_PHOTO` |
| `GET /api/v1/shops/me/members` | Owner. Everyone in the shop: name, phone, role (OWNER, HELPER, BARBER), joined |
| `POST /api/v1/shops/me/helpers` · `DELETE /api/v1/shops/me/helpers/{userId}` | Owner. `{phone, walkIns?}`: **invites** a helper (see "Helpers and barbers join by invitation"). 202 `{message, invite: {id, phone, role, staffId, createdAt, expiresAt, walkIns}}`, the same `message` for any number; no account is made, nobody joins until they accept. 409 `TOO_MANY_HELPERS` (helpers + waiting helper invitations reach 10), 409 `ALREADY_A_MEMBER` (already in this shop), 429 `TOO_MANY_REQUESTS` after 20 invitations a day (one waiting already, asked again, doesn't count), 400 `VALIDATION_FAILED` (`details.phone`: your own number). Remove: membership and walk-in access go, their sessions end at once. A salon's helper sees every barber, starts (also without code), cancels, reassigns and adds breaks; in a kirana the helper's billing and stock rights come with the kirana work |
| `GET /api/v1/shops/me/invites` · `DELETE /api/v1/shops/me/invites/{id}` | Owner. The shop's invitations still waiting (helpers and barbers), by the phone typed, never a name: `[{id, phone, role, staffId, createdAt, expiresAt, walkIns}]`. `DELETE`: cancel one (204; 404 `INVITE_NOT_FOUND` for another shop's) |
| `GET /api/v1/me/invites` · `POST /api/v1/me/invites/{id}/accept` · `.../decline` | Anyone signed in: invitations waiting for their phone, `[{id, shopId, shopCode, shopName, type, area, city, role, createdAt, expiresAt, walkIns}]`. Accept: 200 with the shop (`myRole` HELPER or BARBER), then `POST /auth/refresh`. Decline: 204 (the owner is told). 404 `INVITE_NOT_FOUND` (not for your phone), 409 `INVITE_GONE` with `details.status` (`ACCEPTED`, `DECLINED`, `CANCELLED`, `EXPIRED`, `CLOSED`, `CHANGED`, `STAFF_CHANGED`), 409 `ALREADY_IN_A_SHOP` (leave your shop first), 409 `TOO_MANY_HELPERS` |
| `POST /api/v1/shops/me/leave` | A helper or barber leaves the shop (204), e.g. a phone added without asking. A barber's profile, hours and bookings stay with the salon; only his sign-in goes. 409 `OWNER_CANT_LEAVE` |
| `PUT /api/v1/shops/me/registration-document` | The owner (403 `OWNER_ONLY`): the shop's document, **optional**, added, replaced or removed at any time. A salon's **trade licence** (`type: "TRADE_LICENCE"`); a kirana's **trade licence or Shops and Establishments certificate** (`"TRADE_LICENCE"` or `"SHOPS_ESTABLISHMENT"`). Any other `type`: 400 `VALIDATION_FAILED` naming `type`. `{version, type, fileId}`, `fileId` a `POST /files` upload with purpose `REG_DOC` (a photo, cleaned like the others, or a PDF kept as it came; only the owner uploads, opens or deletes it). 200 with the shop: `registrationDocType`, `registrationDocFileId`, `licenceCheck` (`PENDING` now), `licenceCheckReason`, `licenceValidUntil`, `registrationDocCheckedAt` (the owner's only). Checked automatically (see "The trade licence, checked automatically" below; a kirana's rules in "A kirana's documents"); the shop's status doesn't change (an approved one stays live). The same file again: nothing changes, unless its check FAILED (then it is checked again). 400 `VALIDATION_FAILED` naming `fileId`, 409 `SHOP_CHANGED` |
| `DELETE /api/v1/shops/me/registration-document?version=` | The owner removes it (a salon's or a kirana's): no "Licensed" badge; the status doesn't change; the upload stays for him to delete. 409 `SHOP_CHANGED` |
| `GET /api/v1/admin/shops/licence-ai-usage` | Super admins: the licence checks' AI this credit period (reads, cost of the budget), whether Anthropic refuses our account, whether the key is set and who the alerts reach. See "Credit alerts for the licence checks" |
| `POST /api/v1/admin/shops/{id}/registration-document/recheck` · `GET /api/v1/admin/shops/licences-to-follow-up` | Send the licence for checking again; the super admins' list of licences not accepted or waiting long. See "The trade licence, checked automatically" |
| `POST /api/v1/admin/shops/{id}/registration-document/remove` | `{version, reason}`: a wrong or someone else's licence comes off; the owner gets `SHOP_DOCUMENT_REMOVED` with the reason; a note on the timeline. Any status but CLOSED; a field agent only for a business assigned to them. 409 `NO_DOCUMENT`, `SHOP_CHANGED`, `WRONG_STATUS`. (No one marks a licence as checked: the automatic check decides) |
| `PUT /api/v1/shops/me/type` | Owner (403 `OWNER_ONLY`). `{version, type: KIRANA\|SALON}`: the kind of shop picked by mistake, changed **while registering** (DRAFT, never approved; a registration sent back counts). Name, owner, address, pin, photos and video stay. The document stays and is **checked again for the new kind** (a kirana's trade licence must be a grocery or general store's); a Shops and Establishments certificate, a kirana's only, comes off a shop becoming a salon (its upload released: a salon has no screen for it). A salon's services and hours, and a kirana's UPI ID, food answer and GSTIN (a salon never shows one), stay stored and are used again if it changes back. A `NOTE` on the field team's timeline ("Owner changed it from kirana to salon while registering"). The same type again: 200, nothing changes. 409 `WRONG_STATUS` (submitted, or ever approved), 409 `HAS_BARBERS` (a barber has his own sign-in here, or is invited: a kirana has no barbers), 409 `HAS_COUNTER_DATA` (a kirana sent back after its visit that already has bills, products, khata customers, helpers or a helper invitation waiting stays a kirana: a salon would hide them), 409 `SHOP_CHANGED`, 429 `TOO_MANY_REQUESTS` past 10 changes a day, 400 naming `type`. A barber invitation sent at the same moment as a change to kirana is refused (409 `NOT_A_SALON`, read again under the members' lock). Access to the salon and kirana screens follows at once (read from the database on every call, never from the token) |
| `POST /api/v1/shops/me/submit` | Owner. `{version}`: DRAFT → PENDING_VISIT. 409 `PHOTOS_REQUIRED` until both photos and the shop's video (a salon's and a kirana's) are set; then 409 `REGISTRATION_INCOMPLETE` with `details` naming what is still missing: for a salon each of `services` (at least one active) and `hours` (the opening hours); for a kirana each of `upiId` (`PUT /kirana/settings/upi-id`), `sellsFood` (the answer to "do you sell any food items?", `PUT /kirana/settings/sells-food`) and, when it sells food, `fssai` (its FSSAI licence, `PUT /kirana/online/fssai`: one still being checked will do, a refused or expired one won't; the message says which). The registration document is optional |
| `POST /api/v1/shops/me/close` | Owner. `{version, reason?}` (reason 2–200 characters, for the field team): closes the shop for good, see "Closing a shop or handing it over". 200 with the shop (`status: CLOSED`). 409 `SHOP_CHANGED` for a stale version, 403 `OWNER_ONLY` |
| `POST /api/v1/shops/me/handover` · `GET` · `DELETE` | Owner. `{phone, version}`: asks the person with that phone to take the shop over. 202 `{message, handover: {id, phone, createdAt, expiresAt}}`, the same `message` for any number. 409 `HANDOVER_PENDING` while one waits, 429 `TOO_MANY_REQUESTS` after 5 a day, 400 `INVALID_PHONE` / `VALIDATION_FAILED` (`details.phone`: your own number). `GET`: the waiting one (404 `NO_HANDOVER`). `DELETE`: cancel it (204, also when none waits) |
| `GET /api/v1/me/handover` · `POST /api/v1/me/handover/{id}/accept` · `.../decline` | Anyone signed in: requests waiting for their phone, `[{id, shopId, shopCode, shopName, type, area, city, ownerName, createdAt, expiresAt}]`. Accept: 200 with the shop (`myRole: OWNER`), then `POST /auth/refresh`. Decline: 204. 404 `HANDOVER_NOT_FOUND` (not for your phone), 409 `HANDOVER_GONE` with `details.status` (`ACCEPTED`, `DECLINED`, `CANCELLED`, `EXPIRED`, `CLOSED`, `OWNER_CHANGED`), 409 `ALREADY_IN_A_SHOP` (you work in another shop: leave it first), 403 `PROFILE_INCOMPLETE` |
| `GET /api/v1/admin/shops?type=&group=` | Field team (admins) only, else 403. A group's shops with links to both photos (see "The admin website"). The older `?status=` form is gone: without `type` and `group`, 400 `VALIDATION_FAILED` |
| `POST /api/v1/admin/shops/{id}/approve` | Field team. `{version, note?}` from the page they checked: PENDING_VISIT → APPROVED after the visit (customers can find it from now on), or a live shop's re-check done (stays APPROVED, `recheckSince` cleared, new bookings open again, the owner gets `SHOP_RECHECKED`). 409 `SHOP_CHANGED` if the owner changed something since (reload, check, approve), 409 `WRONG_STATUS` from another status or when nothing waits for a check |
| `POST /api/v1/admin/shops/{id}/reject` | Field team. `{version, reason, note?, checklist?}`: the visit didn't pass but can be fixed, PENDING_VISIT → DRAFT. The owner sees `statusReason`, fixes it and submits again. Bookings already made stay (suspend to cancel them). A live shop's re-check: 409 `WRONG_STATUS` (ask the owner to fix instead) |
| `POST /api/v1/admin/shops/{id}/ask-to-fix` | Field team. The same body: a live shop's re-check needs a fix. It stays as it is (live) and keeps its place in the queue; the owner sees `statusReason` and gets `SHOP_FIX_ASKED`; his next change answers it. Timeline `FIX_ASKED`. 409 `WRONG_STATUS` for anything else |
| `PATCH /api/v1/admin/shops/{id}/address` | Field team. `{version, addressLine, area, city, pincode, latitude, longitude}` (the owner's limits): the verified address or pin changed by them (any status but CLOSED; a field agent only for a business assigned to them, never their own). No re-check; a timeline note with the old and new address; the owner gets `SHOP_ADDRESS_CHANGED`; pending booking messages get the new address; a waiting business whose pincode changed goes by the assignment rule. 409 `SHOP_CHANGED` / `WRONG_STATUS` |
| `POST /api/v1/admin/shops/{id}/suspend` | Field team. `{version, reason, note?, checklist?}`: APPROVED or PENDING_VISIT (e.g. found shut at its visit) → SUSPENDED, off the app at once (no booking can be made). A salon's upcoming online bookings are cancelled within seconds by the background job (`SalonClosingJob`, as for a closing; a suspension reinstated before it is done stops it, the rest stay) and each customer is told ("isn't taking online bookings for now"; the field team's reason goes only to the owner). The salon can still run its own day (walk-ins) |
| `POST /api/v1/admin/shops/{id}/reinstate` | Field team. `{version, note?}`: SUSPENDED → PENDING_VISIT, back in the visit list; live again only once approved after a new check (so nothing changed while suspended goes live unchecked). Cancelled bookings stay cancelled |

The owner gets a message for each field-team decision (approved, sent back, suspended, reinstated).

### Finding the salon from its address

At registration the owner may not be standing in the salon, so the phone's GPS would put the pin at home. "Find my
salon on the map" sends the typed address to `POST /shops/geocode`; the backend asks Google's Geocoding API (classic
v3 endpoint) and answers where it is, and the app drops the pin there for the owner to drag onto the door. GPS stays
the other way, and the field team checks the pin on its visit either way.

```mermaid
sequenceDiagram
    participant P as Partner app
    participant B as Backend
    participant R as Redis
    participant G as Google Geocoding
    P->>B: POST /shops/geocode {addressLine, area, city, pincode}
    Note over B: a helper or barber: 403 OWNER_ONLY
    B->>R: this person's searches this hour (max 20, else 429 TRY_LATER)
    B->>R: this address asked before? (its point: 30 days, partial match: 1 day)
    alt asked before
        B-->>P: 200 the kept point (Google isn't asked)
    else new address
        B->>R: this person's Google lookups today (max 10, else 429 TRY_LATER)
        B->>R: everyone's Google lookups this Pacific day (max 280, else 503 GEOCODING_UNAVAILABLE)
        B->>G: address, components=country:IN|postal_code, region=in, key (4 s in all)
        G-->>B: OK / ZERO_RESULTS / an error status
        B->>R: keep the point (if Redis doesn't take it, the answer still goes back)
        B-->>P: 200 {latitude, longitude, precision, formattedAddress} / 404 ADDRESS_NOT_FOUND / 503
    end
```

- **Precision:** Google's `location_type` becomes `EXACT` (ROOFTOP: the building), `STREET` (RANGE_INTERPOLATED) or
  `AREA` (GEOMETRIC_CENTER, APPROXIMATE); a `partial_match` (Google matched only part of the address) is always `AREA`. Indian addresses are often only found to the street or area, which is why
  the owner always drags the pin; the app says so for STREET and AREA.
- **Errors:** ZERO_RESULTS, or a result outside India, is 404 `ADDRESS_NOT_FOUND`. Any other Google status
  (OVER_QUERY_LIMIT, REQUEST_DENIED, ...), a non-200 answer, an unreadable answer, a timeout (2 s to connect, 4 s for
  the whole answer, headers and body, no retries) or no network is 503 `GEOCODING_UNAVAILABLE` ("use your location").
- **Who:** someone registering (no shop yet) or a shop's owner. Helpers and barbers get 403 `OWNER_ONLY`. Customers
  setting a saved place search through their own endpoints (see "Customers' saved places"), with the same limits.
- **Cost guard:** at most 280 calls to Google a day for the whole backend, under the 300 a day set as the quota in
  Google Cloud (Google's free allowance is 10,000 a month). Customers' saved places may use at most 100 of them
  between all customers (`geocode-day-customers:` counter), so owners registering keep at least 180 from the
  customer app's searches. (Someone registering can't be told apart from a customer, so an account calling
  `/shops/geocode` directly counts as registering; the per-person limits still hold it to 10 lookups a day.) A search
  refused by a later cap gives back what it counted on the way (`RateLimiter.giveBack`), so a refusal never uses up a
  person's allowance. The day is Google's: it starts at midnight Pacific time
  (12:30 IST in summer, 13:30 IST in winter), the moment Google's own quota resets. Per person: 20 searches an hour
  and 10 calls to Google a day (only new addresses count, and not once everyone's day is used up), so one account
  can't use up everyone's day. What is
  shared between people is in Redis by a hash of the tidied address: **only the point**, 30 days (a partial match 1 day). Google's
  terms let nothing else be shared, and the point no longer. A kept point comes back with precision `AREA` and the address as this
  person typed it. Until 26 Dec 2026 the address text was kept too: nobody reads those entries, and `OldAddressCache` deletes them 10
  minutes after a start. If Redis is down the search answers 503 `SERVICE_BUSY` before Google is called; only keeping an
  answer may fail (logged as a WARN), and the owner still gets the pin.
- **The key:** `GOOGLE_GEOCODING_KEY`, restricted in Google Cloud to the Geocoding API only. It goes only in the
  request URL to Google, which is never logged; logs carry Google's status word only, never the address or Google's
  `error_message`. Without the key the call answers 503 `GEOCODING_OFF` and the app hides the button.

**The other way round:** after "Use my location", the app asks `POST /shops/reverse-geocode` with the GPS point and
fills only the address fields the owner left empty. The backend asks Google with `latlng` (rounded to 4 decimals, about
11 m), `result_type=street_address|premise|route|sublocality|locality|postal_code`, `region=in` and `language=en`,
and maps the first result's `address_components`: `addressLine` = the building (premise, else street number) and the
street (route), `area` = sublocality_level_1, else sublocality, else neighborhood, `city` = locality, else the
district (administrative_area_level_2), `pincode` = the postal code only when it is a 6-digit Indian pincode. Answers
are address text, so they are never kept. It shares everything with the forward search: who may
ask, the per-person limits and the day's Google cap, timeouts, key safety and the Redis rules.

### Customers' saved places

The customer app finds salons near the phone's GPS point, or near a saved place: Home, Work, or another with a name
of its own ("Gym", "Mom's place"), up to 10 a person, one Home and one Work. Each is set exactly like a salon's
address at registration: the four address fields, then a pin from the typed address (`POST /me/places/geocode`) or at
the phone's GPS point (`POST /me/places/reverse-geocode` fills the empty fields), which the customer drags onto the
building. Only the customer ever reads them; salons never see them, and deleting the account deletes them
(`PlacesAccountDeletion`).

| Call | Answer |
| --- | --- |
| `GET /api/v1/me/places` | Home, Work, then the others in the order saved: `[{id, kind: HOME\|WORK\|OTHER, name, addressLine, area, city, pincode, latitude, longitude, updatedAt}]` (`name` only for OTHER) |
| `POST /api/v1/me/places {kind, name?, addressLine, area, city, pincode, latitude, longitude}` | 201 the place. 400 `VALIDATION_FAILED` (OTHER needs a `name` of 2–30; addressLine 2–200, area 2–100, city 2–60, a 6-digit pincode, the pin in India); 409 `PLACE_KIND_TAKEN` (a Home or Work already: `details.placeId`); 409 `TOO_MANY_PLACES` (`details.max` 10) |
| `PUT /api/v1/me/places/{id}` (the whole place) | 200 the place; 404 `PLACE_NOT_FOUND` (not this person's, or deleted); 409 `PLACE_KIND_TAKEN`; 400 |
| `DELETE /api/v1/me/places/{id}` | 204, also when it was gone already |
| `POST /api/v1/me/places/geocode {addressLine, area, city, pincode}` | as `POST /shops/geocode` (same cache and per-person limits), for anyone signed in; 503 `GEOCODING_UNAVAILABLE` also once customers have used their 100 lookups of the day |
| `POST /api/v1/me/places/reverse-geocode {latitude, longitude}` | as `POST /shops/reverse-geocode`, with the same customer rules |

Text is cleaned like a shop's address (`TextCleaner`); the pin is kept to 6 decimals. Adds and changes of one person
take an advisory lock (`pg_advisory_xact_lock(7104, …)`), so two phones adding at once can't pass 10 or save two
Homes; the unique index on `(user_id, kind)` for Home and Work backs it up. The places module reaches the address
search through `common.context.AddressSearch` (implemented in shops by `CustomerAddressSearch`), so the modules stay
independent.

### Closing a shop or handing it over

An owner can't leave their shop or delete their account while they own it (409 `OWNER_CANT_LEAVE`, `SHOP_OWNER`).
They close it, or hand it over.

**Closing** (`POST /shops/me/close`): in one short transaction, the shop becomes **CLOSED** (customers can't find it and
no booking can be made from that moment), a hand-over and invitations waiting are cancelled, and everyone's membership
ends (all of them together: a few statements however many people): helpers and barbers as if
removed (walk-in access and a barber's sign-in go, their sessions end at once), and the owner's own. The owner keeps
their sessions and simply has no shop: `GET /shops/me` answers 404 `NO_SHOP`, they may register a new shop or delete
their account; the app calls `POST /auth/refresh`. Every online booking still to come is cancelled **in the background**
by `SalonClosingJob` (every 10 s, 500 a slice, each its own transaction, rows a customer holds at that moment skipped and
taken next round), and each customer is told ("The salon has closed."): a salon with 2,000 bookings ahead closes in
one short request and its customers are told within seconds. Everyone's salon messages are hidden from their lists at
once and deleted in slices by `SalonMessagePurgeJob` (see "Built for scale"). Asking again (a lost reply) answers the closed shop again. The
timeline gets `CLOSED` with the reason. **A closed shop is never opened again**: its owner registers a new one (a fresh
field visit, a new shop number). Its rows stay (bookings, history, timeline, photos), so customers' past bookings
and the field team's records still show it; the admin website lists it in the `CLOSED` group and no decision applies
to it (409 `WRONG_STATUS`).

**Handing over** (`POST /shops/me/handover {phone, version}`): the owner names a phone number. The answer is always
"If that number has a Clozest account, they'll see your request." (whether or not it has one), so this can't be used
to find out who uses Clozest; a shop may ask 5 times a day. The person with that phone sees it after signing in
(`GET /me/handover`; they also get a message in the partner app if they have an account), and accepts or declines. One
request waits per shop; it runs out after 7 days; the owner can cancel it. Accepting needs a verified email and a name
(as registering a shop does), and either no shop or a place in this shop (a helper or barber is promoted; a barber's
own sign-in on his barber profile goes, the profile, hours and bookings stay). On accept, in one transaction: **the old
owner leaves the shop** (as if removed: their sessions end, their salon messages go; they may then delete their account
or register a new shop) and the person becomes its OWNER; the timeline gets `HANDED_OVER` (it doesn't move the shop in
the field team's lists); both are told. The shop's details, photos, bookings and status stay as they are: the new owner
should check the owner's name and photo, and changing the photo sends the shop for a re-check as before.

### Helpers and barbers join by invitation

Nobody is added to a shop without saying yes. The owner names a phone: as a helper (`POST /shops/me/helpers`), or as
a barber's own sign-in (`PUT /salon/staff/{id}/login`, or `phone` when adding the barber). The answer is the same
whether or not that number has an account; no account is made and no name is shown, so it can't be used to look up
who a number belongs to, and nothing says whether the person already works in a shop (they learn that themselves
when they accept: 409 `ALREADY_IN_A_SHOP`). A shop invites at most 20 times a day; asking the same phone again answers
the invitation already waiting. The person sees it after signing in with that phone (`GET /me/invites`; a message in
the partner app if they already have an account) and accepts or declines; it runs out after 7 days. The owner sees
the waiting ones (`GET /shops/me/invites`) and cancels them; a barber's waiting one shows on his profile
(`invitedPhone`) and goes when he is unlinked, switched off or invited with another phone. Closing or handing over the
shop cancels them all. Helpers and barbers who joined before this version stay as they are.

**Walk-ins with the invitation (V295).** Both calls take an optional `walkIns` (a salon only; 400 in a kirana): kept with the
invitation, shown to the owner and to the person invited, and given (`walk_in_access`) in the same transaction as the
membership when they accept, by what the invitation says at that moment. Not sent for a phone that waits already: it stays as it
is; sent with another value: that invitation is changed, not a second one made, and it doesn't count among the 20 a day. Declined,
cancelled, run out: nothing is given. Accepting an invitation without it takes away access left from before. The message to the
person invited and the one to the owner when they join say that they see everyone's day (`SHOP_INVITE.walkIns`,
`SHOP_INVITE_ACCEPTED.walkIns`). Whether the caller is still the owner is asked again under the shop's row: after a hand-over 403.

Accepting takes the shop's row (shared), the person's membership, their account row, for a barber his profile (the
owner's unlink and switch-off take it first too, so a switched-off profile answers 409 `INVITE_GONE` /
`STAFF_CHANGED`), then the invitation: every step takes them in this order and can only wait for another.

**Races.** Every step takes the shop's row first (closing, asking, cancelling, accepting, declining), then the
person's membership, then their account row: they run one after the other. An accept and a close at the same moment:
one of them wins (the close answers 404 `NO_SHOP` after an accept; the accept 409 `HANDOVER_GONE` after a close). The
old owner deleting their account while someone accepts: refused (`SHOP_OWNER`) until the accept committed, then
allowed. A helper accepting while deleting their account: either the deletion is refused (`SHOP_OWNER`, they own it
now) or the accept is (401, or 409 `TRY_AGAIN` when the database broke a tie); the shop always has exactly one live
owner.

Rules: the GPS pin is required and must be inside India; pincode is 6 digits; a kirana's GSTIN is optional,
checked, and stored in capitals (a salon has none; no shop is asked for a Udyam number: anything sent is ignored, and an
old value is never shown); text is
trimmed. Unknown fields are refused with 400 `UNKNOWN_FIELD`, so nobody can send
`"status": "APPROVED"` for their own shop. Status moves DRAFT → (both photos, Submit) → PENDING_VISIT → (field team
visits and approves) → APPROVED; from any status the owner can close it for good (CLOSED). **Once approved, the
address and pin are the field team's to change** (409 `ADDRESS_LOCKED` for the owner; `PATCH /admin/shops/{id}/address`).
A new photo, salon video, or a kirana's GSTIN or Udyam number on an APPROVED shop puts it in the field team's **re-check** (V41): it
stays APPROVED, live and bookable (its helpers and barbers work as usual) and `recheckSince` (owner's
`GET /shops/me`) says since when it waits. The first change sets it; further changes while it waits keep its place in
the queue (the field team sees every change since the last check). The field team then approves it (`recheckSince`
back to null, the owner gets `SHOP_RECHECKED`), asks the owner to fix something (it stays as it is, the owner sees the
reason) or suspends it. A new name or owner's name needs no check. A new address (from the field team) rewrites the
pending booking reminders, so customers are sent to the new place. A photo that a shop or barber uses can't be deleted
(409 `FILE_IN_USE`).

A shop is a **kirana** or a **salon**: send `"type": "SALON"` when registering (left out = `KIRANA`); `GET /shops/me`
returns it. An owner who picked the wrong one changes it with `PUT /shops/me/type` **only while registering** (a draft
never approved, also one the field team sent back); once submitted, and for good once ever approved, it is locked.

## The admin website (`/api/v1/admin`)

For Clozest's own team. Everything here needs an admin's sign-in (the normal phone OTP); anyone else gets 403.
Who is an admin is read from the database on every call, so someone removed is refused at once even with a token
issued before.

**Roles** (`users.admin_role`) **and designations** (`users.admin_designation`, V30):

- `ADMIN` always has a designation; today the only one is `FIELD_AGENT`. A field agent covers a list of 6-digit
  pincodes (`admin_pincodes`) and sees and decides only the businesses assigned to them (see "Field agents and
  assignment" below). More designations may come later, each with its own allowed actions.
- `SUPER_ADMIN` has no designation and no pincodes, and does everything: every business, the team, assignments,
  support and OTP test mode. There may be several. The first is set by hand, once, in Neon:

```sql
UPDATE users SET admin_role = 'SUPER_ADMIN', admin = true WHERE phone = '9xxxxxxxxx';
```

(Sign in once first, so the account exists. `admin` is the old column, kept in step for a version still running
during a deploy.) After that, super admins add and change each other on the Team page. A super admin can't delete
their own account (409 `SUPER_ADMIN`): another super admin changes their role first.

| Endpoint | Notes |
| --- | --- |
| `GET /admin/me` | Who is signed in: `{userId, name, phone, adminRole, designation, testMode: {on, until}}` (`designation`: `FIELD_AGENT` for an admin, null for a super admin; the website shows a red banner while test mode is on) |
| `GET /admin/dashboard` | For `KIRANA` and `SALON`, how many shops are in each group: `FIRST_VISIT` (waiting, never approved), `RECHECK` (waiting, approved before: a live shop whose owner changed a photo, the video, GSTIN or Udyam, which stays APPROVED meanwhile; or a reinstated one), `SENT_BACK` (a draft sent back with a reason), `LIVE`, `SUSPENDED`, `CLOSED` (closed by its owner). A draft never submitted is in no group. Counted at most every 30 seconds (kept in Redis); a field-team decision shows at once, an owner's own step (submitting, a moved pin) within 30 seconds |
| `GET /admin/shops?type=&group=&q=&assignedTo=&unassigned=` | A field agent gets only the businesses assigned to them (`assignedTo` and `unassigned` are ignored for them); a super admin gets all, or one agent's (`assignedTo=<userId>`), or those waiting with no agent (`unassigned=true`; both: 400 `VALIDATION_FAILED`). Each has `assignedTo` (`{id, name}`, null when unassigned). A group's shops, longest in it first (`statusSince`: its latest timeline entry other than a note, so an owner fixing a typo doesn't move it), 50 a page (see "Pages" below), each with `group`, `ownerPhone` and `waitingForVisit` (true for the first visit and the re-check, also a live shop's: Approve is for these; Send back for `PENDING_VISIT`, Ask the owner to fix for a live re-check). `type` and `group` are required (400 `VALIDATION_FAILED`, `details` naming each missing one: `{"type": "is required"}`, `{"group": "is required"}`). `q`: the shop number exactly (`1042` or `#1042`, any length), the owner's phone in part (spaces, `+91` and dashes ignored; at least 3 digits), or the name or owner's name in part. A `q` of 1 or 2 characters that isn't a shop number is 400 `VALIDATION_FAILED` with `details: {"q": "type at least 3 letters"}`; a blank `q` is no search |
| `GET /admin/shops/{id}` | The shop; a salon's barbers and services; `changes` since the moment it was last approved (name, owner, address, area, city, pincode, pin with `pinMovedMetres`, GSTIN, Udyam, photos with the old photo links), so edits a live shop made without needing a visit show up too; the `timeline`, newest first, its first 50 entries, and `timelineNext` (`{afterAt, afterSeq}`, or null when there are no more) |
| `GET /admin/shops/{id}/timeline?afterAt=&afterSeq=` | The rest of the timeline, 50 a page: `{items: [...], next}` with the same entries as `timeline` and `next` like `timelineNext`. See "Pages" below |
| `POST /admin/shops/{id}/notes {note}` | A note only admins see (2–500 characters), 201 |
| own shops | An admin who works in a shop (owner, helper or barber) can't approve, send back, suspend, reinstate or write notes about it: 403 `OWN_SHOP` "You can't decide on a shop you belong to. Ask another admin." A super admin too. Checked after who may see it (a field agent: 404 for a business not assigned to them) |
| decisions | approve, reject (send back), suspend, reinstate as in "How shops work". The status is checked before the version: when another admin decided first, the answer is 409 `WRONG_STATUS` with `details.status`, not `SHOP_CHANGED`. Now with an optional `note` (admins only, up to 500 characters) and, for send back and suspend, an optional `checklist`: `NAME_BOARD_NOT_VISIBLE`, `OWNER_PHOTO_UNCLEAR`, `PIN_WRONG`, `ADDRESS_MISMATCH`, `GST_UDYAM_MISMATCH`, `SHOP_SHUT`, `OTHER`. The owner sees only the `reason` |
| `GET /admin/team` | Super admins only (403 `SUPER_ADMIN_ONLY` for a field agent, as for every Team, assignment, support and test-mode call). Super admins first, then by when they joined: `{userId, name, phone, email, emailVerified, adminRole, designation, pincodes, pendingVisits, pendingLists, since, version}` (`pendingLists`: the waiting visits per list, e.g. `{"SALON:RECHECK": 2, "KIRANA:FIRST_VISIT": 1}`) |
| `POST /admin/team {phone, email, name, role, designation, pincodes}` | Adds a member, 201 with the member. `role` `ADMIN` needs `designation` `FIELD_AGENT` and 1–300 pincodes (6 digits, not starting with 0; trimmed, each once); for `SUPER_ADMIN` both are ignored. A phone with no account gets one with this name and email; an existing account (a customer's) takes this name and email. Nothing is sent: they sign in with the phone's code, and the email is stored unverified, so they confirm it first thing (an old verified address is told it changed). Their open sessions end. 409 `ALREADY_ADMIN`, `TEST_PHONE` (a test number, or an account made in test mode), `TEST_EMAIL`, `EMAIL_IN_USE` (another account's verified email); 400 `VALIDATION_FAILED` with `details` per field (`phone`, `email`, `name`, `role`, `designation`, `pincodes`) |
| `PUT /admin/team/{userId} {version, phone, email, name, role, designation, pincodes}` | Changes anything about a member (a super admin too), with the `version` the Team page showed: 409 `MEMBER_CHANGED` if someone changed them since. A new phone or email signs them out everywhere (the email unverified again, the old verified address told); 409 `PHONE_IN_USE`, `EMAIL_IN_USE`, `TEST_PHONE`, `TEST_EMAIL`; 404 if they aren't on the team. Pincodes removed, or made a super admin: their waiting businesses go by the rule below. Logged as `ADMIN_EDITED` with what changed |
| `DELETE /admin/team/{userId}` | Removes a member (a super admin too, never yourself: 409 `CANT_REMOVE_YOURSELF`); their sessions end at once, their pincodes go, their waiting businesses go by the rule below |
| `GET /admin/team/coverage` | Every covered pincode with its agents: `[{pincode, agents: [{userId, name, phone}]}]` |
| `POST /admin/shops/{id}/assign {adminId}` | Super admins: a waiting business to this field agent (any pincode), 204; the same agent again changes nothing. 404; 409 `WRONG_STATUS` (not waiting); 400 `NOT_A_FIELD_AGENT`; 409 `OWN_SHOP` (that agent works there) |
| `POST /admin/assignments/move {fromAdminId, toAdminId}` | Super admins: every business waiting for one admin goes to a field agent (leave): `{moved, stayed}` (`stayed`: ones the new agent works in, left where they were). 400 `NOT_A_FIELD_AGENT`, `VALIDATION_FAILED` (the same person) |
| `GET` · `PUT {hours}` · `DELETE /admin/test-mode` | Super admin only. OTP test mode on for 1–8 hours (it switches itself off), or off now |
| `POST /admin/test-mode/phones {phone, label}` · `DELETE /admin/test-mode/phones/{phone}` | Super admin only. The test numbers. 409 `ADMIN_PHONE` (an admin's number), 409 `REAL_ACCOUNT` (a number that already has a real account), 409 `ALREADY_TEST_PHONE`. Removing one signs its test account out |
| `POST /admin/test-mode/emails {email, label}` · `DELETE /admin/test-mode/emails/{email}` | Super admin only. The test emails (stored trimmed and in lower case; `GET /admin/test-mode` lists them as `emails`, each with `inUse`). 409 `REAL_ACCOUNT_EMAIL` (already verified by a real account or an admin), 409 `ALREADY_TEST_EMAIL`. Removing one changes nothing else |

**Field agents and assignment.** A business that starts waiting for a visit (submitted; an approved one changed its
address, photos or video; reinstated) goes to the field agent covering its pincode with the fewest businesses waiting
(the longest on the team on a tie), never to someone who works in it; if nobody covers it, it is Unassigned and a super
admin assigns it. A waiting business that changes its pincode goes through the rule again when its agent doesn't cover
the new one. When an agent stops covering a pincode (removed from their list, made a super admin, taken off the team,
or their account deleted), their waiting businesses there go through the rule too. A super admin can assign any
waiting business to any field agent, or move all of one agent's to another. The assignment stays after the decision,
so an agent still sees the businesses they visited. A field agent sees only their own in the dashboard, the lists and
search; any other business answers 404 for the page, the timeline, notes and decisions; suspending and reinstating are
for super admins. Every assignment is logged (`shop_assignments`: from, to, by whom, why) and the new agent gets an
in-app message ("New visit for you").

Assignments and Team changes take one database lock first (`TeamLock`: exclusive for Team changes, shared for
assignments), then the rows, so a business is never given to an agent whose pincode is being taken away at that
moment, and the two never deadlock. A decision locks the business's row before checking who it is assigned to, so a
reassignment and a decision on the same business wait for each other.

**Known limits (decided):** a super admin can change anything about any member, so adding someone's existing
account and then changing its phone hands that account over; the old phone and verified email are always told (as
account recovery tells them), and every change is in `admin_events`. The last super admin can change their own role:
then one is set again by hand, as the first was. Removing a field agent with thousands of waiting businesses holds the
team lock while each is reassigned, so owners' submits and edits wait for it (seconds at that size); agents normally
have far fewer.

**OTP test mode.** The super admin adds test numbers and test emails; while test mode is on, those sign in and
verify with any 6-digit code, and no SMS or email is sent to them. Everything else always needs the real code.

- Test numbers: only a number nobody has signed in with can be added. The account its first test sign-in makes is
  a test account (`users.test_account`), and only such an account ever takes any code, never a real customer's, a
  shop's or an admin's. It stays signed in only while test mode is on for its number: switching it off, the time
  running out, or removing the number ends its sessions (refresh answers 401 `TEST_MODE_OFF`). If the number's real
  holder later signs in with the SMS code (or the account is recovered onto a real phone), it becomes a normal
  account for good, its email and name are cleared, and every tester still signed in to it is signed out.
- Test emails: an email already verified by a real account or an admin can't be added. Only a test account, with
  test mode on, verifies a listed email with any code; a real account or an admin verifying it gets the real code
  by email as usual. Verified emails stay unique (409 `EMAIL_IN_USE`), but a test account never blocks a real person:
  whoever proves with the real emailed code that the inbox is theirs takes the email, and the test account loses it.
  The any-code path never replaces an already verified email (403 `PHONE_CODE_REQUIRED`, as the normal change flow
  asks for the phone code first), is limited to 10 tries an hour per account (429), and is checked again inside the
  save (test mode off, the number or email removed, or the account claimed meanwhile: 400 `WRONG_CODE`, nothing
  stored); once that check passes it holds those rows until the save commits, so switching test mode off or
  removing the number or email waits for it. A test account never takes an email another account holds. No "email
  changed" notice is sent when a test account leaves a test email; a real account always gets one.
- Recovery ("lost phone") and account deletion always need the real codes.

For testing on the real deployment without SMS credit or real inboxes, switched on for a few hours at a time. Every
change (admins, test numbers, test emails, test mode on and off) is logged in `admin_events`.

**Timeline** (`shop_events`): sent for a visit (owner), changed after approval (owner), approved, sent back,
suspended, reinstated, note, closed (owner, with their reason), handed over (the new owner). A note and a hand-over
don't change `statusSince`. Shops registered before it existed have an empty timeline and count their waiting time
from registration. The photos a shop had when last approved can't be deleted while it waits for its re-check (409
`FILE_IN_USE`): the field team compares them with the new ones. "Last approved" is the history row where it became
APPROVED or where its last re-check was approved (`recheck_since` cleared).

## How salon setup works

A salon lists its services, its barbers, which services each barber does and when each one works. Online bookings
are worked out from exactly these. Anyone in the salon can read the setup; only the owner can change it.

| Call | What it does |
| --- | --- |
| `GET` / `POST /api/v1/salon/services` | List (by `sortOrder`, then name) / add: `name`, `durationMinutes` (5–480, steps of 5), `pricePaise`, `priceIsFrom`, `sortOrder`, `returnAfterDays` (0–180: days after a visit to remind the customer to come back for it, 0 = never; 14 when left out) |
| `POST /api/v1/salon/services/batch` | `{services: [...]}` (1–30, each as for one): all or none, 201 with them in the order sent; without `sortOrder` they go after the salon's services in that order (also for one added alone), so lists and cards show them as added, not alphabetically. The same name twice in the list: 400 `VALIDATION_FAILED` naming `services[i].name`; one an active service already has: 409 `SERVICE_NAME_TAKEN`; the limit counts them all (409 `TOO_MANY_SERVICES`) |
| `GET /api/v1/salon/service-catalog` | Anyone in the salon: the common services to tick at registration, `[{name, durationMinutes, returnAfterDays, priceIsFrom}]` (suggestions only; the owner sets the prices). The same list for every salon, ordered by its kind; `priceIsFrom` true for make-up, bridal make-up and mehendi |
| `GET` / `PUT /api/v1/salon/hours` | The salon's opening hours: `{version, days: [{weekday, open, close}]}`, a weekday left out is closed (its weekly off), `version` null while none are set. `PUT {version, days, trimStaffHours?}` (owner) replaces the week: one block a day on 15-minute steps, close after open (up to `"24:00"`), at least one day; 409 `HOURS_CHANGED` for a stale version. Barbers whose hours fall outside: 409 `STAFF_HOURS_OUTSIDE` with `details.staff [{staffId, name}]`, or with `trimStaffHours: true` their hours are cut to fit (409 `BOOKINGS_IN_THE_WAY`, nothing saved, if that would strand an upcoming booking). Festival holidays are closed days (`/salon/closures`) |
| `PATCH /api/v1/salon/services/{id}` | Edit, or `"active": false` to switch off (kept for old bookings). Send `version`; 409 `SERVICE_CHANGED` if stale. `priceChecked: false` asks about a price under half the old one first: 409 `PRICE_UNDER_HALF` |
| `GET` / `POST /api/v1/salon/staff` | Barbers with their `serviceIds`, `hours`, `loginPhone`, `photoFileId` / add one: `name`, and optionally `phone` to give him his own sign-in |
| `PATCH /api/v1/salon/staff/{id}` | Rename, or `"active": false` when a barber leaves (409 `STAFF_HAS_BOOKINGS` while he has upcoming ones; his sign-in is removed). Switching back on: 409
`BLOCK_CONFLICTS` if a leave of his runs into a closed day (remove it, switch him on, add it again around that day). Switched back on, his hours are cut to the salon's. Send `version`; 409 `STAFF_CHANGED` if stale. Switching off is the way to pause a contract barber who comes and goes |
| `POST /api/v1/salon/staff/me` | The owner also cuts hair: a barber profile for him, linked to his own sign-in at once (he stays the owner), doing every active service in the salon's opening hours, with its closed days. 201. 409 `ALREADY_A_BARBER`, 409 `TOO_MANY_STAFF` (he counts like any barber). His own profile keeps his sign-in while switched off (switch it on again; `ALREADY_A_BARBER` meanwhile) and lets go of it only when removed; `DELETE .../login` on it is 409 `OWNER_PROFILE`. Booking messages for his own chair follow the owner's SMS setting (`OWNER_BOOKING_SMS`), each message once. A barber who becomes the owner (hand-over) stays a barber; an owner who hands over leaves the salon like a barber who leaves (his profile loses the sign-in; the new owner switches it off or removes it) |
| `DELETE /api/v1/salon/staff/{id}` | The owner removes a barber for good (one who won't come back): switched off, his sign-in and any waiting invitation go, he leaves the list (`removed_at`) and can't be edited or switched on again (404); his past bookings keep his name. 204. 409 `STAFF_HAS_BOOKINGS` while he has upcoming ones |
| `PUT` / `DELETE /api/v1/salon/staff/{id}/login` | `{phone}`: his sign-in becomes a BARBER member of the salon (409 `ALREADY_IN_A_SHOP` if that phone works in a shop). Delete: membership and walk-in access go, his sessions end at once |
| `PUT /api/v1/salon/staff/{id}/photo` | Optional photo: `{fileId}` of a `STAFF_PHOTO` upload, or `{"fileId": null}` to remove |
| `PUT /api/v1/salon/staff/{id}/services` | `{"version": 3, "serviceIds": [...]}` replaces what he does; newly added ones must be active services of this salon. 409 `BOOKINGS_IN_THE_WAY` (listing them) if an upcoming booking of his uses a service he'd drop |
| `PUT /api/v1/salon/staff/{id}/hours` | `{"version": 3, "hours": [{"weekday": 1, "start": "10:00", "end": "14:00"}, ...]}` replaces his week. Once the salon has set its opening hours, every block must lie inside them (400 `VALIDATION_FAILED` naming `hours`: "… is outside the salon's hours (10:00-21:00)", "the salon is closed on Sundays"). 409 `BOOKINGS_IN_THE_WAY` (listing them) if an upcoming booking of his would fall outside the new hours: reassign or cancel it first |
| `GET` / `PATCH /api/v1/salon/settings` | Earliest booking (`minLeadMinutes`, default 30) and latest (`maxDaysAhead`, default 7). `version` is null until the first save |

**Database:** V4 runs `CREATE EXTENSION IF NOT EXISTS btree_gist` (needed by the no-overlap rule). Neon and the
Docker image used by the tests have it; on your own Postgres, the role running Flyway must be allowed to create it.

**Time:** every salon is in India (`Asia/Kolkata`, no daylight saving). Hours are `"HH:mm"` in salon time on
15-minute steps, `weekday` 1 = Monday ... 7 = Sunday, up to `"24:00"`; two blocks on one day make a split shift. They
are stored as minutes after midnight (10:00 = 600), so the database itself refuses overlapping blocks
(`ex_staff_hours_no_overlap`). Exact moments are stored in UTC and returned with their offset.

**Safety:** every call checks in the database that you belong to a salon (404 `NO_SHOP`, 409 `NOT_A_SALON`) and,
for changes, that you are its owner (403 `OWNER_ONLY`). Services and barbers are always looked up together with your
salon, so another salon's ids give 404; the database's keys also refuse linking a barber to another salon's service.
Changing a barber's services or hours raises his `version`, and both calls need the version you last read: two edits
from the same old screen run one after the other (row lock) and the second gets 409 `STAFF_CHANGED` instead of
silently replacing the first.

**Limits and errors:** up to 100 active services and 50 active barbers per salon (switched-off ones don't count):
409 `TOO_MANY_SERVICES` / `TOO_MANY_STAFF`, also when switching one back on. Two active services can't share a name,
capitals ignored: 409 `SERVICE_NAME_TAKEN`. Another salon's ids: 404 `SERVICE_NOT_FOUND` / `STAFF_NOT_FOUND`; in
`serviceIds` of `PUT .../services`, another salon's or a switched-off service is 400 `VALIDATION_FAILED` naming
`serviceIds`. A stale settings save is 409 `SETTINGS_CHANGED`. The limits are a guard against runaway lists, not
exact: two adds at the very same moment could both pass at 99.
Separately, one request carries at most 200 `serviceIds` and 50 blocks of `hours` (more is 400 `VALIDATION_FAILED`).

## Ratings, the salon list's cards and the messages after a visit

**Ratings.** A customer rates a completed online booking (a walk-in has no customer account), and may change it until
14 days after the visit (`rateUntil` on the booking; null otherwise). `POST /api/v1/bookings/{id}/rating
{stars 1-5, tags?, comment?}` returns the booking with `rating {stars, tags, comment, ratedAt, updatedAt}`. Tags:
`ON_TIME`, `CLEAN`, `FRIENDLY`, `SKILLED`, `GOOD_VALUE`. The comment (up to 300 characters) is for the salon only.
409 `NOT_RATEABLE` before the visit is done, 409 `RATING_CLOSED` after 14 days, 409 `OWN_SALON` for someone working
in that salon (owner, helper or barber booking it from a customer account), 404 for someone else's booking. Each
salon's running totals (`salon_rating_totals`) move in the same transaction, so lists never count ratings. Customers
see the average and the tags from 5 ratings on (`average: null`, `tags: []` before: the app shows "New" and no line of praise;
with fewer the owner could tell whose word it is); the salon sees both from the first.
`GET /api/v1/salon/ratings?afterAt=&afterId=` (owner and helpers; 403 `NOT_ALLOWED` for barbers): 30 a page, newest
first, the first page with the `summary`. A deleted account's comments go; its stars stay in the totals.

**The salon list's cards.** Each salon in `GET /salons` also carries `addressLine`, `rating {count, average, tags: []}`,
`topServices` (its first 3 services a barber does, with prices), `serviceCount`, `today` (its hours today, null when
closed or not set), `openNow` (null when no hours are set), `closedToday` (weekly off, a closed day, or no working barber has hours that day) and
`registered` (its trade licence passed the automatic check and is still valid today: the card says "Licensed"; no
badge otherwise; the name stays for older apps). One more
query per page however many salons (`SalonCardStore`). The salon's page (`GET /salons/{id}`) shows the salon's own
hours (a salon without any yet: from its barbers, as before), `closedDates` within its booking window and its
`rating` with the tags customers ticked most (from 5 ratings on).

**After a visit** (`VisitFollowUpJob`, every minute; rows in `visit_follow_ups`, written in the same statement that
completes the booking, by the automatic end or Finish):

| Message | When | Not sent if | Opens |
| --- | --- | --- | --- |
| `BOOKING_RATE_VISIT` "How was your visit?" | 10 minutes after the end; only between 9:00 and 21:00 (a visit ending later: the next morning) | rated already (rating takes it off the queue); the customer works in the salon; over a day late (the job was down) | `/bookings/{id}?rate=1` |
| `BOOKING_COME_BACK` "Time for your next Haircut?" | 10:00 India time, the shortest `returnAfterDays` of the visit's services (0s left out) after the visit's day; only between 9:00 and 21:00. Names and picks only the services due on the day it was scheduled for (all of them if the owner lengthened an interval since, so it isn't lost), at most 5 (the link fits `notification_jobs.url`) | the customer switched these off, has a booking coming up, completed another online booking since, the salon isn't live, or it offers none of those services any more | `/salons/{salonId}?services=a,b` |

Both are push and in-app messages of the customer app (`BOOKING_` types), never SMS unless a template is set for the
type. `GET` / `PUT /api/v1/me/salon-preferences {comeBackReminders?, salonOffers?}` (either or both; neither: 400): each
on until switched off.

## Saved salons, and salons whose messages a customer stopped (V284, V285)

Both lists are the customer's own (`MySalons`). A salon is never told who saved or stopped it; nothing about them is
logged or shown on the admin website; both go with the account, with no copy kept (`SalonAccountDeletion`). There is no
data export in this backend; one added later must carry both.

**Save** (`salon_saves`, V285): `PUT` / `DELETE /me/saved-salons/{id}`, safe to repeat; at most 100 a person (409
`TOO_MANY_SAVED`), checked under the person's lock, so two phones at once can't pass it. `GET /me/saved-salons` gives 30
at a time, the last saved first, each with the salon list's own card and next free time, and a `state`: `BOOKABLE`,
`PAUSED`, `NOT_TAKING_BOOKINGS` (its subscription lapsed) or `NOT_ON_CLOZEST` (closed, suspended or waiting for a check:
only its name). `card` is the very card of `GET /salons/list` (`ListCards`): price group, brand, what it is known for, small photo,
whether today's offer still has a free time. The number of statements doesn't grow with the page. A salon that left can be saved again ("Undo"), one
that was never live can't (404).

**The owner's total** is in every plan's Dashboard (`saved`): `{count: 30, fewerThan5: false}` for 30 to 39 (see
"Totals he could guess from" below), or `{count: null, fewerThan5: true}` below 5, 0 included. The salon's own people don't count. Kept 5 minutes, like the rest.

**Stop messages from this salon** (`PUT /salons/{id}/messages {on: false}`): its come-back reminders, birthday wishes and
offers, for one person. Everything about a booking still comes: confirmations, reminders, changes, an earlier time, "How
was your visit?". The WhatsApp thank-you never goes to a number with an account, so there is nothing to stop there.
- Kept in `salon_offer_mutes` (V284), where "only its offers" always was: `stopped_at` says everything is stopped,
  `offers_stopped` that the offers were stopped on their own. "Start again" (`{on: true}`) takes away only the first, so
  offers stopped before stay stopped. The general switches (`/me/salon-preferences`) are never touched.
- **Who can stop** (`salonMessages` on `GET /salons/{id}`): `ON` when this salon can write to the customer, now or
  later: they came once, by a booking in the app or as a walk-in with their account's number (the account made before the
  number's latest walk-in there), and don't work there. `STOPPED`: they stopped it. `NONE`: nothing to stop. The senders
  and this answer are built from the same conditions (`SalonMessageRules`). The general switches, a birthday not typed
  in yet and the salon's plan don't change it: each can change without another visit. One read by indexes, on the
  salon's page only; lists don't have it. A walk-in's number is kept 12 months, then it is `NONE` again.
- Checked when a message is made (offer recipients, `VisitFollowUpStore`, `BirthdayStore`), when a come-back or wish
  leaves the day's queue (`WalkInWhatsApp`; the row says `NO_APP` or `NO_ACCOUNT`, as for someone without the app, never
  that they stopped it), and once more just before the push (`NotificationSendJob` asks `SalonMessageStops`, one statement
  per group of at most 16 and none without such a message): one waiting to be tried again is then `CANCELLED`. Offers
  stopped on their own are checked there too. A message already in the app's list stays there.
- **Nothing tells the owner who stopped him, nor that somebody did.** On a customer's page `wishedOn` is always null. The
  Dashboard says in words that Clozest reminds the customers who use the app (`due.auto` is always 0). About an offer's
  message he is told when it goes and to how many, rounded down, never a number below 5 (0 included). That nobody can get it, because all
  had one this week or somebody stopped, looks the same as "fewer than 5"; the app always adds that nobody gets more than
  one a week.
- **Totals he could guess from** (`PrivateTotal`): who gets, will get or got an offer message, and who saved the salon, are
  rounded down to 5, 10, 20, 30 and so on, everywhere he reads them, the old `customers` and `notified` included. The
  preview, the waiting and the sent message and the list say the same; the real number stays in the database. What he can
  count himself (bookings, visits, new customers, how many use Clozest) is exact. **Known limit:** at the edge of a step
  one person can still change it (20 people, one stops: 20 becomes 10; 5 becomes "fewer than 5").
- Stopping has its own 60 a minute (`requireStopsLeft`), apart from the salon reads.

## The business's registration (V286)

The e-commerce rules ask a marketplace to say, before a purchase, whether a seller is registered. The owner of a live
salon is asked "Do you have any of these?" and gives **one** answer (`salon_registrations`, one row a salon); the salon's
page always has exactly one line about it (`SalonRegistrations`, `RegistrationKind`).

| His answer (`kind`) | Number | Customers' line (`registration.paper`) |
| --- | --- | --- |
| `GST`, `UDYAM`, `COMPANY` (a company or an LLP) | needed, shown to customers | the same, with `number` |
| `TRADE_LICENCE`, `SHOP_REGISTRATION` | not asked for; one sent is dropped | the same, "yes" |
| `NONE` | | `NONE_GIVEN`: "none given by the salon" |
| `NOT_SURE`, or no answer yet | | `NOT_TOLD`: "the salon hasn't told us yet" |

- Never "registered" or "not registered": which papers count isn't settled. The number's **form** is checked (GST with its
  check character, `common/text/Gstin`; Udyam; a company's CIN or an LLP's LLPIN), not whose it is.
- `GET` / `PUT /salon/registration`: the owner only (403 `OWNER_ONLY`), once the salon is live (409 `SALON_NOT_LIVE`; also
  while suspended). Without the edit code, like services and hours. The choices say which number customers will see
  (`numberShown`) and which has a PAN inside (`holdsPan`), so he is told before he types it.
- The Dashboard's `registrationWaiting` (every plan) is true until he answers; "not sure" is asked again after 30 days. No
  message is sent about it. No answer, or any answer, changes nothing else: bookings, the salon list, the re-check.
- Two saves at once run one after the other (the shop's and the owner's rows are held); the last one stays, whole.
- A closed salon's answer goes into the locked copy and is deleted here. When the salon changes hands the old owner's
  answer is deleted and the new owner is asked: a GST number may hold the old owner's own PAN.
- Only an answer its **present** owner gave is ever read (`SalonRegistrationStore`), so one that an older server left behind
  in a hand-over is never shown under the next owner.
- The number is never in a log, a notification or an error. Our team sees it on the shop's page
  (`GET /admin/shops/{id}`, `salon.registration`), by that page's rules: a field agent only for a business of theirs.
- The old `shops.gstin` and `udyam_number` of a salon are neither asked for nor shown.

## The salon web page (V288)

The page behind a salon's shared link: `clozest.in/salons/{id}` and its short form `clozest.in/s/{linkCode}`, both with
`?day=2026-12-29` for that day's free times. Our website's server (a Cloudflare Function) makes the page from one address
here; a browser never calls it.

**`GET /api/v1/web/salons/{id or linkCode}?day=&service=`**, with our secret in `X-Clozest-Web-Page`. No sign-in, read only.

| Part | What | From |
| --- | --- | --- |
| `name`, `area`, `city`, `category`, `mapLink` | as in the app; never the owner or anyone who works there | `ShopDirectory` |
| `address` | the street line and PIN code too; no line when there is a phone number in it (`PhoneInText`). **This one, `level`, `brand`, `praise` and `holidays` are null until the salon's owner agreed to a partner policy that names them** (`POLICY_SALON_PAGE_VERSION`; not set: null for all) | `SalonPageConsent` |
| `level`, `brand` | as in the app; `level` is null once there is a `profile` | `ShopDirectory` |
| `profile` | `{says: {readyLine, ownWords}, knownFor: [{serviceId, name, icon}], goodToKnow, workPhotos: [{id, url, serviceName}], publicPhone, landmark, priceGroup}`, as on the salon's page in the app. **Null until its owner agreed to `POLICY_PUBLIC_NUMBER_VERSION`**, the policy that says anybody can read it. `publicPhone`: only the number he chose for everybody, never one of "Show my number". **Never who works there, what somebody is best at, or which of them is a woman**; `WOMEN_STAFF` says only that one is | `PublicNumberConsent`, `SalonSetups`, `PublicNumberRule` |
| `praise` | what customers ticked, with how many; none below 5 ratings | `RatingStore` |
| `week`, `holidays` | the seven days (none: no hours given) and the closed days as far as it takes bookings: the salon's, not one service's staff | the app's own (`BookingService`) |
| `today`, `bookableUntil` | the day in India, the last day that can be booked | `SalonCalendar` |
| `rating` | `{average, count, fewerThan5}`: no number below 5 ratings | the salon card's sum |
| `hours` | `openNow`, `openUntil` or `opensAt`, `closedToday` | the salon card's rule (nobody works: closed) |
| `takingBookings`, `pausedUntil` | false while paused, or its subscription lapsed (then without a reason) | `SalonSetups` |
| `services[]` | price, and `offer` **only when really lower**, with the lowest price before it | `SalonOffer`, `OfferPriceView`: the app's own |
| `registration` | `{paper}`: which paper, always; **never its number**, which only the app shows (anybody can read this page) | `SalonRegistrations` |
| `frontPhotoUrl`, `insidePhotoUrls`, `previewPhotoUrl` | links that don't run out | public copies, below |
| `card`, `link` | the salon's own card for the next visit and its link, only while it goes out (see "Salon cards") and the salon takes bookings; else null | `SalonOwnCards.onWebPage` |
| `shopNumber` | for the Play Store link only; never taken as an address | `SalonLinks` |
| `day` | with `?day=` or `?service=` (alone: today): `state`; all of the day's free times in `free.starts` (one a quarter of an hour, so 96 at most), for every salon, whatever its owner agreed to; 3 of them in `free.times`, for callers from before; `days`, the state of today and the next days, 14 at most | `SalonCalendar`, `Availability`: the app's own |
| `keepSeconds` | how long the website may keep the answer | 300; 60 with a day; less before it opens, closes or ends a pause |

The day's `state`: `FREE`; `FULL`; `CLOSED` (weekly off, holiday, nobody works); `OVER` (past, or its last hour is);
`NOT_YET` (further than the salon takes bookings). Except for `FREE`, `free` is the first day that has a time, today
included, at most 14 days ahead; null: none. The times are for the service named, else (none, unknown, another salon's) the
first; each has its price then. No phone number, and nothing of how full a day is but `FULL`.

**Who may read it (`WebPageDoor`), in this order:**

| Answer | When |
| --- | --- |
| 503 `WEB_PAGE_OFF` | `SALON_WEB_PAGE_ENABLED=false`, or no secret of at least 32 characters. **This is the switch:** the website shows its general page |
| 403 `BAD_SECRET` | no secret, or a wrong one (counted in the log once a minute) |
| 429 `TOO_MANY_REQUESTS` | over 120 links a minute that name no live salon we know of (their ids and codes are in memory; one approved this minute isn't in it yet, so these aren't called gone); or over `SALON_WEB_PAGE_PER_MINUTE` pages **worked out**, all together (an answer we still have counts for nothing; a visitor's own limit is Cloudflare's) |
| 400 `VALIDATION_FAILED` | `day` or `service` isn't one |
| 404 `SALON_NOT_FOUND` | not a live salon (a draft, suspended, closed, a kirana, a test salon), or a shop number: those could be counted through |
| 503 `SERVICE_BUSY` | `SALON_WEB_PAGE_READS_AT_ONCE` are being worked out already, and none was done within 0.3 s |
| 200 with `timesBusy: true`, `day: null` | the page is right, only the free times were over a limit: 200 days a minute of one salon, `SALON_WEB_PAGE_DAYS_PER_MINUTE` of all, or no place. Opened days never use up the pages: they have counters of their own and leave one place |

**A link in a big WhatsApp group is not felt by anyone booking.** Each server keeps an answer 30 seconds; many asking at
once read it once; a salon that isn't there is kept too. Made-up links don't make more reads: every past day is one entry,
every one past the salon's booking window too, and an unknown service is the first. What is kept of days is bounded by the free times in them (300,000, about 40 MB). One answer is fewer than 25 short reads by key, at most 3 at once per
server (of 20 connections); one more waits 0.3 s at most. An answer that stopped being right (it opened, closed, midnight) is read again though it is kept. The free times use what free-time checks keep
in memory anyway.

**Public copies of photos.** The bucket of all files holds licences and owners' photos and stays closed. The photos customers
already see of a **live** salon (the approved front photo, the approved inside ones) are copied to a second, public bucket:
- Database triggers on `shops` and `shop_photos` write the salon into `public_photo_checks` in the transaction that changes it,
  so an approval, a new photo, a suspension, a reinstatement and a closing can't be missed. `PublicPhotosJob` (every minute,
  one server, outside any transaction) then makes the bucket equal to what customers see: copies, or deletes.
- Each copy is drawn again (`PhotoCleaner`), so nothing hidden in the file goes along, and has a random name
  (`public_photos.object_key`), written down before the copy is made: none is left behind there.
- The page takes only copies of photos customers see **at that moment**, so a photo taken away is off the page before it is
  deleted. Copies may be kept 5 minutes (`max-age=300`) by Cloudflare and browsers.
- A failure is tried again after 1, 2, 4 ... minutes, at most 6 hours. A photo that can't be read has no copy.
- Without the four `PUBLIC_PHOTOS_*` settings nothing is copied, the page has no photos, and the salons wait in
  `public_photo_checks`. The main bucket as the public one is refused at the start.

**The short link.** `shops.link_code`: 7 random letters and digits without 0, o, 1, l, at least one a letter (`LinkCode`), unique, never made from the
shop's number, never changed. The owner's `linkCode` is in `GET /shops/me` (null for a kirana). Capitals work too.

**Before going live** (names only; nobody writes a value anywhere else than in the two dashboards):
1. Cloudflare R2: a **new** bucket for public photos (such as `clozest-public-photos`), in the same account. Settings → Custom
   Domains → `photos.clozest.in`; leave the `r2.dev` address off. **Never** connect a domain to the main bucket.
2. R2 → Manage API tokens: a token with Object Read & Write on **that bucket only**.
3. Cloudflare → clozest.in → a Cache Rule for `photos.clozest.in`: browser and edge cache time "use the origin's" (else the
   zone's default keeps a deleted photo for hours).
   The bucket's Settings → CORS Policy: `AllowedOrigins` `https://clozest.in`, `AllowedMethods` `GET`, `HEAD`,
   `MaxAgeSeconds` 3600; no other origin and no `PUT`.
4. Railway: `PUBLIC_PHOTOS_BUCKET`, `PUBLIC_PHOTOS_ACCESS_KEY`, `PUBLIC_PHOTOS_SECRET_KEY`,
   `PUBLIC_PHOTOS_BASE_URL=https://photos.clozest.in`, `SALON_WEB_PAGE_SECRET` (random, 32 or more characters).
5. Cloudflare Pages, the website's project, as encrypted secrets: `SALON_WEB_PAGE_SECRET` (the same), and `EDGE_SECRET` (the
   backend's; a Function's own call may not pass the rule that adds it, as with the support-email Worker).
6. Cloudflare → clozest.in → Security → a rate limiting rule for paths starting with `/s/` and `/salons/`, for each visitor's
   address: our server can't tell visitors apart here, so this is the only limit for one of them.
7. Changing the secret: `SALON_WEB_PAGE_SECRET=new,old` on Railway, then the new one in Pages, then only the new one.

## Salon cards (V290)

A salon on Grow, Pro or the free trial can send its own card with its come-back reminders (`NEXT_VISIT`) and birthday wishes
(`BIRTHDAY`), in the app only, never on WhatsApp. **The apps draw it**; the server keeps a design's number (0 to 9, the same
in both apps' `src/cards`; a number is never given to another drawing), a ready line's code or the owner's own words, one of
the salon's approved photos, "made with AI" and "Show my number" (the number stands on the salon's page, never on a card). A ready line reaches each reader in
their language, his own words as typed.

- **Versions** (`salon_cards`): a row's content never changes (but for the number, a switch), and a change is another row, so a message keeps the card it
  went with (`salon_card_sends.card_id`). One current row a salon and kind (a unique index). Saves hold the shop's and the
  owner's rows: of two phones the last card stays, whole; the same card again writes nothing.
- **The plan, in one place** (`SalonOwnCards.sends`): with the messages. Nothing runs when a plan changes: on Start the card
  is saved and goes with nothing, and goes again by itself later. Stopping and removing work on any plan. Before a salon's
  first approval its owner may choose already. A pause changes nothing.
- **What he may choose** (`CardDesign`, `CardSalon`): lines by the kind of salon, as in the apps; no chair or barber's pole for
  a spa; `SERVICES` with two services or more, `BRIDAL` with a bridal one. If that, or the photo, isn't true any more when a
  message goes, it is put right then (`CardLine.trueFor`, the front photo). Own words: at most 100 characters, the rules of a
  message's line. They, and his own picture (design 0), are checked first: "Own pictures and words" below.
- **No link and no number on a card** (taken out in V308). `POST /salon/cards/link` answers 400 `CARD_LINK` whatever is sent, and a
  `link` or `services` sent with a card is left out; `link` and `phone` in the answers are always null, for apps installed before.
  `showPhone` left out keeps what he had said.
- **With the message** (`WalkInWhatsApp`): its address ends with `card=<id>` (`MessageCards`), in the push too. The title and
  text are complete without the card, for older apps; the salon's own line is left out beside a card. The messages list has
  `card`; `GET /me/cards/{id}` is the same, full screen.
- **What a customer sees later:** the card as it was sent. Not drawn any more (`available: false`) when our team took it off,
  the salon isn't live, or it has another owner. A photo
  customers may not see any more isn't shown.
- **Totals for the owner:** people in the last 30 days, rounded (`PrivateTotal`; below 5 no number): shown to, opened, then booked (a booking made within 14 days after seeing it, not cancelled). Without the salon's own
  people. Counted up to the last midnight (India), so they change once a day: "10 or more" just after Asha booked would name her; for
  the same reason a booking cancelled today counts till midnight. Kept till then (1 to 3 s for the biggest salon). One row a person and
  message; each step is written once. Kept 90 days, deleted with the account.
- **"Tell us"** becomes the customer's own message in the support chat, 10 in 24 hours. Again for the same card is a new message,
  also with another reason; "isn't right to show" stays so, and its hour goes on from the first time. The same within a minute is one.
  One card's count starts anew after a day without. The chat only tells whoever
  holds the ticket that somebody wrote; so support people and super admins get a notification of their own on the admin website,
  and the super admins an email within a minute (`CardReports`), at any hour, whatever the reason chosen. Never who told us. Support people and super
  admins take a card off everywhere at once (`/admin/salon-cards`), with every other of that salon with the same picture
  or words; the owner is told why in his language (`SALON_CARD_OFF`), and can't choose that part again. `put-back` undoes
  a mistake.
- **Hidden until our team has looked** (`CardHides`, V292). Whoever says a card "isn't right to show" doesn't see it any more, at
  once. For everybody it hides (`hidden_at`) within a minute when three different customers said so in 30 days, or when one said so
  of the owner's own picture and nobody looked for an hour. Only a card with something of his own on it (picture, words); a
  ready one is ours. Every version with the same is hidden, a new one too. Meanwhile its messages go with words only, the web page
  drops it, the public copy goes, he reads `HIDDEN`, and it is no refusal. Hidden ones come first in our team's list. "It's fine"
  shows it again and starts the count anew: who told us before doesn't count twice, but somebody new does, and one new person's
  report on his own picture starts a new hour (it may be the one in the picture).
- **Whose word hides a card** (`CardHideStore`, V294). Our team is told of every report at once, and the card is gone for whoever
  told us. For hiding it from everybody, owners of any salon never count, its staff only when one word about his own picture
  is enough (they may be in the photo), not among the three; nor who was found wrong at two moments in the time
  reports are kept. The three must have been on Clozest for seven days when they told us, or have a kept booking. The one who
  hides a picture alone may be new, but does so once a day, and it reaches only cards with that same picture, not those that share its
  words (`hidden_alone`); once there are three, those too.
- **"It's fine" is said of what our team saw:** that card, and those whose own picture and words are each the same or not
  there; what was said before of the others doesn't hide it again. A picture beside the same words stays hidden, with its report. `put-back` clears the reports on what it puts back.
- **What our team must look at** (`/admin/salon-cards/waiting`, 50 a page, with the total): "isn't right to show" that nobody looked at
  first, hidden or not; then every hidden card, also when its reports have gone with an account; then the others. The
  notifications are for all of them, not for a page. A report is kept 90 days from when it came.
- **While a card is hidden**, the next own picture or words of that salon or owner go to a person when the AI finds nothing
  (`HIDDEN`): one cut pixel is another file. So does a spare picture that only
  the AI passed earlier, unless people see it on a card of his now. Ready cards stay free.
- **The owner** gets one notice (`SALON_CARD_HIDDEN`, six languages): we are checking it, usually by tomorrow, he can write to us. Never who,
  nor how many. With fewer than 5 people who got or saw it, no notice: he could work out who. His page says `HIDDEN` either way.
- **Only the number** (`PUT /salon/cards/{kind}/phone`): on the card he has and the one being checked, which goes on being checked.
- **Closed or handed over:** the cards end (`ended_at`), its words are emptied (a closed salon's go into the locked
  copy), and the new owner starts without any. Only a card its present owner chose is ever read.
- `SalonCardCleanupJob`, every hour: rows over 90 days old, then versions nobody can see (one taken off stays a year).
- **A customer's list** is told "nothing changed" for up to 15 minutes, so the small picture of a salon just suspended, closed
  or handed over may stay there that long; opened, the card is gone at once. Taking a card off is seen at once everywhere.
- **Under load:** a page of messages costs one read more, and one for the photos, only when a message has a card; taking a
  card off moves the inbox versions of the people who have it (`Notifications.listsChanged`).

| Call | Who | |
| --- | --- | --- |
| `GET /api/v1/salon/cards`, `PUT /{kind}`, `PUT /{kind}/on`, `PUT /{kind}/phone`, `DELETE /{kind}`, `POST /link` | the owner (403 `OWNER_ONLY`) | 409 `PLAN_FEATURE`, `CARD_TAKEN_OFF`; 400 `CARD_WORDS_PHONE`, `CARD_WORDS_LINK`, `PHOTO_NOT_APPROVED`; 404 `NO_CARD` |
| `GET /api/v1/me/cards/{id}`, `POST /me/cards/seen`, `POST /me/cards/{id}/report` | the person it went to | 404 `CARD_NOT_FOUND`; 429 `TOO_MANY_REPORTS` |
| `GET /api/v1/admin/salon-cards?shopId=` or `?shopCode=`, `/waiting?page=`, `/reported` (its first page), `/taken-off`, `POST /{id}/fine`, `/{id}/take-off`, `/{id}/put-back` | support people, super admins (403 `SUPPORT_ONLY`) | never who reported. `fine` puts away what was reported until `lastReportAt`; a later report brings the card back; `lastReportAt` null for a hidden card without any. `taken-off`: by our team in the last 30 days, one a take-off, for undoing it; 409 `PICTURE_LOCKED` on `put-back` |

**On the salon web page:** `card` (with the lasting link of its photo's public copy, never a signed one); `link` is always null. A card's
photo is always one of the salon's approved ones, so it has its copy already, and loses it when it is taken off the salon.
Stopped, taken off, on Start or while bookings are paused, the card is out of the answer within half a minute, and off the
page once the website's own copy runs out (5 minutes at most). A photo said to be made with AI is never `previewPhotoUrl`,
`frontPhotoUrl` or in `insidePhotoUrls`, which have no label; only the card shows it. As long as he says so on a card he has.

**Setup at go-live:** the public photos bucket needs a CORS policy too: `https://clozest.in`, `GET` and `HEAD` (the page tones
the photo to the card's colours). And the apps read the photos as data to make a picture for sharing, so the R2 bucket (`R2_BUCKET`) must
answer both apps' addresses: in its CORS policy (see "The salon video") `https://partner-app.clozest.in` and
`https://app.clozest.in` with `GET` and `HEAD` (`PUT` stays for the partner app only).

### Own pictures and words (V291)

An owner may put his own picture on a card (`design` 0; `POST /files` with purpose `CARD_PHOTO`, JPEG or PNG up to 10 MB, only
the owner) and his own words on any card but the quiet one. No customer sees either before it is checked.

```mermaid
flowchart LR
    A["Use this"] --> B{"New picture<br/>or new words?"}
    B -- no --> ON["The salon's card"]
    B -- yes --> C["The next card: waits<br/>(the card before goes on)"]
    C --> D["Smaller model"]
    D -- "plainly fine" --> ON
    D -- "anything else" --> E["Bigger model"]
    E -- fine --> ON
    E -- "no, with a reason,<br/>or not sure" --> R["Refused: he is told why"]
    R -- "Is this a mistake?" --> P["Our team"]
    E -- "no answer in 24 hours, or the<br/>text talks to the checker" --> P
    P -- yes --> ON
    P -- no --> R
```

- **The next card** (`salon_cards.is_next`): a version beside the current one, at most one a kind. A database rule keeps what
  isn't checked from ever being current. Another "Use this" replaces it, `DELETE …/next` puts it away. Stopping the card
  while the next one waits means that one doesn't start by itself.
- **One verdict for a picture, and one for words, in the whole salon** (`CardVerdicts`): found fine on one card, they aren't
  checked again; refused on one, they are refused on the other, and a card that already has them is taken off. The no is asked
  for first, everywhere, and only our team's yes overturns it, on both cards; until then a refusal he asked about stands, also when he puts the card
  away. Refused ones can't be tried again for 30 days (409 `CARD_REFUSED`). The same file again is the same picture (its SHA-256).
- **Taken off while a card with the same is checked:** only that card ends (`refused` `{part: CARD, reason: LINK}`, or `PICTURE`,
  `WORDS`, `RULES`). That says nothing of the picture beside a bad link: no refusal, no strike, and put-back ends it. Our team's
  yes to such a card is 409 `CARD_TAKEN_OFF`.
- **Before a salon's first approval** its picture only waits (`next.afterApproval`): nobody could see it yet, and made-up
  salons don't use up the day's money. The 24 hours count from the approval. Never approved: it goes after 90 days.
- **What is sent to the AI** (`AnthropicCardChecker`; the question is in `src/main/resources/card-check`): the picture as drawn
  again by us, the words, and the question. Not the salon's name, nor anything about a person. The AI only reports what it
  sees; `CardCheckRules` decides, and `SalonNames` compares the names it read with the salon's own. Text in a picture is
  something to report, never an instruction; text that talks to the checker goes to a person, also when only our own pattern
  sees it, and a picture with more than six words on it is never passed by the smaller model alone. A QR code a phone could
  read, dark or light, is found in code (`QrCodes`), before anything is asked; its corner marks are counted first, as the
  library tries every three of them and would not come back from a picture covered with them; with more than 20 a person decides,
  whatever the AI sees.
- **Prices and discounts** go in Offers. A number or a percentage alone is none ("100% Ayurvedic"); one with rupees, only, just,
  off, discount or free is, and a service's name followed by a bare number, in the six languages. Refused in the words by our own pattern (`PriceWords`, 400 `CARD_WORDS_PRICE`), on a
  picture by the check (`PRICE`), and in the salon's line under its reminders (400 `LINE_PRICE`; one saved before isn't sent).
- **`CardCheckJob`**, every 15 seconds, one server at a time, no transaction open while it reads a picture or asks. The lease
  is for two checks and 7 minutes, then taken again, so a server that stops in the middle holds the others up for minutes
  only. An answer counts only for the try it was asked in, and only while that card is still the next one (`CardVerdicts` holds
  the salon's and the owner's rows, as every save does). No answer, or one that stops in the middle (`WholeAnswer`): again
  after 1, 2, 4 ... minutes, at most an hour. An answer we can't use: the bigger model, then three times. A check two servers
  began and never ended goes to our team. What waits too long is found by a schedule of its own. Nothing passes unchecked.
- **The limit a day** (`CARD_CHECK_USD_PER_DAY`, India's day): a question's highest cost is held in the same statement that
  looks at the limit, so servers can't go over it together. Over it, checks wait (asked again every hour, in case the limit was
  raised) and the super admins get one email. Also one a day when the AI refuses our account.
- **Limits**, of the salon and of the person, who may have closed another: 10 checks a day, 40 in 30 days (429
  `CARD_CHECKS_LIMIT`). Five refusals in 30 days, with the times our team took a picture or words of his off, stop own
  pictures and words (409 `CARD_OWN_STOPPED`) until our team allows them again. A price, a star on
  the picture, or a photo that is only dark, unclear or unsure, doesn't count. For 30 days after such a take-off, what the AI finds fine goes to a person too.
- **"Made with AI"** is on the card when he ticks it, when the file says so (`AiMark`, read before the photo is drawn again
  without what is hidden in it), when the bigger model is sure, or when our team adds it after a complaint
  (`POST /admin/salon-cards/{id}/made-with-ai`). He can only take off his own tick. It is of the photo, not of the card: ticked
  on any card he has now, or ever found by us, the photo says so on every card, also in another one's place, and never stands
  for the salon on the web page (`SalonOwnCardStore.KNOWN_AI`).
- **Locked pictures** (`salon_card_locks`, `files.locked`): one that may be a sexual picture of a child (a plain yes locks it,
  whatever else the AI says; a "maybe" never passes; that a child is on a photo is no reason at all), one the AI refuses to look
  at, or one our team locks (`/checks/{id}/lock`, `/{cardId}/lock`). The lock is on the file: no call gives a link to it, to
  anyone, and the database itself keeps the row (trigger `tr_files_keep_locked`), and so the bytes, through a closing, a
  hand-over, a clean-up or an older server. For the owner it is refused like any other, he can't ask about it, and own pictures
  are stopped, in his next salon too. Super admins get an email without a link; they see where the bytes lie (`storageKey`), and
  only they end a lock (`/locked/{pictureId}/unlock`, with a reason), by the written procedure. A link given before the lock
  is dead within about 20 seconds ("Where a photo's bytes are"). Since V321 the same lock is for work photos, a salon's own photos and files in tickets (`kind`). If a hand-over or a
  closing took the file while the AI was looking, its bytes are kept all the same (`salon_card_locks.storage_key`). When the
  smaller model refuses to look, the bigger one's yes isn't enough. An answer HTTP 400 isn't a refusal to look (a wrong setting would lock every
  picture): it goes to our team as "no answer", without a link in the list.
- **What our team isn't met with by surprise:** a picture nobody has looked at, or that was found indecent, violent or unsure,
  has no link in the list (`hidden`); `POST /checks/{id}/show` gives it.
- **Files:** a picture on no card any more goes by itself (`SalonCardCleanupJob`): never used after a day, refused or replaced
  after 30, sent with the last message that has it (90). As for every file taken out of use, its bytes follow a year later. A closed
  salon's go with its other photos, a former owner's when he leaves.
- **On the salon web page** the picture of the card for the next visit has a public copy while it goes out, by the job for the
  salon's photos (V291's triggers); it is never among the salon's photos nor the preview. When the plan ends it goes within five minutes
  (`salon_cards.in_plan`).
- **Before switching it on:** the written procedure for a locked picture exists and names who acts; `tools/card-check/measure.py`
  asks the same question about folders of real photos and of attack pictures.

| Call | Who | |
| --- | --- | --- |
| `PUT /api/v1/salon/cards/{kind}` | the owner | also 400 `CARD_PICTURE_GONE`; 409 `CARD_CHECK_OFF`, `CARD_OWN_STOPPED`, `CARD_REFUSED` (`details` part, reason); 429 `CARD_CHECKS_LIMIT` |
| `DELETE /{kind}/next`, `POST /{kind}/next/ask` | the owner | 409 `NOTHING_REFUSED` |
| `GET /api/v1/admin/salon-cards/checks`, `/checks/{id}`, `POST /checks/{id}/yes`, `/no`, `/show`, `/lock`, `/checks/allow/{shopId}`, `/{cardId}/lock` | support people, super admins | 404 `CHECK_NOT_FOUND`; 409 `CHECK_OVER`, `SALON_LOCKED` |
| `POST /api/v1/admin/salon-cards/locked/{pictureId}/unlock` | super admins (403 `SUPER_ADMIN_ONLY`) | 409 `NOT_LOCKED` |

### "Featured nearby" is gone (V293 to V308)

Until V308 a third kind of card, `NEW_PEOPLE`, was a salon's ad for people near it. The ads, who saw or hid which, the link and the
"Call" on cards are deleted, with their pictures (the clean-up job), the plan's third card and `POLICY_ADS_VERSION`. **Installed customer
apps still ask for them**, and get nothing (`SalonAdController`; nothing is read or kept): `GET /featured` `{ad: null, more: false}`,
`/featured/all` `{ads: [], asOf, more: false}`, `/featured/{id}` and its report 404 `CARD_NOT_FOUND`, `/featured/seen` 204, hiding and
undoing `{hidden}`. `GET /salon/cards` has two cards, so an installed partner app shows two; `prices` is an empty list. Delete the
controller and these fields once the oldest app let in doesn't ask any more. Pro keeps everything else it has.

## Salon offers

A discount the owner publishes whenever he likes (nothing is automatic, and there is no limit on how often): 5 to 50%
off all the salon's services or some, from a first to a last day (India dates, at most 90 days ahead) and, if he
likes, only from one time to another each day (15-minute steps). Bookings that **start** inside it are priced with it
(`SalonOffer.price`: each covered service at the rupee price fixed when the offer was published, see "The lowest price
of the 30 days before" below; the list price where that is lower); the booking keeps that price
(`appointment_services.list_price_paise` and `offer_id`), whatever happens to the offer later. A **move** prices the
booking again for its new time, from the prices it was booked at before any offer: the offer there if one applies,
the price without one if not (so an offer's days and hours can't be carried to any time by moving). A walk-in is
priced the same way at the minute it starts: inside the offer's days and hours, the offer price. Publishing or ending an offer takes the shop's row
against bookings (like a pause): a booking in progress finishes first, and one after it sees the change.

| Call | Who | What |
| --- | --- | --- |
| `GET /api/v1/salon/offers` | owner, helpers (403 `NOT_ALLOWED` for barbers) | every running or coming offer first (so each can be ended), then the newest ended ones, up to 100 in all: `{offer, state RUNNING/UPCOMING/ENDED, createdAt, endedAt, notified, bookings}` |
| `POST /api/v1/salon/offers/preview` | owner | `{percentOff, serviceIds (empty: all), startsOn, endsOn, from?, until?}` → `{services [{serviceId, name, pricePaise, offerPricePaise, priceIsFrom, offerPrice, lowestOn}], customers, percentShown, lowerServices}` after every check below |
| `POST /api/v1/salon/offers` | owner | the same body → 201, and the message goes at once (see below) |
| `POST /api/v1/salon/offers/{id}/end` | owner | ends it now: new bookings at the normal price; messages still waiting aren't sent. 409 `OFFER_OVER` if it already ended; 404 `OFFER_NOT_FOUND` |
| `PUT /api/v1/salons/{id}/offer-messages {on}` | a customer | stops (or allows again) one salon's offer messages |

Checks, in order: the request's own limits (400 `VALIDATION_FAILED`: `percentOff` 5–50, both dates, up to 100
services); the salon is live (409 `SALON_NOT_LIVE`); the times (`from`/`until` both or neither, on 15-minute steps,
`until` after `from`) and the dates (first day today or later, last day on or after it and at most 90 days ahead) (400
naming the field); the salon has services (409 `NO_SERVICES`) and these are among its active ones (400 `serviceIds`);
the first day inside the salon's booking window (409 `OFFER_TOO_FAR`, "Customers can book up to 7 days ahead, so start
the offer by 17 Nov.", `details.lastStart`: a message about days nobody can book yet would only disappoint); online
bookings not paused over its first moment (409 `SALON_PAUSED`); opening hours set (409 `NO_SALON_HOURS`: a salon
registered before V34 that never set them, sent to Setup → Opening hours); the daily hours inside the salon's opening
hours on **every open day** in the dates (409 `OFFER_OUTSIDE_HOURS`, the message and `details.days` name each such day
with its hours; weekly offs and closed days are skipped, not refused); some opening time left in the dates (409
`NO_OPEN_TIME`, e.g. only closed days, or today's hours already over); no running or coming offer on the same service
at the same time (409 `OFFER_OVERLAPS` with `details.offerId`; another service at the same time is fine, and an offer
whose services were all switched off since is not in the way).
Publishing runs under the salon's calendar lock, so two at once are checked one after the other, and a double tap is
refused as an overlap (nobody is told twice). Later changes to the opening hours are allowed: the offer simply covers
the slots that remain.

**The message** (type `BOOKING_OFFER`: push, and in the customer app's message list; no SMS template) goes between 9:00
and 20:35 India time (published later: at the next 9:00), at most one a week from a salon to a person (V283; see "When an
offer's message goes"), to the
salon's past customers: anyone who completed an online booking there, whose account isn't deleted, who doesn't work in
the salon, and who hasn't switched offer messages off (for every salon: `salon_customer_prefs.salon_offers`; for this
one, or all its messages: `salon_offer_mutes`). "New offer at Sharma Hair", "Haircut ₹160. Lowest in the 30 days before this offer: ₹180. Offer: 29
Dec, 10 AM to 12 PM. See all prices in the app." (`OfferMessage`: up to two really lower services with both prices, the
others counted, never a percentage; a service nobody at the salon does isn't named). Nothing really lower: no message (`notified` 0). It opens
`/salons/{salonId}?offer={offerId}` (the app picks the services it covers). `notified` is for older apps, which print "Sent
to N": rounded down, 0 below 5 and while the message is held (`message` says it all). How many there
are is read before the salon's locks are taken, through `ix_appointments_completed_customers` (V38), so a big salon's
publish doesn't hold up its day.

**When an offer's message goes** (V283). Publishing only notes when it is due (`salon_offer_messages`);
`OfferMessageJob` sends it (every 20 seconds, one server at a time). As it goes, everything is looked at again: the offer
isn't ended, the salon is live and takes bookings, a time is free inside the offer, something in it is really lower, and
who takes this salon's offers now. Otherwise no message goes; a paused salon's waits until the pause is over. Resuming
early (or a shorter pause) makes it due at the next allowed hour, or drops it when the offer is over by then
(`SalonOfferService.resumed`, under the offers' locks).
- **One a week:** each person's turn is taken in the transaction that queues the message (`salon_message_turns`: the last
  India day), so two servers or two offers never reach somebody twice, and an offer that sent nothing uses up nobody's
  week. The next one may go on the same weekday a week later, at any hour. Rows go after those 7 days and with the account.
- **No message at all** when nothing is lower, when the offer is over before the next 9:00, or when nobody came through
  the app yet. The preview says which (`message.why`).
- **Two offers:** the second one's message waits behind the first's (`afterAnother`). The week's turns keep anyone from
  getting both; if the first is ended or dropped, the second goes to everybody.
- **SENT to "fewer than 5"** also when nobody was left to get it (`sent_at` with `told` 0): "nobody" would show that
  somebody stopped. `NONE` after WAITING means it was dropped.
- **Many at once** (every offer held for 9:00): at most `OFFER_MESSAGES_PER_ROUND` (600) offers wait to be sent at any
  time. A round queues only what is missing to that, so nothing while a slow push service leaves 600 waiting; 200 of one
  salon at a time, salons taking turns within a round and from one to the next (`last_at`). `NotificationSendJob` takes
  messages about bookings before offers. An offer that fails is tried again after 10
  minutes; the salon's next one goes meanwhile. Ending an offer stops the rest of its messages.
- **Never at night:** `NotificationSendJob` sends an offer only from 9:00 to 21:00 India time (one that waited longer is
  `CANCELLED`; it stays in the app's list), and the push service keeps it for a phone that is off until 21:00 at most.

**Customers see it** on the salon's card (`offer {percentOff, startsOn, endsOn, …}`: the soonest running or coming one
that is really lower (when none is, the soonest), the biggest of those starting the same day; an offer whose services are all switched off is left out everywhere), on its
page (`offers`, and `offerMessages`: null until they completed a visit
there, then whether they get its messages), on each service (`offerPricePaise`: the price in its best offer), on each
free time (`pricePaise`, and `listPricePaise` when an offer applies at that start) and on the booking
(`totalListPricePaise`, each service's `listPricePaise`).

**No extra reads on the hot path:** the offers travel with the salon's setup kept in memory (`SalonSetups`), and
publishing or ending one moves the salon's `setup_version` (triggers in V37, like a change to its services), so every
server prices free times and bookings with the current offers at its next read. The cards take their offer from the same
setup, read for the page's busy labels anyway. A deleted account's mutes go (`SalonAccountDeletion`).

### The lowest price of the 30 days before an offer (V282)

From 1 January 2027 the Consumer Protection (E-Commerce) Rules want the lowest price of the 30 days before beside any
price cut. When an offer is published, each service's list price, offer price and that lowest price are written once to
`salon_offer_prices` and never change:

- **Offer prices are fixed in rupees, rounded down** (₹101 less 20% is ₹80: ₹81 would be 19.8%), never below ₹1. A list
  price changed later doesn't move them; where it has fallen to the offer price or below, the list price is charged and
  there is no offer on that service. A service added later isn't in the offer, "all services" or not (the customer's
  page then lists the services), nor in the way of another offer. Loyalty rewards still round to the nearest rupee.
- **The lowest price** is worked out in one place, `LowestPrice`, from the services' history (`salon_services_aud`), the
  salon's first approval (`shops_aud`) and its earlier offers: (1) the price already in force when the 30 days began
  counts; (2) times it was switched off don't; (3) a service is found by its id and by its name, so one switched off and
  added again keeps its past; (4) earlier offers count from publishing until they ended, also for a few hours; (5) "from"
  prices count by their starting price; (6) only since the salon went live. The 30 days are India days: from midnight 30
  days before. A service never on offer before they began says "Lowest price before this offer" (`BEFORE_OFFER`); one
  with no time before the offer has none.
- **What may be said** is decided in one place, on the line as it is priced (`BookedService.reallyLower`): `lower` is true
  only when what is **paid** is below the stored lowest and the line's list price (for a booking: the one it was booked
  at) isn't. Else apps show the price alone: a list price lowered under that lowest after publishing makes neither number
  the honest one to cross out. The lowest itself never changes, so "Lowest in the 30 days before this offer" is always
  exactly true. `percentShown` is the percentage only while every service in the offer that customers can book (free ones
  aside) is lower by at least that much, else null: it can go away while an offer runs. So the same offer repeated within
  30 days is no price cut the second time. The crossed-out total adds the lowest prices of what is really lower and what
  is paid for the rest, a loyalty reward included.
- **Offers from before V282** still running or to come are fixed once, as they were when published, by `OfferPricesJob`
  (15 seconds after a start, then every 10 minutes: also those an older server published during a deploy). Until then
  they are the percentage off today's list price, with no lowest price told. A round goes on until none is left (at most 4
  minutes); one that can't be fixed (no price history) is logged and passed. Ended ones never get rows; for rule 4 they
  count at the percentage off the list price of the time.
- **Typing mistakes count too** (₹15 for one minute is the lowest for 30 days), so a new price under half the old one is
  asked about: `PATCH /salon/services/{id}` with `priceChecked: false` answers 409 `PRICE_UNDER_HALF` and saves nothing;
  with `true` it saves; left out (older apps) it saves and the answer says `priceUnderHalf: true`. `POST
  /salon/services` and `/batch` ask the same (per service) against the highest price the name had here in the last 30 days,
  since a service added again keeps its past.

`offerPrice {serviceId, name, offerId, offerPricePaise, priceIsFrom, lowestPricePaise, lowestPriceIsFrom, lowestPeriod
LAST_30_DAYS/BEFORE_OFFER, lower}` is the same object in every answer: the preview, an offer's `prices`, the customer's
services, the free times (`offerPrices`, each start naming its `offerIds`, with `lowestTotalPaise`; a service the
loyalty reward makes cheaper still is in `rewardServiceIds` and `rewardPrices` instead, never on an offer line), a
booking's services (with `totalLowestPricePaise`) and the card (`offer.service`, `moreServices`). Under load: publishing adds three reads
(all by index) inside its lock; browsing and booking none, since the prices travel with the setup in memory; a booking
read joins them by primary key.

## Kirana switch

Salons and kiranas are on one branch (`main`): the `kirana` branch was merged into it, with its migrations V66–V82
(they run on the next deploy whatever the switch says; their notes are in the kirana sections below). Kirana stays
**off on the server until it launches**, with one switch: `app.kirana.enabled`, the environment variable
`KIRANA_ENABLED`, **`false` unless set** (`KiranaSwitch`; `ConfigurationDefaultsTest` checks the default).

**Off** (the default):
- Every request under `/api/v1/kirana/**`, `/api/v1/admin/kirana/**` and `/api/v1/payments/razorpayx/**` answers
  **404** `{"code": "KIRANA_OFF", "message", "details"}`, signed in or not, admin or not: `KiranaSwitchFilter` runs in
  the security chain right after CORS and before the sign-in token is read (whole path segments only: `/api/v1/kiranaX`
  isn't the kirana API).
- No shop becomes a kirana: `POST /shops` with `type: KIRANA` (or no `type`, which means a kirana) and
  `PUT /shops/me/type` to `KIRANA` answer 400 `KIRANA_OFF`; a kirana row made earlier can't be submitted for its visit
  (409 `KIRANA_OFF`); `POST /files` with purpose `BILL` or `PRODUCT_PHOTO` (a kirana's bills and packs) answers 400
  `KIRANA_OFF`. The customers' kirana lists (shops, products, items nearby) are empty.
- The kirana jobs do nothing (`ReadJob`, `FssaiCheckJob`, `Gs1Job`, `OrderJobs`: timeouts, expiry, refunds, payouts);
  the licence check reads no kirana's document (it stays `PENDING`, untouched, and is read once kirana is on) and the
  licence expiry job tells no kirana (salons' as before); Razorpay
  payment and refund events are never a kirana's (the subscriptions' webhook goes on as before); a hand-over clears no
  kirana UPI ID or FSSAI licence.
- Nothing goes to the AI, GS1 DataKart or RazorpayX for a kirana: besides the above, `KiranaDocumentAi`,
  `KiranaRazorpay` and `KiranaPayoutGateway` say "not configured" while it is off.
- The admin website's shop lists and pages work as before (they show existing kirana rows, if any).
- Salons work exactly the same either way. Every kirana bean still exists (others inject them); each asks the switch.

**On** (`KIRANA_ENABLED=true`): exactly as described in the kirana sections below. On Railway: the backend service's
Variables, add `KIRANA_ENABLED` = `true` (setting a variable redeploys; removing it or setting `false` turns kirana off
again). The tests run with it on (`TestContainers.register`), except `KiranaSwitchOffIntegrationTest` (every kirana path
404 signed in or out, as a customer, an admin or a salon owner; no kirana registered, changed to or submitted; no bill
or pack photo; the jobs and outside calls idle; a salon found and booked as always) and `KiranaSwitchFilterTest` (which
paths count, written any way the controllers would read them). The scenarios are in `docs/scenarios.md`.

## The kirana counter (V66–V67)

The kirana's own counter in the partner app: what it stocks, what it sells to walk-in customers, and who owes it on
khata. **No money passes through Clozest here**: a walk-in customer pays the shop directly (cash, or the shop's own UPI
QR) or buys on the shop's khata, and the app only records it. Online orders (Clozest's Razorpay, splitting across
shops, payouts) are in "Kirana online orders" below. Everything is under `/api/v1/kirana`, for the shop's owner and helpers; anyone
else gets 404 `NO_SHOP`, and **salon people 409 `NOT_A_KIRANA`**: no kirana screen or data ever reaches a salon.

```mermaid
sequenceDiagram
    participant A as Partner app (counter)
    participant B as Backend
    participant D as Neon
    A->>B: GET /kirana/products/barcode/8901262150019 (scan)
    B-->>A: the product and its pack (or 404 PRODUCT_NOT_FOUND: link the barcode)
    A->>B: POST /kirana/bills {clientRef, lines, payment}
    B->>D: lock kirana_settings (bills one at a time) → same clientRef? return it
    B->>D: lock the products (id order) → bill + lines, stock down, kirana_stock_moves (SALE)
    B->>D: KHATA: lock the customer → limit check → kirana_khata_entries (SALE), balance up
    B-->>A: 201 bill + each product's stock before/after
```

**The tables** (V66; V67 validates the keys to `shops` and `users`):

| Table | What it holds |
| --- | --- |
| `kirana_settings` | One row per kirana: the next bill number, the shop's **UPI ID** (owner only) and when it was set |
| `kirana_products` | The catalogue: name (one active product per name, case aside), unit `PIECE` or `KG`, price per piece or kg in paise, **stock** (NUMERIC(12,3); may go below zero), "running out" alert, `active` (removed products stay for old bills) |
| `kirana_barcodes` | A product's barcodes (up to 10: MRP batches, pack designs, a carton), each with its **pack**: how many pieces (or kg) one scan means (1 for a single pack, 12 for a carton of 12). One active product per barcode in a shop; a removed product keeps its barcodes inactive and gets them back when restored (except any another product has meanwhile) |
| `kirana_stock_moves` | Every stock change with its reason: `SALE`, `VOID` (a cancelled sale), `RETURN` (items brought back), `RESTOCK`, `DAMAGED`, `COUNT` (a count by hand), the stock after it, the bill, a note, who and when |
| `kirana_bills` + `kirana_bill_lines` | Walk-in bills: the shop's running number, the app's `client_ref` (a double tap finds the first bill), subtotal, **discount**, total, payment `CASH`/`UPI`/`KHATA`, the khata customer, what of a khata bill was **paid now** (cash or UPI), what was refunded for returns; lines copy the name, unit and price, so a later price change never changes an old bill (a line without a product is an item not in the list; a loose item sold by amount keeps the amount asked for), with how much of each came back; `voided_at`/`void_reason` when cancelled |
| `kirana_bill_returns` + `kirana_bill_return_lines` | Items brought back: which lines and how much, each line's value, the refund split into what came off the khata and what was handed back (cash or UPI), the app's `client_ref` |
| `kirana_bill_changes` | A bill's payment changed after saving: from what to what (payment, khata customer, paid now), who and when; the day's totals count it on that day |
| `kirana_khata_customers` | The khata book: name, optional phone (for the WhatsApp reminder) and note, credit limit (**₹2,000 for a new customer** unless the owner sets another or none), **balance** (what they owe; below zero it is their advance, used up by their next khata bill) |
| `kirana_khata_entries` | Each sale on khata (+, the part not paid now), payment received (−, cash or UPI, with the app's `client_ref`), cancelled sale (−), return (−), bill moved on or off the khata (`CHANGE`, ±), a payment undone (`REVERSAL`, +, naming the payment) and an advance given back (`REFUND`, +), with the balance after it |

**Who may do what:** the owner and helpers bill, scan, link barcodes, add products and stock, add khata customers and
take their payments. A helper may take up to ₹10 off a bill (a round-off), cancel, take a return on or change the
payment of **a bill he made, within 10 minutes**, and undo **a khata payment he recorded, within 10 minutes** (a
mistake fixed on the spot). Only the owner changes a product (name, price, unit before its first sale, alert, removing
it), unlinks a barcode or corrects its pack, sets a credit limit or none, undoes anyone's khata payment, gives an
advance back, sets the UPI ID, takes more off a bill, and changes any bill at any time (403 `OWNER_ONLY`; the window
ones say a helper can within 10 minutes).

| Call | What it does |
| --- | --- |
| `PUT /kirana/settings/sells-food` | Owner. `{sellsFood: true\|false}` (400 naming `sellsFood` without it): whether the shop sells any food, packed or loose, asked at registration. Yes needs its FSSAI licence before Submit for visit (and, once round 2's food filter is in, before online orders; No then means no food listed online). `GET /kirana/settings` returns it (`sellsFood`, null until answered); the field team sees it on the shop's page (`kirana.sellsFood`). Once verified, a change needs the edit code (403 `EDIT_LOCKED`); after Submit, Yes needs an FSSAI licence being checked or verified and not expired (409 `FSSAI_REQUIRED`); the same answer again changes nothing |
| `GET /kirana/settings` · `PUT /kirana/settings/upi-id` | The shop's name (the QR's payee) and UPI ID; the helper sees it too (he shows the QR). `PUT {upiId}` (owner): spaces removed, lower case, must look like `name@bank` (400 naming `upiId`). Once the shop is verified, a change needs the edit code like every checked detail (403 `EDIT_LOCKED`). The field team sees it (and when it was set) on the shop's page (`kirana` in `GET /admin/shops/{id}`). **A hand-over forgets it**: it was the old owner's account, so the new owner sets his own |
| `GET /kirana/products?q=&cursor=` | The catalogue in name order, 50 a page (`next` for the following page; a broken token is the first page). `q`: a name containing it anywhere ("salt" finds "Tata Salt 1 kg"), or a barcode starting with it (digits typed from a pack that won't scan); `%` and `_` are plain letters |
| `GET /kirana/products/running-out` | Products at or below their alert, or below zero (200 a page: `page` from 0) |
| `GET /kirana/products/barcode/{code}` | A scan: `{product, pack}`: the active product with it and how many one scan means (the app adds that many to the bill), or 404 `PRODUCT_NOT_FOUND` (also for a misread code) |
| `GET /kirana/products/{id}` | The product and its latest 50 stock changes (who, why, the bill number) |
| `POST /kirana/products` | `{name, barcode?, pack?, unit, pricePaise, stock?, lowStockAt?}` → 201 (products carry `barcodes: [{code, pack}]`). Pieces whole, kg to the gram (3 decimals), 0 to 9999; price ₹0.01–₹1,00,000; `pack` 1 if left out (400 without a barcode). 409 `NAME_TAKEN`, `BARCODE_TAKEN` (with the product that has it). A first stock is recorded as a count |
| `PATCH /kirana/products/{id}` | Owner. `{version, name?, unit?, pricePaise?, lowStockAt?, noLowStockAlert?, active?}`. `unit` only until it is first sold (409 `PRODUCT_SOLD`; to piece its stock, alert and packs must be whole, 400 naming `unit`). 409 `PRODUCT_CHANGED` (stale version), `NAME_TAKEN` (also when putting a removed product back). Restoring a product brings its barcodes back except any another product has now |
| `POST /kirana/products/{id}/barcodes` · `DELETE /kirana/products/{id}/barcodes/{code}` | Link a barcode `{code, pack?}` (owner or helper; the same code and pack again changes nothing; the owner sending another pack corrects it) → the product. 409 `BARCODE_TAKEN` (another product has it, or a helper sends another pack), `TOO_MANY_BARCODES` (10), `PRODUCT_REMOVED`; 400 naming `code` or `pack` (whole for pieces). Unlink: owner, 404 `BARCODE_NOT_FOUND` |
| `POST /kirana/products/{id}/stock` | `{clientRef, reason: RESTOCK\|DAMAGED\|COUNT, quantity, note?}`: adds (up to 9999 at a time), takes off, or sets the stock to the count (up to 999999). The same `clientRef` again (a retry) changes nothing. A count equal to the stock records nothing. 409 `PRODUCT_REMOVED` |
| `POST /kirana/bills` | `{clientRef, lines (1–100), payment: CASH\|UPI\|KHATA, khataCustomerId?, discountPaise?, paidNowPaise?, paidNowBy?: CASH\|UPI}` → 201 `{bill, stock: [{before, after, runningOut}], khata, upi, repeated: false}`. A line is `{productId, quantity}`, a loose (kg) product by the amount asked for `{productId, amountPaise}` (the weight worked out to the gram), or an item not in the list `{name, amountPaise (each), quantity? (pieces, 1 if left out)}` (no stock kept; 409 `ITEM_IN_LIST` with the `productId` when it is the name of a product in the list, which must be scanned or picked). `discountPaise`: off the whole bill, at most its lines' total; a helper up to ₹10 (403 `OWNER_ONLY` past it). `paidNowPaise`/`paidNowBy`: a KHATA bill part paid at the counter, less than the total; only the rest goes on the khata. `khata` is the customer after a KHATA bill (balance, what is still available), `upi` the QR (`upiId`, `payeeName`, `amountPaise`, `uri` = `upi://pay?pa=…&pn=…&am=…&cu=INR&tn=Bill%20N`, ready to draw) for a UPI bill's total or a khata bill's part paid by UPI; null otherwise or before the UPI ID is set. `upiIdMissing`: true when a QR was needed but the UPI ID isn't set. The same `clientRef` again → 200 with the first bill and its stock changes, `repeated: true`, nothing billed. Listed prices from the catalogue. 400 naming `lines[i]…`, `discountPaise`, `paidNowPaise`, `paidNowBy` or `khataCustomerId`; 409 `PRODUCT_GONE` (`details.productIds`: removed meanwhile or not this shop's); 404 `KHATA_CUSTOMER_NOT_FOUND`; 409 `KHATA_LIMIT` (`details.availablePaise`, `limitPaise`, `balancePaise`). A sale is never refused for the app's stock count |
| `GET /kirana/bills?cursor=` · `GET /kirana/bills/{id}` | Bills newest first, 50 a page (line count, the first three names, cancelled or not, refunded); one bill with its lines (`lineNo`, `returnedQuantity`), who made it (`byName`, and `byId`: the app tells a helper's own bills by it), `subtotalPaise`, `discountPaise`, `paidNowPaise`, `onKhataPaise`, `refundedPaise`, its `returns` and payment `changes` |
| `POST /kirana/bills/{id}/void` | `{reason}` (2–200) → `{bill, stock, khata}`: stock back (`VOID` moves), what it put on a khata comes off, its cash and UPI (a khata bill's part paid now too) counted as handed back on the day of cancelling. A customer taken out of the book meanwhile comes back into it (without their phone if someone else has it now), so their advance stays in sight. 409 `BILL_VOIDED`, `BILL_HAS_RETURNS` (return the rest instead) |
| `POST /kirana/bills/{id}/payment` | `{version, payment, khataCustomerId?, paidNowPaise?, paidNowBy?, advance?}` → `{bill, khata: [customers it touched], upi, upiIdMissing}`: UPI failed and they paid cash, put on khata after all, moved to another customer's khata. Same bill number; the khata moves with `CHANGE` entries; the change is kept in `bill.changes` and counts in the day's totals on the day it was made. The same payment as now changes nothing (also with an old version). The limit is checked only when it puts more on a khata. 409 `BILL_CHANGED` (stale version), `KHATA_LIMIT` (nothing moved), `KHATA_ALREADY_PAID` (the customer's payments already cover it, so they'd be left an advance: `details.advanceAfterPaise`; send `advance: true` to keep it), `BILL_VOIDED`, `BILL_HAS_RETURNS` |
| `POST /kirana/bills/{id}/returns` | `{clientRef, lines: [{lineNo, quantity}], reason?}` → 201 `{bill, returned, stock, khata, repeated}`: listed products back into stock (`RETURN` moves); the refund is each line's share of the bill after its discount, and the last return gives back exactly what is left of the total; it goes back the way the bill was paid: `handBackPaise` in `handBackBy` (`CASH`/`UPI`) for a cash or UPI bill; for a khata bill `offKhataPaise` first (up to what the bill still has on the khata) and the rest, its part paid now, handed back as it was paid. The same `clientRef` → 200, made once. 400 naming `lines[i].lineNo` (no such line, or twice) or `lines[i].quantity` (more than is left); 409 `BILL_VOIDED` |
| `GET /kirana/day?date=` | One India day (today without `date`; 400 more than 2 years away). **Everything counts on the day it happened, so a day's figures never change after its drawer was counted**: bills made that day as they were paid then, cancelled since or not (count, sales after discounts, `discountPaise`; cash and UPI include the part paid now of khata bills; khata is what went on it); **payment changes made that day** (`paymentChanges`, what moved into cash, UPI and khata, ± ); khata payments received less those undone and advances given back that day (cash and UPI apart); **returns made that day** (handed back in cash or UPI, or off the khata); **bills cancelled that day** (their cash and UPI handed back, their khata part taken off); and `cashInPaise` / `upiInPaise`: what the drawer and the shop's UPI should have gained that day |
| `GET /kirana/khata?q=&owing=&cursor=` | The book in name order, 50 a page, with `owedPaise` (everyone together); `owing=true`: only those who owe. `q`: a name or note containing it ("1204" finds "Tower B 1204"), or digits of their phone |
| `GET /kirana/khata/{id}?cursor=` | A customer and their entries, newest first (50 a page), with each sale's bill number |
| `POST /kirana/khata` · `PATCH /kirana/khata/{id}` | `{name, phone?, note?, creditLimitPaise?, noLimit?}` (limit ₹2,000 unless the owner sets another or `noLimit`; the phone as people type or paste it: "+91 98480-12345", "098480 12345"; kept as 10 digits); edits `{version, …, noLimit?, active?}`. 409 `PHONE_TAKEN` (with the customer), `KHATA_CHANGED`, `STILL_OWES` (taking out someone who owes, or is owed) |
| `POST /kirana/khata/{id}/payments` | `{clientRef, amountPaise, method: CASH\|UPI, note?, advance?}` → 201 `{customer, entry, repeated}`; the same `clientRef` → 200, recorded once. Entries carry `byName` and `byId` (who recorded them: a helper may undo his own payment within 10 minutes). Customers carry `owesPaise` and `advancePaise`; the book `advancesPaise` (all advances held). More than they owe: 409 `MORE_THAN_OWED` (`details.balancePaise`, `advancePaise`, `advanceAfterPaise`: "Keep ₹25 as their advance?"); sent again with `advance: true` the extra is kept as their advance (balance below zero) |
| `POST /kirana/khata/{id}/payments/{entryId}/reverse` | The owner, or the helper who recorded it within 10 minutes. `{reason}` → 201 `{customer, entry}`: a payment recorded by mistake (on the wrong customer, ₹500 for ₹50) is undone with a `REVERSAL` entry; the payment stays in the history marked `reversed`. 404 `KHATA_ENTRY_NOT_FOUND` (not one of this customer's payments), 409 `PAYMENT_REVERSED` |
| `POST /kirana/khata/{id}/advance-back` | Owner. `{clientRef, amountPaise, method}` → 201: gives a customer's advance back (all or part; e.g. before taking them out of the book), a `REFUND` entry; counted off the day's khata money. The same `clientRef` → 200. 409 `MORE_THAN_ADVANCE` (`details.advancePaise`) |

**Many at once.** Every bill of a shop first locks its `kirana_settings` row, so a shop's bills are saved one after
the other (a counter does one at a time; two helpers billing together wait milliseconds): each gets the next number,
and a double tap or a retry finds the first bill. Products are locked in id order (bills, cancellations), so two bills
with the same products never wait on each other in a circle; the khata customer is locked last. Different shops never
wait on each other. Lists are pages of 50 read by index (`(shop, lower(name) COLLATE "C", id)` for names;
`(shop, created_at DESC, id DESC)` for bills and entries); "running out" reads
the shop's catalogue (no index mentions `stock`, so a sale updates the product row in place without touching any
index). Searches use `pg_trgm` GIN indexes (a word anywhere in a product's name, or a customer's name and note). One
bill's stock changes are written in one batch. Changes to a saved bill (cancel, return, payment change) lock the bill's
row first, then its products in id order, then khata customers in id order (a payment change between two customers
locks both in that order), so the same return or change sent twice waits for the first and then sees it. Product pages
read their barcodes in one query for the page; a scan is one lookup on the unique `(shop, code)` key, whose `C`
collation also serves the search by a barcode's first digits. Two requests about the same barcode (linking it, restoring
a product that has it) or the same khata phone (adding a customer, changing a phone, putting a customer back in the
book) wait for each other on a transaction-level advisory lock, so their "is it free?" checks never race into an error.
A stock change's `clientRef` sent for another product is a 409 `STOCK_CHANGE_REPEATED`; a stock that would leave its
column's range a 409 `STOCK_OUT_OF_RANGE`. Messages write money as people in India do (₹2,000, ₹1,00,000). Page tokens carry Postgres's own `lower(name)`, so no name is skipped
or shown twice across pages. Times are kept to the microsecond, as Postgres stores them. Quantities go out as plain
JSON numbers (`10`, never `1E+1`). Validation messages are in a shopkeeper's words ("The price can be at most
₹1,00,000").

**Registration.** A kirana needs its UPI ID before Submit for visit (409 `REGISTRATION_INCOMPLETE`, `details.upiId`;
the field team checks it at the visit, on the shop's page). The shops module asks through `KiranaFacts` (common,
implemented by `KiranaFactsService`, which needs only the settings store: anything more would make a constructor loop
with `ShopService`, which the kirana access check needs), so it doesn't depend on
the kirana module. A kirana's GSTIN stays optional (a GST-registered shop shows it on its bills); **no shop is asked
for a Udyam number any more** (2026-11-17): one sent by an older app is ignored, one stored before stays unshown.

**Deploying V66–V67:** new tables only, nothing existing is changed; safe while the old version runs.

## Kirana online orders (V68–V69)

Customers order from a kirana near them in the customer app and pay Clozest by Razorpay (UPI or Pay Later); the shop
packs and delivers; Clozest keeps **₹10 per checkout** and pays each shop its items to its UPI ID by RazorpayX, two
working days after delivery. When the chosen shop lacks something, **shops near it fill in** (see the plans below).
Scenario list: `docs/scenarios-kirana-orders.md`.

```mermaid
sequenceDiagram
    participant C as Customer app
    participant B as Backend
    participant R as Razorpay
    participant S as Shop (partner app)
    C->>B: POST /kirana/quote {shopId, where, cart}
    B-->>C: combined / separate plans with totals (or what isn't available)
    C->>B: POST /kirana/checkouts {clientRef, plan, expectedTotalPaise}
    B->>R: create order (outside the transaction)
    B-->>C: {checkoutId, razorpayOrderId, keyId}
    C->>R: pay (Razorpay checkout)
    C->>B: POST /kirana/checkouts/{id}/paid {signature}  (or R→B webhook payment.captured)
    B-->>S: "New order" (3 minutes to accept)
    S->>B: accept → packed → (nearby shop: handed) → out → deliver {otp}
    B->>B: earnings due in 2 working days → RazorpayX payout to the shop's UPI ID
```

**When a shop takes orders.** All of: approved by the field team, its UPI ID set, its **FSSAI licence verified and
not expired**, and the owner's "Taking orders" switch on. `GET /kirana/online` lists what is `missing`
(`APPROVAL`, `UPI_ID`, `FSSAI`, `SWITCHED_OFF`). The owner adds the 14-digit number and a photo or PDF of the
certificate (a file uploaded as `REG_DOC`); within a minute the AI reads it (`FssaiCheckJob`, at most
`KIRANA_AI_CALLS_PER_DAY` calls a day, 5 tries) and verifies it when it is an FSSAI certificate, its number is the
one typed, it hasn't expired, and the business or operator name shares a word with the shop's or the owner's name
(the usual shop words like "General", "Stores" don't count); otherwise it is refused with the reason in plain words.
**A renewal never takes the shop offline** (V71): when the owner uploads a renewed certificate of the same licence
(the same number) while the verified one is still valid, the earlier licence's last day and certificate are kept
(`fssai.currentValidUntil`; the reason and the refusal notice say so) and the shop takes orders until then, whether the
new one is being checked or refused; once the new one is verified it replaces it. A different number keeps nothing. A
super admin refusing with `endCurrent: true` (the licence was cancelled, or isn't genuine) ends the earlier one too.
**A hand-over forgets the licence** the old owner added (it was issued to him as the food business operator): orders
stop until the new owner adds his own. A licence is only verified with its last day (read by the AI, or typed by the super admin), and stops orders the day
after it. When the AI can't decide (5 tries without an answer) the owner is told "our team will check it" and it waits
on the admin website (`GET /admin/kirana/fssai`); an owner sending the same certificate again after a refusal asks for
a person's look the same way. A corrected number is read afresh, and a read already under way for the old number is
thrown away. **A verified shop changing its UPI ID** (also the first one a new owner sets after a hand-over: the money
still owed may be the old owner's) holds its payouts until the field team checks the new ID with the owner; then any
payout that had failed goes to the new ID.

**The shared catalogue.** The first shop to add a product with a barcode makes a catalogue item (name, brand, size,
unit, MRP, category); every shop that scans that barcode later gets its details filled in, and its product is linked
to the item. That link is how the customer app finds the same item at nearby shops. Super admins correct items.

**Plans.** A cart line is one of the shop's products, or a catalogue item the shop doesn't list (from
`nearby-items`).

- *Quantity short* (the shop has 5, the cart says 7): the rest comes from a shop **within 1 km of the chosen shop**,
  which hands it to the chosen shop: always combined.
- *Whole item missing*: the customer chooses **combined** (the nearby shop hands it over, one delivery) or
  **separate** (another shop within 2 km of the customer delivers it itself, a second order).
- At most 2 other shops in the whole plan (those handing items over and those delivering separately together). The
  shop covering the most of what is missing is chosen first (then the nearest), each item at that shop's lowest price,
  and no shop's stock is promised twice. `nearby-items` shows the lowest price near the shop, so a quote can be a little
  higher when another shop covers more. What nobody can give is listed in `unavailable` (its `line` is the cart
  position from 0, as in error fields). ₹10 is charged once per checkout, on its first order (it comes back when every
  order of the checkout is cancelled). No minimum order, no delivery fee.

**Order states.** Order: `WAITING_PAYMENT → PLACED → ACCEPTED → PACKED → OUT_FOR_DELIVERY → DELIVERED`, or `CANCELLED`.
Each shop's share is a **part**: `OWN` (delivers) or `SUPPLIER` (hands its items to the delivering shop):
`WAITING → ACCEPTED → PACKED | HANDED`, or `REJECTED`, `TIMED_OUT`, `CANCELLED`. Stock goes down when a part is
accepted (`ORDER` move) and comes back for items marked missing or a cancelled part (`ORDER_BACK`). A supplier never
sees the customer.

| Who | Rule |
| --- | --- |
| Shop | 3 minutes to accept (owner or helper); not accepted → the part times out (`accept` answers 409 `TOO_LATE` until the job runs, `WRONG_STATUS` after). The delivering shop's part rejected or timed out cancels the whole order; a supplier's only its items. An order left with nothing to deliver is cancelled, the ₹10 refunded |
| Shop | A shop that stopped taking orders (switched off, licence expired, approval removed) between the checkout and the payment gets no order: its part is dropped and refunded, the whole order when it was to deliver it |
| Shop | The delivering shop sees the customer (name, phone, address, location) only once it accepted; after delivery the name and address only. Shops of one order see each other's phone while it is open, and the customer the shop's |
| Shop | A supplier hands over only once the delivering shop accepted (409 `NOT_ACCEPTED_YET`). An accepted order the shop can't finish (customer unreachable, wrong address, accepted by mistake) is cancelled by it with a reason, refunded in full, every shop's stock back (handed items are collected from it); a supplier can drop its part before handing over |
| Shop | Items marked missing while packing are refunded; all missing cancels the order (₹10 refunded too) |
| Shop | Out for delivery only once every supplier has handed over (409 `WAITING_FOR_SHOP`) |
| Shop | Delivered with the customer's 4-digit code: every 5th wrong code locks it for 15 minutes, the 15th for a day (429 `CODE_LOCKED`) |
| Customer | Pays within 30 minutes (the checkout expires 5 minutes later, so a payment made at the last moment still counts; one after that is refunded in full). Razorpay orders capture on their own. A second payment of the same checkout (paid again from another app) is refunded in full, once |
| Customer | An account can't be deleted while a shop has accepted one of its orders (409 `KIRANA_ORDER_OPEN`); orders not accepted yet are cancelled and refunded with it |
| Customer | Cancels until the shop accepts (409 `CANT_CANCEL` after); rates 1–5 stars within 7 days of delivery |
| Customer | Corrects the address text (flat, tower, landmark) until the order goes out, at most 3 times (`canChangeAddress`); the pin stays, so the shop is still within 2 km; the shop is told once it accepted (409 `CANT_CHANGE_ADDRESS` once it is out or after 3: call the shop) |
| Money | Refunds only before the delivery code is given. Each refund is one Razorpay refund with our id in its notes. A run claims each refund first (two backends never send one together); once asked, a refund is never PENDING again: a lost answer is looked up by our id before asking again, and a failed lookup waits for the next try. Razorpay refusing it makes it FAILED at once (on the admin website) |
| Money | A payout's status only moves forward: SENDING and SENT may become anything, PROCESSED only REVERSED; FAILED and REVERSED stay (a late or out-of-order answer never undoes them) |
| Money | Each shop earns its own items on delivery, due 2 working days later; one payout per shop and run, our id as RazorpayX's idempotency key. Without RazorpayX keys, earnings stay "due" |

| Call | What it does |
| --- | --- |
| `GET /kirana/online` · `PUT /kirana/online/taking-orders` · `PUT /kirana/online/fssai` | The shop's readiness, FSSAI status, rating, money due and recent payouts (amounts for the owner). Switch `{on}` (owner; 409 `NOT_READY` with `details.missing`). Licence `{number, fileId}` (owner; 400 naming `number` or `fileId`) |
| `GET /kirana/online/earnings?cursor=` | The owner (403 `OWNER_ONLY` for helpers): one row per delivered order (the shop's part of it), newest first, 50 a page: order number, amount, delivered, due on, and the payout it went in with its status, UPI ID and why it failed |
| `GET /kirana/catalogue/barcode/{code}` | A scan's catalogue details to prefill a new product (404 `CATALOGUE_NOT_FOUND`) |
| `GET /kirana/nearby?lat=&lng=&cursor=` | Shops taking orders within 2 km, nearest first, 50 a page |
| `GET /kirana/shops/{id}/products?q=&cursor=` · `GET /kirana/shops/{id}/nearby-items?q=&cursor=` | The shop's products (in stock or not); items shops within 1 km of it have and it doesn't, at the lowest price. 409 `SHOP_NOT_TAKING_ORDERS` |
| `POST /kirana/quote` | `{shopId, latitude, longitude, lines: [{productId \| catalogueItemId, quantity}]}` → `{combined, separate, choose, unavailable, separateUnavailable}` (`combined` null when nothing can be given). 409 `TOO_FAR`, `PRODUCT_GONE`, `SHOP_NOT_TAKING_ORDERS` |
| `POST /kirana/checkouts` | `{clientRef, shopId, latitude, longitude, addressLine, lines, plan: COMBINED\|SEPARATE, method: UPI\|PAY_LATER, expectedTotalPaise}` → `{checkoutId, status, razorpayOrderId, keyId, amountPaise, orders}`. The same `clientRef` → the same checkout. 409 `PRICE_CHANGED` / `NOTHING_AVAILABLE` with `details.quote`; 503 `PAYMENTS_OFF` (keys not set) or `PAYMENTS_UNAVAILABLE` (Razorpay didn't answer: sending it again asks again) |
| `GET /kirana/checkouts/{id}` · `POST /kirana/checkouts/{id}/paid` | The checkout with its orders (item counts) and every refund (also a late or second payment's); Razorpay checkout's answer `{razorpayOrderId, razorpayPaymentId, razorpaySignature}` (400 `BAD_SIGNATURE`) |
| `GET /kirana/orders?cursor=` · `GET /kirana/orders/{id}` | The customer's orders; one order with its lines (`fromNearbyShop`, `missing`), refunds, the delivery `otp` (until delivered), `acceptBy` while waiting for the shop, the shop's phone while open, `canCancel`, `canRate`, its rating and comment |
| `PATCH /kirana/orders/{id}/address` | `{addressLine}` (3–200 letters) → the order |
| `POST /kirana/orders/{id}/cancel` · `POST /kirana/orders/{id}/rating` | `{reason?}`; `{stars, comment?}` (409 `CANT_CANCEL`, `CANT_RATE`, `ALREADY_RATED`) |
| `GET /kirana/shop-orders?open=&cursor=` · `GET /kirana/shop-orders/{partId}` | The shop's parts, newest first: `open=true` what it still has to do, `open=false` what is done. Items, `secondsLeft` to accept, the customer (delivering shop, once accepted), what other shops send it and their phones, or for a supplier the shop to hand over to and its phone |
| `POST /kirana/shop-orders/{partId}/accept \| reject \| missing \| packed \| handed \| out \| deliver \| cancel` | The steps above. `reject {reason}`; `missing {lineNos}` (a supplier left with nothing ends its part); `deliver {otp}` (400 `WRONG_CODE` with `details.triesLeft`); `cancel {reason}`. 409 `TOO_LATE`, `NOT_ACCEPTED_YET`, `WAITING_FOR_SHOP`, `WRONG_STATUS` |
| `POST /payments/razorpay/webhook` | The same URL as subscriptions: `payment.authorized` (captured), `payment.captured` / `order.paid` (marks the checkout paid), `refund.processed` / `refund.failed`; each event once (`X-Razorpay-Event-Id`) |
| `POST /payments/razorpayx/webhook` | RazorpayX's own URL and secret: `payout.processed`, `payout.failed`, `payout.reversed` (the owner is told when one fails) |
| `GET /admin/kirana/catalogue?q=&cursor=` · `PATCH /admin/kirana/catalogue/{id}` | Super admins: the catalogue with its barcodes; corrections `{version, name?, brand?, size?, mrpPaise?, category?}` (409 `CATALOGUE_CHANGED`) |
| `GET /admin/kirana/fssai?status=` · `POST /admin/kirana/shops/{id}/fssai` | Super admins: certificates waiting for a person (`CHECKING`, default) or refused (`REJECTED`), with the number and file; a decision `{verified, reason?, validUntil, endCurrent?, fileId, status}` (`validUntil` needed to verify, 400 naming it; `endCurrent` ends a licence kept during a renewal; `fileId` and `status` as the list showed them: 409 `FSSAI_CHANGED` when a new certificate came or another admin decided meanwhile), the owner told; refused renewals show `keptUntil` |
| `GET /admin/kirana/orders/open` · `POST /admin/kirana/orders/{id}/cancel` | The team (a field agent: only the shops assigned to them): paid orders still open 2 hours after they were placed, with the shop's phone; super admins cancel one no one can finish `{reason}` (refunded in full; 409 `WRONG_STATUS`) |
| `GET /admin/kirana/upi-checks` · `POST /admin/kirana/shops/{id}/upi-check` | The team (a field agent: only their shops): shops whose UPI ID changed after approval, the longest waiting first, with the ID it replaced (`previousId`, the last one checked) and the owner's phone; checked `{upiId}`: the ID they checked (409 `UPI_CHANGED` with the new one when the shop changed it meanwhile; 404 `NOTHING_TO_CHECK`; 404 for a field agent's shop that isn't theirs) |
| `GET /admin/kirana/refunds/failed` · `GET /admin/kirana/payouts?status=` · `POST /admin/kirana/payouts/{id}/retry` | Super admins: refunds Razorpay refused and not settled, with their orders, shops and the customer's phone; payouts by status with the shop's name, its UPI ID now and whether it waits for a check (`sentAgain` once sent again); a failed or reversed payout sent again (409 `SENT_AGAIN` the second time) |
| `POST /admin/kirana/refunds/{id}/settled` | Super admins: a failed refund paid back by hand `{note}` (how): it leaves the list and the customer sees it as done (409 `NOT_FAILED` once settled) |
| `GET /admin/kirana/waiting` | What waits on the kirana screens (the badges): `openOrders`, `upiChecks` (a field agent: their shops), and for super admins `fssaiToCheck`, `failedRefunds`, `failedPayouts` |

**Many at once.** A checkout is unique per customer and `clientRef`, so eight taps make one. Razorpay and RazorpayX
are always called outside database transactions; a checkout, its orders and parts are locked in that order
(checkout → orders by number → parts → products by id), so the shop accepting, the timeout job and the customer
cancelling never cross. Jobs (timeouts every 15 s, expiry every minute, refunds every 30 s, payouts every 10 minutes,
the FSSAI check every minute) each run on one replica at a time (`job_leases`) and take their rows with
`FOR UPDATE SKIP LOCKED` (refunds are claimed one by one, so a run outlasting its lease never sends one twice). The
shop's order screens read `(shop_id, board, updated_at DESC, id DESC)` (`board` is OPEN or DONE, kept with the part and
its order); the timeout job reads a partial index on `accept_by` of waiting parts; the payout run reads earnings by
payout and skips shops that can't be paid (so they never hold other shops' places); shops near a customer come from
the PostGIS `location` index.
Lists are pages read in one query for the page (lines, shops and people fetched in batches).

**Configuration:** `RAZORPAY_*` as for subscriptions (the same webhook URL; add the `payment.*`, `order.paid` and
`refund.*` events); `RAZORPAYX_KEY_ID`, `RAZORPAYX_KEY_SECRET`, `RAZORPAYX_ACCOUNT_NUMBER`,
`RAZORPAYX_WEBHOOK_SECRET` (webhook URL `https://api.clozest.in/api/v1/payments/razorpayx/webhook`, the `payout.*`
events); `KIRANA_AI_KEY` (defaults to `ANTHROPIC_API_KEY`), `KIRANA_AI_MODEL`, `KIRANA_AI_CALLS_PER_DAY` (500).

**Deploying V68–V69:** new tables, a new nullable column on `kirana_products` and `kirana_stock_moves`, the stock
move reasons widened and `created_by` made optional for order moves; keys and checks on the existing tables are added
`NOT VALID` and checked by V69 without blocking writes; V71 adds a nullable column (no rewrite); V70 builds the stock moves' order index `CONCURRENTLY`
(counter bills go on meanwhile). Safe while the old version runs.

## Kirana stock from photos and scans (V72–V73)

Round 3: getting stock in without typing. Everything is under `/api/v1/kirana` for the shop's owner and helpers
(salon people 409 `NOT_A_KIRANA`); the team's parts are under `/api/v1/admin/kirana` (super admins).

```mermaid
sequenceDiagram
    participant A as Partner app
    participant B as Backend
    participant J as ReadJob (every 15 s)
    participant AI as Sonnet
    A->>B: POST /files?purpose=BILL (photo of the distributor's bill)
    A->>B: POST /kirana/reads {clientRef, kind: PURCHASE, fileIds}
    J->>B: claim the read (lease), take the shop's and the day's AI call
    J->>AI: the pages + the answer's JSON shape
    AI-->>J: distributor, bill no., lines (brand, name, size, quantity, rate, MRP)
    J->>B: draft: each line matched (remembered wording, else one clear match in code)
    A->>B: GET /kirana/purchases/{id} → lines to check, with up to 3 likely products
    A->>B: PATCH …/lines/{n} (pick / quantity / skip) → POST …/add (stock + cost, once)
    A->>B: POST /kirana/scans {clientRef, purchaseId?, scans[]} (while shelving)
    B-->>A: ADDED / TICKED / UNKNOWN (+ needsLabel) / REJECTED
```

**Bills in any format** (`BillFiles`). A distributor's bill may come as a photo (JPEG, PNG, WEBP), a PDF (up to 20
pages), an Excel file (`.xlsx`, `.xls`), a Word file (`.docx`), a CSV, a GST e-invoice's JSON (signed or not) or plain
text: whatever reached the owner's phone (WhatsApp, email, the distributor's app), he uploads it in the app (or shares
it into the app) with purpose `BILL` (spreadsheets, documents and text at most 2 MB; an iPhone HEIC photo: 400 with
"share it as JPEG"). Before any AI, the reading job reads it in code: an Excel or CSV bill whose columns it finds (item
/ description / particulars, qty, free, rate, amount, MRP; bill no. and date above them) and an e-invoice's item list
become the draft **with no AI call at all**; a PDF made by billing software, a Word file or a sheet it can't place goes
to the AI as **text** (far fewer tokens than pictures); only photos and scanned PDFs go as pictures.

**Photos read by AI** (`kirana_reads`). Upload the file first (`POST /files`, purpose `BILL` for bills, 1–3 files;
`PRODUCT_PHOTO` for packs), then `POST /reads {clientRef, kind: PURCHASE | PAPER_BILL, fileIds}` (201, `READING`;
the same `clientRef` again returns the first). `ReadJob` reads 10 at a time under a lease, each claimed for 5 minutes
(`SKIP LOCKED`), outside any transaction. The photo is downloaded first; then a shop may have 30 reads a day, all
shops together `app.kirana.ai-calls-per-day` (500): over either, the read waits until 00:05 without losing a try. The
AI or storage down, or anything unexpected: tried again after 1, 2, 4, 8, 16 minutes, then `FAILED` with "send it
again later or enter it by hand"; a photo that isn't a bill or can't be read: `FAILED` with why. A thrown-away or
failed bill photo is deleted unless something else uses it.
`GET /reads?kind=`, `GET /reads/{id}`, `POST /reads/{id}/discard` (409 `READ_USED` once it became stock or a bill).
Photos of bills and products have their own 600 uploads a day per shop, apart from the other 100.

**Distributors' bills** (`kirana_purchases`, `kirana_purchase_lines`). Each line's product: this distributor's
wording matched before (`REMEMBERED`, `kirana_wordings`), else one clear match by name (`SURE`); the rest wait for the
shop with up to 3 suggestions (its products, then catalogue items it doesn't have). Names are compared in Java
(`NameMatcher`): flexible about units (500ML, 0.5 L), short forms (TM = toned milk), spellings (Taza/Taaza), word order
and brand; never a match for another size; a different variant (toned/gold) is never one tap. `PATCH
/purchases/{id}/lines/{n} {version, productId?, quantity?, skip?}`; `POST /purchases/{id}/add {version, addAgain?}`:
409 `LINES_TO_CHECK` (naming them), 409 `BILL_ALREADY_ADDED` (the same distributor, number and date added before:
send `addAgain` for another delivery), 409 `PURCHASE_CHANGED` (stale version), 409 `PURCHASE_DONE`, 409
`PRODUCT_REMOVED`. Adding takes a lock on the bill's distributor and number (two copies added at the same moment go one
at a time: the second gets `BILL_ALREADY_ADDED`), locks the products in id order, adds each one's stock in one
`RESTOCK` move (with the bill), sets each product's cost to the rate paid and remembers the wordings. What was paid
(`ratePaise`, `amountPaise`, `totalPaise`, `costPaise`) is the owner's only: null for a helper.
`PATCH /purchases/{id}/lines {version, lines: [...]}` changes many lines at once (accepting suggestions down the bill);
`newProduct {itemId | name, unit, pricePaise}` instead of `productId` makes and picks a product the shop doesn't have;
`ratePaise` (owner) corrects a misread rate; `POST /purchases/{id}/lines` adds a line the reading missed; `PATCH
/purchases/{id} {version, distributor, billNo, billDate}` corrects the bill's top. Once added, `POST
/purchases/{id}/lines/{n}/correct {productId | newProduct}` (owner) moves a wrongly picked line's stock to the right
product (one `MOVE` each), sets its cost and remembers the wording for it. `POST /purchases/{id}/discard` throws a
draft away.

**Scanning while shelving.** The phone reads barcodes (BarcodeDetector, or ZXing compiled to WebAssembly) and sends
them in batches: `POST /scans {clientRef, purchaseId?, scans: [{code, times}]}` (1–200). Each scan: `ADDED` (its pack
times `times` into stock, one `RESTOCK` move per product and barcode), `REJECTED` (a wrong EAN-8/12/13/14 check digit,
or too many at once: scan again) or `UNKNOWN`. With `purchaseId` (a draft) nothing goes into stock by scanning: each
product's scans are **held with the bill** (`kirana_purchase_scans`): `TICKED` when it is on one of its lines (with
`scannedTotal` and the line's `lineQuantity`: "12 of 24"), `HELD` otherwise. Adding the bill adds its lines'
quantities plus what was held of products on none of its lines; throwing the draft away (from the bill or its photo)
puts everything held into stock, since it is on the shelves. So stock is never counted twice, whichever comes first. Shop-printed loose labels (20–23…) carry the weight in grams or the price; the
first 7 digits are linked to the kg product like a barcode. The same `clientRef` again counts nothing (`repeated`).

**Unknown barcodes ("Needs a tap").** `GET /scans/unknown` (20 a page) lists each unknown barcode with its scans, what
the shared catalogue says (`catalogue`, `trusted`), its label as read, the brand other barcodes of the same company
have, and up to 3 likely products with `sure` for one clear match. When nobody knows the barcode (`needsLabel`), the
app sends the scan frame: `POST /scans/unknown/{id}/label {clientRef, fileId}`; Sonnet reads it once for the whole
network (another shop scanning the same pack reuses that read: no photo, no AI call). `POST /scans/unknown/{id}/link
{productId | itemId/name/unit/pricePaise, pack?, oneTap?}` links the barcode (as `POST /products/{id}/barcodes`) and
settles every open entry of it (one per bill it was scanned with): held with a bill still a draft; nothing when the
bill was added with this product on it (the bill brought them); else into stock (`quantity`, `held`, `note` when a
loose label adds nothing or a pack was rounded). `needsPhoto` asks for a front photo when neither the product nor its
catalogue item has one. `POST /scans/unknown/{id}/dismiss` (204) puts one away; `GET /scans/unknown?dismissed=true`
lists them and `POST /scans/unknown/{id}/reopen` brings one back. Another shop's read of a pack is reused, but a shop
may send its own photo over it (that read may have been of the wrong pack).

**The owner's corrections, any time.** `POST /products/{id}/move-barcode {code, toProductId, moveStock?}` (owner):
the barcode moves with its pack; with `moveStock` the stock scanned in with it moves in the same go, else
`suggestedQuantity` (the stock scanned in with it) is offered for `POST /products/{id}/move-stock
{clientRef, toProductId, quantity}` (owner; one `MOVE` on each; same unit only: 409 `UNITS_DIFFER`; at most the
first product's stock: 400 naming quantity). Setting the
count stays `POST /products/{id}/stock` (`COUNT`); names and prices `PATCH /products/{id}` (the unit can't change after
a sale; bills keep what they were). `PUT /products/{id}/photo {clientRef, fileId}` (owner or helper);
`PUT /products/{id}/cost {costPaise}` (owner). Products now carry `photoFileId` (the shop's own, else the catalogue's
shared one), `photoUrl` (a signed link: a shared photo is another shop's file) and `costPaise` (owner only). A file a
product, the catalogue, a paper bill, an FSSAI certificate or a read still points at can't be deleted (409
`FILE_IN_USE`), and a photo the kirana stops using is deleted only when nothing else points at it (uploads of the same
bytes share one file). `NAME_TAKEN` names the product that has the name (`details.productId`).

**The shared catalogue's trust.** A barcode one shop linked is a suggestion until a second shop links it to the same
item (or it came from a product master or the team): then `trusted`. A shop that links it to another item keeps its
own link, and the barcode goes to the team's review list (`CONFLICT`); an owner moving a barcode corrects the
catalogue when the link was only his shop's say, else the team reviews it (`CORRECTION`). A product's photo whose label
shows its catalogue item becomes that item's shared photo (once). Admin: `GET /admin/kirana/catalogue/reviews`,
`POST /admin/kirana/catalogue/reviews/{id} {itemId}` (one of the two, or any item when both are wrong; 204; 409
`REVIEW_DONE`; an item made only for the review that lost goes), `POST /admin/kirana/catalogue/import` (a distributor's
product master: a CSV file, multipart field `file`, up to 5,000 rows / 2 MB: a header naming at least barcode and name;
bad rows listed; a row confirms a shop's link only when the names clearly match, else it is reviewed as `IMPORT`), `GET /admin/kirana/scans/stats?days=30` (scans, the unknown-barcode
rate, one-tap / picked / new links per day).

**Counter suggestions.** `GET /suggestions?khataCustomerId=&with=…`: `now` (sold most around this hour in the last 14
days), `usual` (the khata customer's), `together` (often on the same bill as the last 5 items on it). Each list is
counted at most once per 10 minutes per server and kept in Redis for every server (Redis down: counted in the
database); products removed or out of stock, and those on the bill already, are left out. "This hour" wraps around
midnight.

**Paper bills.** A backup for when the counter couldn't scan: `POST /reads {kind: PAPER_BILL}`, then `GET
/paper-bills/{readId}` (the lines matched to products; `readDate` as read and `writtenOn` when usable, else
`dateProblem`; `failure` when it couldn't be read) and `POST
/paper-bills/{readId}/confirm {writtenOn, lines, payment, …}`: exactly a new bill (every check of `POST /bills`),
plus `writtenOn` (the day on the paper, today or up to 7 days back: 400 otherwise) and the photo kept on the bill
(`paperPhotoFileId`). The bill's `createdAt` is when it was confirmed, so the day's totals count it on that day, like
any money that moves then. Confirming again returns the same bill (`repeated`), even after midnight; 409 `READ_NOT_READY` while reading.

**Under load.** No AI call or file download ever runs inside a transaction or a lock; reads are claimed with `SKIP
LOCKED` and leases, so several servers share the queue. Matching reads the shop's products once per request (at most
8,000) and compares in memory; catalogue candidates come from a trigram index. Locks are always taken in one order:
bills (by id; a photo's bill before its read), then unknown scans (by barcode, then id), then products by id. Two
batches opening the same unknown barcode at once end on one entry (unique key); retries are counted once
(`kirana_scan_batches`, kept a day, derived `clientRef`s). A product master import runs in one transaction (super
admins only, at most 5,000 rows).

**Deploying V72–V73:** new tables; nullable columns on `kirana_products`, `kirana_stock_moves`, `kirana_bills`,
`kirana_catalogue_items` and `kirana_catalogue_barcodes` (the barcodes' `source` and `confirmed` have constant
defaults: no rewrite); keys and checks added `NOT VALID` with `lock_timeout` 3 s, then checked by V73 without blocking
writes. Every barcode shops linked before starts as a `SHOP` link; each shop's existing link is counted as its say, and those
two shops already agree on start trusted. Set `ANTHROPIC_API_KEY` (or
`app.kirana.ai-key`) for the reading; without it reads fail at once with "enter it by hand".

**Deploying V74–V75** (backend PR "kirana ↔ salon while registering; a kirana's video, food answer and documents"):
V74 adds the nullable `kirana_settings.sells_food` (no default: instant, no rewrite) and replaces the PASSED rule on
`shops` (`ck_shops_licence_passed`: a Shops and Establishments certificate may pass with no last day), added `NOT VALID`
with `lock_timeout` 3 s; V75 checks it without blocking writes. Every row the old rule allowed the new one allows.
Safe while the old version runs: it never writes `sells_food`, and its PASSED rows all have a last day.

### A kirana's registration and documents

- **Video:** a kirana records the shop's video like a salon (15–45 s, the same upload); Submit needs it.
- **"Do you sell any food items (packed or loose)?"** (`PUT /kirana/settings/sells-food`): needed before Submit. Yes:
  the FSSAI licence (`PUT /kirana/online/fssai`, checked by the AI within a minute) is needed too, one still being
  checked will do (the field team sees how it went on the shop's page, `kirana.fssai`: status, number, reason, last
  day), a refused or **expired** one won't. No: no FSSAI asked. After Submit (waiting for the visit, or live), No can
  become Yes only with an FSSAI licence that counts (409 `FSSAI_REQUIRED`), so the Submit rule can't be skipped by
  answering No first; the change holds the shop's row, so it can't slip between a Submit's check and its save. Online
  orders still need a verified FSSAI from every kirana until round 2's food filter (No shops then list no food).
- **One upload as two papers:** uploads of the same bytes share one file, so a PDF with both certificates can be the
  shop's document and its FSSAI certificate. Neither side deletes the file while the other still points at it (the
  document dropped by a kind change or replaced; the FSSAI certificate replaced).
- **A kirana that became a salon while registering** keeps its FSSAI row (for if it changes back), but the FSSAI job
  spends no AI read on it meanwhile.
- **Its document, optional:** a municipal trade licence or a Shops and Establishments certificate, checked by the same
  job as a salon's licence (`LicenceCheckJob`, the AI reads both kinds). For a kirana: a trade licence must be for a
  grocery, kirana, provisions or general store (`retailTrade`; else `NOT_A_SHOP_TRADE`); a certificate must be one
  (`NOT_SHOPS_ESTABLISHMENT`), and a nature of business printed on it must be a grocery or general store's; one that
  prints **no last day passes with no end date** (`licenceValidUntil` null, never "expiring"). The name, address,
  editing, number and one-shop-per-licence checks are the salon's. The owner's messages point at `/register/licences`
  while registering, else `/kirana/licences`, and speak of the shop (never "salon"); a kirana's "Licensed" badge is
  promised for when customers can find kiranas, not claimed as shown, and a reminder names the paper (trade licence or
  Shops and Establishments certificate).

**GS1 later.** Once the company is registered, unknown barcodes are to be looked up in GS1 India's product data before
the label is read (see the project's future plans): Sonnet then reads only packs GS1 doesn't know.

## Kirana product setup after Submit (V76–V78)

A kirana is approved only once the field agent has seen that its products are in the app. So after Submit the owner
(and helpers) set up **every product the shop sells, each with a count** of what is on the shelf. Signup itself is
unchanged; the counter works from Submit, so a sale after a product is counted takes it off the stock.

```mermaid
sequenceDiagram
    participant A as Partner app
    participant B as Backend
    participant J as ReadJob
    A->>B: POST /files?purpose=BILL (one page of the shop's list)
    A->>B: POST /kirana/reads {clientRef, kind: STOCK_LIST, fileIds: [page]}
    J->>B: the page read by AI into lines (wording, brand, name, size, by weight, MRP, quantity)
    A->>B: GET /kirana/setup/lines → 20 lines, each with likely products
    A->>B: POST /kirana/setup/lines/{id} {action: ADD, productId? | name/unit/price?, quantity} / SKIP / UNDO
    A->>B: GET /kirana/setup → progress, canFinish
    A->>B: POST /kirana/setup/finish (owner) → the field visit booked
```

- **`GET /kirana/setup`** (owner or helper): `products`, `uncounted` and up to 20 `uncountedProducts` (`{id, name}`),
  `linesToCheck`, `linesAdded`, `linesSkipped`, `pagesReading`, `pagesFailed`, `pagesLeft` (of 60), `pages` (each kept
  page: `pageNo`, `fileId`, `status`, `failure`, `linesLeftOut` past the 150 one read keeps, its lines' counts),
  `canFinish`, `youCanFinish` (the owner only), `readyAt`.
- **Pages of the list** (`kind: STOCK_LIST`): one BILL photo or file each, at most 60 kept a shop (409
  `TOO_MANY_PAGES`, counted under a per-shop lock; a page deleted or that failed frees its place) and 100 sent a day,
  deleted and failed ones too (409 `TOO_MANY_PAGES_TODAY`: each was an AI read). They don't use the shop's 30 daily AI
  reads for bills. A page that isn't a list, or can't be read, fails with the reason, to retake. Deleting a page takes
  its unchecked lines away (deciding one: 404); products added from it stay.
- **`GET /kirana/setup/lines?status=&cursor=`**: lines to check (`NEW`, the default, with suggestions), `SKIPPED` (to
  bring one back) or `ADDED` (with what was `counted`), 20 a page, in the order the pages were sent, each with `pageNo`.
- **`POST /kirana/setup/lines/{id}`**: `ADD` with `quantity` (400 naming it if missing) either onto a product the shop
  has (`productId`: its stock becomes the count; when another line was already added onto it, 409 `ALREADY_COUNTED`
  with its stock until `addToCount` true adds or false replaces) or as a new one (`itemId` from the catalogue and/or
  `name`, `unit`, `pricePaise`; left out: brand + name + size as read, kg for loose goods else piece, the MRP read if
  a product may have it, else 400 naming `pricePaise`; 409 `NAME_TAKEN`). Sent again: the line as it is. `SKIP` /
  `UNDO` (409 `LINE_ADDED` once added: the product is changed instead). 404 `LINE_NOT_FOUND`.
- **`POST /kirana/setup/finish`** (owner; 403 `OWNER_ONLY`): 409 `NO_PRODUCTS`, `LINES_TO_CHECK` (also while a page
  is reading), `PAGES_FAILED` (retake or delete), `PRODUCTS_NOT_COUNTED` (with `{id, name}`s). Checked under the
  shop's setup lock (lines and pages wait). Then `shops.products_ready_at` is set, a note goes on the shop's timeline
  and, if it was submitted and never approved, the visit is booked with the agent covering its pincode. Again: as it
  is.
- **A picture for every product** before finishing (409 `PHOTOS_NEEDED`: `missing`, `checking`, `refused`): its
  shared catalogue item's, or the shop's own photo once checked. `GET /kirana/setup/photos?cursor=` lists the products
  without one, 20 a page, each with `sizeToShow` and `loose` (for the camera screen's guidance) and its photo's check.
  `PUT /kirana/products/{id}/photo {clientRef, fileId, sizeFileId?}`: the photo is checked by AI before it shows
  (`photoCheck` CHECKING; the old picture stays meanwhile) against the product (`PhotoRules`): the right product and
  variant, the right size (code compares it with the name's), the front of the pack, sharp, one product, no people;
  loose goods only need to be those goods. Refused (`REFUSED` / `NEED_SIZE`: a photo of the side with the size, sent with
  the front's) with `photoCheckReason` in the shop's words. 300 checks a day a shop (409 `TOO_MANY_PHOTOS_TODAY`); they
  don't use the 30 daily reads for bills. Removing the shop's own photo needs a catalogue picture (409 `PHOTO_NEEDED`).
  A checked photo of a pack matching its catalogue item becomes the item's picture where it has none, only while the
  shop is approved (`KiranaFacts.shareCheckedPhotos` at approval, then at each check). Each refusal has a `code`
  (WRONG_SIZE, OTHER_PRODUCT, NEED_SIZE, BLURRY …) and what the photo showed (`seen`) for the app to word in Hindi or
  Telugu. After NEED_SIZE the side alone is sent; `fileId` null lets go of a waiting or refused photo, keeping the
  accepted one. A product renamed or its unit changed has its photo checked again. **AI cost:** each photo check is one
  AI call, from the platform's own daily allowance for photos (`app.kirana.photo-checks-per-day`, 3,000), so bills
  (`app.kirana.ai-calls-per-day`, 500) are never held up; set both to what the budget allows.
- **The field team:** a submitted kirana still setting up is in no review group, not on the dashboard and not assigned
  (nor counted in an agent's load; one held from before is let go when it is submitted); its page shows
  `waitingForVisit` false and `productsReadyAt`; approving it is refused with 409 `PRODUCTS_NOT_READY`. A kirana ever
  approved is never held back. (`ShopAssignmentStore.setUp`, `Shop.visitBookable`.)
- **Counted products** (`kirana_products.counted_at`): set when a product is added with a stock or counted (Count, a
  setup line, or created from a distributor's bill or a scan: it starts at 0 and what came in is added); cleared when a
  sale takes it below zero or it is missing while packing an online order. **Only counted products are offered
  online** (the shop's list and nearby shops' items); each product says `counted`.

**Deploying V76–V78:** V76 adds nullable `shops.products_ready_at`, `kirana_products.counted_at`, the photo-check
columns of `kirana_products` (`photo_shareable` NOT NULL DEFAULT false: no rewrite; its keys and rule `NOT VALID`) and
`kirana_reads.lines_left_out` (no default: no rewrite), marks products with stock above 0 as counted and lets go of
the agent holding a kirana waiting for its first visit (kiranas aren't live yet: few rows; they are booked again when
they finish their setup), widens the read kinds (`NOT VALID`) and creates the empty `kirana_list_lines`; V77
validates; V78 builds the uncounted-products index `CONCURRENTLY`. Safe while the old version runs: it never reads the
new columns. **Deploy with the partner app's setup screens** (its next PR): without them a new kirana can't finish its
setup, so its visit is never booked.

## GS1 DataKart: official pictures and barcodes (V79–V80)

**Off until both `GS1_DATAKART_URL` and `GS1_DATAKART_KEY` are set** (Railway variables; `GS1_IMAGE_HOSTS` optionally
lists other hosts DataKart's pictures may come from). Railway can't keep a variable without a value, so `NULL`, `NONE`
or `OFF` (any case) count as not set: GS1 stays off with those. Then `Gs1Job` runs every minute on one server:

- **By barcode (CODE):** every barcode new to the shared catalogue whose item has no picture is queued. GS1's product
  must be ours (brand, name and size agree) and its picture must pass the AI photo check; it becomes the item's
  picture for every shop selling it (stored as the platform's own file, `CATALOGUE_PHOTO`, no shop's), and the item's
  missing brand and size are filled in.
- **By name (NAME):** a packed product added without a barcode, with its size in its name ("Tata Salt 1 kg"), is
  queued; loose goods and names without a size aren't (they can't be matched clearly). On one clear match (a sure
  score, clearly ahead of any other likely product) its barcode joins the catalogue (source `GS1`, trusted) and the
  product is linked to that item, so its picture follows; the product's own barcode is still set only by the shop: the
  product shows `suggestedBarcode` ("Is this its barcode? Tap to add").
- **The shop's view:** a product shows `pictureFrom` (SHOP, CATALOGUE or null) and `findingPicture` while GS1 may still
  bring a picture. Setup counts those as `photosFinding` (listed last in the photos to take, `findingPicture: true`):
  with only those left, `nextStep` is WAIT, but the shop may photograph them anyway.
- **"Not this product"** (`POST /kirana/products/{id}/not-this-product`, owner): GS1's match by name was wrong; the
  link, picture and suggestion go and it isn't looked for again under that name (409 HAS_BARCODE: matched by its
  barcode; 409 NOT_MATCHED). Renaming a product without a barcode drops what was found and looks again under the new
  name.
- **Admin:** `GET /admin/kirana/gs1?status=REFUSED|NOT_FOUND|WAITING|FOUND&cursor=` (super admins): lookups newest change
  first with their note, shop and product, the counts at each status, and whether GS1 is switched on.
- Not found: looked up again a month later. GS1 or the AI unreachable or busy: 30 minutes later, for a day, then a
  month later; the shop is never kept waiting on it (after 3 failures or a day it's a photo to take). A wrong key
  (401/403) or URL stops the run and gives the lookups back untouched (logged), so fixing the variable is enough. A picture the AI can't make out is skipped. GS1's picture
  checks have their own daily allowance, `GS1_CHECKS_PER_DAY` (1000), apart from shops' photos
  (`KIRANA_PHOTO_CHECKS_PER_DAY`).
- GTIN-14s with leading zeros are read as the EAN-13 (or EAN-8) a pack prints.
- `DataKart` was written before access to DataKart's API documentation (it calls `GET <url>/products/<gtin>` and
  `GET <url>/products?q=<name>` with the key as a bearer token, and reads GS1's core attribute names); when access
  comes, only that class is adjusted to the real API.

**Deploying V79–V80:** V79 widens two `files` rules and the catalogue barcodes' sources (`NOT VALID`) and creates the
empty `kirana_gs1_lookups` and `kirana_gs1_ai_calls`; V80 validates. Safe while the old version runs.

## Recount pages, products added after finishing, failure codes (V81–V82)

- **Recount** (`POST /kirana/reads {kind: STOCK_LIST, recount: true}`): a page of the list sent again to update counts.
  A line clearly naming one of the shop's products, with a count written, takes that count without asking (as the
  shop's Count would); the line is ADDED with `autoCounted`, `countBefore`, `productName` and `stockNow`, the page says
  `linesAutoCounted`; `GET /kirana/setup/lines?status=ADDED&readId=` lists what one page changed. Never guessed, so
  asked as usual: a product named twice on the page, kg against pieces, a product the shop never counted itself, one
  that changed after the photo was sent, one counted from a list in the last 12 hours, a count it can't have.
  `UNDO` on such a line puts the count back as it was, keeping sales since (a newer count stands), and brings the
  line back to check; its answer says `countPutBack` (true, or false when the count was left as it is). `ADD` or
  `SKIP` on it is 409 `AUTO_COUNTED`. A page's `pageNo` is its place among all pages kept (a recount page no longer shown
  included), so it only changes when an earlier page is thrown away; a
  recount page is shown in setup for a week (and however old while read, failed, or with lines to check). Lines'
  `countBefore`, `productName` and `stockNow` are null until the line is added. Throwing the page away puts its counts back first. Recount
  pages aren't among the 60 kept pages (the 100 a day still count them). 400 naming `recount` for another kind.
- **Before the first approval** every product needs its count and picture, those added after
  `POST /kirana/setup/finish` too: setup says `beforeApproval` (`nextStep` COUNT, PHOTOS or WAIT; the visit stays
  booked), the field team's shop page lists them (`kirana.productGaps`, with how many photos are still `checking`)
  and approving answers 409 `PRODUCTS_INCOMPLETE` until none is left (also for a shop with no products at all). A shop ever approved is never held back.
- **`failureCode`** beside every `failure` of a read (reads, list pages, paper bills, scanned labels), from
  `ReadFailure`, for the app to word in the shop's language; `OTHER` for a reason kept from an older version.
- Scenarios: `docs/scenarios-kirana-recount.md`.

**Deploying V81–V82:** V81 adds `kirana_reads.recount` (NOT NULL DEFAULT false: no rewrite) and V82 the nullable
`kirana_list_lines.auto_before`, each under a 3 s lock timeout and in its own migration (one table locked at a time).
Safe while the old version runs. Next migration: V83.

## Explaining the day (V100–V101)

Helps salons and customers know what to expect, with no new screens to learn:

- **Day summaries** (`SalonDaySummaryJob`, every minute under a lease): at 8 am today's bookings ("Today: 3 bookings,
  first at 10:30 AM with Raju") and at 8 pm tomorrow's, to the owner and helpers (the salon's) and each barber with a
  sign-in (his own). In the app only. Sent once a day per salon (`salon_summary_sent`; once nobody is left, the day
  is marked done in `salon_summary_done` and the rounds stop searching), in batches
  (`app.jobs.summary-batch`, 200), never late (morning 8–11, evening 8–10). Each person can switch either off:
  `GET/PUT /api/v1/salon/summaries` (`salon_summary_settings`).
- **A walk-in kept for later today**: `POST /salon/walk-ins` takes `startAt` (the barber's next free time, from the
  options); the walk-in is CONFIRMED at that time and the salon tells the customer the time (nothing is sent to them).
  `GET /salon/walk-ins/prices?at=` prices a kept walk-in at its time. A kept time that has just passed: 409
  `WALK_IN_TIME_PASSED`.
- **Get found on Google Maps too** (`SalonGoogleListingJob`, every 30 minutes, 20 salons a round): asks Google Places
  (Text Search, New) once per approved salon with `GOOGLE_GEOCODING_KEY` (Places API (New) must be enabled on it). Only
  when Google clearly has no such salon near its pin is the owner told, once, and once more a week later; unsure (a
  name in another script included) or found: nothing. Google failing: retried daily 5 times, then weekly.
  `GET /api/v1/shops/me/google-listing`, `POST …/answer` (`ADDED` or `NOT_NOW`, owner only).
- **Directions**: every map link (salon page, booking, confirmation and 1-hour reminder messages) is Google Maps
  directions to the salon's pin.
- Messages that named the partner app's More tab now say “You”.

## Kirana admin checks tied to what the team saw (V102)

The admin website's kirana screens act on what the person looked at, not on whatever the row holds by then:

- **UPI re-checks.** The list shows the ID now, the one it replaced (`upi_previous_id`: the last one the team checked,
  kept through a second change) and the owner's phone, oldest change first (`upi_changed_at`, not `updated_at`, which a
  switch on or off also moves). "Checked" sends the ID the agent checked; a change meanwhile is a 409 `UPI_CHANGED`
  with the new one (both run under the `kirana_online` row's lock, as the owner's change does).
- **FSSAI decisions** carry the certificate (`fileId`) and status the list showed: a new certificate or another admin's
  decision meanwhile is a 409 `FSSAI_CHANGED`, never overwritten.
- **Field agents** see open orders and UPI re-checks only for the shops assigned to them (`shops.assigned_admin_id`, as
  their Businesses list and a shop's page), and can confirm only those.
- **Failed refunds** list their orders, shops and the customer's phone; a super admin settles one by hand
  (`settled_at`, `settled_by`, `settled_note`): it leaves the list and the customer sees the refund as done. A payout
  sent again twice is a 409 `SENT_AGAIN` (nothing left to free), and the list names each payout's shop and its UPI ID
  now.
- **Badges:** `GET /admin/kirana/waiting` counts what waits per person (one count statement each, on the partial
  indexes). The Team page's waiting visits come per list (`pendingLists`: salon or shop, first visit or re-check), so
  each count links to its list.

## Leads: salons found on the map (V96–V99, R__India_places)

The admin website's **Leads** page (field agents and super admins; 404 for support and anyone else) finds every salon
and beauty business in an area, so the team can contact them and sign them up. `AdminLeadsController` →
`LeadService` (who may do what, saving leads) → `LeadScanner` (the live search) → `MapboxSearch` (Mapbox's API);
`LeadStore` and `PincodeDirectory` read and write the database.

**Cities, districts and areas.** An area is a pincode, shown with its post office names ("500072 · Kukatpally,
Vivekanandanagar Colony"). The data lives in two CSV files, the only source of it:

- `src/main/resources/db/data/india-pincodes.csv`: all 19,300 pincodes in 733 districts (pincode, district, state,
  post offices, location, radius), built by `docs/tools/pincodes.py` from India Post's directory (Government Open Data
  Licence – India). India Post's locations are often far off (Yapral 500087 is placed 54 km away), so the script marks
  a location far from the rest of its district **doubtful** (1,171 of them; see `mark_doubtful_points`): a scan uses
  such a point only when Mapbox doesn't know the pincode, and then keeps only businesses that give this pincode, so a
  real far-off village can still be searched and a wrong point can't bring in another area's shops. Post office names
  keep their initials ("JJ Nagar Colony", "A.I.E. R.C.Puram").
- `src/main/resources/db/data/india-cities.csv` (kept by hand): about 70 cities, each with other names people use
  (Bangalore, Bombay, Gurgaon, Vizag…) and its districts. A city covers all areas of its districts: India Post files
  Hyderabad under Hyderabad, Medchal Malkajgiri, Ranga Reddy and (Patancheru, Ameenpur, Tellapur) Sangareddy, so
  "Hyderabad" lists all four (169 areas).

`R__India_places` (a repeatable **Java** migration in `src/main/java/db/migration`) loads both into `india_pincodes`,
`india_cities` and `india_city_districts` (V99), and Flyway runs it again by itself whenever either CSV changes (its
checksum is the files'): **updating the data is editing a CSV**, no new migration. Pincodes are updated in place;
cities replaced; a broken file fails the migration and changes nothing. (V96 created `india_pincodes` with a first
copy of the data and stays as it is: an applied migration is never changed.)

`PincodeDirectory` reads the tables once into memory. **`GET /admin/leads/districts?q=`** (free) finds, best first: a
city or district by its name or another name ("bangal" → Bengaluru, "Bangalore"); the districts of a state; pincodes
starting with what was typed (a whole pincode: just that one) or post offices with a word starting with it ("alwal" is
not Palwal), each offered as its place with that area to tick (`pincode`): areas in a city first, then elsewhere, in
pincode order. The admin website sends `cities=true`; without it (the website from before cities, during a deploy)
only districts come back. A pincode in a city's district is offered as the city ("500087 · JJ Nagar Colony"
→ Hyderabad), else as its district ("852201" → Saharsa); every pincode in India is found. **`GET
/admin/leads/places?q=`** looks up a name our list lacks on Mapbox ("Yapral": one map request, counted against the
month's cap; `app.leads.lookups-per-hour`, 30 per person, not counted when the map couldn't answer; nothing kept) and offers each answer's pincode the same way.
**`GET /admin/leads/areas?kind=CITY|DISTRICT&district=&state=`** lists a place's areas (a city's district by district,
its own first, each saying its district) with the leads contacted, interested and signed up there, the Clozest salons
there, and whether the caller covers it; `/funnel` takes the same place.

**What Mapbox is.** Mapbox is a maps company (like Google Maps for developers). Its *Search Box API* answers "which
businesses of this category are in this box on the map": name, address, point, pincode, often the phone and the
opening hours. We call it from the backend with `MAPBOX_TOKEN`; the token never reaches a browser. Mapbox's terms let
us use its results only while showing them, never store them, so a scan is made live each time and nothing of it is
saved (see "What is stored").

**A scan** (`POST /admin/leads/scan/{pincode}`) searches one area:

1. Where the pincode is: Mapbox's own postcode box (India Post's office points are sometimes far off); a box over
   0.27° (a whole rural district) becomes 8 km around its centre, a missing or flat one 2 km (or India Post's spread,
   if wider) around Mapbox's point; else India Post's point and spread. 404 `AREA_NOT_ON_MAP` when neither knows it,
   503 `MAPBOX_UNAVAILABLE` (Retry-After 60) when Mapbox didn't answer and India Post has no point.
2. Seven Mapbox categories (`salon`, `hairdresser`, `spa`, `nail_salon`, `massage_shop`, `beauty_store`,
   `tattoo_parlour`); a box that comes back full (25) is searched again as four quarters, up to 3 times, so busy
   areas are covered.
3. 25 searches by words, one for each service the salon section offers (beauty parlour, threading, waxing, bridal
   makeup, mehendi artist, saree draping, keratin…), so a business not filed as a salon is found too.
4. Businesses Mapbox puts in another pincode are left out (that area's scan has them); only beauty businesses are
   kept (`PoiKinds.relevant`: a beauty category, or a beauty word in the name). Each gets a kind (ladies parlour,
   unisex salon, men's salon and barber, bridal and makeup, mehendi, spa and massage, nail and lash, skin and hair
   clinic, tattoo, cosmetics shop), whether it's a known chain, and a priority score (`PoiKinds.score`: our own
   estimate, Mapbox has no ratings).
5. Each is matched to a Clozest salon (`ClozestMatch`): the same phone as the salon's owner, or a similar name within
   120 m; each salon at most once. Salons in the area no business matched are listed too (`clozestOnly`), so "On
   Clozest" shows every salon. A field agent sees a salon's name and status; only super admins get its id (agents see
   only their assigned salons' pages). An owner's phone is used for matching and never sent.
6. The team's saved leads are joined in; contacted leads Mapbox no longer lists are shown from their saved details.

A scan makes about 40 to 150 Mapbox requests. Limits, so many people scanning can't overload the server or run up
the bill:

- every request is counted in `mapbox_usage` *before* it is sent, in one statement that never passes the month's cap
  (`MAPBOX_MONTHLY_CAP`, default 50,000), even with several servers; a scan cut short says `capReached`, one that
  can't start answers 429 `MAPBOX_CAP_REACHED`;
- at most 60 scans per person per hour (429 `TOO_MANY_REQUESTS`, Redis; if Redis is down the cap still holds); a
  scan refused before searching (busy, cap, not set up, not on the map) doesn't count;
- at most 4 scans at a time per server (503 `SCAN_BUSY`, Retry-After 5) and 8 Mapbox requests at a time; a request
  is counted only once it has its turn, so waiting requests never use the month's cap up;
- a scan stops 60 s after it started (the postcode lookup included) and answers what it has, marked `partial`; also
  when Mapbox failed a request or a box was still full after 3 splits.

Without `MAPBOX_TOKEN` a scan answers 503 `MAPBOX_OFF`; a token Mapbox refuses answers 503 `MAPBOX_REFUSED`.

**What is stored** (`leads`, `lead_events`, V97): only the team's own work, keyed by Mapbox's id for the place:
the pincode, status (`NEW`, `NO_ANSWER`, `CALLED`, `VISITED`, `INTERESTED`, `NOT_INTERESTED`), note, who it's given to, a
call-back date, the owner's WhatsApp consent (when and who recorded it), and the Clozest salon it became. The
business's name, phone and point (to 6 decimals) are kept only once someone tried to reach it (status past `NEW`,
`contacted_at` set the first time): from then on it is the team's own contact record, and it can't go back to `NEW`
(400 status). `NO_ANSWER` is kept but not counted as contacted. Every change is in `lead_events` (the lead's
history: status, note, assignment, call-back, WhatsApp, phone, signed up).

**Saving a lead** (`PUT /admin/leads/{mapboxId}`): the page sends the team's fields, the business's details from
the scan, and the version it showed (null for a new lead); 409 `LEAD_CHANGED` (with the lead now) when someone saved
it meanwhile. Anyone on the field team may change any lead's status, note, follow-up and consent; a field agent may
take an unassigned lead (or one given to someone who has left the field team) or let go of their own, and only a
super admin gives a lead to someone else (403 `ASSIGNED_TO_SOMEONE_ELSE`). WhatsApp consent needs a mobile number
and someone who spoke to the owner (called, visited, interested or not interested); a new (or no) phone number
ends it (logged), and it is ticked again once the owner is asked. A call-back date can't be in the past when it's set (an overdue one already saved can stay). A
signed-up lead's status no longer changes (409 `LEAD_SIGNED_UP`); its note still can.

**Signed up.** A contacted lead is tied to the salon it became (`shop_id`, once: one lead per salon, unique) when a
scan matches it and by `LeadMatchJob` every 15 minutes (one server at a time, 500 leads per batch), only when the
salon registered after the team first reached the business and isn't closed: a salon already on Clozest is shown as
such but credits nobody. Saving a lead never ties it (a typed phone can't claim a salon). The person assigned, else
the last to work on it, gets the credit (`credited_to`).

**Keeping a searched area up to date** (no map requests). While the Leads page is on screen it asks every 30 seconds
which of its areas changed: **`POST /admin/leads/changes`** with `{areas: [{pincode, since}]}` (at most 300: the
searched areas and the pincodes of the businesses shown in them; `since` is the `asOf` of the area's scan, refresh or
last check). It answers the areas where a lead was saved or tied to a salon, or a Clozest salon registered or changed,
after their `since` (`leads.updated_at`, `shops.updated_at`; one query, indexed per pincode), and `asOf` for the next
check (30 s before now, so a change stamped a little before it was committed, by the matching job or a save waiting
for a lock, is still found; such a change may be listed once more). A pincode no longer in the list is skipped (one old
area never stops the others); a time in the future counts as now. For each changed area the page sends the businesses
it shows there to **`POST /admin/leads/refresh/{pincode}`** (`{shops: [{mapboxId, name, latitude, longitude, phone,
matchKey}]}`, at most 3,000; this path may send up to 1 MB, other JSON 64 KB) and gets each one's lead and Clozest
salon now, matched as a scan matches them, plus contacted leads it doesn't show yet (`saved`) and the salons no
business matched (`clozestOnly`). A phone counts for matching only as the lead's saved phone or with the `matchKey` the
scan gave with it (an HMAC of the business's id and phone, `LeadMatchKeys`, keyed from `JWT_SECRET`), so made-up
numbers can't reveal whose phone a salon's owner has (a phone typed on a saved lead counts, as it does for scans and
the matching job: each such save is in the lead's history, with who made it). The details come from the page, so a refresh saves nothing:
only a scan or `LeadMatchJob` ties a lead to a salon (the job stamps each tie when it is made, so the next check
finds it). Limits per person: 6 checks and 60 refreshes a minute (`app.leads.checks-per-minute`,
`app.leads.refreshes-per-minute`; 429 `TOO_MANY_REQUESTS`, which the page skips quietly). Both read only our own
database and run outside a transaction, so if Redis is down or slow they go ahead without holding a connection. Not
noticed until the area is searched again: a salon or lead moving to another pincode, a salon becoming a kirana, a new
owner or an owner's new phone number. Matching ties go the same way whatever order the businesses come in. Scans now
also answer `asOf`, and each business's `matchKey`.

**Follow-ups and the funnel.** `GET /admin/leads/due`: leads with a call-back date today or earlier, not signed up,
the caller's own (a super admin can ask for everyone's). `GET /admin/leads/mine`: the leads given to the caller
that were tried and haven't signed up, most recent first (300 at most), from their saved details, so no map search
is needed (a super admin can ask for everyone's). `GET /admin/leads/funnel` (super admins): per area and per
person, leads saved → contacted → interested → signed up. `GET /admin/leads/usage`: this month's Mapbox requests and
the cap.

Settings (`application.properties`): `MAPBOX_TOKEN` (console.mapbox.com › Tokens; the default public scopes),
`MAPBOX_MONTHLY_CAP`, `app.leads.scans-per-hour`, `app.leads.lookups-per-hour`, `app.leads.scans-at-once`,
`app.leads.requests-at-once`, `app.leads.checks-per-minute`, `app.leads.refreshes-per-minute`.
V98 adds an index of salons by pincode (built without locking writes).

## WhatsApp to walk-ins since 21 Dec 2026: the thank-you only (V267-V271)

The contract is `docs/round-2026-12/api.md`, part 3. WhatsApp to walk-ins is one thank-you per person and salon, ever, on
every plan, when the services end (Finish sends it at once), 10:00-21:00 India time, never to a number with a Clozest
account, under the tick's words of 21 Dec 2026. There is no monthly count (the 150/300 caps went). Come-back reminders and
birthday wishes go only in the app: one person's from several salons 2 hours apart, the salon visited last first, from each
salon's opening (never before 08:00), none on a closed day for a wish (a come-back moves to the next open day). The queue
(`whatsapp_messages`) orders both; in-app ones end `IN_APP`. A salon may add its own line to both (`salon_message_lines`), read
when each goes. "How was your visit?" goes when the visit ends, also to a walk-in whose number has an account (that account
alone may see and rate it). Walk-ins' birthdays are no longer kept (V270 erased them). The sections below describe the
earlier design where they differ.

## WhatsApp through MSG91 (V272-V274; `WHATSAPP_PROVIDER=msg91`)

The contract is `docs/round-2026-12/api.md`, part 3 ("Sender", "Delivery webhook", "250 people", "One stop"). Only the
thank-you goes on WhatsApp, through MSG91; everything else about walk-ins is as above.

- **Sending:** `Msg91WhatsApp` (helpdesk module) is the `WhatsAppProvider` when `WHATSAPP_PROVIDER=msg91` (`CloudApiWhatsApp`
  otherwise, the default). One JSON request per number to `WHATSAPP_MSG91_URL` (default MSG91's
  `https://api.msg91.com/api/v5/whatsapp/whatsapp-outbound-message/bulk/`), header `authkey`, our queue row's id as `CRQID`,
  the values as `body_1` (salon) and `body_2` (the salon's link code, see "The link in the thank-you"). `ClozestTemplates` says every other kind and every plain text is
  not set up, so nothing else is ever asked of MSG91. 2xx with `hasError`: FAILED; no answer, 502, 504, or 2xx without a
  `request_id`: UNKNOWN, never sent again.
- **The link in the thank-you:** the approved text has `https://clozest.in/?from={{2}}`; the value is `shops.link_code` (`87v5vig`),
  which our website takes to `/s/87v5vig`, the salon's own page. It is read from the salon's row when the message goes
  (`WalkInWhatsAppStore.salon`), never kept in the queue: a message queued before gets it too. A code without a letter (new ones
  always have one) would be read as a number: that salon's number (`shop_code`) goes, which opens the home page, as in
  every message sent before. `GET /salons/by-code/{code}` takes a link code
  as well as a number, with the same answers, for the app that opens such a link itself. **Deploy:** the website that knows link codes first, then the backend; **rolling back:** the backend
  first, and the website only if it must (messages already sent with a link code would open the home page). No migration.
- **The day's people:** `WHATSAPP_DAILY_PEOPLE` (250) different people in any 24 hours, all salons together
  (`whatsapp_day_people`, one row per phone). Counted in `WalkInWhatsApp.countPerson` under the advisory lock 7307
  (`WalkInWhatsAppStore.DAY_LOCK`), taken after the person's lock (7306), in the transaction that marks the message as asked;
  it commits before MSG91 is called. No room: every waiting thank-you moves, in one statement, to when room opens. A clear
  refusal gives the count back (to the time it replaced); UNKNOWN keeps it. Rows go 25 hours after their last message.
- **Turns:** each round of the job takes one message per salon, the oldest due first, then starts the next round.
- **Webhook:** `POST /api/v1/webhooks/msg91/whatsapp` (`Msg91WebhookController`, open, its secret checked before the body
  is read; 64 KB at most by `RequestSizeLimitFilter`). `Msg91Webhook` keeps each event once in `whatsapp_events` (key: MSG91's
  message id + status + out/in) and answers 200 at once; `Msg91Events` (every 5 s on every server, `SKIP LOCKED`) records
  delivery reports on our message forward only (`WhatsAppDeliveries`, implemented by `WalkInWhatsApp`) and acts on STOP and
  START by the event's own time (`whatsapp_words`). Matched on our id (`crqid`) and the number (`customerNumber`); Meta's
  user id (BSUID) is learned from a report of ours naming both (`whatsapp_user_ids`), so a STOP naming only it finds its
  phone. Handled events lose phone and user id at once and go after 8 days; words after 8 days; user ids 90 days after last seen.
- **Alerts** (super admins, `SecurityAlerts`): `WHATSAPP_WEBHOOK` at the 10th wrong secret in an hour; `WHATSAPP_REPORTS`
  when thank-yous went 6 to 7 hours ago with no report (the hourly check, `WalkInWhatsApp.checkReports`).
- **Pause:** `POST /api/v1/admin/whatsapp/pause {reason}` and `/resume` (super admins; `WhatsAppPauses`, logged in
  `whatsapp_pauses`). While paused the job claims no WhatsApp message; one claimed just before waits again with its date.
- **The support number's own webhook** (`/api/v1/helpdesk/whatsapp/webhook`, Meta's format) makes no tickets since part 1 of
  this round (a message only joins an open ticket, STOP/START as before), and with `msg91` it stays off (`WHATSAPP_ENABLED`
  must be false, or the server refuses to start), so it answers 404 to anything, MSG91's events included.
- **Settings:** `WHATSAPP_PROVIDER`, `WHATSAPP_INTEGRATED_NUMBER`, `WHATSAPP_AUTH_VALUE` (references `MSG91_AUTH_KEY` in
  Railway), `WHATSAPP_MSG91_URL`, `WHATSAPP_WEBHOOK_SECRET` (32+), `WHATSAPP_WEBHOOK_SECRET_PREVIOUS`,
  `WHATSAPP_DAILY_PEOPLE`, `WHATSAPP_WALK_IN_TEMPLATES=THANK_YOU=clozest_thank_you`.
- **Retention:** day counts, words and user ids also go on support's "delete number" (when no other salon holds the number),
  a salon's closing (its numbers no other salon holds), account deletion (the account's number) and the hourly walk-in
  retention job (what no salon holds; words once a day old), through `WhatsAppNumbers` (helpdesk) and `WalkInWhatsAppStore`.
- **Review fixes (21 Dec):** a lasting thank-you mark (`whatsapp_thanked`), the approved salon name and BAD_VALUE, the
  safety brake (`WHATSAPP_YESES_A_DAY`, `whatsapp_salon_holds`, `/admin/whatsapp/holds`), no thank-you for unpaid-hidden salons
  or not-started visits, `READY` for waiting rows (older servers never claim them), day slots of deleted numbers, walk-in
  come-backs with the rating's guards and the account's switch, in-app wishes from walk-in salons, super-admin-only brands.
- **Open:** a STOP or START that names only a user id we never learned (no report of ours named both) is logged and not acted
  on; MSG91's sample doesn't name the BSUID field yet, and the `CRQID` key's case follows MSG91's help page. Both to be
  confirmed on the first live delivery report.

## Grow and Pro features: WhatsApp to walk-ins, birthdays, own-gap reminders (stream A, V123)

Stream A of the Grow/Pro round (contract: `docs/grow-pro/api.md` §1, §2, §7; split: `docs/grow-pro/split.md`). On
wherever the salon's plan in effect (`SalonFeatures`: its subscription's plan, the trial is Pro) is Grow or Pro; no
switch. Scenario rows: `docs/scenarios.md` section 21.

- **The tick** (`POST /salon/walk-ins`): `whatsappOk` true (a yes now, needs `phone`), false (the tick taken off: a
  no) or left out (the number keeps its latest row at this salon). `waWords` is the version of the tick's words
  (`2026-12-17`; left out `V1`, the first words, reminders only), stored with the yes and the saved app language of
  whoever ticked (`walk_in_contacts.wa_words`, `wa_language`). `birthdayMonth`/`birthdayDay` only with a yes under the
  current words. `POST /salon/walk-ins/number` tells the screen the number's state (`YES`, `YES_OLD_WORDS`,
  `STOPPED`, `NO`, with `since`, `birthday`, `available`, `capUsedUp`).
- **What is sent** (`WalkInWhatsApp`, every 30 s on one server): T1 an hour before a kept time (only kept more than
  75 minutes ahead; cancelled with the walk-in), T2 come back at 10:00 India time, T3 birthday wishes
  (`BirthdayJob`, from 10:00 on the day; 29 Feb on the 28th in other years; once per salon, person and year), T4 the
  answer to START. Each message is queued (`whatsapp_messages`) and checked again just before it goes: not STOPPED,
  the plan has WhatsApp, the salon's yes still there and its words cover it (`V1`: no wishes), the kept time
  unchanged, the month's cap (Grow and the trial 150, a paid Pro month 300; counted under the month row's lock, a failed send given
  back). The kept-time reminder names the barber the walk-in is with when it goes (given to another
  barber since: his name). Whether a message would go now is one rule (`WalkInWhatsApp.wouldGo`): the kept-time
  reminder lines use it (the cap, the salon live, its plan, STOP,
  the yes and a completed walk-in, 1 a day and 4 a month from the salon); the cap itself is the subscription's own
  (`PlanRules.whatsAppCap`, which the plans view shows). No SMS instead, ever. Until 360dialog's templates are named (`WHATSAPP_WALK_IN_TEMPLATES`) nothing is sent:
  each message ends `SKIPPED`/`NOT_SET_UP` and every screen works. `whatsAppReminderAt` on a kept walk-in is shown
  only while its reminder would go (not STOPPED, the yes still there, the month not used up); when that changes the
  walk-in's row is written again so the day screens refresh. Each plan's cap is in the Subscription view
  (`plans.whatsAppCaps`).
- **STOP and START** come in on the helpdesk's WhatsApp number (`TicketService.receiveWhatsApp`, never a ticket):
  STOP (any case, also in the apps' languages: `STOP_WORDS`) stops every salon's messages to that number, cancels
  the waiting ones and deletes its walk-in birthdays; START brings back each salon's earlier yes and gets T4 once.
- **Birthdays:** walk-ins' at a salon (`walk_in_birthdays`; set at the counter or on the customer's page,
  `PUT/DELETE /salon/customers/{id}/birthday`, 409 `BIRTHDAY_NEEDS_YES`); app customers' own (`/me/birthday`,
  `user_birthdays`, deleted with the account), wished in the app (`BOOKING_BIRTHDAY`) by each Grow/Pro salon with a
  completed visit of theirs in the last 12 months.
- **Own gap** (T2 and the app's `BOOKING_COME_BACK`): on Grow/Pro, a customer with 3 or more visit days at the salon
  is reminded after their own usual gap (median of the last up to 5 gaps, 7 to 180 days) instead of the services'
  days (`own_gap_at` next to `remind_at`, `VisitFollowUpStore.ownGapAt`); on Start the services' days. A service with
  0 days sends none.
- **Keeping (M5, M10, M11):** `WalkInRetentionJob` (hourly) deletes a number's walk-in rows, yes and birthday at a
  salon 12 months after its last visit there, come-back rows older than 12 months, queue rows older than 90 days and
  wishes from before last year; the walk-in's name goes from those visits in the same statement, and wish records of
  numbers gone. A closed salon's numbers, names and birthdays go to its locked copy and are deleted, and its come-back
  rows, messages (any status), wish records and loyalty rows go (`SalonShopChanges.retiring`). Support deletes one
  number at one salon (`POST /admin/salon/walk-in-numbers/delete`, 30 an hour): the same. In all three, the number's
  first-notice record (`whatsapp_noticed`) goes once no salon holds the number (found from the numbers deleted, not
  from the messages, which go after 90 days), and a send that finishes after the delete writes none (it finds its row
  ended; the delete holds the number's messages first). A suspended, sent-back or closed salon sends nothing
  (`SALON_NOT_LIVE`) and queues nothing. Every hour the retention job also deletes, in batches, any first-notice record
  whose number no salon holds, and clears the typed name of walk-ins that kept no number 12 months after the visit
  (a cancelled or no-show walk-in's name goes with its number at once): every walk-in's name now goes 12 months after
  that visit (or, with a number, 12 months after the number's last visit there), matching the 12-month keeping of a
  walk-in's details (Pooja's G3; the policy's own text is in the apps' policy pages). The STOP list is always kept (the number's own choice). The 12-month delete
  reads only the rows that crossed the line since its last round (`job_marks`, V170).
- **Who gets messages:** only a number with a completed walk-in at that salon (a first-time kept walk-in gets no
  reminder); a wish's name is letters and spaces only, at most 30 letters as read (never a split conjunct). A STOP
  shows as STOPPED only where the number has a completed walk-in at the salon. Number lookups at the counter: 120
  distinct numbers an hour per person (the same number again is free), the WhatsApp state, the loyalty number and
  the walk-in form's prices for a number together (`NumberReads`: keyed hashes in Redis for an hour, never the number); 503 `SERVICE_BUSY` while Redis doesn't answer. An online customer's birthday on their page: owner only. A walk-in rarely knows which salon has their number, and support people can't open salon pages, so
  support first finds the salons holding it: `POST /admin/salon/walk-in-numbers/lookup {phone}` (support people and
  super admins only, 403 `SUPPORT_ONLY` for field agents and anyone else; +91 / 0 / spaces taken off, 400
  `INVALID_PHONE`) answers `[{shopId, shopCode, salonName, walkIns, birthday, loyalty}]`, by name, at most 50, `[]` when
  none (a salon holding only a birthday or loyalty for it shows `walkIns: 0`; `loyalty`: Pro loyalty visits or rewards). At most 30 lookups an hour per person (429
  `TOO_MANY_REQUESTS`; while that count can't be checked, 503 `SERVICE_BUSY`, never let through). The number goes in
  the body, never the URL, and is never logged. Each lookup and each delete is written to the team's change log
  (`admin_events` `WALK_IN_NUMBER_LOOKUP` / `WALK_IN_NUMBER_DELETED`: who, when, how many salons found or rows
  deleted; never the number or which salons). Index `ix_walk_in_contacts_phone` (V151).
- **M13, account deletion by support:** for Google Play's "delete without the app", support deletes an account from
  its ticket on a verified request: `POST /admin/tickets/{id}/account-deletion/check` names the account (and the shop
  it owns, with its AutoPay and Google Play renewal), `POST /admin/tickets/{id}/account-deletion {userId}` closes that
  shop by the owner's own close and deletes the account by the app's own deletion (`OwnedShops`,
  `AccountDeletions`: one path each). Support people and super admins, 30 an hour each, logged in `admin_events`
  (V154, validated in V155) without a phone or email, and every deletion emailed to the super admins (ids only). A
  ticket made by hand from an email is verified only by an SMS code to the account's own phone that the person reads
  out (`/send-code`, `/verify-code`; `support_deletion_codes`, V190), never by support's tick. The answer says
  `autoPayStopPending` until Razorpay confirms the cancel. See `docs/grow-pro/api.md` §7b.
- **STOP and START replies:** one a number an India day, held by a unique key (`answer_day`, V191, index V192) even
  when two servers queue one at once. A 502 or 504 from 360dialog's gateway counts as no answer (`UNKNOWN`, never sent
  again).
- **Under load:** the send loop runs on one server (job lease), claims rows (`claimed_at`, taken again after 10
  minutes) and asks the provider outside any transaction; the cap is one conditional UPDATE on the month row. A server
  that dies between the provider's answer and the row's update can send that message twice (the row is taken again):
  rare, accepted, not tested.

## Barbers' week and leave requests (Grow and Pro, V130)

Stream B of the Grow/Pro round (`docs/grow-pro/api.md` §3, `docs/grow-pro/split.md`). On wherever the salon's plan in
effect (`SalonFeatures`) is Grow or Pro, the trial included; no switch.

- `GET /api/v1/salon/week?monday=` (`BarbersWeek`): owner and helpers. Seven days from a Monday (India time), this week
  back 12 weeks and forward to the week of today + 90 days: each active barber's hours and `off` from his weekly hours
  (both `null` in a past week: they keep no history), `leave` and `breaks` from the dated blocks, the weekly closed day (this and
  later weeks) and holidays; the waiting leave requests; and the busy line: the Dashboard's busiest 2-hour window
  (counted exactly as `SalonDashboard`'s busy hours, shown once those are ready), with how many listed barbers work all
  of it in the week shown, only when fewer than all of them. The busy window is kept 5 minutes per salon and week.
- Leave requests (`LeaveRequests`, `leave_requests`): the barber (own sign-in) asks for whole days (no reason), one at
  a time (partial unique index), and may take it back while waiting. The owner approves, which makes exactly today's
  leave through `SalonDayService.addLeaveForRequest` (409 `BLOCK_CONFLICTS` when bookings are in the way, nothing
  saved), or says no. Every status change names the status it expects, so two at once can't both win.
- `LeaveRequestJob` (every 5 minutes, one server at a time, `app.jobs.leave-requests-batch` 200): requests still
  waiting after their last day lapse (the barber is told it wasn't answered in time); those of salons now on Start
  close (told "Ask the owner").
- Messages (push and inbox, no SMS), texts in `notices/*.properties` in all six languages: `SALON_LEAVE_REQUESTED` to
  the owner (opens `/salon/week`); `SALON_LEAVE_APPROVED`, `SALON_LEAVE_DECLINED`, `SALON_LEAVE_LAPSED` ("Leave
  request not answered" / "{when}. Ask the owner.") and `SALON_LEAVE_CLOSED` ("Leave request closed" / "{when}. Ask the
  owner.") to the barber (open `/salon/leave`); the owner's "{name} asked for leave" / "{when}. Open Barbers' week to
  answer."; a declined one "Your leave request wasn't approved".
- `GET /salon/leave-requests/mine` answers the JSON `null` before the barber's first request.
- Scenarios: `docs/scenarios.md`, "Grow/Pro stream B".

## The one-time notice about the three plans (V230; Pooja's F5)

`PlanLaunchNoticeJob` tells each live salon (approved, its free trial in effect: `trial_ends_at` after now, whatever
was paid, as the notice promises Pro) that existed before this release,
once: "New plans" / "Clozest now has three plans: Clozest Start ₹499, Clozest Grow ₹999 and Clozest Pro ₹1,999 a
month. …changed on {day}: read them." in the owner's language (notices/*.properties, `SUBSCRIPTION_NEW_PLANS`), in the
app and as a push, opening `/terms`.

- **Before the release** means created before the moment V230 ran (`release_marks` 'plans-launch'). Salons made later
  never get it.
- **Once only:** a row per salon in `plan_launch_notices` (primary key), written in the notice's transaction; a second
  server or a restart inserts nothing and sends nothing.
- **When:** every 10 minutes from start, 200 salons a transaction, one server at a time, 9 AM to 9 PM India time; and
  only once the trials have moved (Pooja's round 6): `subscription_enforcement` has its row from this release (the
  first server start with payments set up wrote it, `SubscriptionService.beginEnforcement`, at or after the
  `release_marks` moment). A server without payments set up never sends it.
- **The date:** `RELEASE_DATE` (`app.plans.release-date`, default 2026-12-17), written "17 Dec 2026" as the other
  subscription notices.
- **Go-live check: one day everywhere.** `RELEASE_DATE`, `POLICY_CUSTOMER_VERSION`, `POLICY_PARTNER_VERSION` and both
  apps' `policiesUpdated` (`src/lib/business.ts`) must all be the actual go-live day, India date, the day payments are
  set up (the trials move then): otherwise the notice, the policy pages and the consent prompts disagree. Set the
  three variables in Railway before deploying if the day isn't 2026-12-17. That was the three plans' go-live: a later
  policy date (2026-12-25) moves the two policy versions and both apps' `policiesUpdated`, never `RELEASE_DATE`.

## Run it on your laptop

1. **Install:** JDK 21 (IntelliJ can download it). IntelliJ's bundled Maven is enough.
2. **Settings:** every `${...}` name in `src/main/resources/application.properties` needs a value.
   Put them in IntelliJ: Run → Edit Configurations → `ApniDukanApplication` → Environment variables
   (or in a `.env` file in this folder; it's ignored by Git).
   - `DB_URL`, `DB_URL_DIRECT`, `DB_USER`, `DB_PASSWORD` from Neon (use the `dev` branch).
     The pooled URL has `-pooler` in the host; the direct one doesn't.
   - `R2_ENDPOINT`, `R2_BUCKET`, `R2_ACCESS_KEY`, `R2_SECRET_KEY` from Cloudflare R2.
   - `REDIS_URL` from Redis Cloud, like `rediss://default:<password>@<host>:<port>`
     (`rediss` with two s = TLS; use `redis://` only if your database has TLS off).
   - `JWT_SECRET`: a long random value, at least 32 characters
     (for example the output of `openssl rand -base64 48`). Changing it signs everyone out.
   - `MSG91_AUTH_KEY` and `MSG91_OTP_TEMPLATE_ID`: Clozest's MSG91 account and its own OTP template (DLT
     1277179742477822807). OTPs are sent as real SMS through MSG91 with that template.
     Later: `SMS_ACCOUNT_MOVED_ENABLED=true` with `MSG91_ACCOUNT_MOVED_TEMPLATE_ID`, the template for
     "your account was moved to a new number ending ##ENDING##" (sent to the old phone after account recovery).
     Off by default until that DLT template is approved: with `APP_PRODUCTION=true` and it off, the server starts with
     a WARN ("account-moved SMS off: email and in-app notice only") and an account move is told by email (to a
     verified email) and in the app (always: `ACCOUNT_MOVED`, below; release doc §8). Once it is on, `MSG91_ACCOUNT_MOVED_TEMPLATE_ID` is required (the server
     refuses to start while it is unset or blank).
     **Every account move is also told in the app** (`AccountMovedNotices`, the coordinator's decision): recovery to a
     new number, a phone change and a support team change of the phone each write the message `ACCOUNT_MOVED`
     ("Your Clozest account was moved to a new phone number ending {last4}. If this wasn't you, contact us at once:
     +91 63016 47629.", in all six languages, Lakshmi) as one row for exactly the devices the account had before the
     move, those pushed off or signed out in the last 30 days included (Nikhil's F1/F2; see "New devices, and those
     pushed off"), sent by the send job with its retries, so it never goes only to the new phone. The row is the
     account's bell message too, but after the move the account is the new number's; both apps' lists
     show it (since V335), and an owner whose salon shows this number gets `SALON_NUMBER_CHANGED` besides ("The number customers can call").
     `MSG91_SUPPORT_CODE_TEMPLATE_ID`: the template of the code that confirms a request to Clozest support ("{#var#}
     is your code to confirm your request to Clozest support. Give it only to Clozest support on +91 63016 47629.
     -Clozest", variable `##OTP##`). Unset: support's "send code" is refused (503 `SUPPORT_CODE_SMS_OFF`), never sent
     on the sign-in template.
     `SMS_PROVIDER=log` prints SMS in the console instead (only if you choose it, e.g. out of MSG91 credit).
   - Code SMS the app reads by itself (Android SMS Retriever), optional: `MSG91_OTP_HASH_TEMPLATE_ID` (the MSG91 Flow
     template of DLT 1277179742477822807, variables `##OTP##` and `##HASH##`), `SMS_APP_HASH_CUSTOMER` and
     `SMS_APP_HASH_PARTNER` (each app's 11-character hash, made from its **Play app-signing** certificate, not the
     upload key). The sign-in code uses it when the template and the asking app's hash are set; otherwise it goes
     on `MSG91_OTP_TEMPLATE_ID` as before. **A hash can contain `+` or `/`:** in the DLT template, the hash's
     variable must then be `{#var#}` (any characters), not `{#numeric#}` or `{#alphanumeric#}`, or DLT blocks the SMS.
   - Email: `RESEND_API_KEY` and `EMAIL_FROM` to send through Resend (see "Email" below). Without a Resend key,
     `MAIL_USERNAME` (your Gmail address) and `MAIL_PASSWORD` (its 16-letter app password), the same as in
     Vidyavriti: email codes then go through Gmail SMTP. `MAIL_ENABLED=false` prints them in the console instead.
   - Optional: `GOOGLE_GEOCODING_KEY`, a Google Maps Platform key restricted to the Geocoding API, for "Find my
     salon on the map" at registration (see "Finding the salon from its address"). Without it that button is hidden
     and owners place the pin with their phone's location, as before.
   - Optional: `ANTHROPIC_API_KEY` (console.anthropic.com), for checking salons' trade licences with AI (see "The
     trade licence, checked automatically"); `LICENCE_AI_MODEL` (default `claude-sonnet-5-5`). Without the key,
     licences wait as "Checking". `LICENCE_AI_BUDGET_USD` (default 100, the Max plan's monthly API credit),
     `LICENCE_AI_BUDGET_DAY` (1–28, default 1: the day of the month the credit arrives, Console > Billing) and
     `LICENCE_AI_INPUT_USD_PER_MTOK` / `LICENCE_AI_OUTPUT_USD_PER_MTOK` (defaults 2 and 10, Sonnet 5.5's prices)
     for the credit alerts (see "Credit alerts for the licence checks").
   - Optional: `CORS_ALLOWED_ORIGINS`
     (default `http://localhost:5173`, the shop app's dev server; separate several with commas). On the real server:
     the customer and partner Play Store apps' own addresses (their `capacitor.config.ts` `hostname`) and the admin
     website: `https://app.clozest.in,https://partner-app.clozest.in,https://admin.clozest.in`, plus the old
     `https://clozest.in,https://partner.clozest.in` for as long as any phone still has an app from before the
     change (see "Cloudflare in front of the API", step 2). The static websites themselves never call the API.
   - Optional: `EDGE_SECRET` (default empty = off) and `EDGE_ENFORCE` (default true): behind Cloudflare's proxy, the
     value Cloudflare adds to every request as `X-Clozest-Edge`; anything without it gets 503. See "Cloudflare in
     front of the API".
   - On the real server only: `APP_PRODUCTION=true`. The app then refuses to start unless everything a real
     server needs is set: a real SMS provider (not `SMS_PROVIDER=log`), real email (Resend with a verified
     `EMAIL_FROM`, or SMTP with a WARN), the account-moved SMS's template id once `SMS_ACCOUNT_MOVED_ENABLED=true`
     (off: a WARN, email and in-app notice only), the VAPID keys for Web Push,
     `CLIENT_IP_HEADER` (the caller's real IP), `TURNSTILE_SECRET_KEY` (the robot check), `DB_URL_DIRECT` (Neon's
     direct URL, not `-pooler`, for migrations), and `CORS_ALLOWED_ORIGINS` with the real addresses of all three apps
     (partner/shop app, customer app, admin website), never localhost or `*`. Optional limits and sizes: see "Configuration for scale".
   Never commit real values.
3. **Run:** open this folder in IntelliJ, wait for Maven to download, then press ▶ next to `main` in
   `ApniDukanApplication.java`. On first start, Flyway creates the tables by running every file in
   `src/main/resources/db/migration` in order (`V1__create_files.sql` … `V25__invites_closings_and_message_purges.sql`;
   see "Database changes").
4. **Tests:** `mvn test` (or right-click `src/test/java` → Run tests). They start their own Postgres, Redis and S3
   stand-in in Docker (Testcontainers), so Docker must be running; they never touch Neon, Redis Cloud or R2.
   Without Docker the integration tests are skipped on your laptop (on CI they always run). The test Redis runs
   without persistence and with lazy flushes (`--save "" --appendonly no --lazyfree-lazy-user-flush yes`): each test
   class's `FLUSHALL` would otherwise write an RDB file to disk synchronously, which on a busy CI runner sometimes
   passed the app's 500 ms Redis timeout ("Redis command timed out" in a setUp). The 500 ms stays as in production.
   The S3 stand-in is pinned to Adobe S3Mock `5.2.3` (not `latest`), so a new S3Mock release can't change the tests'
   storage without anyone noticing; update it on purpose (`TestContainers.minio`) and let CI run.
   `mvn verify` also runs the code checks (coverage gate, SpotBugs). It needs Docker, because without the integration
   tests the coverage gate fails; use `mvn verify -Djacoco.skip=true` if Docker isn't running.

## Try it

**Sign in** (the code arrives by SMS through MSG91)

```bash
curl -X POST http://localhost:8080/api/v1/auth/otp/send \
  -H "Content-Type: application/json" -d '{"phone":"9876543210"}'

curl -X POST http://localhost:8080/api/v1/auth/otp/verify \
  -H "Content-Type: application/json" -d '{"phone":"9876543210","code":"<code from SMS>"}'
```

Copy `accessToken` from the reply and send it on every other call:

```bash
curl http://localhost:8080/api/v1/auth/me -H "Authorization: Bearer <accessToken>"
```

**Files** need a shop: register one (`POST /api/v1/shops`, see "How shops work"), then refresh your token.
Without a shop, file calls answer `403 SHOP_REQUIRED`.

```bash
# Upload a bill photo: 201 with the file id; the same file again returns 200 and "duplicate": true
curl -X POST http://localhost:8080/api/v1/files -H "Authorization: Bearer <accessToken>" \
  -F "purpose=BILL" -F "file=@/path/to/bill.jpg"

# Link to view it for 5 minutes (add ?download=true to save instead)
curl "http://localhost:8080/api/v1/files/<id>/link" -H "Authorization: Bearer <accessToken>"

# Delete it from Neon and R2: 204, or 409 FILE_IN_USE if attached to a bill, payment or shop record
curl -X DELETE "http://localhost:8080/api/v1/files/<id>" -H "Authorization: Bearer <accessToken>"
```

`purpose` is one of `SHOP_PHOTO`, `OWNER_PHOTO`, `STAFF_PHOTO` (a salon barber), `CARD_PHOTO` (the owner's own picture for
his card, only the owner), `BILL`, `RECEIPT`. A barber's
sign-in can't use files at all (403). Accepted types: JPEG, PNG, WEBP, PDF (checked from the
file's bytes, not its name), up to 10 MB. Another shop's file returns `404`.

## How salon bookings work

No money moves: customers book a time and pay the salon. One table, `appointments`, holds bookings, walk-ins and
blocks (break, leave, closed day). While a row holds a barber's time (CONFIRMED, IN_SERVICE or BLOCKED), the
database's rule `ex_appointments_no_overlap` stops anything else of that barber overlapping it. That rule, not Java,
decides every race.

```mermaid
sequenceDiagram
    participant C as Customer app
    participant B as Backend
    participant D as Neon
    C->>B: GET /salons?lat&lng, /salons/{id}/services, /salons/{id}/availability?services&date
    B-->>C: free start times (quarter hours)
    C->>B: POST /bookings {salonId, serviceIds, startAt} + Idempotency-Key
    B->>D: lock this customer; same key? strikes? 2 active? window?
    loop free barbers, least booked that day first
        B->>D: INSERT ... ON CONFLICT DO NOTHING
    end
    B->>D: services copied, event BOOKED, messages CONFIRMED (+ REMINDER at start - 60 min)
    B-->>C: 201 booking with start code (or 409 SLOT_TAKEN + 3 nearest times)
```

**Customer (any signed-in person):** `GET /salons?lat=&lng=` (approved, not paused, within 2 km, nearest first, 30
a page; the next page with the last salon's `distanceMetres` and `id` as `afterDistance` and `afterId`; see "Built for
scale"; `&q=` searches them by name or service, see "Salon search"),
`GET /salons/{id}`, `/services`, `/availability?services=a,b&date=YYYY-MM-DD` (these three together at most 60 a
minute per person: then 429 `TOO_MANY_REQUESTS` with `Retry-After`), `POST /bookings` (header
`Idempotency-Key`: a new UUID per attempt, the same one on retry), `GET /me/bookings?when=upcoming|past` (past: 30 a
page, see "Pages" below),
`GET /bookings/{id}`, `POST /bookings/{id}/cancel`, `POST /bookings/{id}/reschedule {startAt}` (not in the last hour:
409 `TOO_LATE_TO_MOVE`, so moving can't dodge a late-cancel strike; `canMove` says when),
`PUT /bookings/{id}/earlier-alert {on}` ("tell me if an earlier slot opens", see "Earlier-slot alerts"),
`PATCH /auth/me {name}`.
The customer picks services and a time, and may choose a barber (`GET /salons/{id}/barbers`, `staffId` on free times,
booking and moving: "Choosing a barber" below); with any barber, the backend picks him. Another person's booking is 404.

**Salon (`/api/v1/salon/...`):**

| Call | Who | What it does |
| --- | --- | --- |
| `GET /day?date=` | owner, helper, and anyone with walk-in access: all barbers; other barbers: their own | A column per barber with his hours and appointments (`notStarted` once its time passed), and `myStaffId` (the caller's own barber profile, null for owner and helpers). Never the start code. Answers carry an `ETag`; send it back as `If-None-Match` and an unchanged board is `304` (see "ETags of the day board and upcoming list"). With `&since=<seq>`: only what changed (see "Day board deltas") |
| `GET /upcoming?afterStart=&afterId=` | owner, helper, anyone with walk-in access: the salon; other barbers: their own | Online bookings still to come today and the next 31 days, soonest first, 100 a page (see "Pages"), including ones running late. `ETag` and `304` as for the day board |
| `GET /history?from=&to=&afterStart=&afterId=` | owner, helper | India dates, at most 31 days: bookings and walk-ins latest first, 100 a page with `next` (see "Pages"); how many ended in each status, and what the completed ones were worth at their booked prices (offer applied; "from" prices at their starting price) (both over the whole range, on the first page only: later pages carry `counts: null, completedPaise: null`, keep the first page's) |
| `GET /walk-ins/prices` | owner, and people he gave walk-in access | Every active service's price for a walk-in starting now: `[{serviceId, pricePaise, priceIsFrom, listPricePaise, offerUntil}]`, the salon's offer applied where it covers this minute (`listPricePaise` its own price then, else null; `offerUntil` "14:00" when the offer's hours end today, null when none applies or it runs all day) |
| `GET /walk-ins/options?services=` · `POST /walk-ins` | owner, and people he gave walk-in access | Per barber: free now, or when he is next free today (exact minutes, for information). A walk-in always starts now with a barber who is free now (IN_SERVICE at once, no code: the customer is in the chair); there is no booking a walk-in for later. 409 `BARBER_BUSY` with his next free time |
| `GET /members` · `PUT /members/{userId}/walk-in-access {allowed}` | owner | Who may add walk-ins besides the owner (a helper or barber) |
| `POST /appointments/{id}/start` | owner, helper; barber: own | From 15 min before until 10 min after the start (then it is a no-show). A booking needs `{code}` (400 `WRONG_START_CODE` with `triesLeft`; 5 wrong → 429 `START_CODE_LOCKED`) or `{withoutCode: true}` (owner, helper). Started early, it holds the barber from now for its length; if someone (or a break) still holds his chair, 409 `BARBER_BUSY` (`reason: STILL_BUSY`). Started late, it runs its full length from now when he is free for that, else keeps its planned end |
| `POST /appointments/{id}/finish` | owner, helper; barber: own; and whoever added a walk-in that is still in the chair | Done before the planned end: IN_SERVICE → COMPLETED now, and the rest of the barber's time is free |
| `POST /appointments/{id}/no-show` | owner, helper; barber: own | From 10 min after the start (the late allowance). Frees the time; a booking gives the customer a strike. Rarely needed: the job below does it within a minute |
| `POST /appointments/{id}/undo-no-show` | owner, helper | Within 24 h of the start: the strike goes, the booking is closed as cancelled by the salon ("No-show undone"), and the customer is told it no longer counts. Later, only support can remove the strike |
| `POST /appointments/{id}/reassign {staffId}` · `/cancel {reason}` | owner, helper; and whoever added a walk-in that is still in the chair (while he still has walk-in access) | Another barber who does its services: a booking at the same time; a walk-in already in the chair (added to the wrong barber) continues with him from now for the rest of its time; both barbers and an online customer are told · salon cancel of a booking, a walk-in, or a walk-in in the chair within 15 minutes of it being put in a chair, which a move doesn't reset (later: 409 `IN_CHAIR_TOO_LONG`, finish it instead; the owner and that chair's barber are told when someone else cancels one). A booking's customer and barber are told; no strike |
| `GET /staff/{id}/blocks/conflicts` · `POST /staff/{id}/blocks` · `DELETE .../blocks/{blockId}` | break: owner, helper, the barber; leave: owner | 409 `BLOCK_CONFLICTS` listing what's in the way; nothing saved. A barber's own breaks: today or tomorrow, at most 4 hours a day in all (longer time off is leave); he removes only breaks he added (`addedByMe` on each appointment says which; on a walk-in it is set only while the viewer may add walk-ins, so it marks what he may fix) and only before they start (409 `WRONG_STATUS`, `reason: STARTED`) |
| `GET /closures` · `POST /closures {date}` · `DELETE /closures/{id}` | read: anyone in the salon; change: owner | A festival holiday: the salon's own closed day (`salon_closed_days`), set even before any barber exists (during registration), with a CLOSED block for every working barber, all or nothing; barbers added or switched on later get it too. 409 `ALREADY_CLOSED` for a day already closed, 409 `BLOCK_CONFLICTS` listing bookings in the way. Blocks an old copy wrote during a deploy without a day row: closing that day again adopts them, and delete removes them too. The weekly off is the salon's opening hours; leave and breaks stay per barber |
| `GET /pause` · `POST /pause {until?}` · `POST /resume` | read: anyone in the salon; change: owner, helper | Stop new online bookings (default: until midnight) |

On the salon's screens a booking shows the customer's name and, for the owner and helpers only (never barbers),
`customerPhone`, to call someone who is running late, only while the booking is ahead or in progress (CONFIRMED,
IN_SERVICE): once it is over, the history shows the name only (DPDP, see "Privacy (DPDP)"). This holds for online
customers too, so a helper sees an online customer's number on that booking while it is ahead or in progress, even
though Customers shows it to the owner only (decided 17 Dec 2026: helpers run the day's bookings and may need to call
that customer; it was so before this round).

### The city list: every salon of the city (V298–V302; customer app: the round of 26 Dec 2026)

`GET /salons/list` (`SalonListController` → `CitySalons` → `CityListReads`) shows every live salon of the customer's city, nearest
first, 30 at a time. Distance alone decides the order. `GET /salons` stays as it was, for older apps.

| Asks | |
| --- | --- |
| `lat`, `lng` | needed; in India, else 400 on `lat` |
| `q` | 2 to 60 characters; the same finds as the list with a search has (names, bookable services, their pictures, slips), in the whole city |
| `qKind` | `NAME` or `SERVICE`, when the app knows (a chip is a service); left out: a word that names one of our service pictures is a service; other words are a name when a salon's name matches |
| `group` | the open tab: `POCKET`, `MID`, `HIGHER`; left out: All |
| `stayInGroup` | `true` only when the customer tapped that tab during this search: only what is found in it, page after page, never another tab (`foundIn` null) |
| `category` | one or more `SalonCategory` |
| `womenStaff` | `true`: only salons where a woman can serve you: the owner said who, with her yes, it isn't hidden, and she can be booked ("Your salon's page") |
| `cursor` | the page before's `next`, with everything else the same |

| Answers | |
| --- | --- |
| `salons` | the cards: `id, name, addressLine, area, city, distanceKm, distanceMetres, photoUrl, photoSmallUrl, rating, prices, serviceCount, today, openNow, closedToday, offer, offerFreeToday, load, category, priceGroup, brand {name, branches}, knownFor`. As `GET /salons` where the name is the same; `photoSmallUrl` (640 px wide, whole) null: use `photoUrl`; `prices`: at most two `{name, pricePaise, priceIsFrom}`, the searched service first, then the kind's most common, then what it is known for; `offerFreeToday`: a time is still free today inside the offer's hours (null: no offer today); `load.nextFree` is the next free time; `knownFor`: up to three `{name, icon}`, in the owner's order |
| `next` | null: the end |
| `city`, `scope` | the city's name (null: not known); `CITY`, `NEAREST_NO_SALON_IN_CITY` or `NEAREST_CITY_UNKNOWN` |
| `cityTotal` | first page: how many live salons the city has, below 10; else null |
| `tabs` | first page: the groups to show, in order; `[]`: no tabs (fewer than 10 salons, or one group). Later pages: null |
| `shownGroup` | the group these salons are of; null: All |
| `foundIn` | null: nothing moved; `{where: GROUP, group}` or `{where: ALL, group: null}`: the search moved there. The next pages go on there by themselves |
| `matchedBy` | `NAME`, `SERVICE`, null (no search, or nothing found) |
| `filtersIgnored` | filters were on, and a search by name leaves them out |
| `allCount` | this tab has none with these filters, or with `stayInGroup` nothing of what is searched: how many are in All, to 100; else null |

`GET /salons/list/count` (the same, without `cursor`): `{count, more}`, to 100.

- **How it is fast.** `salon_list` has one short row for each live salon: its city, place, group, kind, brand, name and services.
  The database walks the map index (`city_id`, `location`) outward from the customer and stops after a page; it never sorts a
  city. `CityListPlanIntegrationTest` fails when a change of the statement makes it sort. Paused, unpaid and test salons are read
  live, so a pause works at once.
- **Across the border.** Salons within 2 km are listed whatever city they are in, by distance among the others. A city without a
  live salon, or none known around the point: the nearest ones, wherever.
- **Which city.** `city_pincodes`, filled by `SalonCityList` (a part of `R__India_places`) from the same directory the Leads page uses. A pincode nobody knows
  takes the nearest known one's city. The table says it for the salons and for the customer's point.
- **How it stays right.** A change of a salon's services, staff, hours, name, place, status, kind, brand or price group moves its
  `setup_version`; that makes its row anew at commit, in the same transaction, under a lock for that salon. If the row can't be made,
  the change isn't saved. `CityListCheckJob` compares all rows at 3:20 every night; anything it finds is an ERROR in the log.
- **Limits.** 60 pages a minute and 100 a day for a person (429 `TOO_MANY_REQUESTS`), 30 new searches a minute (a search's next
  pages count as pages only; its count counts as one); at most 10 lists at once on a server, from the first read to the last card, each
  statement at most a second (503 `SERVICE_BUSY`). And the pages of at most 200 different salons a day (`SALON_PAGES_PER_DAY`, `GET
  /salons/{id}`): each has the owner's number, and nobody collects a city's. All with `Retry-After`. Redis down: let through.
- **Two services in one search** ("haircut facial") are somewhere in most salons and on one line of none: each line is asked the cheap question
  (is each word, or one spelled nearly so, in it?) before the exact rule. 20,000 salons: 1,076 to 77 ms, measured on a laptop-sized Postgres.
- **Words** no salon uses any more leave `salon_list_words` at night (`CityListCheckJob.forgetWords`).
- **Not stored:** the list itself. Only which groups a city has is kept, for 60 seconds.

**By hand in the database.** A statement that changes thousands of salons at once takes a lock for each and may run out of them
("out of shared memory"): do it a few hundred at a time. After changing `salon_list_made`, add one to `ROUND` in
`SalonCityList`.

**Never a new repeatable migration of its own.** Flyway refuses a database on which one ran that the program doesn't know, so a revert on `main`
could not migrate any more; newer numbered ones it leaves alone. `MigrationUpgradeIntegrationTest.theVersionBeforeStillMigrates…` proves both.

**Small photos.** A shop's photo gets a small copy at upload (`SmallPhotos`: the whole picture, 640 px wide, about 40 KB, beside the big one in
R2). `SmallPhotoJob` makes the ones from before, at most 60 a minute, and stops a round when storage doesn't answer; one that can't be
read is left as it is. Deleting a photo deletes both. How many are left: `SELECT count(*) FROM files WHERE purpose = 'SHOP_PHOTO' AND
NOT has_small AND small_tries < 10`. To try the given-up ones again: `UPDATE files SET small_tries = 0 WHERE NOT has_small`.

### Price groups instead of levels (V298)

A salon's group comes from its own list prices, never from the owner's choice. It says price, not quality.

- **The rule** (`PriceGroupRule`): each common service that counts for the salon's kind is compared with its own range; the salon gets
  the middle group, of two the lower. Men's: haircut, beard trim, facial. Parlour: women's haircut, eyebrow threading, clean-up,
  facial. Unisex, other: all six. Spa: 60-minute body massage, then the parlour's four. It needs two of them, or the men's haircut or the massage
  alone; with fewer it has no group and is only in All. Offers don't count, ₹0 isn't a price, and **neither is a "from"
  price**: "Haircut from ₹99" that costs ₹600 would buy the lowest group, and what customers paid is never asked for it. The owner reads which
  service needs one fixed price (`fromPrices`); a live salon keeps its group for the 30 days, with the date. Our list suggests "from" for no
  service that counts.
- **Common services** are recognised by their exact names in our service list (`CommonService`), and "Threading" as that list called
  it before; a name the owner typed is never guessed at. "Haircut" uses the men's range, in a beauty parlour the women's; a salon with
  "Haircut" and "Women's haircut" has both counted. The service list now has "Eyebrow threading", "Bridal trial" and "Body massage, 60 minutes"; salons'
  services keep their names.
- **The ranges** are rows of `price_group_ranges`: `city_id` null is everywhere's, a city's own row wins. Changing them needs no
  release: `INSERT INTO price_group_ranges (city_id, service, mid_from_paise, higher_from_paise) SELECT id, 'FACIAL', 80000, 200000
  FROM list_cities WHERE kind = 'CITY' AND name = 'Pune';`. A salon that this moves gets its 30 days from the next night on.
- **Over time** (`PriceGroupState`): for 7 days from its first group (at approval; for salons live before this version, the first
  round after the deploy) it follows the prices at once. After that it moves once the prices have given another group for 30 days. A
  salon without a group gets one at once. `PriceGroupJob` moves them every hour, and looks at all of them at 2:10 every night: a price
  saved by an older server is found then, and its days count from the services' history (`salon_services_aud`).
- **Our team** (super admins) can correct the group, with a reason; it is kept with who and when (`salon_price_group_events`) and
  stays while the prices give what they gave then. It **never changes a price**: it asks, and only the owner's yes changes it, in his
  name.

| Call | |
| --- | --- |
| `GET /salon/price-group` | The owner (403 `OWNER_ONLY`), before the salon is live too. `{now, live, counted: [{serviceId, serviceName, pricePaise, priceIsFrom, group, ranges: {midFromPaise, higherFromPaise}}], next: {group, on} or null, missing: [names in our service list], fromPrices: [{serviceId, serviceName, pricePaise}], bridalOnly, correctsUntil, levelsGone, suggestions: [{id, serviceId, serviceName, pricePaise, suggestedPaise}], note: {words, at, answer, reason} or null}`. `next.group` null: to none |
| `PUT /salon/price-group/note` | `{words}` (2 to 500): "Is this wrong? Tell us". Answers with the group. One waits for each salon; new words replace it |
| `POST /salon/price-group/levels-gone-seen` | 204: `levelsGone` is false from now on |
| `POST /salon/price-suggestions/{id}/answer` | `{yes}`. Answers with the group. 404 `SUGGESTION_NOT_FOUND`; 409 `SUGGESTION_OVER` (answered, replaced, or the price changed meanwhile) |
| `GET /admin/price-groups/notes?page=` | Super admins. `{notes: [{id, shopId, salonName, words, at, priceGroup}], total}`, 20 a page, the longest waiting first |
| `POST /admin/price-groups/notes/{id}/right` | `{reason}` → 204; the owner reads the reason. 404 `NOTE_NOT_FOUND`, 409 `NOTE_OVER` |
| `GET /admin/price-groups/{shopId}` | `{shopId, salonName, priceGroup, history: [{kind, from, to, byName, reason, at}], suggestions: [{id, serviceId, serviceName, oldPaise, suggestedPaise, byName, at, answer, answeredAt}]}`. 404 `SALON_NOT_FOUND` |
| `PUT /admin/price-groups/{shopId}` | `{group, reason}`; `group` null or left out: none. Answers as above |
| `POST /admin/price-groups/{shopId}/price-suggestions` | `{serviceId, pricePaise}` (from ₹1). Answers as above. 404 `SERVICE_NOT_FOUND` |

**The old levels** (`shops.level`) stay for installed apps: they may send, read and filter by them, and our team's calls work.
Nothing new reads them. Sending a salon for its visit needs none any more. A brand is still kept inside as `CITY_BRAND` or
`BIG_BRAND` and approved by our team; the new apps send `brandName` and `branchName` without `level` to ask for one, and a blank
`brandName` to say the salon is of none. How it ends: once no app from before this round is in use (Analytics, app versions; or the
lowest allowed version is raised), `level` leaves the requests and answers and `GET /salons`, a migration adds
`shops.brand_approved` in place of the two brand levels, and `level` and `level_requested` are dropped.

**Asking about a price.** `GET /admin/price-groups/{shopId}/prices` has every active service, and `POST …/prices/{serviceId}/ask` `{pricePaise}` asks the
owner whether it is typed wrong: super admins, and the field agent the salon is assigned to (another: 404; 403 `OWN_SHOP`). The same question
again asks nothing new. Only the owner's yes changes a price.

**What the owner is told** (`PriceNotices`; in the app and by push, written with the change, so once): `SALON_PRICE_ASKED`; `SALON_PRICE_SETTLED` when our team
answered his note, set the group, or closed what customers paid after having asked him (the question itself is the chat's message; who was never
asked hears nothing); `SALON_PRICE_GROUP_MOVED` when the group moves after its 30 days, from 9 AM to 9 PM, with why: his new prices, or his kind of
salon or our ranges (`SalonPriceGroups.byPrices` reads it from the price history), or no group any more (with a "from" price: which service).

**A brand.** `POST /admin/shops/{id}/no-brand` `{version}` refuses the one asked for or takes the linked one off. Nothing about levels is sent
(`SHOP_BRAND_CHANGED`).

### Your salon's page (V303)

What an owner tells customers of his salon. All of it optional, in every plan, from sign-up on; it never changes a place in the list.
Customers get it in `GET /salons/{id}`: `priceGroup`, `says` (`{readyLine, ownWords}`, one of the two; null: nothing), `knownFor`
(`[{serviceId, name, icon}]`), `goodToKnow` (`WOMEN_STAFF, WOMEN_ONLY, WOMEN_ROOM, AC, PARKING, CHILDREN, NO_STEPS`; what isn't there
wasn't told, which is no "no"), `landmark`, `people` (`[{id, name, photoUrl, bestAt, freeThatDay: null, woman}]`; `[]` past 200 salons a
day for a person: names and faces). `GET /salons/{id}/barbers` has `woman` too, and `choose` is true for one alone who is a woman.

It is read with the salon's setup (`SalonSetups`), one statement for a whole page of salons, and kept in memory with it: every change
moves `setup_version`, which also makes the salon's row of the list anew.

| Call | The owner only (403 `OWNER_ONLY`). Every save answers with the page |
| --- | --- |
| `GET /salon/page` | `{version, readyLine, ownWords, newWords: {words, state: CHECKING or REFUSED, reason, waitsForApproval} or null, knownFor: [ids], goodToKnow, canTick, womenStaff: {state: ON, OFF, HIDDEN or STOPPED, staffIds, offBecause, reply, repliedAt}, landmark}`. Send `version` back with each save: 409 `PAGE_CHANGED` |
| `PUT /salon/page/says` | `{version, readyLine}` (`ready1` to `ready5`: the apps have the words), or `{version, ownWords}` (2 to 80 letters), or neither. Own words are checked first, as on a card; what customers read goes on until then. 400 `PAGE_TEXT_REFUSED` (`details` `field`, `reason`: `PHONE`, `LINK`, `PRICE`); 409 `CARD_REFUSED`, `CARD_CHECK_OFF`, `CARD_OWN_STOPPED`; 429 `CARD_CHECKS_LIMIT` |
| `PUT /salon/page/known-for` | `{version, serviceIds}`: at most 3 active services of his. One switched off leaves by itself, and isn't back by itself |
| `PUT /salon/page/good-to-know` | `{version, goodToKnow, womenStaff: {staffIds, saidYes} or null}`. `womenStaff` null: stays; `staffIds` empty: off. 400 on `womenStaff.saidYes` when somebody new is ticked without it; 409 `WOMEN_STAFF_HIDDEN`, `WOMEN_STAFF_STOPPED` |
| `PUT /salon/page/landmark` | `{version, landmark}`: 2 to 60 letters, no phone number or link; blank: none. It shows at once. 409 `LANDMARK_TAKEN_OFF`: our team took these words off |
| `GET`, `DELETE /salon/page/shown-as-woman` | for each of the staff about herself: `{shown, salonName}`; DELETE takes it off |
| `POST /salon/page/women-staff/reply` | `{words}`: his side while it is hidden. 409 `NOTHING_HIDDEN` |
| `GET /salon/page/as-customer` | `{salon, services}`: exactly what the customer app gets of `GET /salons/{id}` and its services. Before the first approval with his own words that still wait for their check |

- **Women staff.** `salon_women_staff` keeps who, when he told us she said yes, and that he did. Her row goes when she is switched off or
  removed (under the salon's calendar lock, so ticking her at that moment can't leave it); the owner reads `offBecause`. It goes too when she
  leaves, deletes her account or takes it off herself. She is told each time she is newly ticked (`SALON_SHOWN_AS_WOMAN`), so an owner who
  didn't ask her is found out. **One credible
  complaint hides it** everywhere at once: customers tell us in the chat, and our team says which is credible. The owner is told (never
  by whom, nor her words) and can answer; he can't change it until we decided: true, shown again; not true, off, and he can't tick
  it until we allow it. `GET /salon/staff` has `woman` for the salon itself.
- **The check of own words** (`PageCheckJob`, `salon_page_checks`) is the cards' own: the same questions, models, rules, money a day and
  24 hours, then our team. 30 a day and 120 in 30 days for a salon and its owner, words and work photos together. Refusals here and on
  cards count together: five in 30 days stop both, and `POST /admin/salon-cards/checks/allow/{shopId}` starts both again.

| Our team: support people and super admins (403 `SUPPORT_ONLY`) | |
| --- | --- |
| every list here, and `decisions` | `?page=2`: 50 a page, 1 to 1000. What is decided leaves the list, so after a decision page 1 is read again |
| `GET /admin/salon-checks/salons?code=1234` | a salon by its number: `{shopId, salonName, shopCode, area, city, status}` |
| `GET /admin/salon-checks/salons/{shopId}/page` | what its page says, and its number |
| `GET /admin/salon-checks/counts` | `{photos, words, womenStaff, numbers, prices}`: how much waits, for the numbers beside "Salon checks" |
| `GET /admin/salon-checks/salons/{shopId}/decisions` | everything we decided about a salon's page: who, when, why |
| `GET /admin/salon-checks/words`, `POST …/words/{id}/yes`, `…/no` `{reason}` | own words a person must decide on: `[{id, shopId, salonName, shopCode, words, why, since}]`. 404 `CHECK_NOT_FOUND`, 409 `CHECK_OVER` |
| `GET /admin/salon-checks/women-staff`, `…/{shopId}` | `{shopId, salonName, category, state, women: [{staffId, name, saidYesAt}], complaint, hiddenAt, reply, repliedAt, decisions: [{about, item, decision, byName, note, at}]}` |
| `POST /admin/salon-checks/salons/{shopId}/landmark/take-off` `{landmark, note}` | "How to find us" isn't right: off, the owner is told, the same words can't come back (`salon_pages.landmark_off`). 409 `LANDMARK_CHANGED` |
| `POST …/women-staff/{shopId}/hide` `{words}`, `/back`, `/take-off` `{note}` | 404 `SALON_NOT_FOUND`, 409 `WOMEN_STAFF_OVER` |

### The full load test on Neon (Siddharth): at 1,000 live salons in one city, 10 list pages a second, or before a big campaign

For this release a smaller one was enough: the go-live list, A1.

On a Neon branch with 20,000 salons and 200,000 appointments, bookings running beside it; the test accounts' limits raised (100 list pages and 200 salon pages a day).

- **A, single searches:** also "threading facial", "facial salon" and "haircut threading waxing". Pass: each under 250 ms alone. Once with `jit` on and once off; keep both numbers.
- **B, list pages beside bookings:** a page keeps its place until its cards are made. When 503s pass 0.1%, look at how long that is before raising the 10 at once.
- **D, 20 two-service searches a second:** at least 95% answered, the rest 503 with `Retry-After`; bookings as in B.
- **E, V298 to V324** with one 6-second read of `appointments` in the middle: the job may fail once, and no write waits over 3.5 s.
- **G, 15 minutes, two backends on one database:** 500 salons removed from the list of those live before, 100 public copies deleted. Pass: each put right once, no message twice,
  and nobody who took his number back is on the list.

### Our work: photos (V305, V306)

Up to 12 photos an owner shows of his salon's own work, each with a service, from the camera or the gallery. Customers get them as
`workPhotos` in `GET /salons/{id}`: `[{id, url, smallUrl, serviceName}]`, only those that were checked, in his order. They are read with the
salon's setup; their links are one read together with the page's other photos, and one for the small copies (640 px wide).

| Call | The owner only (403 `OWNER_ONLY`). Each answers `{max: 12, photos: [{id, url, smallUrl, serviceId, state: CHECKING, ON, REFUSED or HIDDEN, reason, hiddenFor: PERSON, UNDER_18 or NOT_RIGHT, canReply, reply, repliedAt}]}` |
| --- | --- |
| `POST /files` | `purpose=WORK_PHOTO`, JPEG or PNG to 10 MB. Drawn again by us: where it was taken is gone. One never sent goes after a day |
| `GET /salon/page/photos` | |
| `POST /salon/page/photos` | `{photos: [{fileId, serviceId}], agreed: true}`: 1 to 12 with one tick, kept with each photo; all or none, and sent twice is sent once. 409 `TOO_MANY_PHOTOS` (`details` `max`, `have`), `CARD_REFUSED` (`index`, `reason`: this picture was refused, hidden or taken off before), `NO_PHOTOS_OF_CHILDREN` (`index`: a service like "Kids haircut"; also when changing the service), `CARD_CHECK_OFF`, `CARD_OWN_STOPPED`; 429 `CARD_CHECKS_LIMIT`; 400 `CARD_PICTURE_GONE` |
| `PUT …/photos/{id}/service` `{serviceId}`, `POST …/first`, `DELETE …/{id}` | 404 `PHOTO_NOT_FOUND` |
| `POST …/photos/{id}/reply` `{words}` | after a refusal, once: our team looks again; while it is hidden: his side. 409 `NOTHING_TO_ANSWER` |

- **The check** is the cards' (`PageCheckJob`): copied pictures, stars, other salons, contacts, prices, QR codes, indecent ones. Two more
  reasons are a work photo's alone: `MADE_WITH_AI` (the file says so, or the bigger model is sure) and `UNDER_18` (our team). The AI is
  asked one thing more of a work photo: is somebody clearly a child? A yes refuses nothing; the photo waits, unseen, for our team (`CHILD_SEEN`). After our team took one off, a person looks at that salon's next ones for 30 days. A picture nobody may see is
  locked away as a card's (`salon_card_locks`).
- **A customer tells us** (`POST /salons/{id}/work-photos/{photoId}/reports` `{reason}` → `{hidden, already}`; 404 `PHOTO_NOT_FOUND`, 429
  past 10 a day). `NUDITY_OR_FAKE` hides it at once, always the first time. Once our team
  found the photo fine for that, it hides only on the word of somebody who booked there and was never wrong; another's is first on our list, and
  the photo hides itself after two hours if we haven't decided (`WorkPhotoAlerts`, every minute). `ME` and `UNDER_18` do too, unless our team put this photo back after the same was
  said of it, or found an earlier report of this person false: then our team looks first. `NOT_THEIRS` and `OTHER` never do. One report a
  person and photo; a worse one takes its place. Of `ME` the owner is told, never by whom. **Of nudity, a fake or
  "under 18" he hears nothing until our team tells him** (the police may have to come first): he reads "being checked" (`CHECKING`; `told_for`, `quiet`).
- **Our team** (`GET /admin/salon-checks/photos`, 403 `SUPPORT_ONLY`): the soonest due first (nudity 2 hours, under 18 and "This is me" a day,
  the others 7 days), 50 a page: `{photos: [{id, shopId, salonName, shopCode, serviceName, url, covered, state, check, refusal, reports: [{userId,
  name, reason, at, hid, falseBefore}], reply, repliedAt, since, dueBy}]}`. `covered`: no link, `POST …/{id}/show` gives it. `POST
  …/{id}/decide` `{decision, reason, falseReportsOf}`: `BACK`; `FALSE_REPORT` (back, and the next reports of those named wait for us; with one report
  the name may be left out); `OFF` with a reason, which
  counts; `CANT_TELL` (stays off, no mark). With `version`, the one the screen shows, a screen from before somebody else's decision is refused; `tellOwner: false` tells the
  owner later, by `POST …/{id}/tell-owner`. 409 `PHOTO_OVER`. `GET …/taken-off`: the last 30 days, `BACK` undoes one. `POST …/{id}/lock`. `GET
  /admin/salon-checks/salons/{shopId}/photos`: one salon's. The super admins get an email within a minute, at any hour.
- **A link** given before a photo was hidden works until it runs out, 30 minutes at most; one that is taken off or locked: see below.
- **What goes when:** one that was refused before anybody saw it, 30 days after that decision, from storage too, also when he took it away or
  the salon closed before; one that was up and we took off, 180 days (below); while he or a customer has something open about it, it stays until we decided. **One said to be nude, faked or of
  somebody under 18 doesn't go when its owner removes it, leaves or closes the salon:** it is off his page, and stays with its file for our team
  until we decided (`taken_at`, V318; `removedByOwner`); a decision counts as usual. One hidden for "This is me" and taken away: 180 days, out of everybody's reach. **A service renamed to
  one for children takes its photos off the page** (`SALON_WORK_PHOTO_KIDS`). A photo he takes away, at once (its bytes a year later, as every file's); its row after 40 days, or a year when something
  was wrong with it, so that the same picture can't come back; what customers told us, 180 days after we decided, and with their account (a false one also when the photo is long gone: it still counts); all
  of it with the salon, or with an owner who leaves (the tick was his).

### Where a photo's bytes are, and what ends them (V321, V322)

| Photo | Kept (R2, and its row) | Shown or linked by | Copies | What ends it |
| --- | --- | --- | --- | --- |
| Work photo | `files` `WORK_PHOTO`, `shops/{salon}/work/…`; `salon_work_photos` | `GET /salons/{id}`, the owner's page, Salon checks, `GET /files/{id}/link` (owner). A link: 30 minutes at most, never cached | small one beside it (`-small.jpg`); public bucket for the web page (`public_photos`) | the owner takes it away, leaves or closes: its row at once, its bytes a year later. Refused before anybody saw it: 30 days. **Up, and taken off by us, or hidden for "This is me" and then taken away: 180 days** |
| Outside, inside | `SHOP_PHOTO`; `shops`, `shop_photos` | the list, the salon's page, bookings, cards that show it, the owner's app, the team's pages. A link: up to 2 hours, each server keeps it up to an hour | small; public | replaced: the file stays with the salon until it closes, then a year. **Taken off by us: 180 days** |
| Own card picture | `CARD_PHOTO`; `salon_cards` | the card in the customer's app, the owner's page, Salon cards. 30 minutes at most | public, for the card of the next visit | on no card any more: a year. Taken off by us: out of use at once, with the card for a year, then erased |
| In a ticket or email | `TICKET_FILE` (nobody's salon); `ticket_message_files` | the ticket in both apps and the admin website, WhatsApp (sent once). Up to 2 hours, kept up to an hour | **not ours:** the email in the support Gmail, WhatsApp's own | 6 months after the ticket, or with the account; bytes a year later |
| Owner, staff, video, documents | the same store | their own screens | none | not part of this: they have no "take off" and no lock. For one of those: suspend the salon |

- **Kept out of use** (`files.locked` with `kept_until`; `FileRefs.keepAway`): what was up and our team took off. No call gives a link, to anybody: not the owner, not
  us (409 `PHOTO_KEPT`). "Put back" works for 30 days without seeing it.
  After 180 days (`Retention.EVIDENCE`; IT Rules 3(1)(g)) it erases itself, bytes too (`KeptPictures`, every hour), but never while something about it is open.
- **Locked** (`salon_card_locks`, `files.locked` without an end): every photo our team can see, in any state, and any file in a ticket (`PictureLocks`). Only a
  super admin ends it. One that was up then goes back to being kept, until its 180 days are over.
- **Links given before are dead within about 20 seconds.** Storage honours a link until it runs out, whatever we do, so the bytes move to a new key
  (`LockedFileMover`: the new key into the deletion queue, due in an hour; the copy; the row, which takes that key off the queue again; then the old object goes. A server that stops anywhere
  loses nothing and leaves no copy behind). A picture a phone or browser already has can't be
  reached: up to an hour there. The public copy goes with the next minute's round, and Cloudflare and browsers keep theirs 5 minutes more.
- **Nothing wipes evidence early.** A closing, a hand-over, a deleted account, a clean-up and an older server all meet the database's own rule: a row with `locked`
  isn't deleted, and bytes with a row aren't either. The photo's row in `salon_work_photos` goes with a closed salon; the file and its time stay.
- One that its owner takes away without anybody having said anything keeps its last link for up to 30 minutes, as before.
- **What our team opens stays on no phone** (`FileRefs.teamLinks`): stored pictures say "keep for an hour" (`private, max-age=3600`), but the link itself can ask storage for another
  answer, `response-cache-control=no-store`, signed with the rest; and it ends after 10 to 15 minutes. For work photos, a salon's own photos and card pictures in the checks, and pictures in
  tickets. Videos, voice messages and documents: as before. R2 must honour that part of the link: tried with the tests' stand-in, not with R2; look once at go-live (line
  B18 of its list).

### "Did you pay more?" (V307)

After the stars: "Your booking was ₹250. Did you pay more?" `GET /bookings/{id}` has `priceQuestion` `{pricePaise, answer}`; null: don't ask
(a "from" price, a walk-in, ₹0, not completed, too late to rate; also in lists). `POST /bookings/{id}/rating` takes `paidMore`: `NO`, `YES`,
`ADDED_SERVICE`; left out, there is no answer, also when there was one, as with the comment. Where it isn't asked, nothing is kept.

**Only our team sees it.** The salon isn't told, and its ratings say nothing of it. `GET /admin/salon-checks/prices` (403 `SUPPORT_ONLY`) has a
salon once **three or more people, and at least 1 in 10 of the answers, say yes within 30 days**: `[{shopId, salonName, shopCode, people, yes,
answers, askedAt, visits: [{bookingId, bookingNo, startsAt, pricePaise, services}], earlier}]`, without who said it. `POST …/prices/{shopId}`
`{step, note}`: `ASKED` (we asked him in the chat; it stays), `EXPLAINED` (what was answered until now doesn't count any more), `LATER` (not
for 30 days); 409 `PRICES_OVER`. Nothing happens to a salon by itself: it is a question, never proof. Kept 90 days, and no longer than the
account or the salon.

### The number customers can call (V304)

"Which number can customers call?" The owner chooses the number he signs in with, or another one. Which number customers are shown is one
rule, `PublicNumberRule.of`, and nothing else decides it: **with his agreement to a partner policy that says every customer sees it
(`POLICY_PUBLIC_NUMBER_VERSION`; kept in `policy_consents` as every consent: when, which version, from where) and his answer, that number.
Else none, and no new online bookings** (rule 5(3)(a) of the E-Commerce Rules: whoever books must see it before).

**No number, no new online bookings** (`NumberNeeded`). It works like a pause without an end: the salon isn't in the lists or their counts, its
page opens from a link and says `notTakingBookings`, a booking is refused (409 `SALON_NOT_BOOKABLE`), no come-back reminder goes; walk-ins, its
own tools and bookings already made go on, also moving one. With a confirmed number it takes bookings again at once. Read live with each
list and booking, by keys: nothing runs when an answer, a consent, an owner or the day changes.

- **From when.** A salon approved once the policy is in force (`POLICY_PUBLIC_NUMBER_VERSION` not later than `POLICY_PARTNER_VERSION`): from its
  approval. One that was live before (`salon_number_grace`): from `POLICY_NUMBER_NEEDED_FROM`, midnight in India, at least 7 days after the
  policy (an earlier day counts as that one; `NumberNeed`). **Set it, never later than the day the public can book**; not set, those go on
  without, with a warning in the log. A salon that an older server approved before the policy is put on that list by itself, within 20 seconds
  of a start and every 10 minutes (`NumberNotices.keepWhoWasLive`). Until its day such a salon is as before: "Show my number" counts, and it takes bookings.
- **Changing it later:** the old number shows until the new one is confirmed, and bookings go on. A new owner hasn't answered: off until he does.

`GET /salons/{id}` has it as `publicPhone` (and as `phone`, for older apps), `GET /bookings/{id}` as `publicPhone`, with `landmark`: 10
digits, or 0 and 10 digits for a landline. It is always there, as whoever books must see it; only numbers
of the rule of before ("Show my number") end at 100 salons a person a day.

| Call | The owner only (403 `OWNER_ONLY`), from sign-up on |
| --- | --- |
| `GET /salon/public-number` | `{needsAnswer, sameAsSignIn, number, landline, waiting: {number, landline} or null, refused, signInNumber, shown, bookings, stopsOn}`. `bookings`: `ON`, `STOP_ON_A_DAY` (from `stopsOn`, a date, not without a number) or `STOPPED` (off until one shows). `needsAnswer`: the card on Today; `shown`: customers see it (he answered and agreed) |
| `PUT /salon/public-number` | `{sameAsSignIn: true}`: at once. `{number}`: a code by SMS, again when sent again. `{number, landline: true}`: our team calls once. What customers see stays until it is confirmed. 400 `INVALID_PHONE`; 429 `TOO_MANY_CODES` with `Retry-After` (5 a day for an account, 5 a day to one number whoever asks, and the codes' own limits), `TOO_MANY_REQUESTS` for a fourth landline in a day |
| `POST /salon/public-number/confirm` | `{code}`. 400 `WRONG_CODE`, `CODE_EXPIRED`; 409 `NOTHING_TO_CONFIRM`; 429 `TOO_MANY_ATTEMPTS` |
| `POST /admin/salon-checks/numbers/{shopId}/take-off` | `{number, note}`: he wrote to us that he wants none. See below. 409 `NUMBER_CHANGED` |
| `GET /admin/salon-checks/numbers` | our team: landlines to call, `[{shopId, salonName, shopCode, number, since, bookings, stopsOn, couldBeMobile}]` (`couldBeMobile`: ask first who has it): first `STOPPED` (no online bookings until we called), then `STOP_ON_A_DAY` (so from `stopsOn`), then the rest; the longest waiting first in each |
| `POST …/numbers/{shopId}/confirm`, `/not-theirs` | `{number}`: the one that was called. 409 `NUMBER_CHANGED` |

The answer goes when its owner leaves the salon or the salon closes.

**The number he signs in with changes** (`SignInNumberSeen`, `SignInNumberOnPage`): customers see the new one at once, so he is told. The ways,
all of them: "change number" in either app (`AuthService.changePhone`), "lost phone" (`completeRecovery`), and our Team page for one of us who
owns a salon (`AdminTeamService.edit`). Each writes one `SALON_NUMBER_CHANGED` in the change's own transaction (in the salon app's list,
in his language, without the number; its push often reaches nobody, as the change signs every phone out and the job looks 2 seconds later: don't count on it), only if customers see that number, "Show my number" of before included; a refused try or a second one writes none.
The email about the change says it too, in English as the rest of it. **`user.customersSeePhone`** in `GET /auth/me` lets both
apps say it before the codes go out, and in the answers to the change and to "lost phone" after it: there as found inside the save,
so nothing read afterwards for it can turn a saved change into an error, and false when "lost phone" was given the number he has already. Null in a sign-in and a refresh: not looked up, a
refresh stays six round trips. Before "lost phone" nothing is said, as whoever asks isn't signed in.

**Taken back completely (V315).** He writes to us; our team takes the number off (`SalonChecksDesk.takeNumberOff`). The one customers see and the one
that waits are deleted, "Show my number" of before doesn't bring one back, and new online bookings stop at once, also for a salon that was live
before the rule. The row stays with only `taken_back_at`, so that he isn't asked again; choosing a number ends it. Kept: who took it off, when and
the note (`salon_page_decisions`, `TAKEN_BACK`), never the number. He is told in the app and by push.

**Telling the owners** (`NumberNotices`, V312): once the policy is in force every live salon's owner without a number gets one notice, and
from 2 days before `POLICY_NUMBER_NEEDED_FROM` counts, those live before get one reminder. In the app and by push, from 9 AM to 9 PM; no
setting of its own. That he was told is written with the message, under a key, so two servers or a restart send nothing twice; another day
set later has a reminder of its own, and the salon's next owner is told again. Whose landline waits for our
own team's call gets no notice, but the reminder: that it waits for us, and that the number he signs in with will do for now (choosing it
takes the landline off our list; he can choose it again later, and the first one shows until we called).

### Directions inside the app (V310)

`POST /directions` `{fromLat, fromLng, salonId}` → `{mode, metres, seconds, line, warnings, straightMetres, bearing}`. Our server asks
Google's Routes API (`GoogleRoutes`), so the key never leaves it: on foot under 1 km in a straight line, else by two-wheeler, with a field
mask of duration, distance, line and warnings. **Where the customer is, the line, the time and the distance are only passed on: in no table,
cache or log.** Google gets the two points and the language of its warnings; no name, number, account or booking.

| Answer | When |
| --- | --- |
| 409 `DIRECTIONS_YES_NEEDED` | the customer hasn't said yes to it (`GET`/`PUT /me/directions` `{allowed}`; `directions_yes` keeps only since when, until it is taken back or the account goes) |
| 503 `DIRECTIONS_OFF` | no key, or this kind's cap is 0 |
| 429 `DIRECTIONS_LIMIT` with `Retry-After` | this person's 10 a day, or everybody's cap of the day for that kind (`DIRECTIONS_WALKS_PER_DAY`, `DIRECTIONS_TWO_WHEELERS_PER_DAY`; Google's day, from midnight Pacific time). Half of each cap is for customers with a booking at that salon today |
| 409 `NO_ROUTE` | Google knows none, or it is over 100 km (then Google isn't asked) |
| 503 `DIRECTIONS_UNAVAILABLE` | Google fails or takes over 4 seconds, or 20 are being asked at once on this server |

The caps as they are stay inside what Google gives free (7,000 two-wheeler and 70,000 walking routes a month). A question that then fails
counts, as it may for Google; a refusal of ours counts nothing. Redis down: 503 `SERVICE_BUSY`, Google isn't asked. No transaction is
open meanwhile. **The key:** `GOOGLE_ROUTES_KEY`, restricted to the Routes API; without it `GOOGLE_GEOCODING_KEY` is used, which today
allows only the Geocoding API: every try would then be `DIRECTIONS_UNAVAILABLE`, with "Google Routes answered HTTP 403" in the log.

### "I can't find the salon" (V311)

One ready message about a booking, from 30 minutes before it until its kept time ends (10 minutes after the start). `CantFindMessage` has the
rules, `CantFind` does it.

- **Told:** the owner, the helpers and the booking's barber, in the app and by push (`SALON_CANT_FIND`). The first answer counts: "Coming out"
  (also the barber), "I'll call you" (owner and helpers, who have the number). An answer takes back what others weren't sent yet.
- **3 minutes without an answer:** the customer is told (`CANT_FIND_NO_ANSWER`; it waits in the queue from the start and an answer takes it
  back), can send once more, and can move the booking to a later time once, also after its start: the only exception to
  `TOO_LATE_TO_MOVE`. An answer may still come until the kept time ends.
- **It doesn't count:** never answered and sent at least 3 minutes before the kept time ended, a miss gives no strike; nor does a cancel
  under an hour, once the 3 minutes are over. Once in 90 days for a customer: `salon_cant_find_free` has one row each, and the database
  decides between two at once. **Two ways round a late cancel are closed:** once it was sent, the free 10 minutes after booking are over; and a
  booking moved late counts as late when it is cancelled at its new time, unless that one time is still free. The salon can mark the no-show and free the chair as ever; undone, the customer has the one time back.
- **At the same moment:** whoever sends, answers, starts, cancels, moves or marks holds the booking's row and looks at the clock after that. So
  of two answers the second is 409 `ALREADY_ANSWERED`, and an answer after a cancel or the end is refused.
- **Kept 90 days**, no longer than the account or the salon: when it was sent, seen and answered, by whom, and whether it counted. No place.

`GET /salon/day` has the open ones as `cantFind`; a change moves the salon's counter, and the end of a kept time ends the tag, so a poll
still costs one read while nothing happens. Paths, fields and codes: "API changes for directions and I can't find the salon".

### Salon sign-up: level, brands, photos, no licence (V263–V266; round 2026-12)

**Levels are gone since the round of 26 Dec 2026: see "Price groups instead of levels"; what follows is for older apps.**

The contract is in `docs/round-2026-12/api.md`, part 5. A salon picks a level (`shops.level`; a brand level waits in
`level_requested` until our team links its `brands` row and approves); each branch is its own salon. Photos are kept one by
one in `shop_photos` (the owner's and the front photo stay in `shops` too, for older apps): customers see only what a person
approved (`shops.shown_photo_file_id`, `shop_photos.shown`), and a replaced photo stays up until its successor is approved.
Approving a salon whose owner's photo nobody approved needs `sameOwner`. A salon is never asked for a trade licence, nor is one
read, reminded or badged (`Shop.checkable`: kiranas only). `GET /salons/count` counts with the same statement as the list.

### Choosing a barber, and "Best at" (V251–V254; round 2026-12)

The contract is in `docs/round-2026-12/api.md`, part 2. `appointments.requested_staff_id` is who the customer asked for
(null: any barber); `staff_id` stays who the booking is with, so the salon can still reassign it.
- **No double booking:** a chosen barber goes through the same steps as any barber (his row locked, then
  `ex_appointments_no_overlap`), but only he is tried. If it fails, the reason is read again: `BARBER_NOT_AVAILABLE`
  (switched off, or no longer doing the services) or `SLOT_TAKEN` with his own nearest times and `anyBarberFree`.
- **Given away by the salon:** the request stays, the customer gets `BOOKING_YOUR_BARBER_CHANGED`, and
  `lateCancelFrom` becomes the start, so their cancel is never a strike. "Keep it" (`POST /bookings/{id}/keep-barber`,
  `barber_kept_id`) ends that until it is given on again.
- **Earlier slots:** a booking that asked for a barber is offered his freed times only (`EarlierSlotAlerts.earliest`).
- **"Best at"** is `staff_services.best_at`, so it goes with the row when he no longer does the service; switching a
  service off clears it under the salon's calendar lock, which `PUT /salon/staff/{id}/best-at` takes too.

### A customer who chose a woman (V314)

`appointments.woman_chosen`: who the customer asked for was told to customers as a woman when they chose her (`salon_women_staff`; also while
our team looks at a complaint, as they may have seen it a moment before). It stays, whatever becomes of her mark.

- **Giving it away** (`POST /salon/appointments/{id}/reassign`): to a woman customers see as one now, or back to the one they asked for, as any
  booking. To anybody else only with `customerSaidYes: true`; else 409 `ASK_CUSTOMER_FIRST` and nothing changes, also for an app from before
  this, which can't say it. Looked at under the booking's lock, so a mark taken back or hidden a moment ago counts. The yes is about that one
  person (`woman_yes_id`); who said it is in the booking's history (`CUSTOMER_SAID_YES`).
- **Every other way leads there.** A break, leave, a closed day, switching somebody off or removing them refuse while bookings are in the way.
- **What only the app chooses** (`BookingService.mayServe`): moving it without `staffId` offers and takes only women, the one asked for and the one
  it is with, unless the customer tapped "Anyone" (`anyone: true`). An earlier time is offered with her alone.
- **The customer** reads what the salon says ("… says you agreed that Ravi will serve you. If you didn't agree, cancel free …"), can cancel free until the start, and a
  miss gives no strike (`Appointment.givenOnSalonsWord`), until they tap "Keep it". It doesn't use up the one time in 90 days of "I can't find
  the salon".
- **A walk-in** is added with whoever is free: that customer stands in the salon.
- **Another name on her profile** (`PATCH /salon/staff/{id}`; V323). The app asks "Is this still the same person?" when `askSamePerson` says so (she is ticked, somebody
  with a coming booking asked for this one by name, woman or not, or the profile has a sign-in or a waiting invitation; the owner's own sign-in alone doesn't count) and sends `samePerson`.
  **The server never guesses:** another name without an answer, when it has to be asked at that moment, is 409 `SAME_PERSON_NEEDED` and saves nothing (a wrong guess signs a real employee out, or leaves whoever left signed in).
  It also comes when a booking by name or an invitation arrived after the screen was loaded; the new app then reads again and asks, an older one shows the sentence. Nobody to ask about: a corrected name.
  True: only the name changes. False: her tick ends, and every coming booking of
  those customers counts as given to somebody else (`appointments.asked_name`, `other_person_id`; `Appointment.missNeverCounts`): the usual message, cancelling is free until the start and a miss
  gives no strike, until they tap "Keep it". It goes by the bookings, not by the tick, so taking the tick off first hides nothing. Only other capitals or spaces: the same person.
  What the owner said is in the bookings' history (`SAME_PERSON`, `ANOTHER_PERSON`) with the profile and its numbers; the names are in the profile's own history, which is wiped when the salon closes.
  Two servers: the bookings are locked first, then her row, as everybody who moves one does; a booking, a move or "Give to…" that comes at the same moment looks at the tick again
  under her row's lock, so it is either told of the new person or refused.
  With `false` the photo and "Best at" leave the profile too; the file stays with the salon, as a replaced photo's does.
  **Whoever had the profile can't open the salon any more** (Padma): `false` ends the sign-in and a waiting invitation exactly as "Remove" does (`SalonSetupService.unlink`: membership, walk-in access, salon messages, every
  session at once; no message to him, as with a removal). The new one is invited anew. On the owner's own profile only the link goes: he stays the owner, signed in.
  A new name and "Remove" ask again who the owner is once they hold the salon's calendar lock, which accepting a hand-over takes first (`SalonSetupService.ownerHoldingCalendar`): whoever has just handed the salon over gets 404 `NO_SHOP`, nothing saved.
  A waiting leave request of the one before becomes `CLOSED`, without a message, also when the profile gets another name while it has no sign-in (then nothing is asked), and nobody sees another person's requests under `/salon/leave-requests/mine`. "Remove" leaves a waiting request as it is: the owner can say no, or it lapses.
- **Which person a profile is** (`salon_staff.person_no`, V324; `person` in every answer where customers see somebody of the staff). It goes up when the owner says
  "Somebody else"; never for a corrected name. **Same id, other number: another human being.** The app sends back the number that stood beside the name:
  - Booking, moving and "Keep it" with another number now: 409 `PERSON_CHANGED` (`staffId`, `person`, `name` of now), and nothing happens. Looked at first, and again under the profile's row lock, which the new name holds too: a booking
    is either there before it, and its customer is told, or it is refused.
  - **Whom she asked for stays the one before**, for everybody who asked by name: `asked_name` and `asked_person` keep her; from then on that profile is nobody's "asked for" (`Appointment.isWhomTheyAsked`): not when moving, giving, offering
    an earlier time or keeping. An app from before `person` can't say whom it showed: **once the one asked for is gone, its id alone is never a choice**, so the question and the free cancel stay.
  - Visits and bookings of before show who it was then (`salon_staff_former`: name, number, until when), without the new one's face. When the salon closes these names go too.
  - An app from before `person` that makes a new booking from a page left open can still get the new person: the server can't know what it showed. Only the same moment is refused.
- **A new time is no yes to a new person** (Kabir; for everybody who asked for somebody). While `barberChanged` is true, a move (`BookingService.reschedule`) tries whom they asked for first,
  then for a customer who chose a woman the women, then the one it is with. With anybody but the one they asked for the booking stays unanswered: the question, the free cancel and their choice stay. It ends
  with "Keep it", with `staffId` and `byName: true`, or with `anyone: true`. **Apps from before `byName`** fill in `staffId` by themselves with whom the booking is with; so an id is taken for theirs only when
  the salon never gave the booking to that person (`AppointmentStore.givenTo`): only a tap on a card can have sent it. If such an app sends a move again because the answer was lost, nothing moves twice.
- **An earlier time** is offered to an unanswered booking only with whom they asked for, or a woman when they chose one; the message names that person and its link has `&with=` and `&person=`. Else none until they answered.
- **"The salon hasn't told us that Raju is a woman."**: `womanNotTold` on a booking, worked out at each reading, and in the message for a new name on her profile (`BOOKING_ANOTHER_PERSON`). A message already
  sent stays as it was when the owner ticks the new person afterwards.

### Customers, and walk-ins' phone numbers (V118–V119; partner app "Customers")

**What it is.** The partner app's new Customers screen (Salon tab, second row; owner and helpers) lists who came to the
salon, from its completed visits, and opens each one's visits. Scenario rows: `docs/scenarios.md` section 18.

| Call | Who | What it does |
| --- | --- | --- |
| `GET /salon/customers?q=&filter=&afterAt=&afterId=` | owner, helper (a barber: 403 `NOT_ALLOWED`, as History and Ratings) | Latest visit first, 30 a page, `next` as in "Pages". `q`: part of a name, any case (at most 60). `filter`: `ALL` (default), `REGULAR`, `NEW`, `AWAY`. `counts {all, regular, newCustomer, away}` with the search applied, and `unnamedWalkInVisits`, on every page. Each item: `id` (the customer's first completed visit's id), `kind` `ONLINE`/`WALK_IN`, `name` (null: say "Customer"), `phone`, `visits`, `firstVisitAt`, `lastVisitAt`, `usual` (at most 2 service names), `regular`, `newCustomer`, `away`. At most 60 calls a minute per person (`SALON_CUSTOMER_READS_PER_MINUTE`), then 429 `TOO_MANY_REQUESTS` |
| `GET /salon/customers/{id}/visits?afterAt=&afterId=` | owner, helper | Newest first, 30 a page: `{id, at, services, barber}`; `customer` (as in the list) on the first page only. 404 `CUSTOMER_NOT_FOUND` when the id isn't this salon's customer or nothing of theirs is left |
| `POST /salon/walk-ins` (new optional fields) | as before | `phone` (an Indian mobile as the apps' phone inputs take it; 400 `INVALID_PHONE`) and `whatsappOk` (the customer's yes to WhatsApp reminders; needs `phone`, else 400 `VALIDATION_FAILED`) |

**Who is one customer.** An online booking's account; a walk-in's number when one was typed; else the walk-in's typed
name, trimmed and case ignored (two people called Raju look like one). Walk-ins with neither are only counted.
Deleted accounts stay, with no name or number ("Customer" in the app).

**Rules (defaults Premanshu didn't object to; `CustomerFilter`).** Regular: 3 or more completed visits. New: the first
visit within the last 30 days. Haven't come lately: longer since the last visit than the shortest come-back interval
(`return_after_days`, 0 ignored) of their 2 usual services (most frequent, latest first on a tie), or 60 days.

**Phone numbers.**
- A walk-in's number, typed at the counter, is shown to that salon's owner and helpers at once.
- An online customer's number is shown to the owner of each salon they book (Premanshu, 16 Dec 2026), always:
  `CUSTOMERS_SHOW_PHONES` was removed (no switches, 17 Dec 2026). Helpers see walk-ins' typed numbers only, never an
  online customer's (`phone` null for them; security review of #111, decided); barbers see no Customers at all. The
  partner agreement (`auth.agreePoint2`), the privacy policies and the customer app's booking-screen line must say so
  in the same release as this backend.
- Walk-ins' numbers are stored as 10 digits, the same form as `users.phone` (same rule as `PhoneNumbers.normalize`),
  so a walk-in who later signs up with that number can be joined to their visits. The joining is not built.
- `walk_in_contacts` keeps `whatsapp_ok` with `whatsapp_ok_at` and `whatsapp_ok_by` (who ticked it), one row per
  walk-in. **Only the latest row for (salon, number) counts** (`CustomerStore.whatsAppYes`). Since Grow/Pro (V123): a
  walk-in that leaves `whatsappOk` out copies the number's latest row at that salon (its yes, words and language), so
  the yes stays; `whatsappOk: false` (the tick taken off) is a no from then on. What is sent: see "Grow and Pro
  features".
- A walk-in that ends without becoming a visit takes its number with it: deleted when the salon cancels it, and by
  `WalkInContactPurgeJob` (hourly) once its day is over if it was a no-show or cancelled (one still in the chair past
  midnight is left: it will be completed). It looks only at rows added in the last 3 days.
- Deleting a row whose tick was "no" first turns that salon's older yes rows for the number into no, so a delete never
  brings an older yes back.
- The same Idempotency-Key with another number or yes is 409 `IDEMPOTENCY_KEY_REUSED` (nothing recorded changes).
- Numbers are never in a URL, an error message, a log line or analytics. A write the database refuses is logged with
  its SQL state and first line only, never "Failing row contains (...)" (`DatabaseErrors.withoutRowData`).
- When a salon closes for good, its walk-ins' numbers go to the locked copy and are deleted
  (`SalonShopChanges.retiring`).

**Removing a walk-in's number when they ask (no button yet: an engineer does it, support raises it).** In Neon's SQL
editor on the main branch, as one transaction, stopping at any surprise:

```sql
BEGIN;
-- 1. The salon: by its name and area, or its shop code (support has the code from the ticket)
SELECT id, shop_code, name, area, city, status FROM shops
 WHERE type = 'SALON' AND (shop_code = 1042 OR (name ILIKE '%Sharma%' AND area ILIKE '%Kondapur%'));
-- 2. That salon's rows for the number (10 digits, no +91): check they are the ones meant
SELECT appointment_id, whatsapp_ok, whatsapp_ok_at, created_at FROM walk_in_contacts
 WHERE shop_id = '<id from step 1>' AND phone = '9848012345' ORDER BY created_at;
-- 3. Delete them all (every row for the number at this salon, so no older yes is left behind)
DELETE FROM walk_in_contacts
 WHERE shop_id = '<id from step 1>' AND phone = '9848012345'
RETURNING appointment_id;
-- 4. The count from step 3 must equal the rows seen in step 2; if not, ROLLBACK and ask
COMMIT;
```

Then write the ticket's reply (number removed from that salon) and note the date. The name typed with the walk-in stays
on the visits (a name, not a number). Still open, not in this round: removing a number from **every** salon in one go
(across salons), and from a **closed** salon (its numbers are already in the locked copy, which only a lawful request
reads, `docs/tools/vault_read.py`). A deleted number stays in Neon's restore history until that ages out (the
project's history retention), then it is gone.

**Load.** One statement per call on the read copy, over one salon's completed visits (`ix_appointments_shop_completed`,
V119, built CONCURRENTLY; an index-only scan, each visit's services by their key). Measured warm on Postgres 16 with
1.5 million other visits, 1.6 million service rows and 500,000 other walk-in numbers: the list in 7 ms for a salon with
1,500 completed visits and 0.5–1.0 s for one with 60,000 (depends on the plan); one walk-in by number 0.5 ms (their visits 0.3 ms); an
online customer 0.4 ms; a walk-in by name 6 ms. Nothing is written and no lock is taken. Each server runs at most 2
lists at once (`SALON_CUSTOMER_LISTS_AT_ONCE`); one more is 503 `SERVICE_BUSY` with `Retry-After: 2`, which the apps
wait out (never a sign-out). The app debounces the search and doesn't poll.

**Decided (Premanshu, 16 Dec 2026, 14:09): the simple version.** No per-customer "let salons see my number" setting
and no WhatsApp double opt-in. App customers' numbers are shown to the salons they book (always, no switch since 17 Dec
2026), released together with the customer app's booking-screen line ("Your number is
shared with the salon you book."), the partner agreement (`auth.agreePoint2`) and both privacy policies. Walk-ins:
the number and the barber's tick; every WhatsApp message will say "Reply STOP" (when sending is built).

**Still open (not in this round):** Remove number / forget a number across salons; STOP handling (with the sending);
who sees walk-in numbers (owner only, or helpers too: today both); how long walk-in numbers are kept.

**Deploy order.** Backend first: the new app sends `phone`/`whatsappOk`, which an older backend refuses (400
`UNKNOWN_FIELD`).

### Plans: Clozest Start, Grow and Pro (V121; always on, no switch)

**What it is.** Premanshu's three plans, ₹499, ₹999 and ₹1999 a month, no barber limit on any, features by plan
(only the Dashboard's sections read the plan today; every listed feature is to be built). The plan is never shown to
customers and never read by search. Design: partner `design/plans` (`spec.md`). Scenario rows: `docs/scenarios.md`
section 20.

**Always on (Premanshu, 17 Dec 2026: no feature switches while the apps aren't public).** `PLANS_ENABLED` and the
single ₹500 plan of before (`SUBSCRIPTION_PRICE_RUPEES`) are gone: everything is sold, priced and messaged on the
three plans. `RAZORPAY_PLAN_ID` is never sold on any more (kirana's payments still wait for it to be set, and the
payments import lists its old subscriptions); `GOOGLE_PLAY_PRODUCT_ID` is never sold either, only the product a stored
purchase without one of its own is acknowledged or cancelled with. `SUBSCRIPTIONS_ENFORCED` is gone too (17 Dec 2026): unpaid salons
are hidden after the 3-day grace whenever payments are set up (Razorpay's keys and a plan id: `PaymentsReady`, a
safety guard and not a switch, so a server without Razorpay settings never hides a salon that couldn't pay; the view's
`enforced` says which), so the plan ids must be set before this release.

**Setting it up** (Premanshu): make three monthly Razorpay plans at exactly ₹499, ₹999 and ₹1999 and set
`RAZORPAY_PLAN_ID_START`, `_GROW`, `_PRO`; three Google Play subscription products (one monthly base plan each) and
`GOOGLE_PLAY_PRODUCT_ID_START`, `_GROW`, `_PRO`; add `order.paid`, `payment.authorized`, `payment.captured`,
`refund.processed` and `refund.failed` to the Razorpay webhook's events. A plan whose id is empty is simply not
offered; with none set the payment screen says "not available yet"
(503 `SUBSCRIPTIONS_OFF`).

**UPI upgrades are two steps.** Razorpay's help says add-ons aren't available on UPI, so the one-step upgrade (the
difference taken as an add-on with the new AutoPay's approval, `PLANS_UPI_UPFRONT`) was removed with its switch. If
Razorpay's answer to ticket #22411531 says otherwise, it can be added back (see the commit that removed it).

**The rules (`PlanRules`).** The 30-day trial gives Pro (`Plan.TRIAL`, Premanshu, 18 Dec 2026), with Grow's 150
WhatsApp messages a month (`Plan.TRIAL_WHATSAPP_CAP`, `SalonFeatures.cap(UUID)`), until `trial_ends_at` whatever was
paid meanwhile (a salon paid past its trial's end, or whose older AutoPay charged on its first start date, keeps Pro
to the trial's end: Neha's 1a); the 150 stays after it while AutoPay's first charge is on its way (Pro's 300 only
with a recorded paid month: Neha's 2a); a plan taken when none is picked or
recorded (a checkout without a choice, a row without a plan, the plan the approval message says follows the trial,
the Play Store grace) is Grow (`Plan.DEFAULT`). A paid month has the plan it was paid for
(`salon_subscriptions.paid_plan`). AutoPay's charge on its way: its plan. Unpaid after the trial: Start's features in the
grace (data kept), except a salon that opened Subscription in the Play Store app (`?app=play`, `play_app_seen_at`),
which keeps Grow through the 3-day grace; after a paid month, the month's plan through the grace; hidden: Start.
Nothing is sold or priced at the single ₹500 of before (no salon ever paid it; Premanshu replaced it): only the three
Razorpay plans and Play products are used, and a row without a plan counts as Grow (`Plan.DEFAULT`) at its price.

**Messages.** The approval message names the three plans and the trial's "up to 150 WhatsApp messages a month";
every subscription notice names the salon's own plan and its price ("Clozest Grow, ₹999 a month": its AutoPay's
plan), never a generic "from ₹499", except for a trial salon that picked no plan: "Pick your plan…", no plan or price,
a week before, at the end and once hidden (`SUBSCRIPTION_ENDING_PICK`, `SUBSCRIPTION_ENDED_PICK`,
`SUBSCRIPTION_HIDDEN_PICK`; the last two English only until translated). Other
languages use the `_PLAN` texts (`notices/*.properties`); the single-price texts they replaced were removed. No policy
text changed.

**Changing plan (`PlanChanges`, `salon_plan_changes`).**
- Upgrade: the pro-rated difference for the days left, rounded down (`PlanQuote`; today in India counts, the month its
  own 28–31 days), fixed when the change is made and reused for an hour, so the amount charged is the amount shown
  (also across midnight).
- UPI or netbanking: step 1 is a one-off Razorpay order for the difference (Pro starts once it is paid: signed answer
  `POST /plan/difference` or `order.paid`); step 2 a **new** subscription on the new plan, first charge on the old next
  payment date (Razorpay can't change a UPI AutoPay, and has no add-ons on UPI). It waits next to the live one and
  becomes the salon's only on `subscription.authenticated` (or activated, charged, or Razorpay saying so when the
  5-minute job asks after a lost webhook); only then is the old one cancelled. The checkout's signed answer
  (`POST /plan/confirm`) marks it APPROVED only.
- Downgrade or a change in the trial: nothing to pay; the new subscription from the next payment date (the higher
  plan runs to it; nothing is refunded).
- Card: Razorpay changes the card's AutoPay in place from the next charge (`PATCH /subscriptions/{id}`,
  `schedule_change_at: cycle_end`); an upgrade pays the same difference (our order, our amount) first.
- No change starts within 25 hours of the next charge (the bank's pre-debit notice has gone), nor until that charge is
  in: 409 `PLAN_CHANGE_TOO_CLOSE` (`chargeOn`, `changesFrom`). An approval that arrives that late is cancelled
  (`CHANGE_TOO_LATE`), and the job drops waiting changes at that point. Two charges for one month are never kept: the
  second is refunded in full at once (`subscription_refunds_due`, the job retries) and logged as an ERROR; so is a
  difference paid after its change was replaced. A charge that goes back anyway (made after its subscription's stop
  was asked, or for a closed shop) is decided first: then only it goes back, and the month's other charge is kept
  with the month it paid for (Neha's N2: never both refunded).
- One change waits per salon. The same pick reuses it; a different pick replaces one nothing happened on; one in
  progress (difference paid, or approved and not yet confirmed) refuses it: 409 `PLAN_CHANGE_WAITING` with `plan` and
  `startedAt`.

**Google Play.** Any of the three products is accepted. Every line item is read (a
DEFERRED downgrade shows two), so the plan now and the next one are known (`play_plan`, `play_next_plan`). An upgrade
(CHARGE_PRORATED_PRICE) brings a new token naming the old (`linkedPurchaseToken`): the old one is retired, never
cancelled at Google. The ledger takes Google's own order total (`orders.get`), never our formula. A Razorpay change
made in the Play Store app carries on its user-choice billing: each payment is reported to Google with a new id.

**Under load.** Razorpay and Google are asked outside database transactions; every write is under the salon's
subscription row lock (two servers handling the same webhooks promote once); a unique index keeps one waiting change per
salon; the job (every 5 minutes, one server, `plan-changes` lease) works in batches of 50.

**Refunds and messages.** A refund is sent once at a time (a server takes it for 10 minutes; receipt = the payment
id), the payment is read before and after a 400, and it is marked done only when the payment shows it refunded in
full; any other refusal stays due and is logged as an ERROR; `refund.failed` puts it back. The owner is told when an
unfinished change is dropped (`PLAN_CHANGE_DROPPED`), and reminded once about 48 hours before it closes
(`PLAN_CHANGE_REMIND`). Each Razorpay plan is checked (monthly, every month, rupees, at exactly its
price; the three ids different) before anything is sold on it (`PlanCheck`); a wrong one is never offered. Google
Play's base-plan prices aren't checked (Google charges its own; the ledger records what it took).

**Rolling back.** The jar before the switches were removed defaults all four switches to off:
deployed as it is, it sells the single ₹500 plan on `RAZORPAY_PLAN_ID` again and hides the Dashboard. So set
`PLANS_ENABLED=true`, `DASHBOARD_ENABLED=true`, `SUBSCRIPTIONS_ENFORCED=true` and `CUSTOMERS_SHOW_PHONES=true` on
Railway before rolling back (leave `PLANS_UPI_UPFRONT` unset,
false), and it keeps handling the plans and any waiting plan changes. V121, V122 and V150 never need rolling back (new
tables, nullable or defaulted columns and indexes only; the old jar ignores them). After V150 the old jar's plan change
with a token already used by another change fails (500) instead of being taken: harmless, as no app sends one yet.

**Follow-up (not in this round).** An index on `subscription_payments (charge_id)` for the same-month check's refund
sum (Siddharth, database architect): small per salon today.

**API for the partner app (the app work comes after).** See the PR description (#109).

**For the plan screens (#111).** The view's `plans` also has:
- `autoPayCard`: `true` when the salon's Razorpay AutoPay pays by card (a change is one step, made in place), `false`
  for UPI or netbanking (two steps), `null` when there is no Razorpay AutoPay or Razorpay hasn't said yet (kept from
  each subscription webhook's `payment_method`, `razorpay_payment_methods`, V122).
- `dropped`: a change dropped this month with money on it, `{plan, paidRupees, paidAt, money, until}`. `money` is
  `KEPT` (the difference was paid in time, so the higher plan runs to `until`, nothing goes back), `REFUNDING` (paid
  after the change was over: refunded in full, `LATE_DIFFERENCE`) or `REFUNDED`. A replaced change's difference paid
  after it was replaced shows here too (`REFUNDING`, then `REFUNDED`). `null` otherwise, and after `until`.

- `upgradeBlocked`, `upgradesUntil`: an upgrade on a UPI or netbanking AutoPay is two steps and needs the hour
  before the cutoff for step 2, so from `upgradesUntil` (the cutoff less an hour; the cutoff itself for a card's)
  `upgradeBlocked` is `PLAN_CHANGE_TOO_CLOSE` while `changeBlocked` is still null (a downgrade may start). Otherwise
  `upgradeBlocked` is `changeBlocked` (in the trial without AutoPay: `PLAN_CHANGE_NEEDS_AUTOPAY`). `upgradesUntil` is
  null in the trial and on Pro (nothing to pay above it), and whenever `changeBlocked` is set.
- `originalExternalTransactionId`: only with `?app=play`, and only for a Razorpay AutoPay the Play Store app opened (it
  carries Google's token): the external transaction id its payments name at Google, which the app passes to Google
  when the owner changes plan there. Its own first report (`s-<subscription>`); for a subscription made by a plan
  change, or a card changed in place in the app, that change's first report (`d-<payment>`). `null` otherwise, and
  until its first payment is reported.

**Plan changes in the Play Store app (user choice billing).** `POST /plan`, `/plan/difference` and `/plan/confirm`
take `?app=play` (the answers are then the Play Store app's view). `POST /plan` from there takes
`externalTransactionToken`, the token Google gave the app for this upgrade or downgrade after Razorpay was picked on
Google's choice screen; it is kept with the change (`salon_plan_changes.app_billing_token`, V122). Google's backend
guidance says to report an upgrade or downgrade "sending the externalTransactionToken that was provided to the app for
the upgrade or downgrade transaction", with a new external transaction id, and every transaction within 24 hours
(developer.android.com/google/play/billing/alternative/backend). So the difference is reported as a new purchase
(`d-<payment>`, with that token), and once the new AutoPay is the salon's its charges name it (`p-<payment>`). A
change without a token (the website, or an older app) is reported as before. Security review of #111:
- A token is refused with 503 `IN_APP_PAYMENTS_OFF` while Google Play isn't set up (as the checkout), and with 400
  `VALIDATION_FAILED` (`details.externalTransactionToken`: "is not Google's token" or "was used already") when it was
  used already: another change's (`ux_salon_plan_changes_app_token`, V150), a salon's subscription's, or in a report to
  Google. The same token again on its own change (a tap again, step 2) is kept. A token sent without `?app=play` is
  ignored.
- A card's AutoPay changed in place in the app is the app's from then (the change's token on the subscription), so its
  later charges name the change's `d-` (an upgrade) or start a new first with that token (a downgrade: `s-<sub>`, or
  `d-<payment>` when the subscription already has its own `s-`).
- Which first a charge names: a subscription made by a plan change, or a card changed in place in the app, goes on
  from the salon's first report with its token; any other only from its own `s-` (a change dropped unfinished leaves
  the old AutoPay's charges naming their own first). Another salon's report is never named.
- Google refusing a first (`s-` or `d-`) takes the app's billing off the salon (its token cleared from the
  subscription and its changes): later charges aren't queued against a refused first; the token is never taken again.
- `POST /plan/difference` and `/plan/confirm`: at most 20 an hour per owner (each asks Razorpay about the payment),
  then 429 `TOO_MANY_REQUESTS` with `Retry-After`.

Errors keep the usual shape, `{code, message, details}`; the app shows its own words by `code`:
`409 PAYMENT_STARTING` (details `{}`, `Retry-After: 5`), `429 TOO_MANY_REQUESTS` (more than 10 plan picks an hour;
details `{}`, `Retry-After`: the seconds left), `409 PLAN_NOT_OFFERED` (details `{}`).

### Dashboard, and the salon's plan (V120; partner app "Dashboard"; always on, no switch)

**What it is.** The salon owner's Dashboard tab (second tab, the owner only): graphs of the salon's visits, busy
hours, customers, income, services and barbers, as designed in round 2 (Riya, Fatima; approved by Premanshu 16 Dec
2026, 15:45). Scenario rows: `docs/scenarios.md` section 19.

**Always on (Premanshu, 17 Dec 2026).** `DASHBOARD_ENABLED` and `DASHBOARD_DEFAULT_PLAN` are gone: the owner always
has the tab (`/salon/dashboard/status` says `enabled: true` for the owner, false for helpers and barbers; the field is
kept for the app).

**The salon's plan.** The salon's own plan, from its subscription (`PlanRules`: the trial's Pro, the plan paid for,
Start when unpaid). A salon without a subscription yet (not approved) falls back to its `salon_plans` row (V120;
nothing writes one), else Start. The plan decides only which sections are sent: Start = Visits and Busy hours; Grow
adds Your customers, Due this week and Who comes back; Pro adds Recorded income, Best services and Each barber.

| Call | Who | What it does |
| --- | --- | --- |
| `GET /salon/dashboard/status` | any salon member | `{enabled, plan}`: `enabled` true only for the owner while the setting is on (the app shows the tab then) |
| `GET /salon/dashboard?week=YYYY-MM-DD&month=YYYY-MM` | the owner (helpers and barbers: 403 `NOT_ALLOWED`) | `plan`, `readAt`, `approvedOn`, `hasAny` (false: the empty state), `default14`, and the sections below; a section the plan doesn't include is null. `week`: the Monday of the week on Visits, from 12 weeks back (or the week of approval if nearer, `visits.earliestWeek`) to this week; `month`: Best services and Each barber, this month or up to 5 back. Anything else: 400 `VALIDATION_FAILED` naming the field. At most 60 a minute per person (`DASHBOARD_READS_PER_MINUTE`), then 429 |

**What each number is** (India dates and hours, Monday to Sunday; a visit is a COMPLETED appointment, the same set as
History's "Done"; income is the booked price of its services):
- `visits`: each day's completed visits; on this week also `booked` (bookings and walk-ins kept for later that haven't
  ended, as Today's "still to come"). `closed`: a closed day or a "Closed" block (both dated), and on this week also
  the weekly off (by the hours now; none when no hours are set). The weekly hours keep no history (`salon_hours` is
  only the week as it is now), so a past week is never marked closed by today's weekly off: its days show the visits as
  they were (an open day with none shows 0). `beforeApproval`: before the first APPROVED event (`shop_events`).
- `busy`: whole visits by the hour of their start over each weekday's last 4 **open** days before this week, going
  back up to 8 weeks, never counting a weekly off, a closed day or a day before approval. `ready` once approved 4 weeks
  before this week and 100 visits on those days (`dash.waitBusy` until then). Emptiest: the open 2- to 4-hour window
  on one day with the fewest visits per hour (ties: longer, then earlier); busiest: the 2-hour window with the most;
  `even` when the emptiest isn't under half the average open hour (`BusyHours`).
- `busy.next`: the next time the emptiest window comes (`QuietTime`: `date`, `from` and `until` inside the opening hours).
  Today only until it begins; a closed day is passed over (`closedOn` names it); null while the window isn't ready or
  even, or when none comes while customers can book. `offerId`: the offer running then. Read on every call.
- `saved` (every plan): see "Saved salons".
- `registrationWaiting` (every plan): see "The business's registration". Read on every call.
- `newOnClozest` (every plan): people whose first **online** booking here that was done is in this month, and in the last
  (null in the salon's first month; then `since` is the day it was approved). Not Your customers' "new", which counts
  walk-ins too. The salon's own people and deleted accounts are left out. The names:
  `GET /salon/dashboard/new-customers?month=`, this month or the last, 30 a page.
- `customersOnClozest` (every plan): the customers of the Customers page, and how many of them booked in the app (a number
  only from 5; 0 is said), without deleted accounts and the salon's own people. A walk-in whose number has a Clozest
  account isn't counted: that would tell the salon who has one.
- `saved`, `newOnClozest` and `customersOnClozest` are read together as light reads (`people`): on the biggest salon they
  take half a second, and the one heavy place refuses other owners meanwhile.
- `GET /salon/dashboard/free-days`: today, tomorrow and `busy.next`, each with whether a start is still free (for the salon's first
  service that can be booked, as on its web page) and the link to
  share, `/salons/{id}?day=YYYY-MM-DD` (the customer app and the website open the page on that day; the backend only makes
  it). Nothing while bookings are paused or the subscription lapsed.
- `customers` (Grow): CustomerStore's customers, each counted once: new, then haven't come lately, then regulars, then
  the rest. `ready` from 10.
- `due` (Grow): each customer's last visit, due on its India end date plus the shortest non-zero come-back interval of
  its services (the reminder's own rule, VisitFollowUpStore.REMIND_AT), today to 6 days ahead, leaving out anyone with
  a booking or walk-in still to come, or in the chair now (IN_SERVICE, even past its planned end). "The next 7 days" is
  today and the 6 days after it (`CustomerFilter.DUE_DAYS`, 7 days in all). A booking left CONFIRMED after its time
  isn't "still to come". The first 4 (id as on Customers, name, service, day), the count, and how many get Clozest's reminder
  by themselves (an online customer with reminders on and that visit's reminder not sent yet). No item says whether
  that customer is reminded: it would show who turned the reminders off. "N more" opens Customers on the same people:
  `GET /salon/customers?filter=DUE` (no chip of its own; `CustomerFilter.DUE` and DashboardStore's Due share the rule,
  the days and the "still to come" statement, `CustomerStore.UPCOMING_KEYS`). That list is paged and searched like the
  chips, latest visit first, and its `counts.due` is how many are due (left out of every other list's answer). The due
  day is worked out for each customer's last visit only, by key.
- `back` (Grow): customers by the month of their first visit, back = a second visit within 60 days; the latest 3
  months whose last day + 60 days has passed. `ready` from 10 new customers in them.
- `income` (Pro): this month so far and the 5 before; `lastMonthByNowPaise`: last month from the 1st to this day and
  time (capped at its end), only once the whole of last month was after approval.
- `month` (Pro): the services by income (the top 5 by their names now, then "Other services"), and each barber's
  visits and income (removed barbers too; `from` when he was added inside that month). `ready` from 10 visits.

**Checks first.** The setting, the owner, the week's and month's form and range (not after this week or month, not
more than 12 weeks or 5 months back) are checked before anything is read or cached; only "not before the week of
approval" needs the salon's approval day.

**Fresh or cached.** This week's Visits is read on every call, so a walk-in added a moment ago shows at once. The rest
is kept 5 minutes per salon on each server (`DASHBOARD_CACHE_SALONS` salons, 5,000): busy hours, customers, due, who
comes back and income together; each month's services and barbers; each past week. Changing the week re-reads only
Visits, changing the month only services and barbers.

**Load.** All from the read copy. The customers' three statements are each one pass over the salon's completed visits,
like the Customers list (7 ms for 1,500 visits, up to a second for 60,000), at most once in 5 minutes per salon. The
rest read one salon's rows by `ix_appointments_shop_completed`, each visit's services by their key (a subquery per
visit: a plain join over 6 months scanned every salon's service rows, 3.8 s cold; now 55 ms warm for 9,400 visits).
Each server has two bulkheads, so the heavy reads never hold up the light ones: at most 1 core read at once (busy
hours, customers, due, who comes back, income: `DASHBOARD_HEAVY_READS_AT_ONCE`) and at most 5 of the rest (this week,
a past week, a month's services and barbers: `DASHBOARD_LIGHT_READS_AT_ONCE`, kept below the read copy's pool of 10,
`READ_DB_POOL_SIZE`). A salon whose core is cached is never held up by other salons' core reads. One more of either
is 503 `SERVICE_BUSY` with `Retry-After: 2`, which the apps wait out. Two calls for the same salon at once wait for one read. Nothing is written.

**Deploy.** Backend first (the app asks `/status` and shows no tab on 404 or `enabled: false`). Before this release
goes live (the Dashboard is on with it): Siddharth's (database architect) check, timing the RING and DUE queries on a
Neon branch for the largest salon and confirming (Customers 3 + heavy 2) × replicas ≤ about 1.5 × Neon read vCPUs.

### Yearly income (Pro; round 2026-12, no migration)

`GET /salon/dashboard/income-year?year=` (`SalonDashboard.incomeYear`): a calendar year's recorded income by month, from
the same statement as the Dashboard's monthly income, so the two agree. The owner, on Pro; up to 5 years back, not before
the year of approval. It counts as one of the heavy reads and is kept 5 minutes.

### Grow and Pro, stream C: loyalty, offer results, the Monday summary, priority support, own-gap Due (V140–V141; always on, no switch)

**What it is.** The Pro features and one Grow change of the Grow/Pro round (design: partner `design/plan-features`
`7479d12`; contract: `docs/grow-pro/api.md` §2, §4–§6; split: `docs/grow-pro/split.md`, stream C). Everything
follows the salon's plan in effect (`SalonFeatures`: the trial is Pro): no switch. Scenario rows:
`docs/scenarios.md` section 22.

**Loyalty (Pro).** Every 6th visit 50% off by default; the owner changes the two numbers (4–10 visits, 10–100%).
A visit counts once it is done (`LoyaltyJob`, every minute, reads the completed visits from `visit_follow_ups` and
`walk_in_follow_ups`, which get a row in the statement that completes a visit), with a priced service, one a day
(India date of its start), walk-ins only by number, only while the salon is on Pro, from the first moment it is seen
on Pro (`loyalty_settings.pro_from`). After `every − 1` counted visits the reward is earned; the next visit uses it.
At the counter (`SalonDayService.addWalkIn`) and in the customer app's booking (`BookingService.book`) it is priced
after the offers: a service's reward price is its list price less the reward's %, to the nearest rupee (half up),
never below ₹1 unless 100%; each service takes the lower of offer and reward; the reward is used when it makes one
cheaper (else `loyaltyKept: true`, the reward stays). The backend works the money out: the walk-in form's prices for
a typed number come from `POST /salon/walk-ins/prices`. A reward
priced into a visit is HELD by it under its row's lock (two walk-ins at once never share one), USED when the visit is
done, given back when it is cancelled or missed. Leaving Pro (the hourly check, or any loyalty read): nothing new
counts, earned rewards are given for 30 days from the end of the India day the plan changed (`PlanRules.proEndedAt`: the trial's
end while no paid month is recorded after it, the paid month's or the grace's end; the day it was noticed
when the subscription can't say, e.g. a paid month after the trial, or Google Play), so it is good all of its last day. Then every earned reward expires
(whenever it was earned: nobody earns off Pro): not given, not brought back if the salon comes back to Pro later, and
not given back if a booking priced with it is cancelled or missed (it is deleted; a booking that goes ahead keeps its
price). Coming back marks them in one row (`loyalty_settings.expired_before`, V245: `LoyaltyStore.onPro`, O(1), so a
big salon's booking never waits for it); every read treats them as expired (one rule: `Loyalty.shown`), and
`LoyaltyJob` deletes them with the visits that earned them, 5,000 a transaction (Siddharth's review, 18 Dec 2026).
The expiry's deletes are not undone by a rollback, on purpose. The owner can switch it off: "Loyalty off and on" below. Visits count for 12 months after the customer's last visit; their rows go then (nightly).

**Pricing on service lines.** Every booking, walk-in and day answer's service line has `pricedAs` (`OFFER`,
`LOYALTY`, `LIST`) and, on a `LOYALTY` line, `loyaltyPercent` (read from the reward the visit holds or used, on every
read). A `LOYALTY` line keeps
its list price with no offer, so V140 changes V37's check to "an offer always with its list price". The app never
computes a reward price: it sums the prices `POST /salon/walk-ins/prices` gives for `expectedPricePaise`.

**Did my offer work? (Pro).** On an ended offer: completed visits in the hours it actually ran (from publishing,
until ended early), and `usual`: the same hours moved back by the number of days it ran; `usual` is null when the
salon wasn't approved for the whole earlier period.

**The Monday summary (Pro).** `SALON_WEEK_SUMMARY`, Mondays from 8:00 India time (the morning summary's window), to
the owner unless switched off (`weekly`): last week's visits, the week before's, recorded income (rupees) and new
customers, with the Dashboard's own definitions; not sent when there were no visits last week; once per salon per
Monday. It opens `/salon/dashboard` (the partner app opens only `/salon/...` links).

**Priority support (Pro).** Tickets from someone (owner, helper, barber) of a Pro salon are tagged `pro` when made
(the helpdesk asks `common/context/ProSalons`); the admin list takes `?pro=true`. "Call me back": the owner of a Pro
salon asks once (a ticket "Call me back" with their sign-in number), one waiting at a time, until support marks it
called. `inCallHours`: asked from 10 AM to 7 PM India time (no hour is promised).

**Due lists, own gap (Grow).** The Dashboard's "Due this week" and the Customers "Due" chip use the customer's own
usual gap on Grow and Pro (3+ visit days: the median of the last up to 5 gaps, 7–180 days; `VisitFollowUpStore.ownGapAt`,
as their come-back reminder), else the services' days (`CustomerStore.DUE_ON`, one rule for both lists). Due's
`auto` is always 0 since 23 Dec 2026: any number would show who stopped the salon, or whose number has an account.

| Call | Who | What it does |
| --- | --- | --- |
| `GET /salon/loyalty` | owner, helpers | `{available, every, percent, proFrom, rewards, rewardsNext}`; not on Pro: `available: false`, the rest null |
| `PUT /salon/loyalty` `{every, percent}` | owner, Pro | 400 `VALIDATION_FAILED` (`details.every` / `details.percent`), 403 `OWNER_ONLY`, 409 `PLAN_FEATURE`; answers as GET |
| `GET /salon/loyalty/rewards?afterAt=&afterId=` | owner, helpers | the next 30 rewards given (`{rewards, rewardsNext}`) |
| `POST /salon/loyalty/number` `{phone}` | walk-in access | `{available, count, every, percent, reward}`: `count` = counted visits since the last reward; within 30 days after Pro only `reward` |
| `GET /salon/offers/{id}/result` | owner, helpers, Pro | `{visits, usual}`; 409 `WRONG_STATUS` while it runs, 404 `OFFER_NOT_FOUND` |
| `GET /salon/offers/results?ids=a,b,…` | owner, helpers, Pro | up to 30 at once for the offers list: `{results: [{offerId, visits, usual}]}`, running or unknown ones left out |
| `POST /salon/walk-ins/prices` `{phone, at}` | walk-in access | every service priced for the number, the reward where lower (`pricedAs`), and `reward` |
| `GET /salon/customers/{id}/loyalty` | owner, helpers, Pro | `{countsForLoyalty, count, every, percent, reward, given}` (409 `PLAN_FEATURE`, 404 `CUSTOMER_NOT_FOUND`) |
| `GET`/`PUT /salon/summaries` | any salon member | gains `weekly` (a Pro owner's; null otherwise; 403 `OWNER_ONLY`, 409 `PLAN_FEATURE`) |
| `POST /help/callback` `{}` | owner, Pro | 201 `{askedAt, phone, inCallHours}`; 409 `CALLBACK_WAITING` (details: the waiting one), 403 `OWNER_ONLY`, 409 `PLAN_FEATURE` |
| `GET /help/callback` | signed in | the waiting call-back, or empty |
| `GET /admin/tickets?pro=true` | support | only tickets from Pro salons; every summary has `pro`, `callbackAt`, `callbackDoneAt` |
| `POST /admin/tickets/{id}/called` | support who may open it | marks the call-back done (409 `WRONG_STATUS` if it isn't one waiting) |
| `GET /admin/tickets` | support | Pro salons' tickets first on every page, then newest activity; next page `before`, `beforeId`, `beforePro` (the last one's `lastMessageAt`, `id`, `pro`; `beforePro` optional) |
| `GET /admin/tickets/{id}/shop-plan` | support (tickets they hold), super admins | the ticket person's salon: plan, price (in the free trial: its AutoPay's price, else 0), `autoPayFailed` (the owner's screen's: a payment failed or Google Play is retrying one), state, trial/paid until, AutoPay ON/STOP_PENDING/OFF, Razorpay or Google Play, last payment's date and status (no other amounts, no ids) |
| `POST /admin/tickets/{id}/no-answer` | support who may open it | a call-back rang and not answered: counted (`attempts`, `lastAttemptAt` in the waiting list), still waiting |
| `GET /admin/tickets/callbacks?afterDue=&afterId=` | support (their own), super admins | call-backs waiting, oldest due first, 200 a page (next: the last row's `dueAt` and `ticketId`): `[{ticketId, number, status, askedAt, dueAt, overdue, shopId, salonName, phone, requester, assigneeId, assigneeName}]` |
| `POST /bookings` `{…, expectedPricePaise}` | customer | optional; a different total is 409 `PRICE_CHANGED` (`details.pricePaise`) |
| `POST /admin/shops/{id}/subscription/stop-autopay` `{reason}` | super admins | stops AutoPay (Razorpay cancelled after the commit), timeline note; 409 `NO_AUTOPAY` / `SUBSCRIPTION_NOT_STARTED` |
| `POST /admin/shops/{id}/subscription/check-payment` | super admins | `{paidInvoices, applied: [{paymentId, periodEnd, result}], subscription}`: a charge whose webhook was lost is applied |
| `GET /admin/subscriptions/refunds/failing`, `GET /admin/subscriptions/waiting` | super admins | refunds not going through (failed, or 3 tries) and the alert's counts `{failingRefunds, cancelsStuck, byHand}` |
| `POST /admin/subscriptions/refunds/{paymentId}/settled` `{note}` | super admins | 204: paid back by hand (a minus ledger row, `by_hand`); 409 `NOT_FAILING`, `REFUND_IN_PROGRESS`, `REFUND_AT_RAZORPAY` ("Razorpay already has a refund of this payment (…): nothing more to do, it leaves this list by itself": the next try, 10 minutes on, finds Razorpay's refunds covering it and clears it; a part refund there: "Razorpay already has a refund of ₹X of this payment's ₹Y (…): don't pay it back by hand. Refund the remaining ₹Z in Razorpay's dashboard…", `details.paidElsewherePaise`, `remainingPaise`). The failing list shows a part-paid one with `paidElsewherePaise`, `remainingPaise` and `todo` (V247) |
| `GET /admin/subscriptions/by-hand` | super admins | Deepak's 1 (V246): every payment item only a person can finish, oldest first: `[{kind, refId, shopId, shopName, status, since, detail, todo, actions}]`. Kinds: `CAPTURE_FAILED`, `PLAY_ORDER_REFUND_FAILED` (payment_follow_ups FAILED), `PLAY_REFUND_REPORT` (FAILED/REFUSED), `PLAY_REPORT` (REFUSED, NO_STATE: the salon's PIN code has no state, LATE: pending over 20 hours), `CHARGE_NO_SALON`, `CHARGE_GONE_SHOP_UNKNOWN`, `CHARGE_CLOSED_NO_PAYMENT`, `PLAY_DROP_NO_REASON`; `todo` says what to do; `actions` `DONE`, plus `RESEND` for Play reports |
| `POST /admin/subscriptions/by-hand/{kind}/{refId}/done` `{note}` | super admins | 204: off the list, on the salon's timeline; 400 `VALIDATION_FAILED` (3–200 characters), 404 `NOT_WAITING` |
| `POST /admin/subscriptions/by-hand/{kind}/{refId}/resend` | super admins | 204: a Play report sent again (PENDING, due now, tries from 0; a payment report with the state of the salon's PIN code now); 404 `NOT_WAITING`, 409 `NOT_RESENDABLE`, `PIN_HAS_NO_STATE` |

**Under load.** The counter's lookup and pricing are a few indexed reads of one customer's rows; the reward's row is
the only lock. `LoyaltyJob` runs on one server at a time (job lease), reads completed visits by an index on
`completed_at` (V140, V141), 500 a batch keyset by (completed, id), up to a minute ago so a completion still
committing is never passed by; the plan of each salon is read once a round. The hourly check reads only the salons on
Pro. Lock order on loyalty's tables, every path: settings, then rewards, then visits; the nightly delete takes its
rows FOR UPDATE SKIP LOCKED and runs in the same round after the expiry, so none of them can deadlock. The Monday summary finds salons through the index of visits by start, once per Monday (then `salon_summary_done`).
The Due lists' own gap is a few indexed reads per customer inside the bulkheads (2 Customers lists and 1 heavy
Dashboard read at once per server: Siddharth, 17 Dec 2026).

**Database (V140, V141).** New tables `loyalty_settings`, `loyalty_visits`, `loyalty_rewards`, `loyalty_marks`;
`salon_summary_sent`/`done` kind gains `WEEKLY`, `salon_summary_settings.weekly` (default on); `tickets.pro`,
`callback_at`, `callback_done_at`; V37's check relaxed (NOT VALID, then validated). V141 builds three indexes
CONCURRENTLY. No new setting or secret.

### Loyalty off and on (V325, V326; deploy the backend first; old apps keep working)

Every 6th visit 50% off is the salon's own money, so its owner can switch it off, and on again (`PUT /salon/loyalty/switch`, Pro and
the trial; helpers read it). Off is what leaving Pro always was: nothing new counts, an earned reward is good for 30 days, then it ends.

- **Its own field, asked before the plan** (`loyalty_settings.off_from`, `off_until`; `Loyalty.standing`). No plan change switches it on or
  starts new 30 days: `pro_until` is the one start of them, whatever ended loyalty first. A second tap changes nothing.
- **Whole days.** `pro_until` is the India midnight that closes the day: switched off (or left Pro) on 27 December, a reward is good until
  26 January, all day. Every answer has that day (`lastDay`, `rewardLastDay`); an app never works it out from a moment.
- **Visits stand still.** One done while it is off never counts, also when it is read after "on"; one whose services were over before the tap
  counts, also when the automatic end notes it later (`Done.doneAt`). On again within the 30 days: rewards are normal again. After them: they
  are gone, with the visits that earned them, as after a return to Pro. `countedSince` is null when older visits go on.
- **Never a day on which she can't use it.** Where no booking can be made until the last day (the salon isn't paid, has no number, is paused that
  long; or her own booking is), the answers have no reward at all, and `rewardLastDay` is null (`Loyalty.canUse`).
- **A booking made with a reward keeps its price**, whenever the visit is. Cancelled before the last day is over, the reward comes back. After it: only
  when **the salon** cancelled (an online booking, or one made by phone that it took off or moved), and then for 30 more days (`loyalty_rewards.good_until`), also if loyalty is on again by then. One rule in SQL
  for the cancel's trigger and for Java: `loyalty_return`, `loyalty_reward_end`.
- **`BOOKING_LOYALTY_ENDS`** (`LoyaltyEndsJob`): each app customer with an earned reward is told its last day, once each time loyalty
  ends (`ends_told_at` before this end: not told of it yet; a reward with a day of its own, `good_until`, once), but the same reward never again within 7 days, however often the
  owner taps the switch (the screens have the true day at once; if it is still off after them, she is told the new one), from 10 AM the next day, also when Pro or the trial ends. Not told: whoever has it in a booking (told if it comes back),
  whoever stopped that salon's messages, anybody once loyalty is on again; asked again just before it goes (`SalonStopCheck`). It waits
  while customers can't book there, and in or after a trial nobody has paid for, if the salon would be hidden within 10 days: with more days left she can still use it. Once a
  payment for Start or Grow is in (AutoPay's first charge on its way isn't one) it goes, if the reward is still good; for Pro, or without any, never.
  Not told either: a customer whose own online booking is paused beyond the last day. At most `LOYALTY_MESSAGES_PER_ROUND` (600) wait at a time, after messages about bookings; one that missed the day goes at 10 AM.
  Walk-ins can't be reached: the owner tells them.

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /salon/loyalty` | also `off`, `lastDay`, `lastDayIfOff`; while off `available` is false, with the rule and the rewards given | partner app: the switch and its sheet |
| `PUT /salon/loyalty/switch` `{on, every, percent}` | new; answers as GET. 400 `VALIDATION_FAILED`, 403 `OWNER_ONLY`, 409 `PLAN_FEATURE` | the numbers only with `on: true` |
| `PUT /salon/loyalty` while off | 409 `LOYALTY_OFF`, nothing saved | read the screen again |
| `POST /salon/walk-ins/prices` | `phone` may be left out; also `loyaltyCounts` | one call with and without a number; "this visit counts" only when true |
| `POST /salon/loyalty/number`, `GET /salon/customers/{id}/loyalty` | `reward.lastDay`; the second answers 200 with `off: true` while off | - |
| `GET /salons/{id}` `myReward`, `GET /salons/{id}/availability` `reward` | also `lastDay`, left out without one | customer app: "Book in the app by …" |
| `GET /salons/{id}/availability` | also `loyaltyEnded`, for 90 days | customer app: its two lines |
| every booking | also `rewardLastDay` | customer app: the cancel sheet |

**Known gaps.** The salon cancels ON the reward's last day: only the rest of that day is left. No message says that a reward is back for 30 days.
After a trial that ends unpaid the salon's page still names the last day for its 3 days of grace: she can book then. A reward earned in the app is not found at the counter by the number: a number said
aloud is no proof of who it is, and an answer for any number would tell a barber who has an account here. It would take her own yes (as the start
code of a booking) and a word to her when it is used. Switched off, on and off again within the minute or two before a visit is read: only the last time is known.

**Rollback.** An older server doesn't know the switch: a switched-off salon on Pro counts again at its next booking or walk-in. Before going back,
`SELECT shop_id FROM loyalty_settings WHERE off_from IS NOT NULL AND off_until IS NULL;` and tell those owners. Forward again it is off as before, and
the hourly check starts its 30 days anew.

### A booking that reached no phone (V327; deploy the backend first; no change for today's apps)

A customer books, comes, and nobody there knew: she never comes back. So our team is told at once and calls the salon (`BookingAlerts`).

- **When it is known.** Each new or moved online booking writes its salon messages (the owner, helpers, its barber) and one row in `booking_alerts`
  that names them. `BookingAlertJob` (every 10 seconds, one server) asks what became of them. One phone got it: the row is deleted. Every message
  ended and none arrived: missed, `NO_PHONE` (no device: alerts switched off in the app, signed out, never switched on, a new phone, the app
  removed), usually within 15 seconds of the booking. Refused, or not even tried because our own sending is behind, for 2 minutes: `NOT_SENT`; we go on trying
  (up to about 21 minutes), and it leaves the list by itself when a try arrives.
- **What nobody can see from here.** The push service said yes, and nobody noticed: a silent phone, a phone that is off or without internet
  (Google keeps the message 6 hours), our notifications switched off in Android's own settings after they were on in the app, a battery saver that holds them back. Until
  that is known better, our team looks at the first 20 bookings by hand.
- **Off the list** when somebody of the salon has the booking on a screen (`GET /salon/day` of its date or `/salon/upcoming`, also only what
  changed: today's app asks only while that screen is open), when our team ticks "Called", when a try arrives, or when the booking doesn't wait any more.
- **Told** on the admin website's browsers once a booking (`BookingAlertTeamWork`), from 8 AM to 10 PM, at night an hour before the booking at
  the latest, **and once more an hour before the booking** while nobody has called (`BookingAlerts.rang`; not when it rang less than 15 minutes before that); and by
  email to the super admins the same, at most every 10 minutes: the notification uses the same push services, and reaches nobody while no browser of our
  team has it on. Never a number in either.
- **No flood, and no silence.** 3 salons refused within an hour, or 10 salons of any kind that are more than a quarter of that hour's bookings: one message
  ("Most likely our side"), again after 3 hours; the list has all of them. A visit less than 2 hours away rings by itself all the same, and is mailed. What the one message
  covered isn't remembered as told (`TeamWork.Item.later`): it rings by itself once the trouble is over.
- **Nobody at the salon answers:** the card has the customer's first name, and from 3 hours before the visit our team can see her number
  (`/{bookingId}/customer-number`), to tell her not to set out. 30 an hour and `CUSTOMER_NUMBERS_PER_DAY` (60) in 24 hours a person; more than 10 in 24 hours are an email to the
  super admins (on a day when no message arrives, every booking is on this list). Each look is in the team's change log (`CUSTOMER_NUMBER_SHOWN`, no name or number) and
  in the booking's history.
- **No strike.** A booking nobody at the salon knew of when it began (`BookingAlertStore.notKnown`: found missing, and no phone, no screen and no call before its
  start) counts neither as missed nor as cancelled late, and she is told so. One whose message we haven't followed up yet counts as any.

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /admin/unreached-bookings` | new; 403 `SUPPORT_ONLY` for field agents | admin website: at the top of the first page, a salon's bookings together |
| `POST /admin/unreached-bookings/called` `{bookingIds}` | new; answers the list | the ids on the screen |
| `POST /admin/unreached-bookings/{bookingId}/customer-number` | new: `{name, phone}`; 409 `TOO_EARLY` (`from`), `NOT_WAITING`; 429 | "Nobody answers", on a tap |

**Under load.** One small insert with a booking; the job reads 500 at a time through a partial index and the messages by their key. A day's whole
answer costs one more small read. Rows go after 45 days. **Rollback:** nothing to do before it; an older server doesn't write the table. **Forward again:**
`DELETE FROM booking_alerts WHERE NOT decided;`, else our team is sent to call about old bookings.

### Booked by phone (V328 to V330; deploy the backend first; old apps keep working)

People phone, now that every salon shows a number. The salon writes the time down (`POST /salon/walk-ins` with `byPhone: true`), and it is gone online.

- **It is a walk-in kept for a later day** (`kind` `WALK_IN`, `appointments.by_phone`): the same Start without a code, missed by itself after 10 minutes, give to
  somebody else, money, Dashboard, loyalty with a number, Customers. Only new: any day customers can book online (their notice isn't asked of the salon), a name
  is needed, quarter hours, and `customerPhone` for the owner and helpers while it is ahead.
- **Never over anything.** As an online booking: the person's row is locked, their hours are checked against the setup of that moment, and the
  database's no-overlap rule has the last word, so of two at the same moment one is refused (409 `BARBER_BUSY`). It never moves anybody.
- **Taken off in one tap** (`/cancel`): the time is free at once; no message, no strike, and the name and number go with it.
- **No message to the caller.** After the visit only what a walk-in with that number gets today: one WhatsApp thank-you if they said yes to it at that salon
  before, and the question for stars in the app if the number has an account. The barber isn't told either: it stands on his day.
- **Privacy: as a walk-in's.** The number goes 12 months after the last visit there; when nobody came, the night after that day, though it may have been written down a
  month before (`WalkInContactPurgeJob` finds these by their day). A call that isn't a visit doesn't make the older visits' number stay longer.

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /salon/walk-ins/times?services=&date=` | new: each person's free quarter hours, and the last day there is | partner app: day, then time and person |
| `POST /salon/walk-ins` | also `byPhone`; then `startAt` and `name` are needed; 400 `OUTSIDE_WINDOW` | partner app |
| `GET`, `POST /salon/walk-ins/prices` | `at` may be on another day | the price for that time |
| every appointment of the salon | also `byPhone`; `customerPhone` also for these | "Booked by phone"; the number to call |

**Rollback:** an older server reads them as walk-ins kept for later: started, cancelled and missed as before. The salon app's new screens fail on it (it refuses
`byPhone`): the app goes back first. Away for more than 3 days: the numbers of callers who didn't come in those days stay for 12 months instead of a night: the statement is at G9 ("Database changes").

### 30 more free days, and what Clozest brought (V331; deploy the backend first; no change for today's apps)

- **`FreeDays`: a super admin gives a salon 30 more free days**, once (the table's key, also for two at the same moment), with a reason. Meant for
  one that Clozest brought no new customer; for another only with a second reason. The number shown is the one on the owner's Dashboard, for all time: people whose first
  online booking there was done, those who work there left out.
- It moves the trial's end and nothing else; all that hangs on it follows: Pro's features, the messages before the end (they start again for the new
  one), being hidden. A trial that is over gets 30 full days from now, and a hidden salon is found again at once.
- **Only while no money is moving for that salon** (Neha, 27 Dec). Refused with the reason (`blocked`): AutoPay is on, also when its last charge failed (`AUTOPAY_ON`:
  our team stops it first with its own button; this tool stops nothing), its stop isn't confirmed by Razorpay (`AUTOPAY_STOPPING`), a payment is due or not counted by us yet
  (`PAYMENT_ON_ITS_WAY`), a payment screen is being made or was opened in the last 70 minutes, as long as it can be approved (`PAYMENT_SCREEN_OPEN`), a plan change waits
  (`PLAN_CHANGE_WAITING`), Google Play runs (`GOOGLE_PLAY_ON`) or told us of a payment that isn't finished (`GOOGLE_PLAY_PENDING`), it paid already (`ALREADY_PAID`), it is closed (`SALON_CLOSED`).
- **Razorpay is asked first**, with nothing locked: the paid invoices and the status of its subscription, and of the ones stopped before (the newest 20), as a payment
  made just before a stop is told after it. We look at the salon, let go, ask, then lock its row and look again (as the checkout does): whatever came in between, a payment, a tap of the
  owner, a second click, is seen, and the days are refused with its reason or 409 `TRY_AGAIN`. No answer, or all answers together longer than 10 seconds: 503
  `PAYMENTS_UNAVAILABLE`, nothing given. An uncounted payment is said before `AUTOPAY_ON`, so that nobody stops an AutoPay that has just paid.
- **A subscription Razorpay doesn't know** (made while the test keys were set) would block the days for ever. 409 `NOT_AT_RAZORPAY` names it: somebody searches for it in Razorpay's
  dashboard, in live mode. Not there: it can't take money; its id is sent back (`notAtRazorpay`), and goes on the timeline. There: don't give the days, ask a developer.
- **Why nobody is counted:** the answer also has what became of all online bookings (`bookings`: made, came, missed, of them never started, cancelled by the salon or the customer, to
  come). An owner who never taps Start has 0 new customers however many came. It refuses nothing: our team asks him first.
- **"Check payment again" finds a payment of a stopped AutoPay too** (`SubscriptionService.checkPayments`), so a payment whose message was lost is counted, whoever stopped AutoPay
  meanwhile. 409 `NO_AUTOPAY` only for a salon that never had one.
- **The day the owner is told after a stop** (by us, by Razorpay or in his UPI app) is the last one customers find his salon, 3 days after the trial's or the month's end; hidden already,
  the message says that instead.
- **A payment that arrives all the same** (made just before and told late, or on Google Play's own screen, which we can't close) counts as always and is never given back by
  itself. It is at once on Payments, By hand (`PAID_FOR_FREE_DAYS`: how much, when, free until when, what to do) and in an email to the super admins
  (`SubscriptionService.paidForFreeDays`). One made less than 3 days before the free days end is for the time after them. A charge Razorpay makes after a stop is refunded by
  itself, as before.
- On the salon's timeline: who, both reasons, the number. A subscription being made at that very moment loses its mark and is cancelled, never offered with the old day.
- **The messages before the trial ends** begin with "4 people booked you on Clozest for the first time." (`{came}` in the texts; nothing at 0): a week before for
  owners without AutoPay, 3 days before AutoPay's first payment for the others.

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET`, `POST /admin/shops/{id}/subscription/free-days` | new; super admins | admin website: on a salon's page |
| `SUBSCRIPTION_FREE_DAYS` | new message to the owner | none |

**Rollback:** nothing to do; the trial keeps its new end. An older server doesn't know the new kind on By hand: such an item isn't on its list (the email has it).

### Security alerts and JSON logs (H3 and M7 of the pre-launch audit; no migration, no app change)

Before this, nothing would have told us about a break-in: every log line was plain text tagged `info`, and a copied
sign-in or a support login misused went only to a log line or a table. Now:

**JSON logs.** Every line the backend writes is one JSON object on one line (`JsonLogFormat`, set by
`logging.structured.format.console`), the shape Railway reads as structured logs:
`{"time":"…","level":"warn","logger":"in.apnidukan.auth.service.AuthService","message":"…","requestId":"3f9c0a7d12e4b6a1","thread":"…"}`.
- `level` uses Railway's words (`debug`, `info`, `warn`, `error`), so Railway's log search and monitors can filter on
  it: `@level:error`, `@level:warn`.
- `requestId` is on every line written while serving one request (`RequestIdFilter`, right after the edge check); the
  same id comes back in the reply's `X-Request-Id` header, so one failing call's lines can be found together. It is
  made by the server, never taken from the caller. Jobs and background tasks have none.
- `error` holds the exception and its stack trace, on the same line. Line breaks and quotes in a message are escaped,
  so nothing inside a message can forge a line.
- The messages themselves are unchanged. What a line may contain is decided where it is logged: never phone numbers,
  tokens, secrets or request bodies (numbers are logged as user ids, or masked as `******2345` in the security log).

**Emails to the super admins** (`SecurityAlerts`, through `TeamEmails`, the channel the licence AI check uses: every
super admin with a verified email). Subjects start "Clozest security: ", so an inbox rule can file them.

| What happens | Email | Where |
|---|---|---|
| An admin passes the admin website's email step (an admin sign-in) | "Prem (super admin) signed in to the admin website", with the time | `AuthService.verifyAdminCode` |
| Someone is put on the team | "an admin was added": who did it, who, their role | `AdminTeamService.add` |
| A member's role or designation, phone number or email changes | "an admin's access was changed": what changed (e.g. "role support → super admin", "phone number changed"), never the old or new values. A rename or pincodes alone send nothing | `AdminTeamService.edit` |
| Someone is taken off the team | "an admin was removed", with the role they had | `AdminTeamService.remove` |
| A copied refresh token comes back (stolen-sign-in detection; every session of that account was just ended) | "a team member's sign-in was copied" (name and role) or "a sign-in was copied" (an account not on the team: its account id only) | `AuthService.refresh` |
| One support person passes 20 walk-in number lookups within an hour (the limit stays 30) | "many walk-in number lookups by …", once for that hour | `SalonSupportService.lookUpWalkInNumber` |
| One support person deletes 3 walk-in numbers within an hour (a delete can't be undone) | "walk-in numbers deleted in a burst by …", once for that hour | `SalonSupportService.deleteWalkInNumber` |

- **No phone numbers in any alert.** The texts name people by name and role; someone outside the team by account id.
  As a second guard, any run of 10 or more digits standing alone (with spaces or a +91, however written) is replaced
  by "(number hidden)" before sending; ids stay whole. No email addresses, salons or tokens either.
- **A flood can't fill the inbox:** at most 20 emails an hour of an admin sign-in or a team change, and 10 of each other
  kind, counted in Redis across servers (each server counts on its own while Redis doesn't answer). Each kind has its
  own allowance, so a flood of one can't hide another. Past it, the alert is only the log line.
- **Every alert is also a log line:** `Security alert KIND: emailing the super admins` (warn), or `…: not emailed,
  over N emails an hour of this kind` (warn), or `…: the email reached no super admin` (error). Railway monitors can
  watch these even when email fails.
- **Sent after the change is saved** (none if it rolls back), in the background: a slow email provider never slows a
  sign-in. The walk-in counts are kept in Redis (`rl:alert-walk-in-lookups:<id>`, `rl:alert-walk-in-deletes:<id>`, an
  hour from the first); while Redis doesn't answer there is no lookup alert (lookups are refused then anyway) and no
  delete alert (each delete is still in `admin_events`).
- **Nobody gets them** when no super admin has a verified email: the licence checks' usage on the admin website already
  counts the super admins the team's emails reach (`alertRecipients`), and the log line says so.

**Health check for an outside uptime monitor:** the existing `GET /actuator/health` (no token; `{"status":"UP"}` only,
no database or other details, cached 10 s). Through `https://api.clozest.in/actuator/health` it shows the backend and
its database answering; pair it with `https://api.clozest.in/api/v1/auth/me` expecting 401, which also proves the
Cloudflare edge check works (the health path skips it).

**For DevOps on Railway (with the founder's OK; not done by this change):**
1. **Railway has no alerts on log lines** (Imran): the logs go through Railway's log drain (Locomotive) to a service
   that can alert on them, Better Stack or Axiom, with 90 days or more of retention; the alerts (`@level:error`
   1 or more in 5 minutes, `"Security alert"`, the payment items for a person: Refunds failing and By hand, part-paid
   refunds, Razorpay's refusals, late in-app reports to Google, kirana refunds and payouts, and the rest) are listed
   in `docs/release/2026-12-18.md` §5b, each string as the code logs it.
2. Monitors for 5xx replies, CPU and memory, as the audit's H3 (b) says.
3. An uptime check (Better Stack's, UptimeRobot and the like) on the two addresses above, every minute.
4. Keep logs past Railway's 7 days if the plan allows (DPDP breach reporting needs to look back).

### The Play review number (G1 of the Play launch plan; V160–V161, no app change)

Google's reviewer must be able to sign in for the whole review (the first can take a week), but OTP test mode lasts
8 hours at most. So one **Play review number** signs in with a **fixed code**, no SMS (`PlayReviewNumber`):
- **Off unless both are set** on the backend in Railway: `PLAY_REVIEW_PHONE` (a 10-digit number the company holds) and
  `PLAY_REVIEW_CODE` (6 digits; a secret: the founder pastes it into Railway and into Play Console only). One without
  the other, a code that isn't 6 digits, or an easy one (111111, 123456, 654321…): the server refuses to start; so
  does a number that a real (not test) account already has (pick a spare SIM no one signed up with). Take
  both off after approval: the number then gets no fixed code, and whoever is signed in with it is signed out at the
  next refresh (within 15 minutes).
- **No SMS** is ever sent to it. The fixed code works for sign-in and for the salon's edit code; never for account
  recovery, deletion, an email or the admin website.
- **Only its own test account:** the account is made as a test account (kept out of analytics; its salon may end its
  own trial). The code is refused (400 `WRONG_CODE`) for an account that is a real one or an admin, or that is a member
  of any salon whose owner isn't a test account, at sign-in and at every refresh (401 then). It stays signed in across
  days without test mode.
- **Bookings at test salons only:** in the customer app the review account can book only at a salon whose owner is a
  test account (the review salon); anywhere else 409 `REVIEW_TEST_SALONS_ONLY`, nothing booked
  (`ReviewAccounts`, checked in `BookingService.book`).
- **Rate-limited:** 10 code tries an hour for the number, right or wrong (429 with Retry-After; 503 while Redis doesn't
  answer), on top of the per-network limits. The 11th try emails the super admins ("the Play review code is being
  guessed").
- **Every sign-in** is in the security log, in `admin_events` (`PLAY_REVIEW_SIGN_IN`, with the device name: letters,
  digits and spaces only, at most 40) and emailed to the super admins ("the Play review number signed in"; no number,
  no code).
- **No shop is ever handed over** to the review number, a test phone or a test account (409 `HANDOVER_NOT_ALLOWED`).

**Setting it up before sending the apps for review (Karthik's 6a):**
1. Founder: Railway → the backend → Variables: `PLAY_REVIEW_PHONE` and `PLAY_REVIEW_CODE` (a code of his choice, not
   easy), then Deploy.
2. Sign in once in the partner app with that number and code, register "Clozest Review Salon", add services and hours,
   and Submit; the field team or a super admin approves it (G7). Add a name and a verified email the company owns, so
   the reviewer meets no sign-up step. The customer app uses the same account (any account can book).
3. Play Console → App content → App access → "All or some functionality is restricted", for each app: phone
   `+91 <PLAY_REVIEW_PHONE>`, and in "Any other instructions": "Sign in with this phone number and the code
   <PLAY_REVIEW_CODE>. It is a review account: no SMS is sent, type the code on the code screen. The salon 'Clozest
   Review Salon' is approved. Subscription: You › Subscription › Pay opens Google's choice screen."
4. After approval: take both variables off and Deploy.

### Cloudflare in front of the API; the apps' own addresses (no migration; partner and customer apps)

**The apps' own addresses.** The Play Store apps' screens are files inside the app, shown under an address of their
own (Capacitor's `hostname`). That address is what CORS, Turnstile, R2 and Razorpay's checkout see; the app never
loads it from the internet. It used to be clozest.in and partner.clozest.in, the same as the websites, which are now
static pages on Cloudflare Pages; the apps now have their own:
- **`app.clozest.in`** (customer): no DNS record, on purpose (nothing needs a page there).
- **`partner-app.clozest.in`** (partner): a DNS record pointing at the static partner site (a Pages custom domain), only
  because Razorpay accepts payments only from a website registered with it, and reviews that site's pages. Delete the
  record together with that Pages domain, never one without the other (a leftover record could be claimed by someone
  else's Pages project).
Both are ours (under clozest.in). Links people share and tap (`https://clozest.in/salons/...`,
`https://partner.clozest.in/...`) are unchanged: Android opens them in the app once the static sites serve
`/.well-known/assetlinks.json`. Without `X-Clozest-Client`, the new addresses still count as the apps
(`ActivityMarks.side`, `PolicyConsents.sideOf`).

**The edge secret (`EdgeSecretFilter`).** With Cloudflare's proxy in front of api.clozest.in, Railway's own address
still answers anyone, skipping Cloudflare. Cloudflare adds a secret header (`X-Clozest-Edge`) to every request it
passes on, and the backend refuses anything without it, first of all filters (the request-size check comes right
after), so a refused request costs no database or Redis work.
- **The refusal is 503 `SERVICE_BUSY` with `Retry-After: 30`,** never 401/403 (the apps end the session on a refused
  token refresh). It carries the CORS headers for an allowed app address, and browsers' CORS preflights pass the
  check (no data, no database), so the apps read SERVICE_BUSY, keep the session and wait as asked. It closes the
  connection afterwards (Tomcat still reads a refused body up to `server.tomcat.max-swallow-size` first, as for any
  refused upload).
- **The caller's IP:** `CLIENT_IP_HEADER` stays `X-Forwarded-For` (the only value production accepts). A request that
  carried the right secret is read from `CF-Connecting-IP` instead, for that request only (`ClientAddress`), so the
  sign-in limits and the security log name the real caller at every step, and nobody calling Railway directly can
  choose their IP.
- **Two values while changing it:** `EDGE_SECRET=new,old`. **Report only:** `EDGE_ENFORCE=false` refuses nothing.
  In both modes, requests without the header or with a wrong value are logged at most once a minute with counts
  ("Requests without X-Clozest-Edge so far: …").
- Railway's health check (`GET /actuator/health`) always passes; its answer is cached 10 s, so a flood of it costs no
  database work.
- The support-email Worker sends the header itself (its own `EDGE_SECRET` secret; one value, never `new,old`).

**Before step 1, check every caller uses `https://api.clozest.in`** (never `…up.railway.app`, which answers 503 from
step 6): the `VITE_API_URL` variable of the customer, partner and admin repos (GitHub → Settings → Secrets and
variables → Actions → Variables; the admin also on Railway), Razorpay's and RazorpayX's webhook URLs (Dashboard →
Accounts & Settings → Webhooks), the Google Play Pub/Sub push subscription's endpoint (Google Cloud → Pub/Sub →
Subscriptions), the Worker's `HELPDESK_URL`, and `CLIENT_IP_HEADER=X-Forwarded-For` on Railway. Set api.clozest.in's
DNS record TTL to Auto.

**Making the secret (Windows cmd):**
`powershell -NoProfile -Command "$b=New-Object byte[] 32;[Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b);-join($b|ForEach-Object{$_.ToString('x2')})"`
Keep it only in Cloudflare's rule, Railway and the Worker.

**Switching on, in this order** (each step can be undone; the undo is written under it). After every Railway Deploy,
wait until the new deployment shows **Active** before the next action.
1. **Deploy this backend.** Nothing changes while `EDGE_SECRET` is empty.
   *Undo:* Railway → Deployments → the previous deployment → Redeploy.
2. **The apps' new addresses** (before installing the new test APKs):
   - Railway `CORS_ALLOWED_ORIGINS`: add `https://app.clozest.in,https://partner-app.clozest.in` to the existing values
     (Deploy). The old `https://clozest.in,https://partner.clozest.in` can go once testers have uninstalled the old APKs.
   - R2: R2 object storage → the bucket → Settings → CORS Policy → JSON: add both new addresses, with `https://`.
   - Turnstile: the widget → Settings → Hostname Management. If `clozest.in` is listed, its subdomains are already
     covered; otherwise add `app.clozest.in` and `partner-app.clozest.in`.
   - **Razorpay, days ahead:** point `partner-app.clozest.in` at the static partner site (Pages → the project →
     Custom domains), with the About, Contact, Pricing, Terms, Privacy and Refund pages reachable from it. Then
     Dashboard → Account & Settings → Business website detail → Add additional website/app details: the address, a
     reason (at least 50 words: "the Clozest Partner Android app's in-app checkout runs under this address; the site
     shows our pricing and policies…"), the pages' links and a sample invoice; "login needed to pay": No (the site has
     no sign-in; if Razorpay asks to see the payment, offer a Play testing-track invite). Razorpay allows extra
     websites only for some business categories (at most 5) and adds a subdomain through its Support Team: if the
     button isn't there, raise a support ticket asking to add `partner-app.clozest.in` to the account's websites.
     Wait for approval before releasing the partner app.
   - The checkout's logo: `SUBSCRIPTIONS_LOGO_URL` (default `https://partner.clozest.in/icon-512.png`) must open; the
     static site serves it, or set the variable to an address that does.
   *Undo:* remove the added values.
3. **Cloudflare, the clozest.in zone:**
   - SSL/TLS → Overview → Custom → **Full** (Railway's advice: not Full (strict), which fails during Railway's
     certificate renewals).
   - Rules → Overview → Create rule → Request Header Transform Rule: when Hostname is in `api.clozest.in`
     `api-test.clozest.in`, **Set static** `X-Clozest-Edge` = the secret → Deploy.
   - Rules → Overview → Create rule → Configuration Rule: same hostnames, Browser Integrity Check **Off**. Bot Fight
     Mode stays **Off** (it can't be skipped and challenges apps, webhooks and CI).
   - Security rules → Create rule → Skip: those hostnames and paths starting `/api/v1/payments/`,
     `/api/v1/app-releases/`, `/api/v1/helpdesk/inbound`: skip the remaining custom rules, the managed rules, Browser
     Integrity Check and Security Level (webhooks can't solve a challenge).
   - Optional: the free rate-limiting rule on `/api/v1/auth/otp/send` and `/api/v1/auth/recover/start`, by IP, well
     above what one phone needs.
   *Undo:* delete the rules.
4. **Support-email Worker** (it is deployed from the dashboard, not by CI):
   - Workers & Pages → the worker → Settings → Variables and Secrets → Add → Secret `EDGE_SECRET` = the secret.
   - Then Edit code: paste this repo's `support-email-worker/worker.js` (the version that sends `X-Clozest-Edge`) →
     Deploy. Without it, support emails get 503 from step 6. Both are harmless while the backend doesn't check.
   *Undo:* delete the secret (the new code sends nothing without it).
5. **Prove the rule on a test name, nothing refused yet:**
   - Railway → the backend → Settings → + Custom Domain `api-test.clozest.in`; add both records Railway shows (the
     CNAME and the TXT) in Cloudflare DNS, the CNAME **grey**; once Railway shows the certificate, turn it **orange**.
   - Railway: add `EDGE_ENFORCE=false` **and** `EDGE_SECRET` = the secret, then one Deploy (never `EDGE_SECRET` alone:
     enforcing is the default, and the live address is still grey, so everything would get 503).
   - In cmd, five times: `curl -i -H "X-Clozest-Edge: wrong" https://api-test.clozest.in/api/v1/auth/me` (401 each
     time). Cloudflare's "Set static" overwrites the wrong value, so the Railway log's line "Requests without
     X-Clozest-Edge so far: …, with a wrong value: 0" keeps 0 (the grey live traffic writes that line once a minute).
     Then wait a minute after the last line and send it once to the Railway address (Railway → Settings → Public
     Networking; replace the whole `<service>` part, angle brackets included):
     `curl -i -H "X-Clozest-Edge: wrong" https://<service>.up.railway.app/api/v1/auth/me` → a line appears at once with
     `with a wrong value: 1` (not 6: the five through Cloudflare were fixed by the rule).
   - Reply to one of our request emails (keep `[CLZ-…]` in the subject): it must show on that ticket. A new email to
     support@clozest.in must arrive in the company inbox, make a ticket and get one reply with its number and your words.
   - Security → Events: nothing blocked that should pass.
   *Undo (only before step 6):* `EDGE_SECRET` empty → Deploy.
6. **Switch the live address** (late at night, salons closed):
   - Turn **api.clozest.in** orange; wait 5 minutes (phones' cached DNS).
   - Railway: `EDGE_ENFORCE=true` (or remove it) → Deploy.
   *Undo:* Railway `EDGE_ENFORCE=false` → Deploy (one variable), then fix the rule at once: until it adds the header
   again, every caller's IP is Cloudflare's own and they share the sign-in limits. If it can't be fixed within minutes,
   turn api.clozest.in grey too (after the deploy is Active).
7. **Check:**
   - The Railway address answers 503 to `/api/v1/auth/me`; api.clozest.in answers 401.
   - The apps work; a reply to a request's email shows on its ticket; the next merge's screen release succeeds in CI.
   - Razorpay → Webhooks (and RazorpayX → My Account & Settings → Developer Controls → Webhooks) still show the
     webhook Active; Razorpay emails when a webhook keeps failing (it turns it off after 24 hours of failures). Pub/Sub
     → the subscription shows pushes acknowledged.
   - One request's IP in the security log matches your phone's.
   - Cloudflare → Analytics & Logs → HTTP Traffic, Host api.clozest.in: 503s near 0; the log line's counts stay flat.
   - An uptime monitor on `https://api.clozest.in/api/v1/auth/me` expecting 401 (not on /actuator/health, which skips
     the check).
   - Remove `api-test.clozest.in` (both records and the Railway domain), or leave it grey.

**Changing the secret later:** Railway `EDGE_SECRET=new,old` → Deploy, wait until Active → Cloudflare's rule and the
Worker to `new` → Railway `EDGE_SECRET=new` → Deploy. Nothing is refused at any step.

**Paying in the app, the live test:** the partner app's checkout opens only after Google Play's choice screen
(`GOOGLE_PLAY_*`) and from 15 minutes before the trial ends, so a live test needs the app on a Play testing track and a
test salon near its trial's end. Paying there sets up AutoPay; the money is taken at the plan's start (after the UPI
pre-debit notice), so keep the subscription until `subscription.charged` arrives, then refund that payment and cancel.
Hiding unpaid salons has no switch (`SUBSCRIPTIONS_ENFORCED` was removed, 17 Dec 2026) and applies wherever payments are
set up (`PaymentsReady`), so owners must have a way to pay before any salon's trial (counted from the first start of
this version with payments set up) and grace run out.

### App updates: screen updates and the update rules for the Play Store apps (V92; partner and customer apps, admin app)

The Play Store apps carry the website built for the app inside them, so a fix to their screens would normally need a
new Play Store release and Google's review. Instead, after every merge to `main` in the partner or customer repo, CI
sends the screens it built to this backend as a **screen update** (a "live update"), and phones switch to it the next
time the app is opened. Only the web part changes this way (Google Play allows that for code running in a web view);
native code still goes through the Play Store. Code: the `appupdates` module (`AppUpdates`, `AppReleases`,
`ReleaseStore`), storage through `AppBundleFiles` (files module, `AppBundleFileService`).
- **Sending (CI):** `POST /api/v1/app-releases/{partner|customer}` with header `X-Release-Token` (the app's own token:
  `APP_RELEASE_TOKEN_PARTNER` / `APP_RELEASE_TOKEN_CUSTOMER` on Railway, the same value as the repo's
  `APP_RELEASE_TOKEN` secret on GitHub; at least 32 characters, else that app's releases are off: 503
  `RELEASES_OFF`) and `{build, nativeLevel, versionName, commitSha, sizeBytes, checksum, sessionKey}` → `{build,
  uploadUrl}`, a link (signed for that size and type, good for 15 minutes) to PUT the zip straight into storage (`app-releases/<app>/…`; the bytes
  never pass through the backend). Then `POST …/{build}/publish` checks storage has exactly `sizeBytes` and makes it
  `LIVE`. Both may be repeated (a retried CI step): a start of a build still `UPLOADING` takes the new details, a
  publish of a `LIVE` build changes nothing. A retried start gets a new storage key, and publish makes the build live
  only if the row still names the zip it checked: an earlier attempt's zip (signed with another session key) is never
  published with a later attempt's checksum (409 `UPLOAD_MISSING`: send this attempt's zip). Storage not answering:
  503 `SERVICE_BUSY` (CI tries again). A build already published is never replaced (409 `RELEASE_EXISTS`); a
  pulled-back one isn't put back by CI (409 `RELEASE_PULLED`); 409 `UPLOAD_MISSING` when storage doesn't have the
  whole zip; 401 `BAD_RELEASE_TOKEN`; 400 `VALIDATION_FAILED` naming the field. Two runs starting the same build at
  once make one row (one `INSERT … ON CONFLICT`).
- **Signed:** CI signs the zip with the app's private key (Capgo's encryption v2, offline; secret `CAPGO_PRIVATE_KEY`
  on GitHub). The `checksum` and `sessionKey` it sends are made with that key; the app checks both with the public key
  it was built with and refuses anything else. The backend never has the private key and never changes a bundle.
- **Which screens a phone gets:** every app asks on every start, signed in or not: `GET
  /api/v1/app-updates/{app}?nativeLevel=&versionCode=&debug=` → `{bundle: {build, url, checksum, sessionKey} | null,
  updateRequired}`. `bundle` is the newest `LIVE` release newer than the screens the app came with (`build >
  versionCode`: the APK and the bundle of the same CI run share the number) that needs no newer native part than the
  app has (`native_level <= nativeLevel`); `null` means "use your own screens". So pulling a release back sends its
  phones to the newest `LIVE` one before it, or back to their own screens. The link is signed for the start of the
  hour, valid for two (the same for every phone in that hour). Answered from memory: each copy of the backend keeps the
  20 newest `LIVE` releases of each native level and the settings of both apps (so an older app always finds the
  newest release it can run), read when the copy starts, every 30 seconds and at once after a change on that copy
  (one read at a time, so an older read never replaces a newer one): no database read per phone. Until the first read
  has worked (the database down at start), every phone is told `bundle: null, updateRequired: false`. Wrong numbers:
  400 (`VALIDATION_FAILED`, or `BAD_REQUEST` for a missing or non-numeric one).
- **Google's review:** a Play Store app (`debug=false`) newer than `store_version_code` (the version Google has
  approved, set on the admin website), or any Play Store app while none is set, gets `bundle: null`: a reviewer sees
  exactly what was submitted. Test APKs (`debug=true`) always get the newest, so releases can be tried before the app
  is on the Play Store.
- **Must update:** `updateRequired` is true for a Play Store app older than `min_version_code`; the app then shows
  only "Please update to continue" (Google Play's update). Never for a test APK.
- **The super admin (admin website, App releases):** `GET /api/v1/admin/app-releases/{app}?before=` (20 a page,
  newest first, with the settings), `POST …/{build}/pull-back` (`LIVE` → `PULLED`, 409 `RELEASE_NOT_LIVE`), `POST
  …/{build}/restore` (`PULLED` → `LIVE`, 409 `RELEASE_NOT_PULLED`), `PUT …/settings {minVersionCode,
  storeVersionCode, version}` (409 `SETTINGS_CHANGED` if another super admin saved since `version`; 400
  `MIN_ABOVE_STORE`: the oldest allowed version can't be above the approved one, or phones would be told to update to
  a version Google doesn't have). Each change is logged in `admin_events` (`APP_RELEASE_PULLED`,
  `APP_RELEASE_RESTORED`, `APP_SETTINGS_CHANGED`). Anyone else on the team: 403 `SUPER_ADMIN_ONLY`. The page never sees
  the storage key, checksum or session key.
- **Kept:** bundles stay in storage (about 1 MB each), so any release can be put back.
- **Setting it up:** see "App updates" in the partner and customer READMEs (one signing key pair per app, the release
  token on both sides).

### Urgent screen updates (V95; partner and customer apps, admin app)

A release that fixes something serious can be marked **urgent**; every other release still reaches phones silently.
- **By the super admin:** `POST /api/v1/admin/app-releases/{app}/{build}/urgent` `{note}` (what it fixes, 3 to 120
  characters after trimming, 400 `VALIDATION_FAILED` on `note`; 409 `RELEASE_NOT_LIVE` unless `LIVE`; already urgent:
  the same note 200, another 409 `ALREADY_URGENT` and the first stays), and `…/not-urgent` to take it back. Logged as `APP_RELEASE_URGENT` /
  `APP_RELEASE_NOT_URGENT`. Super admins only (403 `SUPER_ADMIN_ONLY`).
- **By CI:** a PR titled `[urgent] …`: the app's CI sends the rest of the title as `urgentNote` with the start (same
  check as above), and the release is urgent from the moment it is published (`urgent_by` null: "from an [urgent] PR").
- **Phones:** the check's answer has `urgentBuild`: the newest urgent release among those the phone may get (at most
  the bundle's build, newer than the app's own). A phone whose screens are older shows "A fix for the app is ready"
  with Restart once the bundle is downloaded. Open apps ask every 10 minutes, so it reaches them within about that.
  The answer still comes from memory (`AppUpdates`), refreshed every 30 seconds and at once after a change. Before the
  first read has worked (just started, the database slow) the check answers 503 `SERVICE_BUSY`, so phones keep the
  screens they have (an answer without a bundle would send them back to their app's own).

### Analytics (V93, V94; the admin app's Analytics page)

Super admins only (`/api/v1/admin/analytics/...`; 404 for anyone not on the team, 403 `SUPER_ADMIN_ONLY` for the rest
of it). Only totals and per-salon figures: never a list of customers or what one person did. Days and months are
India's. Code: the `analytics` module (`AnalyticsService`, `AnalyticsStore`, `DailyTotals`, `AnalyticsJob`,
`ActivityMarks`, `ActivityFilter`), the payments ledger in `shops` (`PaymentLedger`, `PaymentImport`) and the version
counts in `appupdates` (`AppVersionCounts`).
- **The payments ledger** (`subscription_payments`): one row per subscription charge and refund, with its source:
  `WEBSITE` (Razorpay on the website), `APP_RAZORPAY` (Razorpay picked in the Play Store app), `GOOGLE_PLAY`.
  Razorpay rows come from `subscription.charged` (its payment: id, amount, fee with GST) and `refund.processed` (a
  minus row pointing at the charge; a refund of another payment, a kirana order's, is left to the rest); Google Play
  rows from its purchase and renewal notices (order id and price, `subscriptionsv2`; a revoked purchase is a refund of
  it; its date is the start of the month it pays for, as Google names no time for its order). A webhook or notice that
  comes twice adds nothing (unique on kind and payment id). A refund that arrives before its charge waits in
  `subscription_refunds_waiting` and is recorded with the charge (a refund of anything else is deleted after 30
  days). Test-mode payments are kept but never counted. Google Play refunds without a revoke aren't seen (Google's
  voided-purchases list isn't read yet). **Past payments:** `PaymentImport`, once (live keys only): every subscription
  on our plan as Razorpay lists it (replaced and cancelled ones too, the salon from its notes) and every one we still
  store; for each, its invoices, payments and refunds (a quarter second between calls), an hour after start. Each
  subscription done is marked (`analytics_jobs` "razorpay-import:sub_…"), so a round cut short (Razorpay busy, or 20
  minutes up) goes on where it stopped; one Razorpay doesn't know (400/404, a test-key id) is skipped. Marked done
  for good once every subscription is through.
- **Google's fee** is not reported per payment (only the Play Console shows it): it is estimated at the rates in
  `analytics_settings` (15% Play billing, 11% Razorpay in the app; `PUT /settings {playFeeBps, userChoiceFeeBps,
  version}`, 0 to 3000, 409 `SETTINGS_CHANGED`, logged `ANALYTICS_SETTINGS_CHANGED`) and always labelled an estimate.
  Razorpay's fee is exact.
- **Active people:** every signed-in call carries `X-Clozest-Client` (`partner-app`, `partner-web`, `customer-app`,
  `customer-web`, `admin-web`; an older app is judged by its Origin). `ActivityFilter` marks each person once a day per
  side and channel in memory (`ActivityMarks`, at most 200,000 a day per copy: past that, nobody more is counted),
  written every 30 seconds in batches of 2,000 to `daily_activity`, kept 35 days. Only someone on the team counts as
  `admin-web`, only someone in a salon (their token names it) as `partner-…`. Nothing is read or written on the
  request's way: a busy database never slows a call.
- **App versions:** the apps' first update check of the day adds `first=true` (never the 2-second quick look before
  switching); `AppVersionCounts` adds them up in memory and writes every minute into `app_version_daily` (day, app,
  version, Play Store or test APK, phones); a failed write keeps the numbers for the next. Only a version that could
  be ours is counted (at most 200 above the newest build or Play Store version known), so made-up numbers can't fill
  the table.
- **Daily totals** (`AnalyticsJob`, hourly, one copy at a time). Test accounts and their salons are never counted.
  Signups by who the person is now, salons registered and approved (their first `APPROVED`), bookings made (and per pincode), visits by kind and outcome, completed per pincode, visits per hour,
  people active that day / 7 days / 30 days, and, for today, accounts and salons by status; into `analytics_daily`.
  The first run works out every day since the first account; after that, today and the two days before (late changes
  such as a no-show); the counts of "now" (accounts, salons by status) are kept per day as they stood at its last
  hour. Each day is its own transaction with the job statement limit. `salon_usage` (one row per salon):
  last active day (never goes back), bookings, completed, walk-ins and no-shows over 30 days, services, barbers,
  pictures. A closed salon's row goes as it closes (`ClosedSalonUsage`), and the hourly job takes any left behind.
- **Reads** (from the read copy, small): `GET /money?months=1..36` (every month, per source: payments, salons, paid,
  refunded, Razorpay's fee, Google's fee estimate, what is left; the monthly money now: each paid-up salon at what it
  last paid, less any part refunded; refunded in full: not counted), `GET /money/{yyyy-MM}.csv` (that month's payments for the accountant, UTF-8 with a byte order mark; a cell
  a spreadsheet would run as a formula starts with '; at most 50,000 rows, and a last line says so if cut), `GET|PUT /settings` (checked after the super admin check: the rest of the team always gets 403), `GET /subscriptions` (trial, paying by
  source and renewing, 3 days to pay, hidden, payment problems; first payments and stops per month; trials ending in 7
  days without AutoPay and payment problems, 50 each), `GET /people?from&to`, `GET /bookings?from&to[&pincode]`,
  `GET /salons?sort=quiet|bookings[&pincode]&page` (50 a page), `GET /app-versions` (the last 7 days). Ranges: both
  days included, at most 366 days, default the last 30; 400 `VALIDATION_FAILED` naming `from`, `to`, `pincode`,
  `month`, `months`, `sort` or `page`.

### The Android apps' notifications (V89, V91; the partner and customer apps' Play Store round)

The partner and customer apps are also published on the Play Store (the same code inside an Android app, see their
READMEs). An Android app can't use Web Push, so the apps get notifications through **Firebase Cloud Messaging (FCM)**,
next to the browsers' Web Push; the website keeps working exactly as before.
- **Devices:** an installed app saves its FCM registration token with `POST /me/push-devices {token}` after the person
  allows notifications (and after every sign-in), and removes it with `DELETE /me/push-devices {token}` on sign-out
  (`PushController` → `AppDevices`). It is a row of `push_subscriptions` like a browser's, with `kind = 'APP'`, the
  token in `endpoint` and no keys (V89 adds `kind`, default `WEB` for every existing row, and lets the keys be empty
  for an app only; V91 checks the rows that were there, in its own transaction, so sign-ins go on meanwhile). So the
  10-devices limit, a token moving to whoever signs in next on the phone, signing out
  everywhere and deleting the account all work for both alike. A token must look like one (letters, digits, `:`, `_`,
  `-`, 20 to 1000 characters): anything else is 400 `VALIDATION_FAILED` on `token`.
- **New devices, and those pushed off (Nikhil's F1, V249):** an account adds at most 5 new devices an hour
  (`NewDeviceLimit`, both endpoints together; one it has already doesn't count; 429 `TOO_MANY_REQUESTS` with
  Retry-After). A device pushed off the ten (TRIMMED, kept 90 days) or signed out everywhere (SIGNED_OUT, 30 days)
  moves to `push_devices_retired` (same id) for the account-moved message only (`MessageCleanupJob` deletes it then,
  and a deleted account's once no account-moved message waits for it); registered again by anyone, it leaves that
  table. A device keeps its first registration (`first_registered_at`, V250) when it registers again, and one first
  registered before the sign-in registering a new device is never pushed off to make room (F1c), nor is the device
  registering (N1: so up to eleven; the trim's DELETE also checks user_id, L1); a hard cap of 15 live devices then
  pushes off the held one registered longest ago, never the one registering. Ordinary messages go to the ten
  registered most recently (`forUsers` orders by created_at, newest first). Deleted accounts' devices go in the
  nightly clean-up once no waiting message needs them (L2). The account-moved message is one row for exactly the
  devices from before the move (`notification_jobs.to_devices`: the first 50 first registered before the moving
  sign-in, L3, plus the 10 of those registered most recently, and at most 20 after it); an email added or replaced sends the same kind of row (`EMAIL_ADDED`),
  sent by `NotificationSendJob` with its retries, only to devices still its person's (K2); FCM and Web Push keep it
  28 days (`NotificationSendJob.ttl`; every other message 6 hours). Deleting the account doesn't cancel it, empty it
  or forget its devices while it waits (F2b).
- **Is it on?** `GET /push/public-key` answers `{publicKey, appPush}`: `appPush` is true when Firebase is set up on the
  server (`FIREBASE_SERVICE_ACCOUNT`). Off, `POST /me/push-devices` answers 409 `APP_PUSH_OFF` and the app says
  notifications aren't available yet; nothing else changes.
- **Sending:** `NotificationSendJob` sends each message to every device of the person: browsers through `PushSender`
  (Web Push, unchanged), apps through `AppPushSender` (`FcmSender`), the apps' sends limited like one more push service
  (per-host limit, host `fcm-app`). `FcmSender` calls FCM's HTTP v1 API (`/v1/projects/{project}/messages:send`) with
  a Google access token it makes from the service account's key (a JWT signed RS256, exchanged at Google's token
  address) and keeps until 5 minutes before it expires: one sign-in serves every message for about 55 minutes, made by
  one send while the others wait for it. The message: the title and text (Android shows them itself while the app is
  in the background, on the app's "clozest" channel, with the app's small icon) and data `{type, url}` (the screen a
  tap opens). FCM's 404 `UNREGISTERED`, 403 `SENDER_ID_MISMATCH`, or 400 `INVALID_ARGUMENT` saying the registration
  token isn't valid (the app was uninstalled, or the token isn't this project's) delete the device; any other
  `INVALID_ARGUMENT` is about our message itself and never deletes anything; anything else (429, 5xx, no answer, a
  refused sign-in) is tried again like a Web Push failure. The token is never logged.
- **Several devices:** a message that reached some devices (a browser) while others failed (the app, Firebase down)
  is tried again for those only: `notification_jobs.sent_devices` (V89) keeps the ones it reached, so nobody gets it
  twice. It is SENT once every device has it, or after the last try if any did.
- **Setting it up:** in the Firebase console (free; Cloud Messaging costs nothing), Project settings → Service accounts
  → Generate new private key, and put the whole JSON file (or its base64) in Railway's `FIREBASE_SERVICE_ACCOUNT`. A
  file that can't be read stops the server at startup. Without it, the apps simply can't turn notifications on.

### Paying the subscription in the Play Store app (V90; partner app, the Play Store round)

Google Play lets an app take payment for its own service only through Google Play's billing; in India it may offer its
own payment (Razorpay) next to it on Google's choice screen (**user choice billing**), and must report each such
payment to Google, which charges a reduced fee on it. The website is not affected: it opens Razorpay as before, and
its payments are never reported.
- **Is it on, and from when?** `GET /shops/me/subscription` now has `inAppProductId` (the Google Play product the app
  buys; null while `GOOGLE_PLAY_SERVICE_ACCOUNT` isn't set or none of `GOOGLE_PLAY_PRODUCT_ID_START`, `_GROW`, `_PRO`
  is: the app then says paying from
  the app isn't open yet), `inAppPayFrom` (15 minutes before the free or paid time ends: the app offers paying from
  then, never earlier) and `googlePlay` (AutoPay runs through Google Play). Google Play has no free trial (one there
  would repeat the salon's own, once per Google account) and charges at once, so the app's Razorpay checkout does too:
  the same first payment whichever the owner picks. Before `inAppPayFrom` the app's checkout is 409 `PAY_IN_APP_LATER`.
  (The partner website no longer takes payments: partner.clozest.in is a static page since December 2026, so the app
  is the only place to pay.)
- **Razorpay picked:** the app sends Google's `externalTransactionToken` with the checkout
  (`POST /shops/me/subscription/checkout {externalTransactionToken}`; 503 `IN_APP_PAYMENTS_OFF` while Google Play
  isn't set up, 400 `VALIDATION_FAILED` for something that isn't a token: printable, no spaces, 10 to 1000 characters).
  It is kept with the Razorpay subscription offered (`salon_subscriptions.app_billing_token`,
  `app_billing_subscription_id`), under the salon's row lock. The app and the website never reuse each other's open
  checkout: each gets its own subscription (the other one is cancelled), so a website payment is never reported and an
  app payment always is. Razorpay's webhook then queues, in its own transaction, each charge
  (`subscription.charged`) in `play_external_transactions` (`PlayReports.recordFromApp`; one row per payment, a replay
  adds nothing): the first charge is the first transaction (`s-<subscription>`, its amount, the token), each later one
  `p-<payment>` naming it. Approving AutoPay is not a payment and is not reported. `PlayReports.runOnce` (every minute)
  claims the due rows (their next try moved in the same statement, so two servers never send one twice) and sends
  them to Google (`externaltransactions.createexternaltransaction`): the first before the charges naming it; Google's
  409 counts as done; a refusal that won't change is kept as `REFUSED` and logged as an ERROR (Google offers no form
  for it in Play Console, only this API: fix the cause, e.g. the salon's PIN code, and send the report again,
  developer: Admin › Payments › By hand, Resend), and so are the later charges already queued naming a refused first (which also takes the app's billing off
  the salon: no later charge is queued against it); anything else is tried again after 1, 2, 4 ... minutes
  (at most an hour apart), with an ERROR once one is 20 hours old (Google wants them within 24). A round stops after 3
  minutes. The tax address is the salon's state, from its PIN code (`PincodeStates`; the areas that cross a state line
  are split by the full PIN code).
- **Google Play picked:** `POST /shops/me/subscription/google-play {purchaseToken}` (owner; the app also sends any
  purchase on the phone not yet acknowledged when the subscription page opens) asks Google about it
  (`purchases.subscriptionsv2.get`), checks it is our product, bought for this salon (the app sets the salon's id as
  `obfuscatedAccountId`), and not a licence tester's (unless `GOOGLE_PLAY_ALLOW_TEST_PURCHASES`), keeps it
  (`play_purchase_token`, state, end, auto-renewing), marks the salon paid until its end (only time Google has the money
  for: not a free trial, not Google's grace period after a failed renewal; `play_paid_until` notes what Google Play
  gave), cancels any Razorpay subscription still live (approved, retrying, or a checkout that could still be approved:
  it would charge twice), and then acknowledges the purchase (else Google refunds it after 3 days; if Google doesn't
  take it now the owner sees no error and the recheck tries again within minutes). 400 `PLAY_PURCHASE_INVALID`, 409
  `PLAY_PURCHASE_TAKEN` (a purchase the salon dropped, or another salon's), 409 `SUBSCRIPTION_NOT_STARTED`. While it
  renews by itself it counts as AutoPay (no reminders, the website's checkout says 409 `ALREADY_SUBSCRIBED`, and a
  Razorpay approval arriving meanwhile is cancelled without any message about it). Not while Google is retrying a
  failed renewal (its grace period or account hold, Neha's N1): then it is a failed AutoPay like any other (the
  "didn't go through" notices, `googlePlay` false, the checkout open to pay another way, hidden at `bookable_until`
  if nothing is paid); if Google's retry goes through the paid end moves on and any Razorpay checkout left open is
  cancelled; if the owner's Razorpay AutoPay is approved first, Google's purchase is dropped and cancelled at Google
  so the month isn't charged twice. One purchase per salon: a newer paid
  one that renews and runs later (another Google account), or any paid one once the salon's stops renewing, replaces
  it, and the older one is dropped (`play_dropped_purchases`, with its `reason`: SWITCHED_TO_RAZORPAY, CLOSED,
  REPLACED by a plan change in Play, or SUPERSEDED, V245) and cancelled at Google (a REPLACED one never is); an old
  cancelled purchase found later never replaces a renewing one and is not acknowledged (Google refunds it). Google
  charging a dropped purchase later is refunded with revoke, except a REPLACED one (that could stop the owner's new
  plan: Nikhil's F2) or one dropped before its reason was kept (an ERROR, by hand).
- **Payment follow-ups' queues** (`payment_follow_ups`, `play_external_refunds`): a claim's answer counts only while
  its `claimed_at` is still the row's (a stale claim taken again by another round is never overwritten); 8 a round per
  kind, so a round's calls (Razorpay 3 s to connect + 8 s to answer; Google 5 + 10 s, its token fetch 10 s) stay
  inside the 5-minute stale window; the round (a 10-minute lease) stops at the provider's first connection error, 5xx
  or 429, the claims it didn't reach going back untried (Imran's F6); a row that goes stale on its 30th try, and a refund report Google hasn't taken
  after 30 tries (waiting for the payment's own report isn't a try, but after 24 hours of waiting it is FAILED too,
  Neha's R3), is FAILED with an ERROR (by hand); finished rows
  (DONE, REFUSED) go after 90 days (nightly, 3 AM India time). A plan change's capture is asked only while the change
  is OPEN (otherwise Razorpay refunds the authorised payment by itself after the capture timeout, 3 days by default);
  Razorpay's "already been captured" counts as done (Siddharth's G1–G5, Nikhil's F3).
- **Pub/Sub push with OIDC (Imran's F3):** with `GOOGLE_PLAY_PUSH_AUDIENCE` and `GOOGLE_PLAY_PUSH_SERVICE_ACCOUNT`
  set, a push's `Authorization: Bearer <token>` is checked by `GooglePushTokens` (jjwt 0.13.0, the app's sign-in
  library, against Google's keys at https://www.googleapis.com/oauth2/v3/certs, kept an hour): header `alg` RS256
  only (none, HS256 and the rest refused before any key is looked at) and its signature, `iss` accounts.google.com
  (with or without https://), `aud` the audience, `email` the push account with `email_verified`, `exp` there and
  ahead (60 seconds' skew); else 403 `BAD_PUSH_TOKEN` (never falling back to the secret). Imran's re-check 4: an
  unknown key id reads Google's keys again (at most once a minute, one thread; meanwhile another unknown key id is
  refused at once, never waiting), an answer with no keys keeps the ones known, and refused pushes are one WARN a
  minute with their count ("Google Play pushes refused in the last minute"), not one each. A push without a token
  still counts with the right `?secret=` while `GOOGLE_PLAY_NOTIFICATION_SECRET` is set (the switch-over); unset it
  and only OIDC counts.
- **Google's notifications:** Real-time developer notifications through Pub/Sub push to
  `POST /api/v1/payments/google-play/notifications?secret=<GOOGLE_PLAY_NOTIFICATION_SECRET>` (403 `BAD_SECRET`
  otherwise). Each one (a subscription's news, or a voided purchase) makes us ask Google again about that purchase (a
  forged one can only make us read Google's own truth); a purchase the app never confirmed is found through the salon
  id it carries; a refund or revoke takes back the paid time Google Play gave (unless something paid for later since);
  a dropped purchase is never attached again. An older answer from Google never overwrites a newer one
  (`play_checked_at`). `PlaySubscriptions.recheck` (every 5 minutes, one server) asks again about purchases not yet
  acknowledged (after 5 minutes) and those near or past their end (after 6 hours), least recently asked first, and
  cancels dropped purchases at Google until that is done.
- **Closing or handing over a salon** drops its Google Play purchase: it stops renewing (`purchases.subscriptions.cancel`
  right after the commit, then by the recheck until Google takes it), and Google's later notices never bring it back.
- **Setting it up** (Railway): `GOOGLE_PLAY_SERVICE_ACCOUNT` (a Google Cloud service account's key file, JSON or its
  base64, invited in Play Console › Users and permissions with "View financial data" and "Manage orders and
  subscriptions"), `GOOGLE_PLAY_PRODUCT_ID_START`, `_GROW`, `_PRO` (one subscription product per plan, each with one
  monthly base plan at ₹499, ₹999 and ₹1,999 and **no** free-trial offer; `GOOGLE_PLAY_PRODUCT_ID`, the single product
  of before, is only used to cancel or acknowledge old purchases that have no product of their own), `GOOGLE_PLAY_NOTIFICATION_SECRET` (a long random string, also in the Pub/Sub push address), and
  `GOOGLE_PLAY_PACKAGE_NAME` if not `com.clozest.partner`. `GOOGLE_PLAY_ALLOW_TEST_PURCHASES=true` only while testing
  with licence testers (their purchases are free and renew every few minutes). In Play Console: enrol the app in
  alternative billing for India (user choice billing).
- **Refunds made in Razorpay's dashboard** for an in-app payment are reported to Google like ours, from Razorpay's
  `refund.processed` webhook (full or part, Tanvi's P2). **Not covered:** a refund paid outside Razorpay (by UPI or
  bank by hand) is never reported to Google; a Google Play refund given in Play Console without revoking the purchase
  leaves the paid time (revoke it, and the time goes back).

### Every item reachable: pages for lists that stopped (no migration; partner, customer and admin apps)

| Endpoint | Was | Now |
|---|---|---|
| `POST /me/notifications/read` | ids (at most 100), or none for all | also `{upTo}`: every message sent up to then (the apps send the newest message shown), any number, older pages included; a message that came after stays unread; ids and upTo together: 400 |
| `GET /admin/tickets/tell-me` | 50 | 50 a page: `after` and `afterId` (the last one's `askedAt` and `id`, both or neither) |
| `GET /admin/tickets/search` | at most 50 | 50 a page: `before` and `beforeId` (the last one's `lastMessageAt` and `id`, both or neither) |
| `GET /admin/leads/due` | at most 200 | 200 a page: `afterDate` and `afterId` (the last one's `followUpOn` and `mapboxId`) |
| `GET /admin/leads/mine` | at most 300 | 300 a page: `afterUpdatedAt` and `afterId` (each lead now has `updatedAt`) |
| `GET /admin/leads/{id}/history` | the latest 50 | 50 a page: `page` from 0 |
| `GET /admin/analytics/subscriptions/salons?group=&page=` | (new) | every salon behind a tile: `TRIALS_ENDING`, `PROBLEMS`, `GRACE`, `HIDDEN`; 50 a page with `more` (super admins) |
| `GET /admin/analytics/salons` | `quietSalons` over all of India | in the area typed (`pincode`), like the list |
| `GET /kirana/products/running-out` | at most 200 | 200 a page: `page` from 0 |
| `GET /kirana/products/{id}/moves?page=` | (new) | a product's older stock changes, 50 a page from page 1 (page 0 is what `/products/{id}` shows), at most page 1000 |

Pages that count from the newest (lead history, stock changes, Running out, subscription groups) can show one row
twice, or move one onto the next page, when the list changes while someone reads it; tickets and leads use cursors
and never skip or repeat. A cursor sent half (only `before`, only `afterDate`) is 400 `VALIDATION_FAILED`, after the
role check.

### How busy salons are: card labels and day colours (no migration; customer app)

Customers see how busy a salon is before they open it, the way BookMyShow shows showtimes:

- **Each salon card** (`GET /salons`) has `load: {date, level, nextFree, nextFreeTime}`:
  - `level` `MANY` ("Many free times"): less than three quarters of the day's bookable working time is taken.
  - `FILLING` ("Filling fast"): three quarters or more is taken, and a start is still free. Until V309 it was half, which
    said more than was true.
  - `FULL` ("Full today"): no start is free for even the salon's shortest service.
  - `date` is today while today still has bookable time; after closing (or on a closed day) it is the next day the
    salon works, so the label is about that day ("Tomorrow: Many free times").
  - `nextFree`: the first free start from now on (today or later, at most 7 days ahead and inside the salon's
    booking window), null if none. `load` is null for a salon with no barber doing a service.
  - Customers are never told how few bookings a salon has: an empty salon reads "Many free times".
- **The free-times answer** (`GET /salons/{id}/availability`) has `days: [{date, level}]` (`DayBusyView`): every day from today to
  the end of the booking window, for the chosen services and the barbers who do them (the day buttons' colours).
  `level` is null on a day that can't be booked at all (closed, nobody works, or its bookable hours are over). With
  `moving=` the booking's own time counts as free, as for its starts.

Only the bookable part of a day counts: from now plus the salon's notice (`minLeadMin`) to the end of the day or of
the window. Time held twice (a break over a booking) counts once. Each barber counts with the shortest service he
does (for `days`: the chosen services' length).

**Classes:**

| Class | What it does | What it uses |
|---|---|---|
| `DayLoad` (domain) | Pure arithmetic: the level and first free start of one day for a list of chairs (a barber's day plus his shortest visit), over [from, until). Empty when no chair has working time in it. | `Availability.firstStart` (new: the first start `starts()` would offer, without the whole list). |
| `SalonLoads` (service) | `forCards(ids, now)`: each card's load; `days(current, barbers, length, now, movingRows)`: the day colours. | `SalonSetups` (the setups kept in memory; new `currentAll` reads a page's counters in one query), `SalonCalendar` (the busy time kept in memory; new `preload` reads every missing day of several salons in one query, and `daysFrom` builds days from rows already read). |
| `SalonVersionStore.findAllWithPause` | The counters, pause and subscription end of several salons in one statement. | `JdbcTemplate` (the main database). |
| `AppointmentStore.salonsBusy` | The busy time of several salons in one statement, each row with its salon. | `JdbcTemplate` (the main database, `ix_appointments_shop_range`). |
| `BookingService.salonsNear` / `availability` | Add `load` to each card and `days` to the free times. A move reads its window's busy time once, without the booking, and both its starts and its days use it. | `SalonLoads`. |

**Never out of date, even with a read copy:** the list of salons comes from the read copy, but the labels never do.
They are worked out from the main database's change counters (`salon_versions`, moved by triggers at the commit of
every booking, cancel, move, walk-in, block or setup change, on any server) and from the in-memory copies of
`SalonSetups` and `SalonCalendar`, which are used only while their counter equals the one just read.

**Cost per page of 30 cards:** one query for all the counters; while the salons are unchanged nothing else (this
server already holds their setups and busy days). Salons that changed: one more query for their today and tomorrow
together; a later day is read only for the salons still full or closed until then (at most one query per day, at
most 7). The first time a server sees a salon, its setup is read once (five queries) and kept, as for free-time
checks. The day colours read the whole booking window's busy time in one query, which the chosen day's free times
then use too, so a free-time check costs no more reads than before (`SalonScaleIntegrationTest`).

### Salon search (V85; customer app 0.27.0)

`GET /salons?lat&lng[&afterDistance&afterId]&q=` (`BookingController` → `BookingService.salonsNear` → `SalonSearch` →
`ShopDirectoryService.nearby`): the same list (2 km, nearest first, 30 a page, same cards), only salons whose name, or
an active service that an active barber with weekly hours does, matches `q`.
- **What matches:** part of the words in any case ("raju", "acia"); a service's picture by its name or a common word
  ("facial" finds "Face clean-up" drawn with the facial picture; "color", "mehndi", "mustache", "eyebrow", "dulhan"…);
  small spelling slips (letters and spaces only), **word by word**: every word of `q` must match on its own, in
  any order: a word that is part of the name ("aju"), or, from 4 letters, a near spelling of one of the name's words
  (as long within 1 letter, 2 from 7 letters, and pg_trgm `similarity` of the two words ≥ 0.35: "facal" → Facial,
  "threding" → Threading, "rajoo" → Raju, "mehndi" → Mehendi). One common word shared is never enough: "haircut"
  doesn't find "Raju Hair Salon", "lakme salon" not "Style Salon", "raju hair salon" not "Ravi Hair Salon", "head
  massage" not "Body Massage", "shave" not "Shampoo". `%`, `_` and `\` are taken literally. A switched-off service,
  one no working barber with weekly hours does, a paused or lapsed salon or one outside 2 km is never found.
- **The whole city by name (round 2026-12):** a salon outside 2 km is found when its own name matches and its pincode is
  one of the customer's city (`CityAreas`: the nearest trusted pincode's district, then that city's districts, all from
  the directory kept in memory). A service is still looked for within 2 km only. A second part of the same statement
  (`ix_shops_salon_pincode`), one list, the same cursor.
- **Kinds of salon (V255–V256):** `&category=MENS_SALON` (one or more of `SalonCategory`), with or without `q`.
- **Cleaning:** `q` is tidied as saved names are (`TextCleaner.tidy`: NFKC, any kind of space made one) before the
  length check and lower case, so full-width "Ｒａｊｕ", the one-character "फ़" (U+095E) and a no-break space match.
- **The card:** with `q`, `topServices` names the services the search matched first (same field), then the others
  in the salon's order, so a salon found by its sixth service shows why.
- **Indian scripts and the database locale:** pg_trgm counts letters of other scripts as parts of words only when
  the database's character type (`datctype`) is UTF-8 (`en_US.utf8`, `C.UTF-8`, …); under `C` a Hindi or Telugu
  word has no trigrams, so it is still found in part, but a slip in it is not forgiven. The tests' postgis image
  (`postgis/postgis:16-3.4-alpine`) initialises with `en_US.utf8`; check the live database with `SELECT datctype
  FROM pg_database WHERE datname = current_database()`, and create a new one with a UTF-8 `LC_CTYPE` if it says `C`.
- **Validation:** tidied as above, then 2 to 60 characters (counted as letters, not bytes): else 400
  `VALIDATION_FAILED` with `details.q`. No `q`, or a blank one, is exactly the list as before.
- **Built for many at once:** one statement per page. The map index finds the salons within 2 km first (a few hundred
  at most); each one's services are checked in the same statement through V85's `ix_salon_services_search`
  (`salon_services (shop_id) INCLUDE (name, icon, id) WHERE active`, built `CONCURRENTLY`), an index-only scan (its barbers' hours by `ix_staff_hours_staff`). On 20,000
  salons × 15 services: about 200 candidates, 10–25 ms cold. A trigram index on service names would be slower here
  (common words like "haircut" are in nearly every salon), so there is none; `shops.name` keeps its V13 one. No
  server cache.
- **Limit:** a request with `q` counts towards the person's searches: 30 a minute (`SALON_SEARCHES_PER_MINUTE`,
  `app.salon.searches-per-minute`), then 429 `TOO_MANY_REQUESTS` with `Retry-After` (seconds), as the salon pages'
  60, but counted apart (searching never uses up the salon pages). The app searches when typing pauses: 30 is one
  every 2 seconds for a whole minute, more than anyone types, while a stuck key or a script can't load the
  database. Without `q` (or a blank one, or a refused one) the list is never counted; Redis down: let through.
- **Deploy:** the backend first, then the customer app 0.27.0 (an older app never sends `q`; an older backend ignores it).

### Messages in the reader's language; the field team's fixed reasons (V83–V84; partner app 0.29.0, customer app 0.26.0, admin app 0.19.0)

**Each person's language** (`users.language`, V83: `en`, `hi`, `te`, `mr`, `ta`, `kn`, or null for none chosen, which
reads English; `Language`).
- `PATCH /api/v1/auth/me` takes `name` and/or `language` (only what is sent changes; `"language": null` clears it).
  Anything but the six codes (a wrong case too): 400 `VALIDATION_FAILED` with `details.language`, and a name sent with
  it isn't saved either (the language is checked first: all or nothing). Neither field: 400 with `details.name`, as
  before. It needs no complete profile, so the apps save it right after the first sign-in. `GET /me` and the PATCH's
  answer carry `language`. Deleting the account clears it.
- **A change rewrites what still waits in the old language.** The customer's booking reminders still waiting
  (`BOOKING_REMINDER`, PENDING) are written again in the new one, in the change's transaction, after his row is
  locked and saved (`LanguageChangeListener`, `SalonLanguageChange`): one statement per salon he has such a booking at
  (at most two, the booking limit), the same SQL a salon's move uses. His other messages go out as soon as they are
  queued, so none waits long enough to matter; a reminder already sent stays as it went. The SMS never changes.

**Push and inbox messages in the reader's language.** Every salon and shared message (bookings to the customer and
to the salon, the shop's decisions, address changes, licence checks, the subscription, hand-overs, invitations, help
replies: 50 types) is written in the recipient's language **when it is queued**.
- **The words** are in `src/main/resources/notices/<language>.properties` (UTF-8): `TYPE.title` and `TYPE.body` per
  message, other keys for the pieces put into them (`reason.<CODE>`, `doc.<TYPE>`, `offer.*`, `ago.*`…). `{blanks}`
  are filled by the code: names, numbers, codes, amounts and times as they are (times "6:30 PM" in every language,
  as today), dates with the language's day and month names (`Notifications.Day`, `DayTime`), digits 0-9, lists with
  the language's "and" (`AndList`). English is the source the others are translated from (everyday words, loanwords
  people use, data never translated, each language's own short form for minutes).
- **A code queues a message** with its English title and body, as before, plus the same as a text (`Notice.in(key,
  values)`). `NotificationService` writes it in each reader's language in `queue`, `queueAll`, `replacePending` and
  `replacePendingAll`; **the readers' languages are looked up once per batch** (`UserDirectory.languages`: one
  `SELECT … WHERE id = ANY (?)`, only when some notice in it has a text), never per message. A language that lacks the
  title, the body, a piece or a blank's value: **title and body both in English**, never one of each. The SMS is
  never changed (DLT templates).
- **The English is checked against `en.properties`** only when `app.notifications.strict-texts=true` (the tests turn it
  on in `TestContainers`): a message whose English differs from its text fails, so the translations, made from that
  file, always say what the code says. Production doesn't check (it would render every English text on every
  message). Day formatters are made once per pattern and language.
- **A salon's move or rename** rewrites the waiting reminders in one statement as before, now with one set of words
  per language, joined on each reader's `users.language` (`AppointmentStore.rewriteReminders`, a `ReminderText` per
  language; a language without its own reminder text gets the English).
- Kirana-only messages aren't texts yet: they stay English (so does a kirana's reinstatement while it still adds its
  products).

**Help ticket emails** (`TicketEmails`) are written in the requester's saved language: the subject's words, the
greeting, the acknowledgement, "Your message:", "To add anything…", "We've marked ticket … as resolved", "Reply to
this email…", "You wrote:", the files note and "Clozest Support" (`email.ticket.*` in the same files). `[CLZ-1042]`
stays exactly so in every subject (a reply finds its ticket by it); the support person's reply and the quoted
messages stay as written; someone with no account (they only emailed) gets English. A language missing any of the
email's texts sends the whole email in English.

**What the field team asks the owner to fix** (V84). Send back (`POST /admin/shops/{id}/reject`), ask to fix
(`…/ask-to-fix`) and decline an address change (`…/address-request/decline`) take **`reasonCodes`**, fixed reasons
(`ReviewReason`: `SHOP_FRONT_PHOTO`, `BOARD_NOT_VISIBLE`, `INSIDE_PHOTOS`, `LICENCE_UNREADABLE`, `LICENCE_NAME_MISMATCH`,
`LICENCE_EXPIRED`, `LICENCE_WRONG_TYPE`, `ADDRESS_WRONG`, `PIN_WRONG_PLACE`, `SERVICES_MISSING`, `HOURS_MISSING`,
`VIDEO_UNCLEAR`, `OWNER_NAME`, `OTHER`; stored by name: never rename one, only add), which the apps show in the
owner's language, and the team's own words as an **optional note** (the old `reason` field; on a decline also
`note`, its new name; both are accepted).
- **Rules** (`ShopAdminService.reasons`): each code once, in the order sent (repeats dropped); a name not in the list,
  or more than 14: 400 `VALIDATION_FAILED` `details.reasonCodes`. With codes the words are optional (2–200 when
  given), but needed with `OTHER` (400 naming the words' field). **No codes: the words are required, exactly as
  before**, and the owner's message is the old one word for word, so an older admin app works unchanged. A 400 about
  the words names the field they came in (`note`, or `reason` from an older app). Suspend still takes a required
  `reason` (no codes: a suspension is explained in words). Any reason is accepted on any of the three (the admin app
  offers only address, pin and Other on a decline).
- **Stored:** `shops.status_reason_codes` (and `shops_aud`), `address_change_requests.reason_codes`,
  `shop_events.reason_codes` (`TEXT[]`, null for none). A send back with codes only keeps `status_reason = ''` (never
  null), so "sent back" is still "a draft with a reason" for the lists and `ix_shops_review_sent_back`; every answer
  shows `''` as null. The timeline's note of an address decline holds only the typed words ("Address change declined:
  …", `VARCHAR(500)`): the reasons are in `reason_codes`, so every reason with 200 characters of words always fits.
- **The owner's message** lists the reasons in his language ("the trade licence has expired, the address is wrong."),
  then the words (`review.reasons`, `reason.<CODE>`). A code without its English text never fails the decision: its
  name is used and a WARN logged (`ReviewTextsTest` checks every reason, licence answer and document type has its
  text in every language). `OTHER` is never listed: its words say it.
- **The answers:** the partner's `GET /shops/me` and `GET /shops/me/address-request` give `statusReasonCodes` (empty
  when none) beside `statusReason` / `reason` (now the note: null when only codes were picked). Rows from before V84:
  codes empty, the old words as the note. The admin shop (`AdminShopResponse`) gives `statusReasonCodes` and
  **`ownerLanguage`** (read in the same one query as the owners' phones), its timeline entries `reasonCodes`, the
  address request **`requesterLanguage`**, and a help ticket's detail **`requesterLanguage`**, so the team knows which
  language the person reads.

| Call | Change |
|---|---|
| `GET /auth/me`, `PATCH /auth/me` | `language` in the answer; PATCH takes `language` (name optional now, one of the two needed) |
| `POST /admin/shops/{id}/reject`, `/ask-to-fix` | optional `reasonCodes`; `reason` optional with codes (needed with `OTHER`), required without |
| `POST /admin/shops/{id}/suspend` | unchanged (`reason` required) |
| `POST /admin/shops/{id}/address-request/decline` | `{version, reasonCodes?, note?}`; `reason` still accepted for `note` |
| `GET /shops/me`, `GET /shops/me/address-request` | `statusReasonCodes` (empty when none); `statusReason` / `reason` may be null with codes |
| `GET /admin/shops`, `GET /admin/shops/{id}` | `statusReasonCodes`, `ownerLanguage`; timeline `reasonCodes`; address request `statusReasonCodes`, `requesterLanguage` |
| `GET /admin/tickets/{id}` | `requesterLanguage` |

- **Migrations: V83 and V84, after kirana's V66–V82.** `main` holds the kirana migrations V66–V82 (merged with it), so
  this round takes V83 and V84. V83 adds the nullable `users.language` (no rewrite) with its check `NOT VALID`; V84
  validates it (without blocking writes) and adds the nullable arrays (no rewrite). Both start with
  `SET LOCAL lock_timeout = '3s'`. **A rolling deploy is fine.** Release order: the backend, then the partner app
  0.29.0 and the customer app 0.26.0, then the admin app 0.19.0 (a send back with codes only shows no words in a
  partner app from before 0.29.0, and an older backend refuses codes without words). Apps on an older backend lose
  nothing: the language stays on the phone and reasons stay words.
- **Tests:** `LanguagesIntegrationTest` (the PATCH's rules, a new account, a send back in Hindi and in English, a batch
  in three languages with one lookup, reason codes saved and shown, the old free reason word for word, a fix asked and
  a declined address with their codes, every reason with the longest words fitting the timeline, the field named in
  a 400, the languages on the admin pages), `NoticeTextsTest` (every language has every text with the same blanks;
  English says what the code always said; day names, times and pieces; one formatter per pattern and language),
  `ReadersLanguageTest` (title and body together; the English checked only when strict), `ReviewTextsTest`,
  `TicketEmailsTest`, `HelpdeskIntegrationTest.ourEmailsAreInTheLanguageOfTheirAccount…`,
  `SalonScaleIntegrationTest.aCustomerWhoChoosesAnotherLanguageGetsHisWaitingRemindersInItAndOnlyHis`. The scenarios
  are in `docs/scenarios.md`.

### How the salon subscription works (V65; partner app 0.27.0, customer app 0.25.2, admin app 0.18.0)

- **Price and trial.** A salon pays its plan's price a month (Clozest Start ₹499, Grow ₹999, Pro ₹1,999; no GST
  added; see "Plans") after a **30-day free trial** (on Pro, with Grow's WhatsApp cap) that starts at its
  first approval by the field team (`ShopAdminService.approve` → `SubscriptionService.startTrial`, in the approval's
  transaction; the approval message says until when, and that nothing is due now). Approving it again later keeps the
  trial it had. Kiranas have none.
- **Paying** (owner only, in the partner app): `POST /shops/me/subscription/checkout` creates a Razorpay subscription
  (the picked plan's `RAZORPAY_PLAN_ID_START`, `_GROW` or `_PRO`, else the salon's own or Grow, the default; 120 months, `start_at` = the trial's or paid month's end, or at once when it has ended,
  `notes.shop_id`) and returns what the app opens Razorpay's checkout with: Clozest's name, logo
  (`app.subscriptions.logo-url`), navy `#0A1F44` (the new brand navy, 10 Dec 2026), the owner's details. The key secret never leaves the backend; the
  app gets only the public key id. Razorpay is called **outside any transaction**: a first transaction locks the
  salon's row and marks "creating" (a second tap within 30 s gets 409 `PAYMENT_STARTING`); one made in the last hour
  and not approved is offered again. **A salon never has two live subscriptions**: any other one still able to
  charge (unapproved for an hour, a failed AutoPay being retried, an overdue one) is cancelled at Razorpay first (503
  `PAYMENTS_UNAVAILABLE` and nothing new if that fails). If anything changes while the new one is being made (a payment
  arrives, a later tap, the salon closes or changes owner), the new one is never offered and is cancelled (409
  `SUBSCRIPTION_CHANGED`). Checkouts: 10 an hour per owner (one owner per salon; Nikhil's F1), the 11th 429
  `TOO_MANY_REQUESTS` with `Retry-After`; a 409 `PAYMENT_STARTING` tap isn't counted. `POST
  /shops/me/subscription/stop-autopay` has its own counter, 60 an hour per owner (Neha's R2, Imran's F8: far above
  real use, so an owner can always stop, but a script can't keep the salon's row lock busy; a stop only cancels
  what a checkout made, so the checkouts bound a checkout-stop loop). A Razorpay cycle charge for time Google Play has already paid (the owner
  approved Razorpay in Google's grace and Google's retry went through first) is never credited and goes back in full
  (SAME_MONTH: Neha's R1). After the owner approves, `POST .../confirm` checks Razorpay's
  signature (HMAC-SHA256 of `payment_id|subscription_id` with the key secret; 400 `PAYMENT_NOT_CONFIRMED`) and shows
  AutoPay as on, without a status time of its own, so Razorpay's own events always count after it.
- **Webhooks** (`POST /api/v1/payments/razorpay/webhook`, no sign-in): checked with `RAZORPAY_WEBHOOK_SECRET`
  (403 `BAD_SIGNATURE`; with no secret set every webhook is refused), each event once (`X-Razorpay-Event-Id` kept 30
  days in `razorpay_events`), older events never overwrite newer ones. `subscription.charged` moves "paid until" to
  Razorpay's `current_end` (never backwards; the owner is told only when it moved, so a replay tells nobody twice),
  also for a subscription the salon has since replaced (found by `notes.shop_id`: money taken always counts). Any event
  about a subscription no salon has any more that is still live at Razorpay gets it cancelled, so nothing keeps
  charging unseen.
  authenticated, activated, pending, halted, cancelled update the status; the owners are told about AutoPay starting,
  a failed charge and AutoPay stopping. The salon counts as paid when Razorpay reports the charge, not when Razorpay
  settles the money to the bank days later.
- **AutoPay that goes quiet.** AutoPay counts as on until a day after the period ends (or after it was set up, when
  later) without a charge arriving; then the salon is treated as unpaid (`autoPayFailed`), so the owner is told and
  can pay another way instead of being hidden while the app says "AutoPay on".
- **When it ends.** Access ends at the later of the trial end and paid-until. The salon stays visible until
  **midnight, India time, ending the third day after** (`SubscriptionStore.bookableAfter`), so "pay by 13 Dec" holds
  for the whole of 13 Dec. Then it is left out of customer search, new online
  bookings are refused like a paused salon, its page says `notTakingBookings: true`, and customers aren't sent "come
  back" reminders for it. **Bookings already made stay and may still be moved** (and offered earlier times). Always
  on (no switch since 17 Dec 2026).
- **When hiding starts.** The first server to start a version that hides unpaid salons (before it takes requests)
  records the moment
  (`subscription_enforcement`, once) and, in the same transaction, counts every salon's trial from then if that is
  later than its own (keeping what it paid), restarts its reminders, and gives live salons without a row (approved by
  an older version) one. Nobody is hidden without the reminders first.
- **Reminders** (`SubscriptionNoticeJob`, hourly 9:00–21:00 India time under the `subscription-notices` lease, 200
  salons a run): 7 days before the end, at the end ("pay by <day>", or "your AutoPay payment didn't go through"), and
  when hidden; never while AutoPay is running.
- **Closing or handing over** a salon cancels the owner's AutoPay at Razorpay (`SubscriptionService.stopAutoPay`,
  in the closing's or hand-over's transaction; Razorpay is called right after the commit and, if it can't be reached,
  `razorpay_cancellations` keeps it for the job, which retries every hour). Days already paid stay with the salon; a
  new owner sets up his own AutoPay. The old owner is told his AutoPay stopped.
- **Endpoints:** `GET /shops/me/subscription` (anyone in the salon: state NONE/TRIAL/PAID/AUTOPAY/GRACE/HIDDEN,
  dates, `canPay`, `paymentsReady`, `testMode`, `autoPayFailed`) · `POST /shops/me/subscription/checkout` ·
  `POST .../confirm` (owner: 403 `OWNER_ONLY`; 409 `ALREADY_SUBSCRIBED`, `SUBSCRIPTION_NOT_STARTED`,
  `PAYMENT_STARTING`, `SUBSCRIPTION_CHANGED`; 503 `SUBSCRIPTIONS_OFF` without keys, `PAYMENTS_UNAVAILABLE` with
  `Retry-After: 30` when Razorpay is down or slow) · admin `GET /admin/shops/{id}/subscription` (also `testSalon`) ·
  super admin `POST /admin/shops/{id}/subscription/end-trial` (only a salon whose owner is an OTP test number, else
  409 `NOT_A_TEST_SALON`: lets Razorpay's reviewer reach the payment screen; a checkout opened before is dropped and
  cancelled at Razorpay;
  noted on the salon's timeline).
- **Deploying V65:** four new tables and a backfill, no change to existing tables; safe while the old version runs.
- **Tests:** the test database now allows 400 connections (`TestContainers`): every test class's cached Spring
  context keeps its own pool, and the default 100 ran out once this suite's context was added.

### Service pictures, second set (V63–V64; partner app 0.25.0, customer app 0.24.0)

- **28 pictures, each checked with a blind recognition test.** Fresh reviewers saw only the numbered, shuffled
  pictures and named the salon service each shows; the ones they couldn't name or mixed up were redrawn or merged.
  The set: haircut, trim (clipper), beard, moustache, shave, hair wash, hair spa, head massage (champi), hair colour,
  blow-dry, straightening, curls, braids, facial, threading, waxing, eyelashes, make-up, bridal/groom (wedding rings),
  mehendi, manicure/nails, pedicure, body massage, body spa, piercing, kids, package, and OTHER: a salon chair, for
  any service none of them shows (saree draping, tattoo, hair extensions…).
- **New:** `TRIM`, `MOUSTACHE`, `HEAD_MASSAGE`, `BRAIDS`. **Retired:** `CLEANUP` (now `FACIAL`) and `NAIL_ART` (now
  `MANICURE`): V63 moves every service and its history to the new name, then checks the new list (NOT VALID, validated
  in V64). A head massage the first set saved as `MASSAGE` (name with head, champi, maalish, oil, सिर; not body, foot, back, leg or hand) gets
  `HEAD_MASSAGE`, a trim saved as `HAIRCUT` (name with trim, not cut) gets `TRIM`. In three steps, so bookings keep
  reading services: the retired names (under row locks), then the check swapped in a moment, then the head massages
  and trims (names only the new check allows). A retired name still sent by an app that hasn't updated is saved as its new picture (`ServiceIcon.parse`),
  so an owner on the old app never sees an error.
- **Deploying V63–V64: with one replica, at a quiet moment.** While the old version still serves next to the new
  one, it can't read a service whose picture is one of the new names (its enum doesn't have them), so a salon's
  services fail to load there for that minute; and it would still save a retired name, which the new check refuses.
  Phones on the partner app before 0.25.0 should reload to the new version: an old one can't open a service whose
  picture is one of the new names (from 0.25.0 an unknown picture is drawn as the one the name fits).
- Nothing else changes in the API: `icon` is taken and given as before. Tested: `MigrationUpgradeIntegrationTest`
  (retired names moved, old head massages and trims get their own, the setups reload, the check validated, a new
  name saved and a retired one refused by the database), `SalonIntegrationTest` (a new one saved, a retired one
  saved as its new picture), `ServiceIconTest` (enum and database list the same).

### Walk-ins at the offer price; a picture for every service (V61–V62; partner app 0.24.0, customer app 0.23.0)

- **Walk-ins get the salon's offer.** A walk-in starting inside an offer's days and hours is priced with it, as a
  booking starting then would be (`SalonOffer.price`, kept on the walk-in as booked). New `GET /salon/walk-ins/prices`
  gives every active service's price now (and when the offer's hours end today), so the walk-in screen shows it and
  the total before adding. Before, walk-ins were always at the service's own price.
  - **The price shown is the price charged.** `POST /salon/walk-ins` takes an optional `expectedPricePaise` (the total
    the screen showed): if the price now differs (an offer started or ended, a price was edited), nothing is added and
    the answer is 409 `PRICE_CHANGED` with `details.pricePaise`, the total now.
  - **Never an offer that just ended.** The add holds the shop's row in shared mode, as a booking does
    (`ShopDirectory.findForBooking`): ending or publishing an offer (`holdAgainstBookings`) waits for a walk-in being
    added, and one added after reads the new setup. Tested with the end held open while a walk-in arrives.
  - **An offer's "bookings" count online bookings only**, not walk-ins priced with it.
- **A picture for every service** (`ServiceIcon`, first set of 26, replaced by the second set above: scissors, moustache, razor, colour, hair dryer, straightener,
  curl, hair spa, hair wash, face, sparkle, massage, eyebrow, eyelashes, wax strip, hand, nail polish, feet, lipstick,
  crown, child, henna cone, lotus, ear, package, and the salon's own). The owner picks it from those that fit the
  service's name (the apps decide which fit; the backend keeps the name, `salon_services.icon`, V61, checked in V62).
  `POST`/`PATCH /salon/services` and the batch take `icon` (any case; 400 `VALIDATION_FAILED` naming `icon`, or
  `services[i].icon` in the batch, for one not in the set; left out on an edit: unchanged; there is no "none" once
  set); `GET /salon/services` and the customer's `GET /salons/{id}/services`
  give it. A service saved before has none (null): the apps draw the one its name fits. The database's list and the
  enum are checked against each other (`ServiceIconTest`).

| Call | Change |
|---|---|
| `GET /salon/walk-ins/prices` | new (owner, walk-in access): prices now, with the offer |
| `POST /salon/walk-ins` | priced with the offer applying at its start; optional `expectedPricePaise`, 409 `PRICE_CHANGED` |
| `GET /salon/offers` | `bookings` counts online bookings only |
| `POST /salon/services`, `/services/batch`, `PATCH /salon/services/{id}` | optional `icon` |
| `GET /salon/services`, `GET /salons/{id}/services` | `icon` (null for a service saved before) |

### Credit alerts for the licence checks (V60; admin app 0.17.0)

The trade licence checks run on the Max plan's monthly API credit ($100, arriving the same day each month). So the
team hears before and when the checks stop, the backend keeps count and emails **every super admin with a verified
email** (`TeamEmails`, through the sign-in codes' email provider):

- **What it costs.** Every answer Anthropic bills (a 200, usable or not) reports its tokens; `AnthropicLicenceReader`
  passes them to `LicenceAiWatch`, which prices them (`LICENCE_AI_INPUT_USD_PER_MTOK`, `LICENCE_AI_OUTPUT_USD_PER_MTOK`,
  Sonnet 5.5's $2 and $10 by default: change them with `LICENCE_AI_MODEL`; a price per million tokens is micro-dollars
  per token) and adds them to the credit period (`licence_ai_spend`, one row per period, starting on
  `LICENCE_AI_BUDGET_DAY` in India). One email at **80%** of `LICENCE_AI_BUDGET_USD` and one at **100%**, each once a
  period. The count is exact for this app's key; anything else spending the same Console organization isn't counted
  (nor an answer billed after our 90-second wait gave up), so the emails point to Console's Billing page for the
  official balance.
- **When Anthropic refuses the account.** `CREDIT`: out of credit or billing (400 naming credit, billing, plan or a
  spend limit; 402 `billing_error`; a 429 without `retry-after`, the usage tier's monthly spend cap). `KEY`: 401/403.
  `MODEL`: 404 (`LICENCE_AI_MODEL` misspelt or retired). An email at once with what to do (links to Console's Billing
  or API keys, the Railway variable to change); again a day later for credit (it may wait for next month's), 6 hours
  for a key or model; a different problem at once. When an answer comes back, every waiting licence is due at once
  (some waited hours between tries) and, only if the problem was emailed, one "working again". A file refused before
  reaching the account (400/413 about the file) says nothing either way. Licences are never failed for this: they
  wait as "Checking".
- **Never twice, never lost.** Each email is claimed by one statement (`licence_ai_alert`, one row; the period's
  `budget_notice`) after its text is built, and handed back when it reached nobody, so the next answer or refusal
  sends it (a "working again" is owed and tried at the job's next round, every 20 seconds, even with nothing
  to read; the dashboard already shows the checks working). While the provider fails for everyone, no
  email is tried for 10 minutes, so checks don't wait on it. Sent from the licence job's thread (one server at a
  time), with no transaction open; a failure in this bookkeeping never stops a check.
- **The admin dashboard** (Businesses, super admins) shows "Licence checks (AI)" on the Salon tab: the period,
  licences read and dollars of the budget; and, on both tabs, in red why the checks stopped and what to do, no
  ANTHROPIC_API_KEY, or no super admin with a verified email (nobody would get these emails).

| Call | Change |
|---|---|
| `GET /admin/shops/licence-ai-usage` | new (super admins; 403 `SUPER_ADMIN_ONLY` for other admins, 404 for anyone else): `{periodStart, periodEnd, reads, spentUsd, budgetUsd, problem (null, CREDIT, KEY, MODEL), problemSince, keySet, alertRecipients}` |

### Fix: the licence reader asks for structured JSON, not a forced tool call (V59)

Sonnet 5.5 refuses forced tool use (`tool_choice` "tool" or "any") with a 400, so every licence read after the key
was set failed as NOT_READ ("we couldn't read it") after three tries. `AnthropicLicenceReader` now asks for the facts
with structured outputs (`output_config.format`, a JSON schema with `additionalProperties: false`; no tools, no
temperature) at low effort, with room in `max_tokens` (4096) for thinking, and reads the JSON from the answer's text
block (an answer that stopped for `refusal` or `max_tokens` is unusable). **V59** checks again every licence that
failed as NOT_READ, from the start (the owner is told the real answer), and makes waiting checks forget the refusals
they counted.

### The trade licence, checked automatically; salons drop GSTIN and Udyam (V55–V58; partner app 0.23.0, customer app 0.22.0, admin app 0.16.0)

**The trade licence check.** A salon's only document is now its municipal trade licence (GHMC, Cyberabad, Malkajgiri or
another municipality), still optional. Nobody marks it as checked by hand any more: LicenceCheckJob (every 20 seconds,
one server at a time) reads each new one with Anthropic's Messages API (`AnthropicLicenceReader`: the photo or PDF, and the
facts asked for as structured JSON output; Sonnet 5.5 by default), and LicenceRules decide in code:

1. it can be read (`UNREADABLE`), is a municipal trade licence (`NOT_TRADE_LICENCE`) and shows no signs of editing
   (`LOOKS_EDITED`);
2. it has a licence number (`NO_NUMBER`), is for a salon, barber shop or beauty parlour (`NOT_A_SALON_TRADE`), and is
   valid today and not more than 10 years ahead, which would be a misreading (`NO_VALIDITY`, `EXPIRED`). A
   provisional licence (issued on payment, before the inspection) passes;
3. the business name or the holder's name matches the salon's name or owner, salon words ("Hair", "Studio", "Unisex"…)
   left out: one name holds the other, or a shared word that isn't a common name ("Sharma", "Lakshmi"), or two shared
   words ("Syed Ali" / "Ali Syed"; "Syed Rafi" doesn't match) (`NAME_MISMATCH`); and its pincode (never taken from a
   plot, road or phone number) is the salon's, or with no pincode on it, its address shares a word that isn't in every
   Hyderabad address ("Hills", "Road", "Colony"…) (`ADDRESS_MISMATCH`);
4. no other salon passed with the same number, compared as letters and digits only ("TR-0934-422-0003" and
   "TR 0934 422 0003" are one licence) (`DUPLICATE`; a unique index stops two at the same moment).

The first that fails is the reason. PASSED: customers see "Licensed" on the card and the salon's page
(`licensedUntil`) until `licence_valid_until` (from India's next midnight, no badge), and the owner gets
`SHOP_LICENCE_PASSED`. FAILED: `SHOP_LICENCE_FAILED` with what to do; the owner's `GET /shops/me` has `licenceRead`
(the name, holder, address read) to compare with his own details. A timeline note in words either way. The model only
reads: text on a document that talks to it can't approve anything, because the rules are code. What the page alone
can't tell (a neighbour's real licence, same pincode, similar name) is left to the field team's visit and Remove.

- **Without `ANTHROPIC_API_KEY`** there is no reader: uploads work and wait as PENDING ("Checking"); the key is read
  at start, so they are read once the service restarts with it (setting a variable on Railway redeploys).
  `LICENCE_AI_MODEL` changes the model. The key goes only in a header and is never logged.
- **When the AI can't answer** (network, 429, 5xx, 529 overloaded; a wrong key or model, or out of credit, both
  logged as errors) the check is tried again after 1, 2, 4… minutes, at most every 6 hours, never the owner's fault;
  after half an hour it shows in the super admins' follow-up list. An answer that isn't the JSON asked for, or a file the API
  refuses (too big, too many pages), is tried 3 times, counted apart, then FAILED `NOT_READ`.
- **The licence or the details change under the check:** the answer is written only for the check it was about (the
  same file, still PENDING, and the try the job took: `licence_check_attempts`, which a new check starts again from
  0), in plain SQL in LicenceCheckStore, which doesn't change the shop's version (the owner's next save isn't refused).
  Starting a check is plain SQL too (the entity, saved with @DynamicUpdate, would leave out a column it thinks
  unchanged). Every owner and admin save of a shop now locks and reads its row fresh, so an answer written a moment
  ago is never undone or broken by a stale copy. A new name, owner, address, area or pincode, by the owner or the field
  team (an approved address request too), checks the licence again; so does the same file sent after it failed. A
  Udyam or Shops and Establishments certificate is never sent to the AI.
- **Limits:** each check is a paid AI read, so a salon starts at most 10 a day: past them a new upload answers 429
  `TOO_MANY_CHECKS`, and a details change is saved and its check waits for the next day.
- **Closing a salon** lets go of its licence (its number never blocks the same business registering again).
- **Its last day:** LicenceExpiryJob (hourly, 9:00–21:00 India time) tells the owner a month before
  (`SHOP_LICENCE_EXPIRING`) and the day after (`SHOP_LICENCE_EXPIRED`), each once.
- **Under load:** uploads never wait for the AI; one licence is read at a time for the whole app, 5 taken per slice,
  a round stops after 10 minutes (its lease lasts 20), so a flood only makes the queue longer. A server that dies
  mid-read gives the check back after 15 minutes. Nothing slow runs inside a transaction. The partner app re-reads the
  shop every 8 seconds only while a screen shows a licence being checked (every 30 after 3 minutes).
- **Data:** V55 adds the licence columns to `shops` (not in `shops_aud`: the timeline keeps each result), checks NOT
  VALID; V56 fills the rows that have a document (a closed salon's goes; trade licences are read again, since the field
  team's check gave no number or last day; a Udyam or Shops and Establishments certificate stays but no longer
  counts: FAILED `NOT_TRADE_LICENCE`); V57 builds `ix_shops_licence_due` (the job's queue), `ux_shops_licence_number`,
  `ix_shops_licence_expiry`, `ix_shops_licence_follow_up` and drops the old to-check index; V58 validates the checks.

| Call | Before | Now |
| --- | --- | --- |
| `PUT /shops/me/registration-document` | any of three types; waited for the field team | `TRADE_LICENCE` only (400 naming `type` otherwise); checked automatically; the same file after a failure is checked again; 429 `TOO_MANY_CHECKS` past 10 a day |
| `GET /shops/me` | `registrationDocCheckedAt` set by the field team | also `licenceCheck`, `licenceCheckReason`, `licenceValidUntil`, `licenceCheckSince`, `licenceRead` (the owner's only); a salon's `gstin`/`udyamNumber` always null |
| `POST /shops`, `PATCH /shops/me` | a salon's GSTIN/Udyam checked; a new one started a re-check | ignored for a salon (a kirana as before); a salon's new name, owner or address checks its licence again |
| `GET /salons` · `GET /salons/{id}` | `registered`: the field team checked a document | `registered`: the licence passed and is valid today (the card says "Licensed") · new `licensedUntil` |
| `GET /admin/shops/documents-to-check`, `POST /admin/shops/{id}/registration-document/check` | the field team's list and "Mark as checked" | gone |
| `POST /admin/shops/{id}/registration-document/recheck` | | new: `{version}` sends the licence for checking again (a field agent for an assigned business, a super admin); 409 `NO_DOCUMENT`, `NOT_TRADE_LICENCE`, `SHOP_CHANGED`, `WRONG_STATUS` |
| `GET /admin/shops/licences-to-follow-up` | | new (super admins): salons whose licence wasn't accepted or has waited over half an hour, longest first, at most 100 |
| `GET /admin/shops/{id}` | `registrationDoc {type, label, url, checkedAt}` | also `check`, `reason`, `licenceNumber`, `validUntil`, `read`, `since`; a salon's `gstin`/`udyamNumber` null; approving a visit no longer marks the document checked |
| messages | | new `SHOP_LICENCE_PASSED`, `SHOP_LICENCE_FAILED`, `SHOP_LICENCE_EXPIRING`, `SHOP_LICENCE_EXPIRED` (salon owner), opening `/setup/document` (`/register/photos` while still registering); `SHOP_DOCUMENT_REMOVED` now says "Trade licence removed" |

Deploy the backend first (an old partner app that sends a Udyam or Shops and Establishments certificate gets 400 naming
`type`; an old admin site's "Mark as checked" and documents list stop working), then the apps, then set
`ANTHROPIC_API_KEY` in Railway.

### Continue with Google for the email step (round 2026-12, no migration)

The contract is in `docs/round-2026-12/api.md`, part 6. It proves the email of someone already signed in with their phone;
it never signs anyone in. `GoogleEmail` gives a one-use `nonce` (Redis, 10 minutes) and takes the app's ID token;
`GoogleIdTokens` checks signature, issuer, audience, expiry, `email_verified` and that Google vouches for the address
(gmail.com or a Workspace domain); `AuthService.verifyEmailByGoogle` then saves it exactly as an emailed code does.
`common.google.GoogleKeys` (Google's public keys, cached) is shared with Google Play's payment messages
(`GooglePushTokens`), whose checks are unchanged.

**Setting:** `GOOGLE_SIGN_IN_CLIENT_IDS` (comma-separated OAuth client ids, not secrets). Empty: 503 `GOOGLE_SIGN_IN_OFF`
and the emailed code is the way, as today.

### Notifications on the admin website (V260; round 2026-12)

The contract is in `docs/round-2026-12/api.md`, part 9. A browser turns them on for its sign-in (`TeamPush`,
`admin_push_devices`); `TeamWorkJob` asks each module every 15 seconds what waits for whom (`TeamWork`: `TicketTeamWork`,
`ShopTeamWork`, `PaymentTeamWork`), remembers what each person was told (`team_told`) and queues `TEAM_` messages, which
`NotificationSendJob` sends only to the admin website's browsers. Security alerts come beside their email (`TeamAlarm`). A new
kind of work needs only another `TeamWork`. No new settings: the VAPID keys there are.
Rounds take turns across servers (an advisory lock besides the job's lease). A name with a link or a long number never goes on a
lock screen (`LockScreenName`). Cancel the waiting `TEAM_` messages just before a rollback and again after it (api.md, section 0).

### Support chat (V257–V259, V261–V262; round 2026-12)

The contract is in `docs/round-2026-12/api.md`, part 1. One conversation per person over the same tickets support already
answers: `SupportChatController` → `SupportChat` (which request a message goes to) → `TicketService` (the ticket itself)
and `SupportChatStore` (the conversation, read by `seq` through one index).

- **No ticket choosing.** Under the person's lock a message goes to their newest open request written in an app, else one
  resolved within 7 days (opened again), else a new one. `client_message_id` (unique per author) makes a retry one message.
- **No email or name needed.** Without a verified email the app's own answer is the acknowledgement (history
  `ACK_IN_APP`), and our reply is a push and a bell entry in the app they last wrote in.
- **The team's screen** reads the newest 100 messages of a ticket and the older ones a page at a time
  (`GET /admin/tickets/{id}/messages?before=`).
- **Lines between the messages and unread:** `ticket_events` gives "solved", "opened again" and "a new request"
  (`ix_ticket_events_turns`); `support_chat_reads` how far each person has read, on all their phones.
- **Visits:** `common.context.SupportVisits` (the salon module) checks that the visit is the caller's and gives its number,
  salon, barber, state and times; the admin sees the topic and the visit on the message.
- **Voice messages:** `POST /files/ticket/voice`. `VoiceFormat` reads the kind and the length from the file's own bytes
  (WebM, Ogg, MP4, AAC); a video track, anything after the recording, over 3 minutes or over 5 MB is refused, and what the
  phone wrote beside the sound is blanked. Same daily limit, retention and deletion as
  other ticket files.
- **Limits:** 60 messages an hour and 150 in 24 hours a person (100 without a verified email), 120 calls a minute (not counted while Redis is down), 30 files a
  day, 500 MB stored (150 MB without a verified email). Limits and repeats are looked at before any lock, then decided
  under the person's lock; deleting an account takes that lock too.
  "My requests" in older apps shares the day's messages and the calls a minute.
- **A new email to support makes a ticket again (V316), and its sender gets one automatic reply** with the number and the day
  (`TicketService.openByEmail`; round 2026-12 had made none). When Cloudflare proves the address (`MailProof`: its result line is read part by part, and only a line of exactly the
  shape we know, with one `dmarc=pass` for the domain in From and before anything the sender chose, counts), the reply has a copy of what
  they wrote: all that the ticket keeps of it (at most 10,000 letters, `InboundEmail.MAX_TEXT`; the rule of 1 January asks for the whole complaint),
  plain text, quoted, no subject, no name, no files, and no link that can be tapped
  (`TicketEmails.unlinked`); the whole reply stays under 50,000 letters. Not proven: the number only, and the ticket stays "Not acknowledged" until our team has asked, with the
  text given there, "Did you write to us?" (no word of theirs in it), so nobody can have us write to a stranger, by hand either. A `dmarc=fail` gets nothing. **Never** to an automatic reply, a bounce, a list or newsletter, a no-reply
  or notification address, one not sent to us in To or Cc, our own domain, or `SUPPORT_OWN_ADDRESSES`; and an unproven reply to one of our
  tickets makes none, so two robots can't go on. The reply says of itself that it is automatic (`Auto-Submitted`). In 24 hours at most 5 from one address (2 when it isn't
  proven), `SUPPORT_EMAIL_TICKETS_PER_DAY` (200) from everybody proven and 50 from all the others together (the super admins hear once a day when one is reached), counted under the helpdesk lock; past that an email is in the company inbox
  only. The setting at 0: as in round 2026-12.
- **A reply to one of our emails** goes onto its ticket only from a proven sender who is the ticket's own
  person (`TicketService.joins`). For the rest **the copy in the company inbox is the only one**, and always for files of a new email:
  before deploying, check that `GMAIL_COPY` works. When it can't be made, the worker hands the email to the backend and then
  fails, so the sender's mail server tries again, and the super admins are alerted (`SUPPORT_INBOX`; `SUPPORT_INBOX_DOWN` from 3 different emails in an hour). **The new
  `support-email-worker/worker.js` has to be pasted and deployed in Cloudflare by hand**, after the backend. Emails over 1 MB
  are read for one ticket at most 10 times an hour; the rest stay in the inbox. `HELPDESK_EMAILS_PER_HOUR` is gone (remove it from Railway if set).
- **Rollback:** the old code reads every chat ticket; one from someone without an email has no address for its emails, so it
  is answered in the new code only. Emails become tickets again.

### New ticket by hand (V111–V113; admin website "Unreleased — New ticket by hand")

A person's new email to support@clozest.in makes a ticket by itself (V316, see "Support chat"); one past the limits, or that looked like a
machine's, is only in the company inbox, and this is how it becomes one when it should. **New ticket by hand** on the admin website is for a
complaint that didn't arrive as a ticket: **by phone, by letter, in person, or an email that didn't arrive as a
ticket** (sent straight to the company inbox, forwarded by someone, or one the backend didn't take: it was down, or
the sender was over the limits). From then on it is a ticket like any other, with its number and its 24-hour and
7-day tracking (the IT Rules' time to resolve a complaint, 7 days since 20 February 2026; it also satisfies the Consumer
Protection (E-Commerce) Rules).

**How it works** (module `in.apnidukan.helpdesk`, `TicketService.fromEmail`, `addEmail`, `acknowledged`):

- `POST /api/v1/admin/tickets/from-email {requestId, email, phone?, phoneConfirmed?, name, subject?, message,
  arrivedAt, fileIds?}` (support people and super admins; anyone else 404) → **201** with the ticket as `GET /{id}`
  shows it; **200** with the same ticket when this `requestId` made it already with the same fields (a double tap, a
  retry after a lost answer, two tabs: the admin website makes one id when the form opens); **409 `REQUEST_REUSED`**
  when that `requestId` comes again with edited fields (a fingerprint of what was sent, `tickets.request_hash`, is
  compared), naming the ticket it made. 400 `VALIDATION_FAILED` naming the field: `email` (their address, one,
  kept in lower case; optional when a phone is given, and `email` is named when neither is), `phone` (an Indian mobile, "+91" or a leading 0 allowed, or empty), `name` (1–100),
  `subject` (at most 100; empty: the text's first words), `message` (what they said, 2–10,000 characters: the request
  stays under the 64 KB limit in any script), `arrivedAt` ("When it came in": required; not in the future, up to 5
  minutes ahead read as now for a browser clock a little fast; at most 7 days back), `requestId`. Its files (a photo of
  the letter, an email's attachments) are uploaded first by support with `POST /files/ticket` (at most 5; 400
  `FILE_NOT_FOUND`, 409 `FILE_ALREADY_SENT`, nothing half-made). A support person's own account's phone (confirmed):
  400 `OWN_TICKET` (someone else makes it). The path and the source value keep their first names (`from-email`,
  `EMAIL_MANUAL`).
- A numbered ticket (`CLZ-1043`, source **`EMAIL_MANUAL`**), given to the support person who makes it. **"When it came
  in"** is its `created_at` and its first message's time, so the 24-hour acknowledgement and the 7-day **Due by**
  count from when the complaint came in, not from when support typed it; due soon and overdue as every ticket. The
  ticket screen shows "Came in …"; its history "Made by hand (it came in …), entered by …".
- **A typed phone never exposes the complaint.** The phone may not be the person's own (copied from an email, said on
  a call by someone else):
  - **"I've confirmed this is their own number" off** (the default; `phoneConfirmed` false,
    `tickets.phone_confirmed`): the ticket is **not linked** to any account (`requester_id` stays null: nothing in
    anyone's My requests), no acknowledgement or reply goes to that number, and the reply is `BY_HAND`. The phone is
    shown (to call them) and searchable. A WhatsApp from that number never joins it by the number alone (it may be
    someone else's): it starts its own ticket, and only a message **naming this ticket's CLZ number** joins it; from
    then on replies go there. "Forget this number" and deleting the account with that phone leave this ticket alone.
  - **On**: a phone that is a live account's links the ticket to that account, **matched by the number only** (the
    ticket screen says so, `matchedByWhatsApp: true`), and the ticket with its message is in their My requests; the
    acknowledgement and replies go on WhatsApp (below).
  - The address is never used to find an account (anyone can type any address). Neither counts against the person's
    own hourly limits.
- **The 24-hour acknowledgement**:
  - On WhatsApp only to a **confirmed** phone that can get one (WhatsApp on, the number didn't opt out, an account's
    phone still that number): the "Got it" with the ticket number, **never quoting what they said** (nor the subject or
    address), even when linked. The person never wrote on WhatsApp, so the 24-hour window is closed: the reply template
    goes first ("Clozest Support replied to your ticket CLZ-1043. Tap Show reply…"), and the "Got it" follows when they
    tap it or write (it isn't cancelled after 23 hours; with no template it waits and the ticket shows not
    acknowledged).
  - Otherwise nothing is sent from here: the ticket shows **Not acknowledged** (history `ACK_BY_HAND`). On a `BY_HAND`
    ticket the screen gives the acknowledgement to copy (`manualAck`: "we've got your request", the ticket number and
    "we'll resolve it by {the Due by date}", in English, and in their language too when it is known: their account's,
    or the Indian script their message is written in), as `text` for an email (reply keeping the number in the
    subject) and `callText` for a call or a letter (without "reply to this email"); support sends one, then taps
    **"I've sent the acknowledgement"** (`POST /api/v1/admin/tickets/{id}/acknowledged`: clears it, history
    `ACK_SENT_BY_HAND`; nothing to do when it is acknowledged already). A reply never clears "Not acknowledged" by
    itself.
- **Replies** (`replyVia`):
  - `WHATSAPP` for a confirmed phone that can get them (or an unconfirmed one once a WhatsApp message from it named the ticket's CLZ number), with the same
    rules as a WhatsApp ticket (opt-out, the window and the template, files as media, Try again). Their WhatsApp
    answer, a tap on Show reply and what the owner types to that number in the Business app join this ticket.
  - `APP` for a linked account otherwise: My requests and a push. Nothing on these tickets is emailed by itself (the
    address was typed in, nobody proved it).
  - `BY_HAND` for someone with no linked account who can't get WhatsApp: the reply is kept on the ticket (history "to
    send by hand"), and support emails it or calls them (a phone alone, not confirmed: the screen says to call them); files are refused (400 `FILES_NEED_APP`: attach them to the
    email).
- **When they answer by email**: the acknowledgement to copy asks them to reply keeping the ticket number in the
  subject. Such a reply to support@clozest.in comes in through the worker like any email and **joins this ticket by
  itself** (`[CLZ-1043]` in the subject, from the address on the ticket, any case), as for an emailed ticket; it is
  never emailed back. For an email about a ticket that didn't come in that way (pasted from the company inbox), the
  form warns "This looks like a reply to CLZ-1042" when its subject or text names a `CLZ-####` that exists, with a link,
  and offers **"Add to CLZ-1042 as their message"** instead of a new ticket: `POST /api/v1/admin/tickets/{id}/from-email
  {email, message, arrivedAt, fileIds?}` (404 when it isn't theirs to see; 409 `NOT_YOURS`; the same validation). It
  is their incoming message (`IN`, the ticket waits on us again, opened again if resolved; history `EMAIL_ADDED`)
  **only when `email` is the ticket's requester email** (any case), marked "(Pasted by support from an email: sender
  not proven)" with no author and `senderVerified: false` (never in their app), as the email intake treats an unproven
  sender; otherwise it is support's **internal note**
  (`NOTE`, "Email from … (not the address on this ticket)": never in their app nor sent anywhere; history
  `NOTE_ADDED`). The same email added again within 10 minutes is added once.
- **Tickets that came by email before round 2026-12** stay as they are: every reply is
  emailed with "reply to this email", and its warnings stay on the admin website ("We couldn't prove
  this email came from …", "sender not proven", files "only in the support Gmail", "They wrote by email and have no
  Clozest account"). "Need help" accepts only `CUSTOMER` and `PARTNER` (400 for `EMAIL`, `EMAIL_MANUAL`, `WHATSAPP`).
- **Privacy**: the address and phone are kept like a WhatsApp guest's. "Forget this number" (a ticket with a phone and
  no account) now clears the address too (into the locked copy); deleting an account forgets its tickets, also those
  made with its phone and no account. A ticket with only an address (made by hand, or emailed) has no erasure button
  yet: see the runbook below.
- **Many at once**: made under the helpdesk lock (as every new ticket, so numbers and who gets it never clash), the
  form's `requestId` looked up first and unique (V112), one insert, the files attached in the same transaction;
  nothing slow inside. Adding to a ticket locks that ticket's row.
- **Rollback**: the WhatsApp round's backend (#97) reads a source it doesn't know (`EMAIL_MANUAL`) as `EMAIL` with a
  WARN, so rolling back to it after tickets made by hand exist doesn't 500 (it would then email their replies to the
  typed address, as for an emailed ticket); a `NOTE` shows there as an incoming message on the admin website only
  (never in the person's app). Flyway ignores the newer V111–V113 already applied.
- **Migrations**: V111 (the check dropped, `tickets.source` widened to 20 characters, which rewrites nothing, the check
  with `EMAIL_MANUAL` added NOT VALID; `tickets.request_id`, `phone_confirmed` (a constant default: no rewrite),
  `request_hash`; `ticket_messages.direction` widened to 4 characters and its check with `NOTE` added NOT VALID), V112
  (the request id's unique index, CONCURRENTLY), V113 (validates both checks).

**Rollout, in this order** (each step only after the one before is deployed): backend **#97** (WhatsApp tickets) →
admin **#47** → backend **#98** (this round) → admin **#48**. Nothing changes in Cloudflare: the worker, its routing
rule and `HELPDESK_INBOUND_SECRET` stay. The worker's copy of every email goes to the company inbox
**clozestnetwork@gmail.com** through its `GMAIL_COPY` setting (Workers & Pages → `clozest-support-email` → Settings →
Variables and Secrets; the address must be a verified destination in Email Routing → Destination addresses).

**The company inbox (owner and support)**:

- Every email to support@ arrives there as a copy. A person's new email also makes a ticket (V316), and a reply to one of our own emails
  (its `[CLZ-…]` in the subject) goes onto its ticket; **for all others, and for every file of a new one, that copy is the only place**.
- **"To ticket" label**: read every new email daily. One that needs work (a complaint, a data request, the grievance
  officer) gets the label "To ticket" by hand, whether it came through support@, straight to the inbox or forwarded. Each labelled email is made a ticket with **New
  ticket by hand** (or added to its ticket with "Add to CLZ-…"), and the label comes off only once its ticket exists
  **and** the acknowledgement is sent. Name a **backup person** for when the owner is away, with access to that inbox;
  write who it is here: ______.
- **Prefer Google Workspace to a personal Gmail** for that inbox: Workspace has Google's Cloud Data Processing
  Addendum (a processor contract, as the DPDP Act expects for complaints that hold personal data), admin control and
  shared access for the backup person; a personal Gmail has none of these. The provider is listed in
  `docs/privacy/processors.md` (marked "to confirm"); keep its data processing terms.

**Runbook: erasing someone who wrote only by email** (until a "forget" action exists for a ticket with only an
address; emailed tickets and those made by hand alike). When they ask for their data to be deleted, a super admin, in
Neon's SQL editor (the production branch), with the ticket numbers found by searching their address on the admin
website:

```sql
BEGIN;
CREATE TEMP TABLE gone ON COMMIT DROP AS
    SELECT id, number FROM tickets
    WHERE lower(requester_email) = lower('name@example.com') AND requester_id IS NULL;
SELECT number FROM gone;   -- must be exactly the numbers the admin website found; otherwise ROLLBACK
-- Their files: unlinked now and queued for deletion from storage after the same 366 days the app's own removal
-- keeps them (Retention.KEEP), then marked removed
INSERT INTO file_deletions (storage_key, queued_at, next_try_at)
    SELECT f.storage_key, now(), now() + interval '366 days' FROM files f
    JOIN ticket_message_files m ON m.file_id = f.id
    WHERE m.ticket_id IN (SELECT id FROM gone) AND m.removed_at IS NULL
    ON CONFLICT (storage_key) DO NOTHING;
DELETE FROM files WHERE id IN (SELECT file_id FROM ticket_message_files
    WHERE ticket_id IN (SELECT id FROM gone) AND removed_at IS NULL);
UPDATE ticket_message_files SET removed_at = now()
    WHERE ticket_id IN (SELECT id FROM gone) AND removed_at IS NULL;
-- Their words and details; the numbers, dates and history stay (as "Forget this number" does)
UPDATE ticket_messages SET body = '(removed at their request)' WHERE ticket_id IN (SELECT id FROM gone);
UPDATE ticket_emails SET to_address = '', body = '' WHERE ticket_id IN (SELECT id FROM gone);
UPDATE ticket_whatsapp SET to_phone = '', body = '' WHERE ticket_id IN (SELECT id FROM gone);
UPDATE tickets SET requester_email = NULL, requester_name = NULL, requester_phone = NULL,
                   subject = '(removed at their request)', updated_at = now(), version = version + 1
    WHERE id IN (SELECT id FROM gone);
INSERT INTO ticket_events (ticket_id, actor_id, event, detail, at)
    SELECT id, NULL, 'FORGOTTEN', 'Their email address and words removed at their request', now()
    FROM gone;
COMMIT;
```

Then, the same day: delete the **original emails** (and any replies sent to them from the inbox) in the company inbox,
and empty them from Trash; note the date and the ticket numbers in the grievance log. (Whether a locked copy must be
kept for a year first, as "Forget this number" keeps one, is a legal call: ask before running this.)

### Support tickets: adding to an open request, and moving a message (V114; customer #48, partner #75, admin "Unreleased — adding to open requests")

"Write to us" in the apps now adds to the person's open request by default. What the backend gives them, and support:

| | API | Rule |
|---|---|---|
| The picker | `GET /api/v1/helpdesk/tickets?open=true` | Every request of theirs not RESOLVED, newest first, up to 100 (never cut by My requests' 30). Each `MyTicket` now also has `source` (CUSTOMER, PARTNER, WHATSAPP, EMAIL, EMAIL_MANUAL: the apps preselect only their own app's) and `dueBy`. Additive: older apps ignore them. |
| Adding | `POST /api/v1/helpdesk/tickets/{id}/messages {message, fileIds?, about?}` | In this order: 400 VALIDATION_FAILED (the words, a bad `about`), 404 (not theirs), **409 TICKET_CLOSED** (resolved more than 7 days ago: send a new request), the same send repeated after a lost answer kept once (same words and files, within 2 minutes, still the newest, not resolved since), 429 TOO_MANY_MESSAGES (20 an hour), **429 TOO_MANY_REOPENS** (this resolved ticket opened again 3 times in the last day, counted from ticket_events REOPENED). |
| The copy | (queued with the message) | An app add now sends the same kind of copy as a new request: `email.ticket.added` ("We've added your message to ticket CLZ-1001…", their words quoted) to their address; with no address and a WhatsApp number the ticket is answered on, `whatsapp.ticket.added` (never their words). A repeated send sends none. |
| The screen | `about` on new questions and adds | A screen key (`bookings`, `salon/day`, `bookings/:id`: lowercase, digits, `/ : _ . -`, at most 60), never translated text; kept on the message (`ticket_messages.about`) and shown to support as "Opened from: …". |
| Due by | `dueBy` (admin and apps), the DUE_SOON / OVERDUE views and counts | Counts 7 days from the **last reopen** (`tickets.reopened_at`, set when the person writes on a resolved ticket or support reopens it), else from when it came in. Reasoning: a message after a resolve is a new complaint received then, and the original one was already resolved inside its 7 days (Contact page: "We acknowledge a complaint within 24 hours, give you its number, and resolve it within 7 days"). To be confirmed by a lawyer. |
| Admin list | `GET /admin/tickets`, `/admin/tickets/search` | Each row has `preview` (the newest message's first 140 characters), `previewFrom` (IN, OUT, NOTE) and `unread` (they wrote after support last opened it: `tickets.support_seen_seq`, set when the ticket page is opened). One extra query per page, no per-row queries. |
| Move | `POST /admin/tickets/{id}/messages/{seq}/move {version}` | A new ticket for the same person and source, dated at that message, given to the same support person; the message and its files move (seq kept, so both conversations keep their order); MOVED_OUT on the old ticket, "Moved from CLZ-…" on the new. The person is told where our replies reach them (WhatsApp `whatsapp.ticket.moved`, else email `email.ticket.moved`) and, with an account, in their app's list (HELP_MOVED). 400 NOT_THEIRS (support's own message), FIRST_MESSAGE (the one the ticket began with stays); 404; 409 TICKET_CHANGED. |

Tests: `HelpdeskIntegrationTest` "the open requests list…", "adding to a request resolved more than a week ago…", "…at most three times a day", "after a reopen dueBy counts from the reopen…", "the screen a message was written from…", "adding to a request sends the same copy…", "the admin list shows the newest message and unread…", "support moves a message…". Not tested: the WhatsApp copy of an add (needs a WhatsApp-only account), moving a message that carries files (the SQL moves `ticket_message_files` with it).

#### Round 3 (V115; the review panel's rechecks)

- **Only their own messages move:** an account's, or (no account) one whose sender was proven; an unproven email is
  never moved as theirs (400 NOT_THEIRS). Each admin message says `movable` and `moveVia` (how they'd be told).
  "Move this and their later messages" (`andLater`) takes them together, files included. The old ticket goes back
  as it was: waiting on them when support's reply is now newest; resolved again, with its earlier due day, when the
  moved message was the one that opened it again. The person's app shows "Moved to CLZ-…" on the old request
  (`movedTo`). The move notice quotes the message (only to their own verified email; its first words on WhatsApp),
  its day and the new resolve-by day; with nothing to reach them it lands in **Tell them yourself** (`view=TO_TELL`,
  `counts.toTell`) until support says they told them.
- **Due by:** only the person's own reopens (by email, WhatsApp or the app) restart it; support's "Open again" keeps
  it (R1). Each person reopen's event says its due day, so every round is provable from the history. A return more
  than 7 days after the resolve adds "Came back after N days: check whether it's a new problem".
- **Acknowledgements:** every reopen by the person is acknowledged ("Your message has opened ticket CLZ-… again …
  we'll resolve it by {day}") by email, or on WhatsApp for a WhatsApp reopen (never twice inside 24 hours; past the
  hourly budget the ticket shows Not acknowledged). A plain add from the app gets one copy per round of support's
  replies, at most one an hour, not counted in the new-ticket WhatsApp budget. Their words are quoted only to their
  account's current verified email. Copies say where we reply (by email and in the Clozest app / Clozest Partner app,
  or by email). WhatsApp's "resolved" text now says it opens again only within 7 days.
- **Apps:** `MyTicket.resolvedAt` and `canAdd` (open, or resolved within 7 days).
- **Admin:** `unread` clears only when the holder opens the ticket (or a super admin opens an Unassigned one);
  previews say who wrote support's newest (`previewBy`, `previewById`).
- **V115:** `ix_tickets_unresolved_due` on `coalesce(reopened_at, created_at)` for the due views and counts, and
  `ix_tickets_to_tell`, both built concurrently.
- A plain add's WhatsApp copy (someone with no email) goes only inside Meta's 24-hour window and while the hour's acknowledgements are within `app.whatsapp.acks-per-hour` (it never counts toward it). Otherwise it's skipped: WHATSAPP_SKIPPED is logged, the ticket is not marked "Not acknowledged" (it was acknowledged already, and the message is in their app), and the skip counts as that round's copy. Test: WhatsAppIntegrationTest.aPlainAddsCopyGoesOnWhatsAppOnlyInsideTheWindowAndTheBudgetOncePerRoundAndHour.
- **The hourly WhatsApp acknowledgement budget holds under a burst:** `acksSince` takes `pg_advisory_xact_lock(hashtextextended('wa-ack-budget', 0))` right before counting, after the ticket's lock, on every path (a new WhatsApp ticket's "Got it", a reopen's ack, a plain add's copy). On the inbound WhatsApp path the number's hold lock comes after it; that lock's only other holder (the send job's hold) takes nothing else, so there is no cycle. A reopen from the app on a WhatsApp-only ticket is acknowledged at most once in 24 hours, as a reopen on WhatsApp is. `copyAllowed` reads only `max(created_at)` of support's replies. Tests: WhatsAppIntegrationTest.twoAppReopensAtOnceAtTheLastAckOfTheBudgetMakeExactlyThatOneAck, aReopenFromTheAppIsAcknowledgedOnWhatsAppAtMostOnceIn24Hours.
- **Support operations and compliance rechecks (V116, V117):**
  - "Opened from" names the app the message was sent from: `ticket_messages.about_app` (CUSTOMER or PARTNER), set from the ask's `app` and from the new optional `app` on an add; null on older rows (the admin names those from the ticket's source).
  - The Move sheet's channel (`moveVia`) and the notice now use one rule (`whatsAppReplyTo`), so an opted-out or WhatsApp-off ticket says "app" in both.
  - MOVED_OUT stores the new ticket's id (`ticket_events.ref_ticket_id`); the app's "Moved to" line uses it, and older events still by the number in their words.
  - "Tell them yourself" keeps resolved tickets until "I've sent the acknowledgement", one page sorted by when the 24 hours run out (`tellBy` on each row); V117 replaces V115's index concurrently (V115 untouched).
  - Every reopen by the person is acknowledged or flagged: with nothing to reach them (an EMAIL_MANUAL ticket, no email and no WhatsApp, or WhatsApp off, stopped or no longer their number) the ticket is "Not acknowledged" with an ACK_BY_HAND event (tell-by and resolve-by times); inside 24 hours of the last acknowledgement an ACK_COVERED event records that it covered this one, with the new resolve-by date.
  - The WhatsApp move notice's quote is cut by code points (an emoji is never split).
  - Forgetting the person (account deleted, or a number forgotten on request) also clears `not_acknowledged`: nobody is left to tell, so those tickets leave "Tell them yourself". A plain add's copy checks the hourly acknowledgement count without the budget's lock (it queues no acknowledgement, so it never waits behind them).
  - A ticket made by hand never gets a WhatsApp acknowledgement or copy on the email/app path unless support confirmed the phone as the sender's own; otherwise it is told by hand (G1). Past the hourly WhatsApp limit, a reopen is told by hand the same way (tell-by and resolve-by times), its event still WHATSAPP_SKIPPED (G2). `GET /admin/tickets/counts` also says how many "Tell them yourself" tickets are past their 24 hours (`toTellLate`).

### Support tickets on WhatsApp (V106–V110; admin website "Unreleased — WhatsApp tickets"; off until `WHATSAPP_ENABLED=true`)

**Since round 2026-12 a WhatsApp message makes no ticket** and gets no answer (people write to support in the apps). It only
goes onto a ticket that came by WhatsApp before, or one made by hand with that number confirmed. STOP, START, delivery
statuses and support's replies on those tickets are unchanged. What follows about new tickets describes the time before.

A WhatsApp message to the support number **+91 63016 47629** becomes a ticket (`CLZ-1043`), just as "Need help" or an
email does, and support answers it from the same ticket screen. The number stays in the **WhatsApp Business app** on
the owner's phone (and WhatsApp Web) through Meta's **coexistence**: the app and the Cloud API share the number. The
code doesn't depend on the email path, so that path can be removed later without touching this one. Everything is
off until the owner sets it up (the webhook answers 404, nothing is sent, and reply routing is exactly as before:
tested).

**How it works** (module `in.apnidukan.helpdesk`):

- **Provider-neutral.** `WhatsAppProvider` (send a text, a template with its Show reply button, a photo/video/document
  by link; read media) is implemented by `CloudApiWhatsApp` in Meta's Cloud API format, at a configurable address
  over https with a configurable auth header. **The chosen provider is 360dialog** (which takes Meta's format and
  relays Meta's webhook unchanged, signed); Meta directly works with the same code.
- **Webhook** `POST /api/v1/helpdesk/whatsapp/webhook` (`GET` answers Meta's subscription check with `hub.challenge`
  for `WHATSAPP_VERIFY_TOKEN`), proved **exactly one** way, set by which secret is configured (two set: the server
  refuses to start): Meta's `X-Hub-Signature-256` (`WHATSAPP_APP_SECRET`), 360dialog's `x-360dialog-signature` (hex
  HMAC-SHA256 of the body, `WHATSAPP_DIALOG_SECRET`), or a shared secret in a header for a provider that doesn't sign
  (`WHATSAPP_WEBHOOK_SECRET`). Constant-time; 403 `BAD_SIGNATURE` otherwise. Up to 1 MB. Changes for another number of
  the same WhatsApp account are ignored.
- **Fast 200, handled after** (`WhatsAppInbox`): every message, echo, status and account update is saved in
  `whatsapp_inbox` once by its id (Meta's retries are no-ops) and the webhook answers 200. Up to 4 workers per backend
  copy (a bounded pool; a burst waits in the database) take one event at a time: **one sender's in the order they
  wrote** (Meta's timestamp, then arrival), different senders side by side, over every copy. The sender's key is an
  **HMAC of the number** under `WHATSAPP_SENDER_KEY_SECRET` (not reversible by trying India's mobile numbers). Words
  and number are wiped from the inbox once handled; an event given up on keeps them (8 days) so a super admin can
  queue it again (the admin website shows the count). Waiting for a free download slot doesn't count as a try.
- **Who wrote**: an Indian mobile (`91` + 10 digits) is matched to a live account (customer or partner: one account)
  by its phone. **The match is by the number only**, so it only ever joins tickets that **came by WhatsApp from that
  number** (or that support made by hand with that number, whose replies go to it): an app or email ticket is never
  taken over, and its replies never move to WhatsApp. The ticket screen says
  "Matched by WhatsApp number only" next to the profile (`matchedByWhatsApp`). No account, or a number from abroad: a
  **guest ticket**, shown with the number and the WhatsApp profile name. Phones are unique on accounts (V2).
- **Threading**: "CLZ-1043" in the words joins that ticket when it came by WhatsApp from this number (reopened if
  resolved); else their WhatsApp ticket still open or waiting, or **resolved within 7 days** (it opens again, as the
  "resolved" message promises); else a new ticket (up to 5 a person an hour, then into their latest). Past 30 messages
  an hour from one number the rest are dropped **before any media is downloaded**.
- **Kinds of message**: text, photo, video, document and voice note open or join a ticket; a **reaction** never does;
  a **sticker** only joins an open ticket ("[A sticker]", not downloaded); a **location** and a **contact card** do,
  as a line of text; an **unsupported** message (a poll, view-once media; Meta's 131051/131060) opens one with a note
  asking for it another way. A message they delete after sending: WhatsApp doesn't tell us, so it stays.
- **"Got it"** on a new ticket: "Clozest Support: we've got your message and opened ticket CLZ-1043. We'll reply here
  on WhatsApp, usually within a working day.", their message quoted back (their copy of the
  complaint: whole, as by email, or as much as fits in WhatsApp's 4,096 characters a message), how to add more, and **https://clozest.in/privacy**. In the account's language, or for a guest the
  script they wrote in (Devanagari: Hindi, also for Marathi; Telugu, Tamil, Kannada; romanised Hindi gets English).
  At most `WHATSAPP_ACKS_PER_HOUR` (300) an hour; skipped, cancelled (over 23 hours late) or not delivered, the ticket
  is marked **not acknowledged**.
- **Today (December 2026)** WhatsApp messages open no tickets (scenario 34.45), so the "Got it" above goes only for tickets support makes by hand. It leaves the person's words out on purpose; support sends the copy of the complaint itself.
- **The 7-day grievance promise** (15 until December 2026) (Contact page), for every ticket: the list and ticket show **Due by** (came in +
  7 days) until resolved; views `DUE_SOON` (5 to 7 days) and `OVERDUE` (past 7) and their counts on
  `/admin/tickets/counts` (a support person's own, a super admin's everyone's).
- **"STOP"** (or रोकें, ఆపు, थांबवा, நிறுத்து, ನಿಲ್ಲಿಸಿ…, the whole message) records that the number doesn't want
  WhatsApp messages from us (`whatsapp_opt_outs`): nothing waiting is sent, replies go only in the app (an account) or
  support calls them (409 `WHATSAPP_OPTED_OUT` for a guest). Support can set or clear it on the ticket
  (`POST /admin/tickets/{id}/whatsapp/opt-out {optOut}`).
- **Files from them** are downloaded (`GET /<media id>`, then its URL: **only https on `WHATSAPP_MEDIA_HOSTS`** or the
  provider's own host, up to 25 MB, **the whole download within 90 s**, well inside the event's 3-minute claim)
  outside any transaction, 3 at a time per copy, and kept by the same code as a support email's files (`EmailedFiles`:
  type from the bytes, photos cleaned, PDFs and videos shown, anything else download-only). Too big, not kept or not
  downloadable after 3 tries: a note in its place; the message is never lost.
- **Replies** (`POST /admin/tickets/{id}/reply`) go **on WhatsApp** when their newest message on the ticket came by
  WhatsApp, the number didn't opt out, and for an account it is still the account's phone; otherwise by email (the
  account's verified email) or only in the app, as before. Signed "— Neha, Clozest Support · CLZ-1043"; **longer than
  4,096 characters, it goes as several messages in order**. Files go as WhatsApp media by a signed link: photos up to
  5 MB, MP4 up to 16 MB, other files as documents up to 100 MB (the reply picker takes up to 10 MB, videos 100 MB);
  over the limit as a text: "open it in the app" (an account) or a link **signed when sent for exactly one hour**, as
  the text says (a guest). An account also sees the reply in My requests, with a push.
- **Meta's 24-hour window** (`WhatsAppSendJob`, every 3 s, one copy at a time, at most 20 a second: coexistence's
  fixed throughput): inside it, a normal message. Outside it, the template `WHATSAPP_TEMPLATE_REPLY` goes once, in the
  person's language **only if that language's template is approved** (`WHATSAPP_TEMPLATE_LANGUAGES`, English alone by
  default), with the quick-reply button component (index 0, payload `SHOW_REPLY`); the reply and its files wait
  (HELD) until they tap Show reply (not written on the ticket) or write. Hold and release take one lock per number, so
  a message arriving mid-hold can't leave it held. Without a template the reply waits until they write. **HELD
  expires after 7 days** (EXPIRED, in the history; Try again after they write). Meta's own "window closed" (131047)
  sends it once more as the template, then it stays not delivered.
- **Never sent to the wrong person**: before every send the job checks the number is still the ticket's and, for an
  account, still its phone (a phone change, an account recovered onto another phone), and not opted out; else the
  message is cancelled. A phone change (`HelpdeskPhoneChange`) cancels at once what waits for the old number; Try
  again refuses a number that is no longer theirs (409 `RECIPIENT_CHANGED`). A recycled number's search shows only its
  current owner's tickets (and guest tickets of that number).
- **Not delivered**: 429, 5xx, no answer and Meta's rate codes are tried again after 30 s, 2, 10, 30 and 60 minutes,
  then FAILED: the ticket shows **not delivered** with **Try again** (`POST .../whatsapp/{deliveryId}/retry`). The
  reply itself is always on the ticket (and in the app for an account).
- **Statuses**: sent, delivered and read are recorded (never backwards); one that arrives before the send is recorded
  is tried again 4 times. **Echoes** (`smb_message_echoes`: what the owner types in the Business app) are recorded only
  on the number's WhatsApp ticket, open or resolved within 7 days, as "Owner, from the WhatsApp Business app"; on an
  open ticket it then waits on them; a sticker, voice note or photo without words is recorded as such and changes
  nothing; other chats on the support phone aren't tickets and are not recorded.
- **Disconnected** (`account_update` PARTNER_REMOVED / ACCOUNT_OFFBOARDED): a WARN in the log and a banner on the
  admin website ("WhatsApp disconnected: open the WhatsApp Business app on the support phone and reconnect"), until a
  message comes through again or PARTNER_ADDED. Under coexistence **the Business app must be opened on the phone at
  least every 13 days**, or Meta disconnects the number (a new onboarding then).
- **Privacy**: phone numbers and messages are personal data; nothing logs a message, a number, a media URL or a
  secret. Deleting an account forgets the WhatsApp number on its tickets and that number's earlier guest tickets,
  cancels and blanks what waits for it (into the locked copy), drops its unhandled events (an event already being
  handled then makes nothing: it is locked and checked after the helpdesk locks), and removes its opt-out. A guest can
  ask to be **forgotten** (`POST /admin/tickets/{id}/whatsapp/forget`): the number, name, subject, every message's
  words and the files of that number's guest tickets go (into the locked copy for a year, under the number's key);
  the ticket numbers, dates and history stay.
- **Admin**: `GET /admin/tickets/whatsapp` (on, disconnected, failed events for super admins),
  `POST /admin/tickets/whatsapp/requeue` (super admins).
- **Many at once**: one insert per webhook event; handling bounded (4 workers, 3 downloads per copy) and ordered per
  sender; sending one copy at 20 a second. Indexes: the inbox's due, per-sender and failed rows; a number's tickets
  and unresolved tickets by date (built `CONCURRENTLY` in V107); unique WhatsApp ids; the outbox's due, per-number,
  held, per-ticket rows. New checks added `NOT VALID` in V106 and validated in V108.
- **Claims picked once; everything claimed is sent** (12 Dec 2026): the email job (`TicketEmailJob`), the WhatsApp
  send job and the inbox workers claim with a `MATERIALIZED` CTE (`WITH due AS MATERIALIZED (... LIMIT n FOR UPDATE
  SKIP LOCKED) UPDATE ... FROM due`), as `NotificationStore.claimDue` already did: as a plain `IN (sub-select)`,
  Postgres may run the sub-select again and claim more rows than asked. Each job claims one row at a time (right
  before sending it, so no claim runs out while it waits behind others) and handles every row a claim returns:
  - **One row's database error doesn't stop the rest**: it is logged, the others still go, and that row keeps its
    claim (tried again when it runs out). If a round stops anyway (an Error), the rows it didn't reach are given back
    at once (`claimed_until = NULL`).
  - **Claims on the database's clock**: `claimed_until` is written and compared with `clock_timestamp()` (as
    `JobLeases`), so a claim left by a copy that died runs out by real time whatever clock the copy reads, and the
    inbox claim's length isn't shortened by its wait for the advisory lock.
  - **The inbox claim checks again on the row itself** that it is still waiting and not claimed: an event a worker
    was marking handled (its payload wiped) while the claim waited for the row is never handled again.
  - **Emails first in, first out**: `ticket_emails.seq` (V109; numbered from a sequence for every new email) orders
    emails due at the same moment (an acknowledgement and a reply queued together); the index for it (next try, then
    seq, the waiting ones only) replaces `ix_ticket_emails_due` (V110, built CONCURRENTLY). Emails queued before V109
    have no seq and go after a new one at the same moment.
  - **An email that keeps stopping the sender is given up**: claimed at most 6 times (the 4 tries, and 2 more for a
    send cut off without an outcome), then FAILED like one the provider kept refusing: the ticket shows it under
    failed emails and its history says "Our email ... could not be sent".
  - **The same for WhatsApp**: a message is claimed at most 9 times (6 tries, one more after Meta's 131047, 2 cut
    off), then FAILED with the error `NO_OUTCOME`: shown not delivered on the ticket, with Try again (which starts the
    count again), and a "Got it" given up leaves the ticket not acknowledged; until then it holds back the next ones
    for its number. An inbox event is claimed at most 8 times (6 counted tries, 2 cut off), then given up before the
    next claim in the same transaction (a later event of that sender never goes first): FAILED, logged and kept with
    its payload for a super admin to look at and queue again. No migration: both tables already allow FAILED.
  Found when `HelpdeskIntegrationTest` lost a reply email in some CI runs (the reply was queued, never sent): the old
  code failed 26 of 300 repeats and the fix none, in the same window; which of the changes cured it is not proven.

**What the owner sets up** (in this order; the backend can be deployed before, it stays off):

1. **Deploy the admin website (#47) first**, then the backend, and only then set `WHATSAPP_ENABLED=true` (an older
   admin website can't show WhatsApp tickets' delivery and Try again).
2. **Meta Business verification** for Clozest Network Private Limited in Meta Business Suite (Security Centre): the
   certificate of incorporation, PAN and the registered address; the name must match.
3. **The provider is 360dialog (decided).** It runs coexistence onboarding (Embedded Signup), takes Meta's Cloud API
   message format at its own address and relays Meta's webhook unchanged, signed. Alternatives, not chosen: Gupshup
   (coexistence, but its own API and webhook format: needs an adapter, not built) or Meta direct (Clozest registers as
   a Tech Provider; longer). What the code expects from 360dialog (360dialog's docs, checked 11 Dec 2026):
   - **Base URL** `https://waba-v2.360dialog.io`: messages go to `POST /messages` (no phone-number id in the path),
     media to `GET /<media id>`.
   - **Auth header** `D360-API-KEY: <the number's API key>` (360dialog Hub → the number → API key). Generating a new
     key removes the number's webhook at 360dialog: set it again (step 5) and update `WHATSAPP_AUTH_VALUE`.
   - **Signed webhooks**: 360dialog signs every messaging webhook with `x-360dialog-signature`, the lowercase hex
     HMAC-SHA256 of the raw body under the account's **platform secret** (360dialog Hub → Integration → Generate
     platform secret). That secret is `WHATSAPP_DIALOG_SECRET`; `WHATSAPP_APP_SECRET` and `WHATSAPP_WEBHOOK_SECRET`
     stay empty (exactly one may be set). Generating a new secret signs every later webhook with it: paste the new one
     in Railway at the same time.
   - **Media via the base** (`WHATSAPP_MEDIA_VIA_BASE=true`): the media URL Meta gives (`https://lookaside.fbsbx.com/…`)
     is fetched with the host swapped for `waba-v2.360dialog.io`, with the same `D360-API-KEY` header, as 360dialog
     requires; such a link works for 5 minutes, so it is read straight after asking for it. 360dialog answers that
     request with a **308** redirect to the file: the backend follows exactly one 301/302/307/308 itself (the HTTP
     client follows none), and only to `https`, no user info, the **same host** it asked and port 443; the
     `D360-API-KEY` goes only there, inside the same 90-second deadline and 25 MB limit. A redirect anywhere else, to
     plain http, or a second redirect is refused (the message keeps the "couldn't be downloaded" note).
4. **Coexistence onboarding of +91 63016 47629** (360dialog Hub → Add channel; the number stays in the WhatsApp
   Business app):
   - Before: the number must have been **active on the WhatsApp Business app for at least 7 days (30 days is
     360dialog's recommendation: use 30)**; the latest Business app on a phone with a camera (Meta's minimum is
     2.24.17); the Meta business portfolio of Clozest Network Private Limited with its legal name, address, website and
     this number in Business Info (verified, step 2); not banned or restricted; no marketing messages enabled on it;
     not connected to the Meta Business Suite inbox or Business AI (a linked Instagram account or Facebook Page can
     block it: unlink first if it fails).
   - Steps: choose the plan, enter the number and pick **"Yes, Business App"**; answer the Facebook-account question
     (an Indian number may go with or without one) and click Open Meta Signup (allow pop-ups); confirm the Business
     app's profile (picture, name, number, website); choose the Clozest portfolio (it can't be changed afterwards); in
     the Business app tap the prompt and **scan the QR code** (or enter the code); choose whether to share chat history
     and contacts (Meta allows one sync per onboarding); confirm the WhatsApp account's name and time zone (Asia/Kolkata).
   - After: **linked devices are unlinked**: link WhatsApp Web again (WhatsApp for Windows and WearOS can't be
     companions under coexistence; the browser is fine). Broadcast lists, disappearing, view-once and live-location
     messages stop. At most 20 messages a second. **Open the Business app at least every 13 days** (see Disconnected
     above).
5. **Webhook, straight after onboarding** (within 24 hours, or the history sync doesn't start; after 7 days Meta's
   history and app-state events are lost): set the number's webhook at 360dialog to
   `https://api.clozest.in/api/v1/helpdesk/whatsapp/webhook` with `POST https://waba-v2.360dialog.io/v1/configs/webhook`,
   header `D360-API-KEY`, body `{"url": "https://api.clozest.in/api/v1/helpdesk/whatsapp/webhook"}`. 360dialog then
   delivers messages, statuses and `smb_message_echoes` there (no Meta subscription step; `WHATSAPP_VERIFY_TOKEN` is
   still set, as the server asks for it, but only Meta direct uses it). In Cloudflare, **add
   `/api/v1/helpdesk/whatsapp/` to the existing Skip rule** (the one for the Razorpay webhook), so its managed checks
   don't challenge 360dialog's servers; the Transform Rule adds the edge secret header as for every request.
6. **Railway variables** (backend; secrets he pastes himself, or Railway's generator where it says so):
   - `WHATSAPP_BASE_URL` = `https://waba-v2.360dialog.io`
   - `WHATSAPP_AUTH_HEADER` = `D360-API-KEY`; `WHATSAPP_AUTH_VALUE` (secret) = the number's API key
   - `WHATSAPP_PHONE_NUMBER_ID`: leave empty
   - `WHATSAPP_DIALOG_SECRET` (secret) = 360dialog's platform secret (step 3); leave `WHATSAPP_APP_SECRET`,
     `WHATSAPP_WEBHOOK_SECRET` and `WHATSAPP_WEBHOOK_SECRET_HEADER` empty
   - `WHATSAPP_MEDIA_VIA_BASE` = `true` (`WHATSAPP_MEDIA_HOSTS` is then not used)
   - `WHATSAPP_VERIFY_TOKEN`: 16+ random characters (Railway's generator)
   - `WHATSAPP_SENDER_KEY_SECRET`: 32+ random characters, **Railway's generator** (backend only)
   - `WHATSAPP_TEMPLATE_REPLY` (step 7) and `WHATSAPP_TEMPLATE_LANGUAGES`: only approved ones, e.g. `en=en` (the
     default), later `en=en,hi=hi`
   - optional: `WHATSAPP_ACKS_PER_HOUR` (300), `WHATSAPP_MESSAGES_PER_SECOND` (20)
   - last: `WHATSAPP_ENABLED=true`. Anything required missing or wrong: the server refuses to start (the deploy fails,
     the old one keeps running).
   - (Meta direct instead: `https://graph.facebook.com/v23.0`, `Authorization` / `Bearer <system user token>`, the
     phone-number id, `WHATSAPP_APP_SECRET`, `WHATSAPP_MEDIA_VIA_BASE=false`, and subscribe the app to `messages`,
     `smb_message_echoes` and `account_update` with the verify token.)
7. **Template approval** (360dialog Hub → Templates, or WhatsApp Manager → Message templates): category **Utility**, name e.g. `ticket_reply`,
   English first; body **"Clozest Support replied to your ticket {{1}}. Tap Show reply to read it."** (sample
   `CLZ-1043`) and one **quick reply** button "Show reply". The code sends the button component (index 0, payload
   `SHOW_REPLY`) and matches the tap on that payload. Add a language to `WHATSAPP_TEMPLATE_LANGUAGES` only once its
   template is approved. Until then replies outside 24 hours wait for the person to write.
8. **Test** from another phone: write → a ticket with "Got it"; reply from the admin website; send a photo; write
   STOP; check WhatsApp Web still works.

**Costs** (Meta's pricing page, rates from 1 October 2026; check the India rate card in INR there, plus 360dialog's
own fee):

- What the owner types in the **Business app** stays **free** (coexistence); messages from people to us are free.
- Messages sent **through the API** inside the 24 hours (the "Got it", support's replies and files) are **service
  messages**: **1,000 delivered a month free per number**, then charged per delivered message.
- **Templates** (the "replied to your ticket" outside 24 hours) are utility messages: charged per delivered message.
- India's billing moves to INR: an account **not moved to INR stops being delivered from 1 January 2027**; a payment
  method must be on the WhatsApp account.

### Support tickets, round 5: every kind of file, and many people at once (V54; admin app 0.15.0, customer app 0.20.0, partner app 0.21.0)

- **Every kind of file**: besides photos (cleaned JPEG), PDFs and videos, any other file (Word, Excel, zip, an
  iPhone HEIC photo, a forwarded email) is kept on its message, from the apps (`POST /files/ticket`, at most 10 MB)
  and from emails (at most 30 an email, 25 MB in all), stored and served as `application/octet-stream` and linked
  only to download (`downloadUrl`, signed with `response-content-disposition: attachment; filename=…`), so it never
  opens or runs in a browser; a kind that runs when opened (exe, html, js, apk, macro documents…) is saved as
  "name.exe.download". Every file also has a `downloadUrl` (a PDF's "Download"). Only an unreadable part, an image
  pasted in the text that is a logo (under 10 KB, or a GIF/SVG/BMP banner), or past 30 stays only in the support
  Gmail.
- **Files of a ticket nobody resolves** go 6 months after its last message (TicketFileRetentionJob; resolved ones 6
  months after resolving, as before).
- **Many people at once** (thousands of salons and their customers):
  - Writing on one's own request locks only that ticket (and the team lock shared): the helpdesk-wide lock (one
    assignment at a time) is taken only when the ticket must go to a new support person
    (`TicketAssigner.lockTeam`, `tryLockAssigning`, which never waits, so it can't deadlock). A ticket written on at
    the very moment its person went away can stay with them: StrandedTicketJob (every 5 minutes) gives any open
    ticket held by someone away or out of support to whoever is here.
  - Limits that hold when requests arrive together (each counted under the person's own lock): 5 new tickets an
    hour and 20 messages an hour per person, 30 uploads a day; and now 30 emails an hour per sender (more are dropped,
    kept in the support Gmail, their files never stored).
  - Heavy work bounded: photos cleaned a few at a time (PhotoCleaning), two big emails read at a time (InboundMail),
    nothing slow (storage, email) inside a transaction or a lock.
  - Polling: the apps re-read an open request every 30 s (an unchanged one answers 304, ETag), a resolved one and a
    background tab never; the admin site stops re-reading a resolved ticket.
  - Indexes (V54): the kept files by ticket and resolved tickets by when (the hourly retention job, two reads each led
    by its index), a sender's emails by ticket and time (the flood limit).

### Support tickets, round 4b: files that come by email (V52–V53; admin app 0.14.0, customer app 0.19.0, partner app 0.20.0)

- **Since round 2026-12** this is for replies to our own emails only: the files of any other email are never stored, and
  its parked copy is deleted unread.
- **What is kept**: the photos (JPEG, PNG; stored as a cleaned JPEG), PDFs (at most 10 MB) and videos (MP4, MOV,
  WebM, at most 25 MB: Cloudflare's limit for a whole email) in an email to support@clozest.in, at most 10, become
  ticket files on that email's message, shown on the admin ticket and, when it is from the account (proven), in My
  requests. They are deleted like the app's files (6 months after resolved; with the account). Any other file (Word,
  zip, HEIC, a forwarded email, one that can't be decoded), or past 10, stays only in the support Gmail: the
  message's `attachments` counts those and its text ends "(Only in the email: notes.docx, …)". A file that can't be
  read or kept never loses the email. The same photo again on a ticket (a reply quoting our email resends its pasted
  photos) is kept once (`ticket_message_files.sha256`). Deleting an account deletes every file that came in on its
  tickets, also those emailed unproven.
  Images under 10 KB shown inside the text (signature logos, tracking pixels) are skipped. A file's kind is told
  from its bytes, never from the email's word for it.
- **Big emails**: up to 1 MB the worker posts the whole email, as before. Over 1 MB it parks the whole email in the
  R2 bucket as `inbound/<uuid>.eml` and posts the headers with a line `X-Clozest-Raw: <key>` (signed with the rest;
  a sender's own header of that name is dropped; and only a post of headers alone may name one). The backend
  (InboundMail) reads only keys of that exact form, two big emails at a time (others wait 20 s, then 503
  `INBOX_BUSY`, which the worker tries once more),
  queues each for deletion 30 minutes after reading, and falls back to "read it in the support Gmail" when the key is
  missing or gone.
- **Order**: the files are stored first (outside the helpdesk lock, like an app upload: queued for deletion in a
  day), then `TicketService.receive` saves the message and attaches them; an email saved already (sent twice) stores
  nothing. A file deleted meanwhile is left out (`FileRefs.tryKeep`), never refusing the email.
- **Migrations:** V52 (`files.uploaded_by` may be null for a ticket file: an email from an address with no account;
  the check `NOT VALID`; `ticket_message_files.sha256`), V53 (validates the check).
- **One-time setup in Cloudflare** (after deploying the backend; the worker is deployed from the dashboard, so
  `wrangler.toml` only records the same settings): Workers → `clozest-support-email` → Settings → Bindings → Add →
  R2 bucket, name `INBOX`, the bucket in the backend's `R2_BUCKET` (`apnidukan-files`; if they differ the backend
  can't find a parked email and says to read it in the support inbox); then paste and deploy the new `worker.js`. R2 →
  the bucket → Settings → Object lifecycle rules → Add: prefix `inbound/`, delete after 1 day (should the backend not
  read one).

### Support tickets, round 4a: photos, videos and PDFs (V49–V51; admin app 0.13.0, customer app 0.18.0, partner app 0.19.0)

- **Uploading** (anyone signed in): `POST /api/v1/files/ticket` (multipart `file`): a photo (JPEG or PNG, stored as
  a cleaned JPEG without the phone's hidden details) or a PDF, at most 10 MB → 201 `{id, contentType, sizeBytes,
  name}`. A video (MP4, MOV or WebM, at most 100 MB) goes straight to R2: `POST /api/v1/files/ticket/videos
  {sizeBytes, contentType}` → a one-time upload link (15 minutes), the phone PUTs it, then `POST
  /api/v1/files/ticket/videos/{uploadId}/complete` checks its size and first bytes. At most 30 uploads a person a
  day, a video counting once (429 `TOO_MANY_UPLOADS`). Ticket files belong to a person, not a shop (`files.shop_id`
  is null for them); `POST /api/v1/files` refuses `purpose=TICKET_FILE`. The photo or PDF upload is let past the
  64 KB limit on other requests (RequestSizeLimitFilter), like `/api/v1/files`.
- **Sending**: `fileIds` (at most 5) on a new question (`POST /helpdesk/tickets`), on adding to one (`POST
  /helpdesk/tickets/{id}/messages`, where the words may then be left out) and on support's reply (`POST
  /admin/tickets/{id}/reply`). Each must be this person's and not sent before: 400 `FILE_NOT_FOUND`, 409
  `FILE_ALREADY_SENT` (naming the file; also when two sends race). The same words and files sent again within two
  minutes (the answer was lost) are kept once: the same message, or the same new question. A file never sent is
  deleted after a day (FileDeletionJob, row and bytes). Support's reply email says the files are in the app; to
  someone who only wrote by email (no account, no app) files are refused (400 `FILES_NEED_APP`).
- **Showing**: each message carries `files: [{id, contentType, sizeBytes, name, url, removed}]` in My requests and
  on the admin ticket; `url` opens it for at least 15 minutes (signed R2 link).
- **Deleting**: a ticket's files go 6 months after it was resolved (TicketFileRetentionJob, hourly; the words stay,
  `removed: true`), and a person's files go when they delete their account.
- **Also fixed**: "Close" sends the ticket's version (409 `TICKET_CHANGED` if it was opened again or given to
  someone meanwhile); an email from an address the person gave up (verified by someone else since) is never shown
  as theirs in My requests, nor on the admin ticket ("Someone else (from an email address they no longer use)", not
  proven), nor quoted in our reply to them. The retention job locks the tickets it reads (`SKIP LOCKED`), so one
  opened again at that moment keeps its files.
- **Migrations:** V49 (the columns, the table, the check `NOT VALID`), V50 (the daily-limit index on `files`, built
  concurrently), V51 (validates the check), as V26–V28 did.
- **One-time setup in Cloudflare (before videos can be sent from the customer app or the admin website):** a video
  is PUT straight to R2 from the app's address, so the bucket's CORS rule (see "The salon video") must list the
  customer app's and the admin website's addresses as well as the partner app's. Without it the video says it could
  not be sent; photos and PDFs go through the backend and are not affected.

### Support tickets, round 3 (V48; admin app 0.12.0, customer app 0.17.0, partner app 0.18.0)

- **Away** (leave, sick): `PUT /api/v1/admin/tickets/away/{userId} {away}` by a super admin, or by a support person
  for themselves (anyone else's: 404) → `{away, moved, stayed}`. Away: their open tickets go to the others by the
  usual rule (what nobody else can take stays), no new ticket goes to them, and one of theirs that comes back (they
  wrote again, opened again by someone else) goes to someone here; one they open again themselves stays theirs. A
  ticket is never given by hand to someone away (400 `AWAY`). Back: they take their share of what waits in
  Unassigned (back always works for someone marked, even after becoming a super admin). 400 `NOT_SUPPORT` for anyone
  not in support. `GET /api/v1/admin/tickets/away` → `[{userId, since}]` (a support person:
  only themselves). Table `support_away`; leaving support or deleting the account ends it.
- **"Support replied"**: each reply (and "Send & resolve") also puts a message in the app the question came from
  (`CUSTOMERHELP_REPLIED` / `PARTNERHELP_REPLIED`; an emailed question: the customer app) and a push to their
  phones, opening `/help/requests/{id}`. Each reply is in the list; a push not sent yet is replaced by the newest
  (quick replies make one push). It shows only the ticket number, never the reply's or the subject's words (a
  subject can be the first words of their message). The email still goes. No SMS.

### Support tickets, round 2 (V47; admin app 0.11.0, customer app 0.16.0, partner app 0.17.0)

- **Find a ticket** (admin website): `GET /api/v1/admin/tickets/search?q=` takes a ticket number (`CLZ-1042`,
  `clz 1042`, `1042`, or a pasted email subject such as `Re: [CLZ-1042] My booking`), an email (the address on the
  ticket, any case, or the account whose verified email it is now) or a mobile number (the account with that phone);
  anything else 400 `VALIDATION_FAILED` (`q`). `?requester={userId}` lists every
  ticket of one person ("N other tickets from them"). A support person finds only their own; at most 50.
- **"Tell me when one opens"** (V333, V334): the customer app sends it as a chat message with `about: "salons/tell-me"`. It is a ticket of its
  own (`tickets.tell_me`), never the one the chat goes on with, so solving something else never closes it.
  `GET /api/v1/admin/tickets/tell-me?view=OPEN|ALL` → `{open, requests}`, oldest first, 50 a page (`after`, `afterId`), with her words. Our first
  answer is due in 7 days as any; after it the ticket has no day (`Ticket.noDay`: no `dueBy`, not in Due soon, Overdue or the reminders) until she
  writes on it again. It is resolved when she was told. At most 3 open a person; a further one is added to the newest. Sent in
  the app's own words (`readyWords: true`) it needs no answer: it starts as `WAITING`, rings nobody, and no email promises a day. **The place in it is erased** (messages,
  our emails that repeat them) when it is resolved, when she deletes her account (it is resolved then, and the place isn't in the locked copy), and 12 months after she asked, when it ends by
  itself (`TicketStore.erasePlaces`, `TellMeRetentionJob`): of all she wrote on it only the app's own sentence stays (`TellMeWords`, the customer app's `list.tellText` in six languages: change both
  together), "-" where her words were all her own; also in the title and where our emails quote her. Files she sent go within the hour (`TicketFileRetentionJob`). From our own answers the coordinates go.
  Answered ones are left out of what the team's notifications read every 15 seconds, and don't count when a new ticket is given to whoever has the fewest.
- **Move someone's open tickets** (super admins): `POST /api/v1/admin/tickets/move {fromUserId, toUserId?}` →
  `{moved, stayed}`. To one support person, or (no `toUserId`) shared out by the usual rule (fewest open). Never to
  the person who asked; `stayed` counts the open ones nobody else could take. 400 `NOT_SUPPORT` for anyone not in
  support (or the same person). Same locks as assignment.
- **Open again without emailing**: `POST /api/v1/admin/tickets/{id}/reopen {version}` → the ticket (OPEN, history
  REOPENED, its activity now, so it is at the top of the lists); nobody is emailed. Resolved by someone no longer in
  support, it goes to the support person with fewest (or Unassigned). 409 `TICKET_CHANGED`. For someone who came
  back by phone. A support person's "other tickets from them" count is of their own only (what their search shows).
- **My requests** in the customer and partner apps: `GET /api/v1/helpdesk/tickets` (the latest 30 of my own,
  newest activity first: id, number, subject, status, createdAt, lastMessageAt, `lastReplyAt`), `GET
  /api/v1/helpdesk/tickets/{id}` (`{ticket, messages}`, the `ticket` with the same fields; messages: each with `fromSupport`, the support person's first name, body, attachments count, time;
  never the internal history, and never an email from an address we couldn't prove; 404 when it isn't mine), `POST
  /api/v1/helpdesk/tickets/{id}/messages {message}` (2–5,000 characters; it goes back to support, reopened if
  resolved; 429 `TOO_MANY_MESSAGES` past 20 messages of theirs an hour, new questions and emails included; the same
  words sent again within two minutes, after a lost answer, are kept once). Support's replies are still emailed as
  before. Migration V47 indexes messages by author for that count.
  `lastReplyAt` (ISO time, or `null`) is when support last wrote on the ticket: a reply that also resolves it counts
  (that ticket is `RESOLVED`, never `WAITING`, so the apps' "answered" dot reads `lastReplyAt` newer than what the
  person last read, not the status); the person's own messages never change it. The list reads it in the same
  statement (each ticket's newest `OUT` message, backwards through `ix_ticket_messages_ticket (ticket_id, seq)`),
  the single ticket from the messages it already reads: no new index or migration.
- Attachments stay in the support Gmail copy (decided): the apps and the admin website show how many there were.

### Support tickets (V46; admin app 0.10.0, customer app 0.15.0, partner app 0.16.0)

Questions from **Need help** and the support chat in the customer and partner apps become tickets
(`CLZ-1001`, `CLZ-1002`, …), answered on the admin website. Module `in.apnidukan.helpdesk`.

- **Support people**: an `ADMIN` with the new designation `SUPPORT` (Team page; no pincodes). They see only the
  tickets given to them; `TeamRole.onTeam()` is now false for them, so every business, dashboard, assignment and
  strikes page answers 404 and the Team and stats pages 403 `SUPER_ADMIN_ONLY`. Super admins see every ticket.
- **Who gets a ticket**: the support person with the fewest open (not resolved) tickets, at random among those tied
  (`TicketAssigner`; the team lock shared, then the helpdesk lock, then rows, so simultaneous tickets spread evenly
  and a team change never deadlocks with it). Nobody in support: **Unassigned** (super admins). Someone joining
  support takes the Unassigned ones; someone leaving it (another designation, removed, account deleted) hands
  their open tickets to the others.
- **From the apps**: `POST /api/v1/helpdesk/tickets {app: CUSTOMER|PARTNER, subject?, message}` → 201
  `{id, number, sentTo}`. Needs a verified email and a name (403 `PROFILE_INCOMPLETE`, `details.missing`); message
  10–5,000 characters; at most `app.helpdesk.new-per-hour` (5) new tickets an hour (429 `TOO_MANY_TICKETS`).
- **By email**: Cloudflare Email Routing hands every email to `support-email-worker/worker.js`, which forwards a copy
  to the support Gmail and posts the raw email (over 1 MB: parked in R2, headers only posted; see round 4b) to
  `POST /api/v1/helpdesk/inbound`, signed
  (`X-Helpdesk-Timestamp`, `X-Helpdesk-Signature` = hex HMAC-SHA256 of `"timestamp.body"` under
  `HELPDESK_INBOUND_SECRET`; 403 `BAD_SIGNATURE` when missing, wrong or 5 minutes off). Auto-replies, bounces,
  newsletters and our own domain's emails are ignored; the same Message-ID from the same sender twice is one email.
  **A forged From is never trusted**: only when Cloudflare's own results header (the topmost
  `ARC-Authentication-Results`/`Authentication-Results` from `mx.cloudflare.net`) has its DMARC pass for that domain (`MailProof`) is the sender's
  account found by verified email (profile shown); otherwise the ticket is from an unknown sender, marked
  `senderVerified: false`, and the acknowledgement doesn't quote their words. A reply with `[CLZ-n]` in the subject
  from the ticket's address (or the account's current verified email) goes into that ticket and reopens it. **A person's other
  email makes a ticket and gets one automatic reply (V316, see "Support chat")**; a machine's stays in the support Gmail. HTML is read in one pass (at most
  200 KB), NUL and control characters are dropped.
- **Emails we send** (queued in `ticket_emails` with the change, sent by `TicketEmailJob` every 15 s, one at a time,
  each claimed just before sending and with Resend's `Idempotency-Key` = the email's id, so none goes twice; from
  `Clozest Support <support@clozest.in>`, replies to support@clozest.in; tried again after 1, 5, 15 minutes, then
  FAILED and shown on the ticket; logs say "ticket email", never the subject): "We've got your request (CLZ-n)" on
  creation, and each reply (to the account's current verified email, signed with the support person's name only,
  their last message quoted).
- **Admin website** (`/api/v1/admin/tickets`): `GET ?view=ACTIVE|OPEN|WAITING|RESOLVED|UNASSIGNED&assignee=&before=&beforeId=`
  (50 a page, newest activity first), `GET /counts`, `GET /stats` (super admins), `GET /{id}` (conversation, history,
  the person's profile from each module's `ProfileFacts`, logged as PROFILE_VIEWED), `POST /{id}/reply
  {seenSeq, body, resolve}` (409 `NEW_MESSAGE` if they wrote after `seenSeq`, `NOT_YOURS`, `REQUESTER_GONE`),
  `POST /{id}/close {seenSeq}` (no email; 409 `NEW_MESSAGE`), `POST /{id}/assign {version, assigneeId}` (super
  admins; 409 `TICKET_CHANGED`, 400 `NOT_SUPPORT`, 400 `OWN_TICKET`: never to the person who asked). A ticket is
  never given to the person who asked it. The Team page's members carry `openTickets`; a super admin holding tickets
  who is demoted or removed hands them on like a support person.
- Deleting an account forgets its address and name on its tickets (also those emailed from its verified address),
  cancels emails still waiting to go to it, and blanks the address and text of every email to it; deleted people show
  as "Deleted account".
- The push services' contact (VAPID subject) default is now `mailto:support@clozest.in`.

New settings: `HELPDESK_INBOUND_SECRET` (at least 32 characters; the worker's `HELPDESK_SECRET`; empty refuses every
email), `SUPPORT_EMAIL_FROM` (default `Clozest Support <support@clozest.in>`), `SUPPORT_EMAIL` (reply-to, default
`support@clozest.in`). Deploy the backend first, then the apps, then the worker.

### API changes for the edit code per device, closing and handing over (V45; partner app 0.15.0)

- **The edit code works on the device it was entered on.** Each sign-in on a device is a session: its refresh
  tokens keep its id through every swap (`refresh_tokens.session_id`, V45) and the access tokens carry it (`sid`).
  The unlock is kept per session (`edit-unlock:{userId}:{sessionId}`), so another device signed in to the same
  account (a phone left signed in at the salon, another computer) needs its own code; a copied token shares its
  device's sign-in until reuse detection ends every session. A token from before V45 starts its
  session on its next refresh (nobody is signed out); an access token from before the deploy (15 minutes at most)
  shares one key.
- **Closing a verified shop** (`POST /shops/me/close`) and **asking someone to take it over**
  (`POST /shops/me/handover`) need the code on this device too: 403 `EDIT_LOCKED` otherwise (for a hand-over
  before the day's count, so asking without the code doesn't use a request). A draft needs none.
- `EDIT_LOCKED`'s words: "Your shop is verified: confirm it's you with the code we send to your phone first."

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `POST /auth/me/edit-unlock`, `GET`, `DELETE` | per person | per device session | none (partner: nothing changes) |
| `POST /shops/me/close`, `POST /shops/me/handover` | no code | 403 `EDIT_LOCKED` on a verified shop without the code | partner app: the code sheet on Close and Hand over |

### API changes for address change requests and the edit code (V44; partner app 0.14.0 and admin app 0.9.0 use them)

**Address change requests.** Once the field team verified the address the owner asks them for a new one in the
partner app: `POST /shops/me/address-request` `{version, addressLine, area, city, pincode, latitude, longitude}` (201,
the request). It waits in `address_change_requests` (one per shop; a new one replaces it); the shop keeps its old
address and stays live and bookable, and a live shop waits in the Re-check list. The field team sees it on the shop's
page (`addressRequest`) and as `addressRequested` in the lists. **Approve** the shop and the request is applied with
it (the address and pin are the shop's, a timeline note, `SHOP_ADDRESS_CHANGED` to the owner, pending booking
messages get the new address); **decline** it with a reason (`SHOP_ADDRESS_DECLINED`, he keeps his address). Changing
the address directly (`PATCH /admin/shops/{id}/address`) answers a waiting request too (CANCELLED). Every request,
cancel and decline gives the shop a new version, so a decision on a page loaded before answers 409 `SHOP_CHANGED`.
A live shop waiting only because of the request (nothing else changed since its last check: GSTIN, Udyam, photos,
video) stops waiting when the request is taken back, declined, or answered by the field team's own change. A waiting
request is cancelled when the shop is suspended, closed or handed over (it was the old owner's). Ending a re-check
that way isn't a check: "What changed" compares with the version the field team last approved
(`shops.checks`, V41), so an unchecked edit made before (a new name) still shows.

**The edit code.** On a verified shop (`addressLocked: true`) the owner's changes to its details (name, owner's name,
GSTIN, Udyam number, photos, video, registration document, an address change request) need a code sent to his own
phone in the last 15 minutes: `POST /auth/me/edit-code` (202), then `POST /auth/me/edit-unlock` `{code}` → `{until}`.
One code unlocks every edit until then; `GET /auth/me/edit-unlock` → `{until}` (null when locked); `DELETE` locks at
once (Done). The answers also carry `secondsLeft` (count down from it: a phone's clock may be off). Only a shop's
owner can ask for the code (403 `OWNER_ONLY`). Without it: 403 `EDIT_LOCKED`. A draft (also one sent back after it
was approved before) or a first visit asks for no code (the owner is registering);
services, hours, barbers and offers don't either. Kept in Redis (`edit-unlock:{userId}`). A test number in OTP test
mode gets no SMS and takes any 6 digits, as at sign-in.

**Barbers see the offers.** `GET /salon/offers/current`: the offers running today or to come, for anyone in the salon
(services and hours were readable already); without the owner's numbers.

**Deploying:** backend, then the admin website, then the partner app, close together: an old partner app can't
change a verified shop's details (it can't ask for the code: the save shows "confirm with the code we send to your
phone first"), and an old admin website doesn't show an address request, which Approve then applies unseen.

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `POST /shops/me/address-request` | none | new (owner; the code): 201 the request; 409 `ADDRESS_NOT_LOCKED` (not verified yet: `PATCH /shops/me`), `WRONG_STATUS` (suspended, closed), `SHOP_CHANGED`; 400 `VALIDATION_FAILED` (also the same address) | partner app: Request address change |
| `GET /shops/me/address-request` | none | new (owner): the latest request (`PENDING`, `APPROVED`, `DECLINED` with `reason`, `CANCELLED`); 204 if none | partner app: the waiting or declined card |
| `DELETE /shops/me/address-request?version=` | none | new (owner): takes the waiting one back; 204 | partner app: Cancel request |
| `POST /admin/shops/{id}/address-request/decline` | none | new: `{version, reason}`; 409 `NO_ADDRESS_REQUEST` when none waits | admin app: Decline with a reason |
| `POST /admin/shops/{id}/approve` | | also applies the waiting address request | admin app: say so before approving |
| `GET /admin/shops`, `/admin/shops/{id}` | | each shop adds `addressRequested`; the page adds `addressRequest` (null if none waits) | admin app: the badge and the old-vs-new card |
| `PATCH /shops/me`, `PUT /shops/me/photos`, `PUT /shops/me/video`, `PUT`/`DELETE /shops/me/registration-document` on a verified shop | | 403 `EDIT_LOCKED` without the code (saving what is there already: as before) | partner app: Edit → the code → 15 minutes |
| `POST /auth/me/edit-code`, `POST`/`GET`/`DELETE /auth/me/edit-unlock` | none | new | partner app: the code sheet, the countdown, Done |
| `GET /salon/offers/current` | none | new: running and upcoming offers for anyone in the salon | partner app: the barber's Salon info |
| `PATCH /shops/me` 409 `ADDRESS_LOCKED` | "Ask them to change it for you." | "Ask them with Request address change." | none |
| messages | | new type `SHOP_ADDRESS_DECLINED` (owner; opens `/setup/address`) | partner app: its icon |

### API changes for re-checks while live (V41–V43; partner app 0.14.0 and admin app 0.9.0 use them)

**What changed once the field team has verified a shop** (before: an owner's new address, pin, photo or video sent an
approved shop back to `PENDING_VISIT`, hidden from customers, with its helpers and barbers locked out of the partner
app, so bookings already made couldn't be started):

- **The address and map pin are locked for the owner** (`addressLocked: true` on `GET /shops/me`): `PATCH /shops/me`
  with a new address line, area, city, pincode or pin answers 409 `ADDRESS_LOCKED`. The field team changes it:
  `PATCH /admin/shops/{id}/address` (no re-check: they checked it; a note on the timeline; the owner gets
  `SHOP_ADDRESS_CHANGED`; pending booking messages get the new address). Locked from the first approval on, whatever
  the status (a sent-back or reinstated shop that was approved before too). The owner asks for it in the app (see
  "address change requests" above).
- **A photo, the salon video, the GSTIN or the Udyam number:** the shop stays APPROVED, live and bookable (its team
  works as usual); `recheckSince` (owner only) is set and it waits in the field team's Re-check list.
- **The field team on a re-check:** Approve (`SHOP_RECHECKED` to the owner) or **Ask the owner to fix**
  (`POST /admin/shops/{id}/ask-to-fix`, the same body as reject: it stays as it is and keeps its place in the queue,
  the owner sees the reason in `statusReason` and gets `SHOP_FIX_ASKED`; his next change answers it). Suspend as
  before. **Send back** (to DRAFT) is now only for `PENDING_VISIT`: a live re-check answers 409 `WRONG_STATUS`.
- Approving a re-check no longer marks a registration document added meanwhile as checked (it keeps its own check).

**Deploying:** deploy the backend first, **with one replica** (or at a quiet moment): during a rolling deploy the old
copy doesn't know `recheck_since`, and an owner edit or a decision it saves on a shop the new copy put in a re-check
breaks V41's check (500) until the old copy is gone. Then the apps. Old apps keep working: an old partner app still
offers address editing (the save answers `ADDRESS_LOCKED` with what to do) and shows a re-checked salon as plain live;
an old admin website shows it in the Re-check list with Suspend only.

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `PATCH /shops/me` | a live shop's new address or pin: back to `PENDING_VISIT` | 409 `ADDRESS_LOCKED` once approved; a new GSTIN or Udyam number: stays `APPROVED` with `recheckSince` | partner app: the address read-only after approval, the words before saving |
| `PUT /shops/me/photos`, `PUT /shops/me/video` on a live shop | back to `PENDING_VISIT` | stays `APPROVED` with `recheckSince` | partner app: "stays live" |
| `GET /shops/me` and shop answers | | adds `recheckSince` (owner only, else null) and `addressLocked`; `statusReason` also holds a fix asked for | partner app: the waiting card with the reason |
| `GET /admin/shops`, `/admin/shops/{id}` | | each shop adds `waitingForVisit`; `group` `RECHECK` for a live shop waiting (no longer `LIVE`) | admin app: Approve / Ask the owner to fix / Assign by `waitingForVisit` |
| `POST /admin/shops/{id}/approve` | `PENDING_VISIT` only | also a live shop waiting for its re-check | admin app: the words after approving a re-check |
| `POST /admin/shops/{id}/reject` | | `PENDING_VISIT` only (a live re-check: 409 `WRONG_STATUS`) | admin app: not offered for a live re-check |
| `POST /admin/shops/{id}/ask-to-fix` | none | new: `{version, reason, note?, checklist?}` for a live shop waiting for its re-check | admin app: the new decision |
| `PATCH /admin/shops/{id}/address` | none | new: `{version, addressLine, area, city, pincode, latitude, longitude}`; any status but CLOSED; a field agent only for a business assigned to them | admin app: Change address |
| timeline | | new entry `FIX_ASKED` (doesn't move `statusSince`); an address change is a note | admin app: its label |
| messages | | new types `SHOP_RECHECKED`, `SHOP_FIX_ASKED`, `SHOP_ADDRESS_CHANGED` (owner) | partner app: the inbox icons |
| `POST /auth/email/verify` 409 `EMAIL_IN_USE` | "This email is already used by another account" | says what to do: "…already on another Clozest account, which uses a different mobile number. Sign in with that number instead, or use another email." | none: both apps show the message as it comes |

### API changes for changing the phone number (no migration; customer app and partner app use them)

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `POST /auth/me/phone/send-code`, `POST /auth/me/phone` | none | new: change the number while signed in | both apps: Profile → Mobile → Change; save the new tokens |

### API changes for saved places (V40; customer app 0.11.0 uses them, old apps are unaffected)

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `GET`/`POST /me/places`, `PUT`/`DELETE /me/places/{id}` | none | new: a customer's saved places | customer app: the place list and the address form |
| `POST /me/places/geocode`, `/me/places/reverse-geocode` | none | new: address search for customers | customer app: "Find on map", "Use current location" |
| `POST /shops/geocode`, `/shops/reverse-geocode` | | unchanged (owners now have at least 180 of the day's 280 Google lookups to themselves) | none |

### API changes for the city list and price groups (V298 to V302; deploy the backend first; old apps keep working)

Unknown fields are refused, so **no app may send anything of this before the backend is live**.

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /salons/list`, `/salons/list/count` | new; see "The city list" | customer app: the home list, tabs, filters and search |
| `/salon/price-group…`, `/salon/price-suggestions/{id}/answer` | new; see "Price groups instead of levels" | partner app: the group before sending and under Services; the "Levels are gone" card while `levelsGone`; read the group again after saving a service |
| `/admin/price-groups…` | new | admin website: "Price group" of Salon checks; the salon's page |
| `POST /shops/me/submit` | never asks for `level` | partner app: take the question away |
| `PATCH /shops/me`, `POST /shops` | `brandName` and `branchName` without `level` ask for a brand (400 naming the missing one); a blank `brandName` takes it away | partner app: "part of a brand" beside the kind |
| `GET /salon/service-catalog` | "Threading" is "Eyebrow threading"; new: "Bridal trial", "Body massage, 60 minutes" | partner app: its translations and pictures go by these names. A salon that has "Threading" keeps it |

### API changes for the salon's page (V303; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `/salon/page…` | new; see "Your salon's page" | partner app: "Your salon's page" in Setup |
| `GET /salons/{id}` | also `priceGroup, says, knownFor, goodToKnow, landmark, people` | customer app: the salon's page |
| `GET /salons/{id}/barbers` | each has `woman`; `choose` true for one alone who is a woman | customer app: "Woman" under her name; older apps show one person to choose |
| `GET /salons/list` | `knownFor` filled; `womenStaff=true` finds salons | — |
| `GET /me/saved-salons` | each also has `card`, as in `GET /salons/list`; null when `NOT_ON_CLOZEST` | customer app: the same card on both screens; `salon` stays for older apps |
| `GET /salons/{id}` | also `photoSmallUrl`, `insidePhotoSmallUrls` (640 px, in the order of `insidePhotoUrls`, null where there is no copy yet) and `load`, exactly as on the card (null: takes no online bookings now, or nobody can be booked this week) | customer app: small photos first; "Next free" from here, also after a link |
| `GET /salons/list`, `/count` | take `stayInGroup` | customer app: send it once a tab is tapped during a search, and no filtering of its own |
| `PUT /shops/me/photos` | at most 3 inside photos, at least 1 on a live salon (`PhotoKind`; they were 6 and 2): 400 `insidePhotoFileIds` "at most 3 photos of the inside". A salon that has more keeps them, may reorder, retake and remove, and adds none until it is below 3. `POST /shops/me/submit` asks for 1 | partner app: 3 places; an older one shows our message |
| `GET /salons/{id}`, the web page | the first 3 approved inside photos in the owner's order; a card of the salon may still use any approved one | none |
| `GET /salon/staff` | each has `woman` | partner app: "Woman" under her name |
| `GET /bookings/{id}`, `POST /bookings/{id}/rating` | `priceQuestion`; `paidMore` | customer app: the price box under the stars, while `priceQuestion` isn't null. **Not before the backend is live:** an older server refuses `paidMore` |
| `POST /files` (`WORK_PHOTO`), `/salon/page/photos…` | new; see "Our work" (V305) | partner app: "Our work" |
| `GET /salons/{id}`, `POST /salons/{id}/work-photos/{photoId}/reports` | `workPhotos`; new | customer app: "Our work", and "Something wrong with this photo" |
| `/salon/public-number…` | new; see "The number customers can call" (V304) | partner app: the question in Salon details, and the card on Today while `needsAnswer`, with `bookings` and `stopsOn` |
| `GET /auth/me`, `POST /auth/me/phone`, `POST /auth/recover/complete` | `user.customersSeePhone`: his salon shows customers this number, whatever it is changed to; null in a sign-in and a refresh | both apps: said on "Change number" before the codes, and after "lost phone". Older apps ignore it |
| `GET /salons/{id}` | `notTakingBookings` also without a number for customers | none: today's words |
| `GET /salons/{id}`, `GET /bookings/{id}` | `publicPhone`; the booking also `landmark` | customer app: plain text, no call button |
| `/admin/salon-checks…` | new | admin website: "Salon checks" |

### API changes for directions and "I can't find the salon" (V310 to V313; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `POST /directions`, `GET`/`PUT /me/directions` | new; see "Directions inside the app" | customer app: our own map; the yes once, and a switch to take it back |
| a customer's booking, everywhere | also `cantFind {state, canSend, sendFrom, sendUntil, sentAt, seenAt, answeredAt, noAnswerAt, canSendAgain, wontCount, canMoveLater}`; null for a walk-in. `lateCancelFrom` is the start while a cancel wouldn't count | customer app: the button and its states |
| `POST /bookings/{id}/cant-find` | new: the booking. 409 `WRONG_STATUS` with `details.reason` `TOO_EARLY` (`sendFrom`), `HELD_OVER` (`heldUntil`), `CHANGED` | the same |
| `POST /bookings/{id}/reschedule`, `GET /salons/{id}/availability?moving=` | while `canMoveLater`: also under an hour and after the start, later times only (400 `OUTSIDE_WINDOW`) | "Move to a later time" when `canMove` or `cantFind.canMoveLater` |
| `GET /salon/day` | also `cantFind`: all open cards; null: as in the answer before; `[]`: none | partner app: the cards on Today |
| `POST /salon/appointments/{id}/cant-find/seen`, `/answer` `{answer}` | new: 204; the card. 409 `ALREADY_ANSWERED` (`details.answer`, `answeredBy`), 403 `NOT_ALLOWED`, 409 `WRONG_STATUS` (`HELD_OVER`, `CHANGED`, `NOT_ASKED`, `REASSIGNED`) | partner app: "seen" once the card is on the screen |
| `POST /shops/geocode`, `/me/places/geocode` | an address somebody asked for before comes with `precision` `AREA` and the address as typed | none: the pin is dragged as today |
| `GET /web/salons/…` | also `profile`; `level` null with it | the website |

### API changes for a chosen woman, our team's lists and prices (V314 to V317; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `POST /salon/appointments/{id}/reassign` | also `customerSaidYes`; 409 `ASK_CUSTOMER_FIRST` | partner app: "Ask first", then the tick |
| every appointment; `GET /salon/day` | also `choseWoman`; `woman` on each column | who to ask about: chose a woman, isn't one, and isn't who was asked for |
| every booking | also `choseWoman`, `salonSaysYes` | customer app: the words of "says you agreed" |
| `POST /bookings/{id}/reschedule`, `GET /salons/{id}/availability?moving=` | also `anyone`; without it and without `staffId` a booking with `choseWoman` goes to women only | send it when the customer tapped "Anyone" |
| `GET /salon/public-number` | also `takenBack` | partner app: don't ask again |
| `/admin/salon-checks/*`, `/admin/price-groups/{id}/prices`, `/admin/shops/{id}/no-brand` | `page`; new calls, see "Your salon's page", "Price groups" and "The number customers can call" | the admin website |
| `POST /helpdesk/inbound` | `CREATED` for a new email that made a ticket | nobody: the worker reads the status only |

**Going back** to a server from before V314: it gives a booking away without asking, so take the apps back last, and not for long. V315 to V317 don't
disturb it: a number taken back stays off, except "Show my number" of a salon live before the rule.

### API changes after the reviews of 26 Dec 2026 (V318 to V320; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /salon/price-group`, `/admin/price-groups/{id}` | also `fromPrices`; a "from" price isn't in `counted` or `missing` | partner app: "Give {service} one fixed price" |
| `POST /salon/page/photos`, `PUT …/{id}/service` | 409 `NO_PHOTOS_OF_CHILDREN` | partner app: the line, and no such service to choose |
| `GET`, `DELETE /salon/page/shown-as-woman` | new; the notification `SALON_SHOWN_AS_WOMAN` opens `/salon/shown-as-woman` | partner app: that screen, also for barbers and helpers |
| `PUT /salon/page/landmark` | 409 `LANDMARK_TAKEN_OFF` | partner app: its words |
| `PUT /salon/public-number` | 429 also for a number that got five codes, and for a fourth landline in a day | none: today's words |
| a customer's booking | `lateCancelFrom` in the past after a late move, and an hour before the start once "I can't find the salon" was sent; `cantFind.wontCount` with `salonSaysYes` | customer app: only what `lateCancelFrom` says; say it before a late move |
| `GET /salons/{id}`; `GET /salons/list`; `POST /directions` | 429 past 200 salons, 100 pages, 10 ways a day | customer app: the message; round `lat` and `lng` to 3 decimals in web addresses |
| `/admin/salon-checks/photos…` | `falseReportsOf` in `decide`; `removedByOwner`; `check` `CHILD_SEEN` | the admin website |
| `POST /admin/salon-checks/salons/{id}/landmark/take-off`; `GET …/numbers` | new; `couldBeMobile` | the admin website |
| `POST /admin/salon-checks/photos/{id}/told` | new: told by email, phone or chat; `reports[]` has `how` and `note`, and no `userId` for these | the admin website |
| `POST …/photos/{id}/decide` | `OFF` for any photo on the page, without a report | the admin website: "Take it off" |
| `GET …/salons/{id}/shop-photos`, `POST …/shop-photos/{photoId}/take-off` | new; the notification `SALON_PHOTO_TAKEN_OFF` opens `/setup/photos` and says the salon stays open for bookings only when it takes them (`OnlineBookings.open`: live, not paused, paid, with a number); the photo is `SENT_BACK` with the new reason `NOT_ALLOWED` | the admin website; partner app: the reason's words |
| a visit named to support, for our team | adds `cantFind` | the admin website's ticket |
| `POST /admin/salon/strikes/{id}/remove` | the customer is told: `STRIKE_REMOVED`, opens `/bookings/{id}` | customer app: nothing new, the usual booking page |

**What rings for our team, day and night.** The server has no quiet hours anywhere; only a phone's or browser's own can keep a ring silent, so whoever
is on call must let the admin website through. A photo said to be nude, faked or of somebody under 18 (`TEAM_PHOTO_URGENT`) rings at once, after 30,
60, 90 and 120 minutes, then every 2 hours until somebody decides. It rings for every support person and super admin who turned notifications on.
Whatever nobody does, a photo said to be nude is off the page after two hours at the latest. A ticket's promise rings before it ends and once more at the
last moment: 4 hours and 1 hour before the 24 hours, on day 5 and 4 hours before the 7 days.

**Known, for after the launch:** an owner's note about his price group, an answer to "Did you pay more?" and an owner's reply about "Women staff" don't
ring; they wait in "Salon checks", counted beside its name.

**A salon's own photos.** Taken off, one is gone from the app at once and from the web page within about a minute; a link somebody opened before works until it
runs out. Locking away as evidence exists for work photos and cards' pictures only: for a salon's own photo, keep the ticket and tell the super admins.

### API changes of the last round of 26 Dec 2026 (V321 to V324; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /salon/staff`, every answer about one of the staff | also `askSamePerson`, true for nearly everybody with a sign-in or an invitation too | partner app: ask before another name is saved |
| `PATCH /salon/staff/{id}` | also `samePerson`; left out while it has to be asked: 409 `SAME_PERSON_NEEDED`, nothing saved. `false`: `loginPhone` and `invitedPhone` are null in the answer | on the 409 read again and ask; send the answer; say before the tap that the sign-in ends; offer to invite the new one |
| a booking on the salon's screens | `requestedStaffId` null once whom they asked for is somebody else | none: `choseWoman` and nobody asked for means ask first |
| `POST /bookings/{id}/reschedule` | the answer's `unchanged` true: this call changed nothing; `anyone` at the same time ends an open question | customer app: `byName` on every tap on a person; never "Moved" when `unchanged` |
| a customer's booking | `barber` and `requestedBarber` may have the same id with two names | go by `barberChanged`, never compare the ids |
| `POST /bookings/{id}/reschedule` | also `byName`; `anyone` counts for every booking the salon changed the person of | customer app: `byName` when they tapped the person, or "Move to … with {name}" |
| every booking | also `womanNotTold` | customer app: the line under "You chose …" |
| `POST /bookings`, `POST /bookings/{id}/reschedule`, `/keep-barber` | also `person`; 409 `PERSON_CHANGED` | customer app: send the number beside the name she saw |
| `GET /salons/{id}`, `GET /salons/{id}/barbers`, every booking's `barber` and `requestedBarber` | also `person`; past bookings show who it was then | compare id and `person` |
| `BOOKING_EARLIER_SLOT` | the link has `&with={staffId}&person={number}` | customer app: name the person on the button; without it no button while `barberChanged` |
| `TeamPhoto` | also `ownSalon`; then `userId`, `name` and `note` of its reports are null | the admin website: "You belong to this salon" |

### API changes for the salon web page (V288; deploy the backend first; old apps keep working)

| Call | Now | Who uses it |
| --- | --- | --- |
| `GET /web/salons/{id or linkCode}` | new; with our website's secret only. December 24: more fields, `?service=` alone is today; what was there is unchanged | the website's server; see "The salon web page" |
| `GET /shops/me`, `POST /shops`, `PATCH /shops/me` and the other answers with the shop | add `linkCode`, a salon's; null for a kirana | partner app: `clozest.in/s/{linkCode}` where it shares the salon's link (the long link keeps working) |

### API changes after the reviews of 23 Dec 2026 (V287; nothing of it was live before)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `POST /salon/offers/preview`, `/salon/offers…` | `message.customers` is `{count, fewerThan5}` or null, rounded down (5, 10, 20, 30...), below 5 (0 included) without a number; `afterAnother`; no `ANOTHER_WAITING`. The old `customers` and `notified` are rounded the same, 0 below 5 and while it is held | partner app: "to fewer than 5 customers"; "Your other offer's message goes first" |
| `GET /salon/dashboard` | `due.auto` always 0; `customersOnClozest` without deleted accounts and own people | partner app: the reminder line without a number |
| `GET /salon/customers/{id}/whatsapp` | `wishedOn` always null | partner app: take the line off |
| `PUT /salons/{id}/messages`, `/offer-messages` | their own 60 a minute | none |

### API changes for a customer who came late (V296, V297; deploy the backend first; old apps keep working)

A walk-in added from a missed booking (`lateBookingId`) means she came: in the same transaction the missed mark and its strike go,
for good. The owner and helpers do it for any booking, staff with walk-in access for their own only (as the partner app shows
it; another's: just the walk-in). She is told (type `BOOKING_NO_SHOW_UNDONE`, its own words; a "Missed booking" message
still waiting is cancelled). The booking's row is locked before any barber's, as reassigning does; NO_SHOW, or CONFIRMED past its 10
minutes (the job marks once a minute), at most 24 hours after its start. Anything else: the walk-in is added and nothing else changes.
The booking stays `CANCELLED_BY_SALON` / "No-show undone" for installed apps; `appointments.late_booking_id` on the walk-in says why.
These are left out of the history's counts and our own daily `visits` by status (`NOT_CAME_LATE`), and still count as brought by
an offer or a card (`NOT_CANCELLED`): she booked and came. Whatever waited to be sent about the booking is cancelled.

| Call | Now | What the apps should do |
| --- | --- | --- |
| `POST /salon/walk-ins` | takes `lateBookingId`; the answer has it when the mark went, else null | partner app: send it from "Add as walk-in" on a missed booking, only once this is live (an older backend refuses unknown fields) |
| the salon's appointments (`/salon/day`, `/salon/history`, ...) | add `cancelReasonCode` (`CAME_LATE`, `NO_SHOW_UNDONE`, null) and `lateBookingId`; tags from before match nothing | partner app: "Came late" |
| a customer's booking | `cancelReasonCode` may be `CAME_LATE` | customer app: its own words |
| a visit named to support (ticket messages, the support chat) | adds `cancelReasonCode` | admin website: "came late" |

### API changes after the first real walk (V295; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `POST /shops/me/helpers`, `PUT /salon/staff/{id}/login` | take `walkIns` | partner app: send the owner's choice with the invitation, only once this is live (an older backend refuses unknown fields) |
| `GET /shops/me/invites`, `GET /me/invites` | add `walkIns` | partner app: show it |
| `GET /salon/day` | adds `mayAddWalkIns`, for the caller, also with `since`; tags from before it match nothing | partner app: no need to ask `/salon/walk-ins/prices` for that |
| a customer's booking | adds `cancelReasonCode` (`NO_SHOW_UNDONE` or null); `cancelReason` stays "No-show undone" | customer app: its own words for the code |
| messages `SHOP_APPROVED`, `SHOP_NOT_APPROVED` | "Your salon ..." to a salon; the types stay | none |

### API changes without "Featured nearby" and links on cards (V308; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `/featured…` | nothing: `{ad: null, more: false}`, an empty list, 404 `CARD_NOT_FOUND`, 204 | customer app: take it out |
| `GET /salon/cards` | two cards; no `fewPeople`, `tryAnother`, `pricesOn`, `card.services`; `prices` empty; `openedLink`, `tappedCall`, `card.link` null; never `PAUSED` or `NOT_BOOKABLE` | partner app: take out the third card, the link and Call |
| `PUT /salon/cards/{kind}` | `link` and `services` are read and left out; `showPhone` left out keeps what it was; `NEW_PEOPLE` 400 | partner app: stop sending them |
| `POST /salon/cards/link` | always 400 `CARD_LINK` | partner app: take it out |
| `GET /me/cards/{id}`, `GET /web/salons/{id}` | `link` and `phone` always null | customer app, website: take them out |
| `POST /admin/salon-cards/{id}/take-off` | reason `LINK` is refused (400) | admin app: take it out |

### API changes for reports on cards (V294; deploy the backend first)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /admin/salon-cards/waiting?page=` | new: `{cards, total, page, perPage}` | admin app, instead of `/reported` |
| `POST /admin/salon-cards/{id}/fine` | `lastReportAt` may be null | admin app: send what the list gave |
| `/admin/salon-cards/checks` | `why` may be `HIDDEN` | admin app: its words |
| `/me/cards/{id}/report`, `/featured/{id}/report` | may be sent again | customer app: "Tell us" stays |
| `GET /salon/cards`, `/featured...` | `pricesOn`: the day the prices are of | both apps: on a shared "Our prices" |

### API changes for ads of salons nearby (V293; deploy the backend first)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `/featured`, `/featured/all`, `/featured/{id}`, `/featured/seen`, `/featured/hidden/{salonId}`, `/featured/{id}/report` | new | customer app |
| `GET /salon/cards` | a third card, `NEW_PEOPLE`; each card adds `canChoose`, `fewPeople`, `tryAnother`; `card` adds `services`; adds `prices`; `state` may be `PAUSED` or `NOT_BOOKABLE` | partner app |
| `PUT /salon/cards/{kind}` | takes `services` | partner app |
| `GET /salons/{id}` | `phone` also while the ad shows it | none |
| `/admin/salon-cards` | `kind` may be `NEW_PEOPLE` | admin app: its name |

### API changes for own pictures and words (V291; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /salon/cards` | adds `own`, and `next` on each card; `state` may be `CHECKING` or `REFUSED` | partner app: "My own photo", the card being checked, why it was refused |
| `POST /files` | takes `CARD_PHOTO` | partner app: the upload |
| `/admin/salon-cards/checks` | new | admin app: "A person must decide" |
| `GET /salon/cards` | `state` may be `HIDDEN` (V292) | partner app: "We are checking this card" |
| `PUT /salon/cards/{kind}/phone` | new | partner app: "Show my number" alone |
| `GET /admin/salon-cards/reported` | hidden ones first; each card adds `hiddenAt`; `?shopCode=` on `/admin/salon-cards` | admin app |

### API changes for the salon cards (V290; deploy the backend first; old apps keep working)

Only added calls and fields; see "Salon cards".

| Call | Now | What the apps should do |
| --- | --- | --- |
| `/salon/cards`, `/me/cards` | new | partner app: "My own card"; customer app: the card full screen, what was seen, "Tell us" |
| `GET /me/notifications` | each item adds `card`, or null; its `url` may end with `card=<id>` | customer app: the small picture |
| `GET /salons/{id}` | adds `phone`, or null | customer app: "Call the salon" |
| `GET /web/salons/{id}` | adds `card`, `link` (or null) and `shopNumber` | the website |
| `/admin/salon-cards` | new | admin app: reported cards, take off |

### API changes for the business's registration (V286; deploy the backend first; old apps keep working)

Only added calls and fields; see "The business's registration".

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET` / `PUT /salon/registration` | new | partner app: the question, and its row in Salon |
| `GET /salon/dashboard` | adds `registrationWaiting` | partner app: the card that asks, while true |
| `GET /salons/{id}` | adds `registration {paper, number}`, never null; `licensedUntil` stays null | customer app: the one line, instead of always "the salon hasn't told us yet" |
| `GET /admin/shops/{id}` | `salon.registration {kind, number, answeredAt}`, null: not answered | admin app: a line on the shop's page |

### "Staff" in the server's messages, and four parlour services (no migration; old apps keep working)

The server's own words (error messages, notifications, SMS values, a ticket's facts for support) say "staff", the person's name or
"someone" instead of "barber", in all six languages, as the apps do. Error codes, field names, enum values, template
keys, database values and logs are unchanged. The apps translate some error messages by their English sentence, so an
app that doesn't have the new sentence yet shows it in English. A closed salon's people are named "Staff" from now on
(rows already named "Barber" keep it). The approved SMS and WhatsApp templates at the providers are not changed.

`GET /salon/service-catalog` adds Make-up (60 min), Bridal make-up (180), Mehendi (60) and Saree draping (30), and
`priceIsFrom` (true for the first three). Its order follows the salon's kind.

### API changes for New on Clozest and the emptiest time (no migration; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `GET /salon/dashboard` | adds `newOnClozest`, `customersOnClozest`, `busy.next` | partner app: the first card, "Next time with few customers" |
| `GET /salon/dashboard/new-customers`, `/free-days` | new | partner app: the names; "Share free times" |
| `GET /admin/tickets/{id}` | `manualAck` texts end with the whole complaint | admin app: none (they are copied as they are) |

### API changes for the hours and the weekly limit of offer messages (V283; deploy the backend first; old apps keep working)

| Call | Now | What the apps should do |
| --- | --- | --- |
| `POST /salon/offers/preview` | adds `message {goes, now, at, customers, afterAnother, why}` | partner app: say when it goes and to how many, or why none goes |
| `/salon/offers…` | each offer adds `message {state, at, customers, afterAnother}` | partner app: "Message tomorrow at 9 AM to 34 customers", "Message sent to 34 customers" |

### API changes for saved salons and stopping a salon's messages (V284, V285; deploy the backend first; old apps keep working)

Only added calls and fields; see "Saved salons, and salons whose messages a customer stopped".

| Call | Now | What the apps should do |
| --- | --- | --- |
| `PUT` / `DELETE /me/saved-salons/{id}`, `GET /me/saved-salons` | new | customer app: the heart, the row on Home, the list |
| `PUT /salons/{id}/messages`, `GET /me/stopped-salons` | new | customer app: "Stop messages from this salon", "Start again", the list in You |
| `GET /salons/{id}` | adds `saved`, `messagesStopped`, `salonMessages` (`NONE`, `ON`, `STOPPED`); `offerMessages` is false while all is stopped | customer app: "Stop messages from this salon" when `ON`, "Start again" when `STOPPED`, neither when `NONE`; while `messagesStopped`, no offer switch |
| `PUT /salons/{id}/offer-messages` | while all is stopped it answers `{on: false}` and changes only what "Start again" brings back | none |
| `GET /salon/dashboard` | adds `saved {count, fewerThan5}`, rounded down | partner app: "Fewer than 5 people saved your salon", or "30+" |

### API changes for the lowest price before an offer (V282; deploy the backend first; old apps keep working)

Only added fields; what each means is under "The lowest price of the 30 days before an offer".

| Call | Now | What the apps should do |
| --- | --- | --- |
| `POST /salon/offers/preview` | each service adds `offerPrice`, `lowestOn`; the answer adds `percentShown`, `lowerServices`; `customers` is 0 when no message would go | partner app: both prices per service, no "20% off" when `percentShown` is null, "Publish" when nothing is lower |
| `/salon/offers…`, `GET /salons/{id}` | `offer` adds `percentShown`, `lower`, `prices`; `allServices` false for customers once a later service isn't in it | never use `percentOff` in customers' words |
| `GET /salons` | `offer` adds `id`, `from`, `until`, `percentShown`, `lower`, `service`, `moreServices` | customer app: the badge names a price, or shows none |
| `GET /salons/{id}/services`, `/availability`, booking answers | `offerPrice`; `offerPrices`, `offerIds`, `lowestTotalPaise`; `totalLowestPricePaise` | customer app: cross out the lowest price, never `listPricePaise` |
| `PATCH /salon/services/{id}`, `POST /salon/services`, `/batch` | optional `priceChecked`; answers add `priceUnderHalf` | partner app: ask before saving |
| `POST /bookings/{id}/reschedule` | optional `expectedPricePaise`: 409 `PRICE_CHANGED` when the new time costs something else, nothing moved | customer app: send the total shown |
| `/salon/walk-ins/prices` | unchanged; `listPricePaise` with `pricedAs: OFFER` isn't the lowest price before the offer | partner app: don't cross it out |
| messages | `BOOKING_OFFER` has new words, and isn't sent when nothing is really lower | none |

### API changes in this version (deploy the backend first, then the apps)

**Salon offers** (V37–V39; partner app 0.10.0 and customer app 0.10.0 use them; old apps keep working, without offers):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `GET`/`POST /salon/offers`, `POST /salon/offers/preview`, `POST /salon/offers/{id}/end` | none | new | partner app: More → Offers |
| `PUT /salons/{id}/offer-messages` | none | new | customer app: the switch on a visited salon's page |
| `GET`/`PUT /me/salon-preferences` | `{comeBackReminders}`, required | adds `salonOffers`; PUT takes either or both (neither: 400) | customer app: the second switch on Profile |
| `GET /salons` | | cards add `offer` (null if none) | customer app: the badge |
| `GET /salons/{id}`, `/services`, `/availability` | | add `offers` and `offerMessages`; `offerPricePaise`; each start's `pricePaise` and `listPricePaise` | customer app: offer prices, "%" on times, Confirm's price |
| booking answers (customer and salon) | | services add `listPricePaise`; the customer's booking adds `totalListPricePaise`; `totalPricePaise` and `pricePaise` are what is paid | customer app: both prices on the booking |
| `POST /bookings/{id}/reschedule` | kept the booked prices | prices again for the new time (an offer there, or none) | customer app: the move screen shows each time's price |
| messages | | new type `BOOKING_OFFER` (customer list) | customer app: opens `/salons/{id}?offer=` |

### API changes in the previous version

**Salon registration, opening hours, ratings and come-back reminders** (V34–V36; partner app 0.9.0, customer app
0.4.0 and admin website 0.7.0 use them; old apps keep working except where said):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `POST /shops/me/submit` (salons) | 200 once photos and video are set | also 409 `REGISTRATION_INCOMPLETE` until a service and the opening hours are set (the registration document is optional) | partner app: the new registration steps (an old partner app can't register a salon any more) |
| `PUT`/`DELETE /shops/me/registration-document`, `POST /files?purpose=REG_DOC` | none | new; the salon stays live, the card shows "Registered" once checked | partner app: the document card, More → Salon → Registration document |
| shop answers (`GET /shops/me`, …) | | add `registrationDocType`, `registrationDocFileId`, `registrationDocCheckedAt` (the owner's only) | partner app types |
| `DELETE /salon/staff/{id}` | none | new: remove a barber for good | partner app: "Remove barber" |
| `POST /salon/staff/me` | none | new: the owner as a barber | partner app: registration question, "Add me as a barber" |
| `POST /salon/closures` | 409 `NO_ACTIVE_BARBERS` without barbers | the salon's closed day even without barbers; 409 `ALREADY_CLOSED` | partner app: holidays at registration |
| hand-over to a barber | his barber sign-in went | he stays a barber | none |
| `POST /salon/services`, `/services/batch` without `sortOrder` | 0 (lists alphabetical) | after the salon's services, in the order sent | none |
| `GET /admin/shops/documents-to-check`, `POST /admin/shops/{id}/registration-document/check`, `/remove` | none | new | admin website: the document section, Businesses → Salon |
| messages | | new `SHOP_DOCUMENT_REMOVED` (shop owner) | partner app: inbox icon |
| `POST /salon/services/batch`, `GET /salon/service-catalog`, `GET`/`PUT /salon/hours` | none | new | partner app: registration steps, Setup → Opening hours |
| service answers and `POST`/`PATCH /salon/services` | | add `returnAfterDays` (14 when left out) | partner app: the field on the service sheet |
| `PUT /salon/staff/{id}/hours` | any hours | inside the salon's hours once set (400 `VALIDATION_FAILED` `hours`) | partner app shows the reason; "Use the salon's hours" |
| `GET /salons` | `{id, name, area, city, distanceKm, photoUrl, distanceMetres}` | adds `addressLine`, `rating`, `topServices`, `serviceCount`, `today`, `openNow`, `closedToday`, `registered` | customer app: the cards |
| `GET /salons/{id}` | `hours` from the barbers | the salon's own hours; adds `closedDates`, `rating` | customer app |
| booking answers | | add `rating`, `rateUntil` | customer app: the rating card |
| `POST /bookings/{id}/rating`, `GET`/`PUT /me/salon-preferences`, `GET /salon/ratings` | none | new | customer app: rating, the switch on Profile; partner app: Ratings |
| messages | | new types `BOOKING_RATE_VISIT`, `BOOKING_COME_BACK` (customer list) | customer app: open `?rate=1`, and `?services=` on a salon's page |
| `GET /admin/shops/{id}` | `salon {barbers, services}` | `salon` adds `serviceList`, `hours`, `ratings`, `ratingAverage`; adds `registrationDoc {type, label, url, checkedAt}`; a change `registrationDoc` | admin website: the salon's setup and document |

### API changes in an earlier version

**Earlier-slot alerts and the 10-minute late allowance** (V33; the customer app needs this for the switch, old apps
keep working):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `POST /bookings` | `{salonId, serviceIds, startAt}` | also takes `earlierAlert` (optional, default false) | customer app: the switch on the confirm screen |
| every booking answer (`POST /bookings`, `GET /bookings/{id}`, `/me/bookings`, cancel, reschedule) | | adds `earlierAlert` (true only while the booking is waiting; a booking made less than an hour ahead stays false) | customer app: show the switch's state |
| `PUT /bookings/{id}/earlier-alert {on}` | none | new: on only while the booking can still be moved (409 `TOO_LATE_TO_MOVE` within the last hour, 409 `WRONG_STATUS` once it can't change); off any time; returns the booking | customer app: the switch on the booking page |
| messages | | new type `BOOKING_EARLIER_SLOT` (customer list), opening `/bookings/{id}?earlier=<startAt>` (since 27 Dec 2026 also `&with=<staffId>&person=<number>`) | customer app: open Move on that time |
| `heldUntil` (bookings), `noShowFrom` (salon screens), the reminder's "Held until" | start + 15 min | start + 10 min; Start refused (`HELD_OVER`) and the automatic no-show from then | apps: nothing (they show what the backend sends); words like "15 minutes" in the apps change to 10 |

**Field agents and assignment** (V30–V32; the admin website 0.6.0 needs this):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `GET /admin/me` | `{adminRole, …}` | adds `designation` (`FIELD_AGENT` for an admin, null for a super admin) | admin website: "Admin · Field agent" |
| `GET /admin/team`, `POST /admin/team` | members by phone only | members with name, email, role, designation, pincodes, `version`; add takes `{phone, email, name, role, designation, pincodes}` (201) | admin website: the Team page and add form |
| `PUT /admin/team/{id}`, `DELETE /admin/team/{id}`, `GET /admin/team/coverage` | none | new, super admin only: edit with `version` (409 `MEMBER_CHANGED`, `TRY_AGAIN`), remove (409 `CANT_REMOVE_YOURSELF`), pincode → agents | admin website: edit, remove, Coverage tab |
| `GET /admin/shops` | | adds `assignedTo {id, name}`; takes `assignedTo` / `unassigned`; a field agent gets only their own | admin website: "Visit by", All / Unassigned |
| `POST /admin/shops/{id}/assign {adminId}`, `POST /admin/assignments/move {fromAdminId, toAdminId}` | none | new, super admin only (409 `OWN_SHOP`, `WRONG_STATUS`; 400 `NOT_A_FIELD_AGENT`) | admin website: Assign / Reassign, Move waiting visits |
| any `/admin/shops/{id}…` read or decision by a field agent | any business | 404 unless assigned to them | nothing |
| `/admin/salon/strikes…` (Support) | any admin | super admin only (403 `SUPER_ADMIN_ONLY`) | admin website: Support under super admin |

**OTP test mode has a test email list** (replaces the example.com rule):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `GET /admin/test-mode` | `{on, until, turnedOnByName, phones}` | adds `emails: [{email, label, addedAt, inUse}]` | admin website: the "Test emails" list |
| `POST /admin/test-mode/emails {email, label}`, `DELETE /admin/test-mode/emails/{email}` | none | new, super admin only (see the table above) | admin website: add and remove test emails |
| `POST /auth/email/send-code`, `POST /auth/email/verify` | a test account's example.com/.org/.net or `.test` address took any 6 digits | a test account's listed test email takes any 6 digits (no email sent); example.com is no longer special. A real person verifying, with the real code, an email a test account holds takes it from the test account | nothing; testers type any 6 digits |

**Salon video at registration** (needed by the partner app before its owners can submit):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `POST /files/video-uploads`, `.../{id}/complete` | none | new (see "The salon video"): a one-time R2 upload link (`expiresInSeconds` too; `durationSeconds` may be null), then record it; 409 `NOT_A_SALON` for a kirana | partner app: the "Salon video" card on registration step 2 |
| `PUT /shops/me/video {version, fileId}` | none | new: sets the salon video (owner) | partner app: after complete |
| `POST /shops/me/submit` | 409 `PHOTOS_REQUIRED` naming the photos | for a salon also names `shopVideoFileId` (a kirana: unchanged) | partner app: block Submit until the video is set |
| `GET /files/{id}/link`, `DELETE /files/{id}` | | 403 `OWNER_ONLY` for a helper on the salon video | nothing (helpers never see its id) |
| `GET /shops/me` | | adds `shopVideoFileId` (owner only; null for helpers and barbers) | partner app: show the video card's state |
| `GET /admin/shops/{id}` | | adds `videoUrl`; a change `shopVideo` ("Salon video") | admin website: a video player on the business page |

**Address search at registration** (optional for the apps):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `POST /shops/geocode` | none | new: the typed address → `{latitude, longitude, precision, formattedAddress}`; 403 `OWNER_ONLY` (helpers, barbers), 404 `ADDRESS_NOT_FOUND`, 429 `TRY_LATER`, 503 `GEOCODING_OFF` / `GEOCODING_UNAVAILABLE` | partner app: "Find my salon on the map" on registration step 1; hide it on `GEOCODING_OFF` |
| `POST /shops/reverse-geocode` | none | new: a GPS point → `{addressLine, area, city, pincode, formattedAddress}`; the same answers and budget as `/geocode`, 400 outside India | partner app: after "Use my location", fill the empty address fields; ignore failures |

**Final review round** (the apps must follow these):

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `GET /salons/{id}` (customer app) | | adds `maxDaysAhead` (1–30, the owner's setting) | draw today plus `maxDaysAhead` day chips (not a fixed number) |
| `POST /shops/me/helpers {phone}` | 200 with the members list; joined at once; 409 `ALREADY_IN_A_SHOP` | **202** `{message, invite: {id, phone, role, staffId, createdAt, expiresAt}}`, the same `message` for any number; nobody joins until they accept. 409 `ALREADY_A_MEMBER`, 409 `TOO_MANY_HELPERS` (helpers + waiting invitations), 429 after 20 invitations a day | shop app: after "Add helper" show "Invitation sent", then reload `GET /shops/me/invites` |
| `PUT /salon/staff/{id}/login {phone}`, `POST /salon/staff {name, phone}` | linked at once (`loginPhone` set); 409 `ALREADY_IN_A_SHOP` | an invitation: `loginPhone` stays `null` and the new `invitedPhone` shows the phone while it waits; 409 `ALREADY_A_MEMBER`, 409 `INVITE_PENDING` (this phone has another invitation here), 429 after 20 a day. `DELETE .../login` also cancels a waiting one | shop app: barber card shows "Invited: <phone>" while `invitedPhone` is set |
| `GET /shops/me/invites`, `DELETE /shops/me/invites/{id}` | none | new: the shop's waiting invitations by phone (no names), cancel one | shop app: a "Waiting" section with Cancel |
| `GET /me/invites`, `POST /me/invites/{id}/accept`, `/decline` | none | new (see "Helpers and barbers join by invitation"): 409 `INVITE_GONE` (`details.status`), 409 `ALREADY_IN_A_SHOP` | both apps: an "Invitations" card with Accept / Decline; after Accept call `POST /auth/refresh` |
| messages | | new types `SHOP_INVITE` (to the invited person), `SHOP_INVITE_ACCEPTED`, `SHOP_INVITE_DECLINED` (to the owner) (partner app list) | show them like other `SHOP_*` messages; `SHOP_INVITE` opens the invitations card (`url: /invites`) |
| `POST /auth/otp/verify`, `/auth/otp/send`, recovery | 429 `LOCKED_FOR_TODAY` also when 50 wrong codes (or 20 codes) came from all networks together | that lock is gone: `LOCKED_FOR_TODAY` now only for the network that made 10 wrong codes; past the all-network numbers, networks that never signed in wait: **429 `TRY_LATER`** with `Retry-After` (60 s to 60 min) | handle `TRY_LATER` like `TOO_MANY_CODES`: "Try again in N minutes" from `Retry-After` |
| `POST /auth/otp/verify` (the number's real holder claiming a test account) | the account kept the testers' email and name | a bare account (no email, no name, no shop: the testers' salon is closed) | the usual "finish sign-up" screens follow (`missing` email and name) |
| `GET /me/notifications/unread-count`, `GET /me/notifications` (first page) | EtagConfig's fingerprint (built from the database each time) | the backend's own `ETag` (`"n1-…"`); `If-None-Match` gives **304 without any database read** while nothing changed | send the last `ETag` as `If-None-Match` on every bell poll (the browser does it for `fetch` only with the header set by hand) |
| `GET /salon/day?since=`, `GET /salon/upcoming?since=` | `seq` "d2…"/"u2…" | `seq` "d3…"/"u3…" (it now holds until when it stays quiet); a "d2" cursor is answered once with `full: true` | nothing: `seq` is opaque, keep sending back the last one |
| `POST /admin/shops/{id}/suspend` | upcoming bookings cancelled in the request | cancelled within seconds by the same background job (SUSPENDED at once); reinstated before it finishes: the rest stay | nothing |
| `POST /shops/me/close` | upcoming bookings cancelled in the request | cancelled within seconds by a background job (the shop is `CLOSED` at once, so no booking can be made meanwhile) | nothing; a customer may see the booking cancelled a few seconds after the close |
| booking messages to the salon | the owner got each new booking, move and cancel by SMS too (when a template was set) | push and in-app only for the owner unless `OWNER_BOOKING_SMS=true`; barbers keep their SMS | nothing |
| salon messages of someone who left a salon | deleted inside the close/removal request | hidden from their list at once, deleted in the background | nothing |
| photo links (`photoUrl` in lists and salon pages) | signed at each server's own moment | the same link on every server for the whole hour, valid at least 60 more minutes | nothing (photos are downloaded once an hour per phone) |

**Earlier in this version:**

Old app versions keep working against this backend; everything new is optional for them, with these differences:

| Call | Before | Now | What the apps should do |
| --- | --- | --- | --- |
| `GET /salons/{id}/availability` | `{date, durationMinutes, starts: [{startAt, time}]}` | adds `freeCancelMinutes` (10) and each start's `lateCancelFrom` | confirm screen: warn when `lateCancelFrom` is less than `freeCancelMinutes` from now |
| booking (`POST /bookings`, `GET /bookings/{id}`, `/me/bookings`, ...) | | adds `lateCancelFrom` | show "free cancel until …" |
| `POST /bookings/{id}/cancel` | late if less than 1 hour before | not late within 10 minutes of booking | nothing |
| `GET /salon/day` | the whole day, ETag | adds `full: true`, `seq`, `setupVersion`, `changed: null`, `removed: null`; `?since=<seq>` gives a delta | partner app: poll with `since` (see "Day board deltas"); old apps unchanged |
| `GET /salon/upcoming` | pages, ETag | unchanged; `?since=<seq>` gives a delta object (see "Upcoming list deltas") | partner app: poll with `since` |
| file calls (`/files/...`) | shop and role from the token | from the database: a token from before a closing, hand-over or removal gets 403 `SHOP_REQUIRED` | nothing |
| `GET /salon/history` | totals on every page | `counts` and `completedPaise` on the first page only (`null` after) | keep the first page's totals |
| `POST /admin/shops/{id}/approve` and the other decisions, `/notes` | | 403 `OWN_SHOP` for an admin working in that shop | admin website: show the message |
| `GET /admin/dashboard`, `GET /admin/shops?group=` | five groups | a sixth, `CLOSED` | admin website: add the group (types: `ReviewGroup`, `ShopStatus` gain `CLOSED`) |
| `GET /shops/me` and shop answers | status DRAFT, PENDING_VISIT, APPROVED, SUSPENDED | also `CLOSED` (seen right after closing) | shop app: add `CLOSED` to the status type |
| `POST /shops/me/close`, `/shops/me/handover` (POST, GET, DELETE), `GET /me/handover`, `POST /me/handover/{id}/accept`, `/decline` | none | new (see "Closing a shop or handing it over") | shop app: Close shop and Hand over screens; a "take over a shop" banner from `GET /me/handover`; after accept or close call `POST /auth/refresh` |
| messages | | new types `SHOP_HANDOVER_REQUEST`, `SHOP_HANDOVER_ACCEPTED`, `SHOP_HANDOVER_DECLINED`, `SHOP_HANDOVER_DONE` (partner app list) | show them like other `SHOP_*` messages |
| `POST /auth/otp/send` (and other code SMS) | 503 `SMS_PAUSED` only at the daily limit | also for numbers without a sign-in in 30 days from 80% of the budget or past the hourly cap | unchanged: show the message, retry after `Retry-After` |

### API changes in an earlier version

Old app versions keep working against this backend, with these differences until they are updated:

| Call | Before | Now |
| --- | --- | --- |
| `GET /salon/upcoming` | up to 200, one list | 100 a page (`afterStart`/`afterId` for the next); an old app shows the first 100 |
| `GET /salon/history` | up to 500, `truncated` | 100 a page with `next`; `truncated` = `next != null`, so an old app shows its "pick fewer days" note above 100 |
| `GET /me/bookings?when=past` | up to 50 | 30 a page (`afterStart`/`afterId`); an old app shows the latest 30 |
| `GET /admin/shops/{id}` | the whole timeline | the first 50 entries + `timelineNext`; the rest from `GET /admin/shops/{id}/timeline` |
| `GET /admin/shops?status=` | the 50 oldest in a status | removed: without `type` and `group`, 400 `VALIDATION_FAILED` (no app used it) |
| `GET /admin/shops?...&q=` | any text | 1–2 letters (not a shop number) is 400 `VALIDATION_FAILED` `{"q": "type at least 3 letters"}` |
| `GET /salon/day`, `/salon/upcoming` | EtagConfig's fingerprint | the backend's own `ETag` (`"s1-…"`); `If-None-Match` and 304 work as before |
| `GET /salons/{id}`, `/services`, `/availability` | no limit | 60 a minute per person, then 429 `TOO_MANY_REQUESTS` with `Retry-After` |
| any request | could run long | a statement past 5 s answers 503 `SERVICE_BUSY` with `Retry-After: 5` |

### Pages (the exact contract)

Long lists come a page at a time (keyset paging: the next page is "everything after the last item", never an offset,
so nothing is skipped or shown twice when items share a time, and a deep page costs the same as the first). The first
page is the same call as before, without the paging values. The cursor values are sent back **exactly as received**
(the same text: the backend reads times back to the microsecond).

| Call | Order | Page | Next page | Last page when |
| --- | --- | --- | --- | --- |
| `GET /api/v1/salon/upcoming` (array of appointments) | `startsAt` ascending, then `id` ascending | 100 | `?afterStart=<last item's startsAt>&afterId=<last item's id>` | fewer than 100 items (exactly 100 left: the next call returns `[]`) |
| `GET /api/v1/salon/history?from=&to=` (object) | `startsAt` descending, then `id` ascending | 100 in `appointments` | `&afterStart=<next.afterStart>&afterId=<next.afterId>` (`next` is the last item's `startsAt` and `id`) | `next` is `null`. `truncated` is still there and equals `next != null` (an older app shows its "pick fewer days" note) |
| `GET /api/v1/me/bookings?when=past` (array of bookings) | `startsAt` descending, then `id` ascending | 30 | `&afterStart=<last item's startsAt>&afterId=<last item's id>` | fewer than 30 items |
| `GET /api/v1/me/bookings?when=upcoming` (array) | `startsAt` ascending | all of them (at most 50; a customer holds 2 waiting bookings) | no pages: `afterStart`/`afterId` with `when=upcoming` is 400 `VALIDATION_FAILED` (`details.afterStart`) | always |
| `GET /api/v1/admin/shops?type=&group=` (array) | `statusSince` ascending, then `id` | 50 | `&afterSince=<last item's statusSince>&afterId=<last item's id>` | fewer than 50 items |
| `GET /api/v1/admin/shops/{id}` `timeline` (newest first, first 50) and `GET /api/v1/admin/shops/{id}/timeline` (object `{items, next}`) | `at` descending, then the order entries were made | 50 | `GET /admin/shops/{id}/timeline?afterAt=<afterAt>&afterSeq=<afterSeq>` from `timelineNext` (shop page) or `next` (timeline call) | `timelineNext` / `next` is `null` |

Errors, the same for every list: only one of the two paging values (e.g. `afterId` without `afterStart`) is 400
`VALIDATION_FAILED` with `details` naming the second one (`{"afterId": "send afterStart and afterId together"}`,
`{"afterSeq": "send afterAt and afterSeq together"}`); a value that can't be read (a time that isn't ISO-8601, an id
that isn't a UUID, a seq that isn't a number) is 400 `BAD_REQUEST`. A cursor from an item that has since changed
(a booking moved or cancelled) still works: paging goes on from that time and id. The upcoming list's pages each have
their own ETag.

### Day board deltas (`GET /salon/day?since=`)

A busy salon (50 barbers, 2,000 bookings a day) changes every few seconds, so the 30-second poll rarely gets a 304
and every phone would download the whole day again. Instead the app asks only for what changed:

1. The first call is as before, `GET /salon/day[?date=]` (no `since`): the whole day, `full: true`, with `seq` (an
   opaque text) and `setupVersion`. Keep `seq`; the ETag and 304 work as before for calls without `since`.
2. Every poll after: `GET /salon/day[?date=]&since=<seq>` with the `seq` of the last answer, **exactly as received**
   (the same `date` as that answer; for "today" leave `date` out on both).
3. The answer is a `DayView` either way. Look at `full`:
   - `full: true`: `barbers` is the whole day again: replace everything you hold.
   - `full: false`: `barbers` is `null`; `changed` lists appointments of this board that are new or changed since `seq`,
     each exactly as in a column (`AppointmentView`, with `staffId`), in the order they were written: replace by `id`, or
     add to the column of its `staffId` (keep each column sorted by `startsAt`). `removed` lists ids no longer on this
     board (moved to another day or another barber, a removed block): drop them if you show them (ids you don't have:
     ignore). A cancelled or finished appointment comes in `changed` with its new status, as the whole day shows it.
     Bookings whose start passed since the last answer come in `changed` with `notStarted: true`.
4. Always keep the new `seq` for the next poll. Nothing changed: `full: false`, both lists empty.

The whole day comes back by itself (`full: true`) when the salon's setup changed since `seq` (barbers, their hours,
their services, services, settings, who works there or may add walk-ins), when `seq` is not one of ours, older than an
hour, ahead of the database, or for another date than the one asked for (the date is in `seq`; for "today", yesterday's
`seq` after midnight), and when more than 300 rows changed. A barber without walk-in access gets deltas of his own
column only: `removed` names only his own rows and rows taken away from him (given to another barber by the salon, or
moved to another barber by the customer: logged as `BARBER_CHANGED`), never another barber's.
No ETag of ours on delta answers (EtagConfig's fingerprint applies as to any GET).

How it can't miss a change: each appointment row records the transaction that last wrote it (V21) and a number from one
sequence (the order of writes). `seq` holds the oldest transaction still running when the answer was read; the next
delta reads every row of the salon written by that transaction or a later one, so a slow write that committed after the
answer, with an earlier number than rows the answer did show, still comes (a few rows the app already has may come
again). When the salon's change counter hasn't moved since `seq`, no row is read at all. A customer renaming
themselves writes their appointment rows again (nothing in them changes), so their new name comes in the next delta.
Polled every 30 s, a quiet board costs **two reads** for the owner (who is asking: the membership with the shop's type,
in one query; then the counters) and three for a helper or barber (their barber profile and walk-in access in one more
query): when the counter is the one in `seq` and no waiting booking's start (for the upcoming list: also no end) has
come since (`seq` carries that moment), the empty answer is made from the counters alone. Otherwise a few small reads
and a few hundred bytes. However old `seq` is, a delta
reads at most 301 rows (in the index's order, then stops): one transaction left open somewhere holds every salon's
cursor back, so the backend logs a WARN "A transaction has been open for ..." when one is older than 10 minutes
(`OLD_TRANSACTION_WARN`, checked every minute, with the process id to end it); point an alert at it.

### Upcoming list deltas (`GET /salon/upcoming?since=`)

The same idea for the upcoming list (polled every 60 s; a busy salon has hundreds of bookings ahead):

1. `GET /salon/upcoming?since=start` (any text that isn't a `seq` of ours) answers `{full: true, seq, setupVersion,
   changed: null, removed: null}`. Keep `seq`, then load the list's pages as before (`GET /salon/upcoming`,
   `afterStart`/`afterId`; these calls are unchanged, with their ETags).
2. Every poll after: `GET /salon/upcoming?since=<seq>` (no paging values with it). The answer is that object:
   - `full: false`: `changed` are bookings now on the list, new or changed, or whose start passed (`notStarted: true`),
     in the order they were written: replace by `id` or insert, keeping the list sorted by `startsAt`, then `id`.
     `removed` are ids no longer on it (cancelled, started, finished, a no-show, moved beyond the 31 days or to
     another barber, or over: its end passed): drop them (ids you don't have: ignore). The list covers all its pages:
     one delta for everything the app has loaded.
   - `full: true`: drop the list and load its pages again, then go on with this `seq`.
3. Always keep the new `seq`.

`full: true` comes for the same reasons as the day board's (setup changed, `seq` unknown, older than an hour, from
another India day: the 31-day window moved at midnight, more than 300 rows changed). A barber without walk-in access
gets his own bookings only, and only his own ids in `removed` (including bookings whose end passed). The two lists'
`seq` are different (`d2.` for the day board, `u2.` for the upcoming list): one sent to the other's call is no cursor
there, and the answer is `full: true`.

### ETags of the day board and upcoming list

The partner app asks for `GET /salon/day` every 30 s and `GET /salon/upcoming` every 60 s. Both answers carry the
backend's own `ETag` (`"s1-…"`); the app keeps the last answer in memory and sends the tag back as `If-None-Match`.
When nothing the answer shows has changed, the answer is **304 with no body**, after a single primary-key read and no
other query. What "changed" covers: any appointment or its services of the salon, barbers, their hours and services,
services, settings, pauses, who works there and who may add walk-ins (a change counter per salon, `salon_versions`,
kept by database triggers), a customer's name, phone or account (shown on the board; the backend moves the counter
when they change), who is asking (a barber sees only his
own column, so his tag is never the owner's), the date or page asked for, and time: the tag says until when time alone
can't change the answer (the next start of a waiting booking, which makes it `notStarted`; the next end, which takes it
off the upcoming list; midnight for "today") and stops matching then. A token without the salon in it (signed in before
joining it and not refreshed) gets EtagConfig's ordinary fingerprint and 304 instead.

**Support (`/api/v1/admin/salon`, admins only):** `POST /strikes/lookup {phone}` lists a customer's strikes (latest
first, with salon and booking number) and `blockedUntil`; `POST /strikes/{appointmentId}/remove {reason}` takes
one back (204; the reason goes into the booking's history as `STRIKE_REMOVED`, and the customer is told that it doesn't count, not why).

**Lifecycle:** CONFIRMED → IN_SERVICE (Start, with the customer's code) → COMPLETED by itself at its planned end (a
job every minute), or earlier with Finish. CONFIRMED →
CANCELLED_BY_CUSTOMER / CANCELLED_BY_SALON. A booking not started 10 minutes after its start becomes
NO_SHOW by itself (the same job; a customer being served has always been started with their code by then): an online
booking gives the customer a strike and a "missed booking" message. BLOCKED → REMOVED. Every change is a
conditional update ("only if still CONFIRMED") and is logged in `appointment_events` with who did it.

**Refusals say why:** 409 `WRONG_STATUS` carries `details.reason`: `TOO_EARLY` (with `startFrom` or `noShowFrom`),
`HELD_OVER` (with `heldUntil`), `TOO_LATE` (undo after 24 h), `CHANGED` (someone changed it first; with `status`),
`REASSIGNED` (a barber's appointment that was just given to another barber), `IN_CHAIR_TOO_LONG` (a walk-in cancelled
more than 15 minutes into its visit), `STARTED` (a barber removing his own break once it began).

**Rules:** 30 minutes' notice and up to 7 days ahead (the salon's settings); quarter hours only (400
`OUTSIDE_WINDOW`); at most 2 upcoming bookings per customer (409 `TOO_MANY_BOOKINGS`); a cancel less than 1 hour
before, or a no-show, is a strike, except a cancel within 10 minutes of booking, which never is (someone who booked
for 40 minutes from now and at once sees the wrong time can put it right). The free times say from when a cancel would
count (`freeCancelMinutes: 10` on the answer, `lateCancelFrom` = 1 hour before each start), so the confirm screen warns
when `lateCancelFrom` is less than 10 minutes away ("you can cancel without a strike for the next 10 minutes only");
each booking carries its own `lateCancelFrom` (the later of 1 hour before the start and 10 minutes after booking:
cancelling after it is a strike, at it is not); 3 strikes within 60 days block online booking until 30 days after the latest
(403 `BOOKING_BLOCKED`, walking in still works). At most 10 new bookings and moves per customer per 24 hours (429
`TOO_MANY_CHANGES`): each one messages the salon, so a book-and-cancel loop can't flood it or use up the SMS
budget. Only changes that happened count; a refused attempt (a taken time, a closed day) never uses one up. One
person can't hold two bookings at the same time (409 `OVERLAPS_YOUR_BOOKING`), booking or moving. The free times
for a move (`GET /salons/{id}/availability?...&moving={bookingId}`, the customer's own booking at that salon only, else 404)
count that booking's own time as free, so it can move by a few minutes, and are for the services and lengths it was
booked with (what the move keeps), not the salon's current ones: a haircut booked at 30 minutes and since made 45
still moves as 30 (`durationMinutes` says 30), and a service switched off since doesn't stop its free times showing.
A booking that can't move any more (cancelled, done, started) gets 409 `WRONG_STATUS` there, as reschedule would
answer (no extra read: the booking is already read). Times that overlap the customer's own other booking are left
out by the customer app from the bookings it already holds, not here: a read here would add a statement to every
free-time check (see "Built for scale"); booking one is still refused 409 `OVERLAPS_YOUR_BOOKING`. One person's bookings run one after the other (an advisory lock),
so tapping twice can't pass these limits.

**Messages:** written to `notification_jobs` in the same transaction as the change; a job every 2 s sends what is
due (in batches, in parallel; see "Built for scale") to each of the person's devices: Web Push to browsers
(`POST /me/push-subscriptions`, the key from `GET /push/public-key`) and FCM to the Android apps
(`POST /me/push-devices`, see "The Android apps' notifications"), retrying after 1, 5 and 15 minutes. Confirmation now; reminder 60 minutes before (only for
bookings made more than 75 minutes ahead) with the address, map link, start code and "held until"; rescheduled;
cancelled. Moving or cancelling a booking cancels its pending messages. The salon is told too: when a customer
books, moves or cancels online (or deletes their account), the owner, the helpers (in the app only, never SMS) and the
barber it's with (if he has a sign-in) get a message; these are never cancelled by a later change, which sends its
own. When the owner or a helper gives a booking to another barber or cancels it, the barbers concerned are told (not
the person who did it). Someone who leaves a salon, is removed, or loses their barber sign-in loses its messages
(`SALON_*`) too: its customers' names aren't theirs to keep. The server only sends to the browsers' real
push services (Google, Mozilla, Apple, Microsoft), so a device address can't point it anywhere else.

### Earlier-slot alerts

A customer can ask to be told when an earlier time opens the same day ("Tell me if an earlier slot opens": the
`earlierAlert` switch when booking, or `PUT /bookings/{id}/earlier-alert {on}` later, while the booking can still be
moved; a booking made for less than an hour ahead stays off, since it can't move). Switching it off also withdraws
an offer still waiting to go out. A booking shows `earlierAlert: true` only while it is waiting (CONFIRMED). When a
**customer cancels or moves** a booking, its time is offered, once that change commits, by `EarlierSlotAlerts` on a
small worker of its own (2 at a time, each in its own transaction): the customer's answer never waits for the offers
or holds a second database connection for them, and a failure there never undoes the cancel or move (it is logged;
so is a burst of over 1,000 freed times waiting, whose extra offers are dropped; offers still waiting when a copy of
the backend stops are lost):

- to that salon's bookings with the switch on, still waiting, starting after the freed time **on the same day** and
  at least **1 hour** from now (a booking can't be moved later than that), soonest first: the first 10 the time suits
  (of the 50 soonest);
- each is offered the earliest quarter-hour start inside the freed time (from the salon's notice, e.g. 30 minutes from
  now), before its own, where **that barber** does all its services and is free for its whole length (its own time
  counts as free), **no other barber who does them was free already** (a time anyone could have booked is no news),
  and that doesn't clash with the customer's other bookings (switched on or not); never to the customer who gave the
  time up;
- the same time is never sent to a booking twice in a row (`earlier_slot_alerts.offered_start`), and such a repeat
  doesn't use up one of the 10 places; another time is sent (the one before may have gone to whoever moved first).
  Moving the booking clears it. A booking moved, cancelled or started between being read and its offer being recorded
  is left out (the offer is recorded only against the start it was read with, still CONFIRMED);
- nothing for a freed time outside the salon's booking window (too soon for its notice, or beyond its last bookable
  day after it was shortened).

The message (`BOOKING_EARLIER_SLOT`, in the app and by push, no SMS): "Tue 10 Nov, 5:00 PM with Raju just opened up.
You're booked for 7:00 PM. Tap to move your booking; the first to move gets it." It opens
`/bookings/{id}?earlier=<startAt>`; the move is the usual `POST /bookings/{id}/reschedule` with all its checks, so
whoever is second gets 409 `SLOT_TAKEN` with the nearest free times. Nobody is ever moved without tapping.

Nothing is offered for a **salon's** cancel (a barber who can't come has his bookings cancelled before his leave can
be added, so his time would be offered just before it disappears), a no-show (its time is already too close to book
online), removed breaks, leave or closed days, or while the salon is paused or not approved. Two cancels of the same
time on two barbers at the same moment may offer it once or not at all (each sees the other barber free).

Cost: one read of `ix_earlier_slot_alerts_shop_start` (that salon's alerts that day), which ends it when nobody asked
(most cancels); otherwise the barbers' busy time that day (kept in memory while the salon is unchanged), the
candidates' services and other bookings, one statement for the offers and one batch of messages. The switch lives in
its own table, not on `appointments`, so flipping it never moves the salon's change counter or its day-board deltas.
Rows are deleted a day after their booking's start (the automatic-end round, every minute, in batches).

**In-app message list:** every message is also kept for the app's own list (its PUSH row in `notification_jobs`,
`read_at` = opened), so people who blocked notifications or missed one can read it in the app. Kept 90 days (the
message cleanup; the SMS rows, never listed, 7 days). Each app sees only its own messages, by the first word of the type (`Audience`):

| First word | Written for | In the list of |
| --- | --- | --- |
| `BOOKING`, `CANT` (`CANT_FIND_…`), `STRIKE`, `CUSTOMERHELP` | the customer | `app=customer` (default) |
| `SALON` | the owner, helpers and the barber it is about | `app=partner` |
| `SHOP`, `PARTNERHELP` | the owner, or whoever was invited or wrote | `app=partner` |
| `SUBSCRIPTION`, `PLAN` | **the owner only** (`SubscriptionStore.owners`), never a helper or barber | `app=partner` |
| `ACCOUNT`, `EMAIL` (`ACCOUNT_MOVED`, `EMAIL_ADDED`) | the person | both |
| `CUSTOMERKIRANA` / `KIRANA` | a kirana order's customer / the shop (its owner, for some also helpers); none are written while kirana is off | `app=customer` / `app=partner` |
| `TEAM`, `FIELD` | our own team, who read them on the admin website | none, on purpose |

**A new type** whose first word isn't in the table fails the tests: `AudienceTest` reads the code and `notices/en.properties`, and `NotificationService`
refuses to queue it while `strict-texts` is on (tests only). Until 27 Dec 2026 `SUBSCRIPTION`, `PLAN`, `CANT`, `STRIKE`, `ACCOUNT` and `EMAIL` were in no
list. Those sent before that release appear in their place by date, **as read** (V335): they add nothing to the bell. A phone that keeps the list's `ETag` may show
them up to 15 minutes later. Someone who hands a salon over keeps the money messages he got as its owner, as he keeps the `SHOP_*` ones.

A message not due yet, or cancelled before it was due (a reminder for a booking
that was moved), isn't listed; one cancelled after it was due stays (it may already have been read). A reminder
whose text is rewritten (the salon moved) is unread again. Messages that name a customer to the salon carry
`about_user_id`, so deleting that customer's account blanks them too.

**Reminder after a cancel (a known window of one message).** A cancel cancels the booking's reminder while it is still
waiting. A reminder the sender had already taken (claimed and being sent in that same moment) still goes out, once: the
sender checks it is still ours just before sending, so this is at most one message, sent in the second the two
crossed; it is never retried.

**The bell's ETag.** `unread-count` and the list's first page carry an `ETag` of their own (`"n1-…"`): the person's
inbox version in Redis (`inbox-v:{user}`, moved after every write that changes their list: a message queued, read,
hidden or emptied), the app, and until when time alone can't change it (the next message of theirs waiting for its time,
at most 15 minutes ahead). Sent back as `If-None-Match` while that holds: 304 after one Redis read, **no database read**.
If Redis doesn't answer, no tag: the answer is built from the database as before.

| Endpoint | Does |
| --- | --- |
| `GET /api/v1/me/notifications?app=&cursor=` | Newest first, 30 a page: `{items:[{id,type,title,body,url,sentAt,read}], unread, next}`; pass `next` as `cursor` for the next page (400 `BAD_CURSOR` if it's not one) |
| `GET /api/v1/me/notifications/unread-count?app=` | `{unread}`, for the bell. Counted up to 100 (the same in the list's `unread`): the apps show "99+" from 100 on. Still a plain number |
| `POST /api/v1/me/notifications/read?app=` `{ids}` | Marks those read (only your own, at most 100); with no body or no ids, everything in that app's list (204) |

**SMS (optional, per message type, no code change):** create the template on DLT and in MSG91 with the variables
below, then set its id on the server (Railway) and restart. From then on every new message of that type also goes
out as one SMS to the customer's phone (its own row, retried on its own). Remove the setting again to switch that
type's SMS off. Each variable is at most 30 characters (DLT's limit). Spending guards: at most 10 booking SMS per
customer per day; for salon owners and barbers (the `SALON_*`/`SHOP_*` messages, one per booking) a separate
`SMS_STAFF_PER_PERSON_DAILY_LIMIT` (default 1000) per person per day; and `SMS_BOOKING_DAILY_LIMIT` (default 100,000)
in total per day, counted separately from sign-in codes. Over a limit the SMS is dropped (the Web Push still goes
out) and logged (the total limit once a day). At 80% of the total a WARN "80% of the daily booking-SMS limit used" is
logged once a day. The limits are checked for a whole batch before it is sent, counting the batch's own SMS, so
parallel sends can't pass them together (two servers at the same moment still can, by a few). The limits
run for 24 hours from the first SMS counted. They guard spending, they aren't exact counts: in rare cases (MSG91
accepts but its answer times out, or Redis fails right after a send) one SMS can go out twice.

| Message | Setting | MSG91 variables |
| --- | --- | --- |
| Booking confirmed | `SMS_TEMPLATE_BOOKING_CONFIRMED` | `##SALON##`, `##WHEN##` (Tue 10 Nov, 6:30 PM), `##BOOKING##` |
| Reminder, 60 min before | `SMS_TEMPLATE_BOOKING_REMINDER` | `##SALON##`, `##TIME##` (6:30 PM), `##AREA##`, `##CODE##`, `##UNTIL##` (6:45 PM) |
| Rescheduled | `SMS_TEMPLATE_BOOKING_RESCHEDULED` | `##SALON##`, `##WHEN##`, `##BOOKING##` |
| Missed (became a no-show) | `SMS_TEMPLATE_BOOKING_NO_SHOW` | `##SALON##`, `##WHEN##` |
| Cancelled by the customer | `SMS_TEMPLATE_BOOKING_CANCELLED` | `##SALON##`, `##WHEN##` |
| Cancelled by the salon | `SMS_TEMPLATE_BOOKING_CANCELLED_BY_SALON` | `##SALON##`, `##WHEN##`, `##REASON##` |
| To the salon: new booking | `SMS_TEMPLATE_SALON_NEW_BOOKING` | `##CUSTOMER##`, `##WHEN##`, `##BARBER##`, `##BOOKING##` |
| To the salon: moved | `SMS_TEMPLATE_SALON_BOOKING_MOVED` | `##CUSTOMER##`, `##WHEN##` (the new time), `##BARBER##`, `##BOOKING##` |
| To the salon: cancelled | `SMS_TEMPLATE_SALON_BOOKING_CANCELLED` | `##CUSTOMER##`, `##WHEN##`, `##BARBER##`, `##BOOKING##` |

In the app only (no SMS): `BOOKING_BARBER_CHANGED`, `BOOKING_YOUR_BARBER_CHANGED`, `BOOKING_NO_SHOW_UNDONE`, `BOOKING_EARLIER_SLOT`,
`CANT_FIND_ANSWERED`, `CANT_FIND_NO_ANSWER`, `CANT_FIND_NOT_COUNTED`, `SALON_CANT_FIND`, `SALON_NUMBER_NEEDED`, `SALON_NUMBER_REMINDER`,
`SALON_BOOKING_REASSIGNED`, `SALON_CANCELLED_BY_SALON`, `SALON_WALK_IN_CANCELLED` (to the owner).

Example DLT text for the reminder: "Reminder: {#var#} at {#var#} today, {#var#}. Show code {#var#} at the counter.
Held till {#var#}. - Clozest". The SMS uses the same MSG91 account as the sign-in OTP.

The product is now called Clozest. SMS text is fixed by the approved DLT templates, so the code doesn't change it:
every DLT template (OTP, account moved, bookings) should be registered (or re-registered) to say Clozest, not Apni Dukan.
Repo, package (`in.apnidukan`), env var, database, Redis key and API path names stay as they are.

## Privacy (DPDP)

What the backend does for the Digital Personal Data Protection Act, 2023 and its Rules, 2025 (most duties apply from
13 May 2027). Migrations V103 (tables and columns), V104 (indexes, built concurrently) and V105 (a check validated).
The breach checklist is `docs/privacy/breach-plan.md`; the providers that process data for us and their data
processing terms are in `docs/privacy/processors.md`.

**Consent to the privacy policy** (`auth`: `PolicyConsents`, `PolicyConsentStore`, table `policy_consents`). Each
app has its own policy, with a version (the date it last changed): `app.policy.customer-version` and
`app.policy.partner-version`. Which app is asking is what it says in `X-Clozest-Client` (customer-app, customer-web,
partner-app, partner-web), else the website it came from (`Origin`); the admin website asks no consent. Every answer
with the person in it (`GET /auth/me`, sign-in, refresh, phone change, recovery) carries `consentNeeded` (true until
the person agreed to the version in force for that app) and `policyVersion`. The app shows the policy and asks; then
**`POST /auth/me/consent`** `{"version": "2026-12-25", "adult": true}` records it (who, which app, which version,
when, from which address): 200 with the person; 400 `VALIDATION_FAILED` (`details.adult`) without the confirmation of
being 18 or older (Clozest is for adults only); 409 `POLICY_CHANGED` (`details.version`: the one in force) when the
app showed an older version; 400 `UNKNOWN_APP` from the admin website or no app; agreeing again changes nothing.
Changing a version makes everyone agree again on their next open. **Change the version together with the policy's
text in the app** (`src/lib/business.ts`, `policiesUpdated`, in both the customer and partner apps).
**Release notes, release A (offer prices, V282):** both versions are `2026-12-25` (before it `2026-12-17`, the Grow/Pro round). If the release day moves, the backend's two versions and both apps' policy dates
move together, in the same release: the backend's are set without a new build by `POLICY_CUSTOMER_VERSION` and
`POLICY_PARTNER_VERSION` in Railway (default `2026-12-25`; a value that isn't a date stops the server at start). **The
backend's main and the customer and partner apps' mains go live in one window** (backend first and healthy, then both
apps at once, the same hour): with the backend on the new version and an app still on the old screens, everyone on that
app is asked to agree again and is shown the old policy text, and their agreeing to the old date answers 409
`POLICY_CHANGED` until the new screens arrive (scenario 21R.17).
**Deploy order for a new policy version** (as for 2026-12-09, when the operator became Clozest Network Private
Limited):

1. the apps and the static websites first (they show the new text; the version people agree to comes from the
   backend, so the new screens work with the old backend);
2. wait until most phones run the new screens (admin, App versions);
3. the backend last, off-peak: from then on it asks everyone to agree to the new version once, and a phone still on
   the old screens would show the old text.

**The server enforces it** (`ConsentRequiredFilter`): a signed-in request from the customer or partner app by someone
who hasn't agreed to that app's policy in force is refused with 403 `CONSENT_NEEDED`, except `/api/v1/auth/**` (the
account, agreeing, signing out, deleting the account) and `/api/v1/me/push-*` (turning notifications off). A request
with no app from someone not on the Clozest team counts as the partner app's when the token is for a shop, else the
customer app's, so claiming to be the admin website doesn't skip it. Someone who agreed is remembered an hour per side
and version (no database read on most requests). The apps then mark the account and open the agree screen.
`app.privacy.consent-required` turns it off for the tests only.

**The security log** (`privacy`: `SecurityLog` in common, `SecurityLogService`, table `security_events`): one row per
code sent to a phone (`CODE_SENT`), sign-in (`SIGNED_IN`: device, new account or not), recovery, phone change, email
verified, name changed, sign out everywhere, the admin
website's email step (`ADMIN_ACCESS`), consent, account deleted, and every change made on the admin website
(`ADMIN_REQUEST`: method, path and the answer's status, written by `AdminRequestLogFilter` just after the answer;
reads aren't logged). The log is plain text for a year, also after an account is deleted, so it **never holds a whole
phone number, email or name**: numbers as their last 4 digits (`******2345`), emails as `r***@gmail.com`, a name change
only as having happened (`SecurityLog.phone`, `SecurityLog.email`); the full values are in the locked copy. Each row has the time, the person, the caller's address (as `CLIENT_IP_HEADER` reads it) and the
app. Written in the change's own transaction (so it exists exactly when the change committed). Nothing in the apps
reads it; it is there for investigating a breach or a lawful request (Neon's SQL editor).

**The locked copy** (`privacy`: `PrivacyVault` in common, `PrivacyVaultService`, `VaultCipher`, table
`retained_personal_data`). DPDP rule 8(3) asks to keep personal data, and the logs of its processing, for a year
after it was processed, even once it is no longer used. So whatever is taken out of use goes into the locked copy
first, in the same transaction: JSON, encrypted with AES-256-GCM under `PRIVACY_VAULT_KEY` (a fresh nonce each time,
bound to its subject and reason, so a copy can't be moved to another person's row), with `erase_after` a year later.
Production refuses the published development key too. Each row says which key encrypted it (`key_id`): to change the
key, keep the old one with the rows it encrypted until they are erased (a year), since `vault_read.py` takes one key.
A copy needed for a lawful request after its year must be read out before `RetentionEraseJob` erases it (there is no
hold: export it first).
Nothing in the apps or the admin website reads it back; only a lawful request, outside the app, with
`docs/tools/vault_read.py` and the key. **Without `PRIVACY_VAULT_KEY` the real server refuses to start** (elsewhere a
development key is used); keep a copy of the key somewhere safe: without it the copies can't be read.

What goes into it, and when:

| When | What leaves use at once (and is kept locked a year) | Reason |
| --- | --- | --- |
| An account is deleted (`AuthService.deleteAccount`, its listeners) | phone, name, email, language, role; saved places (`PlacesAccountDeletion`); saved and stopped salons, and which salons' offers reached them this week (`SalonAccountDeletion`, no copy kept); rating comments (`SalonAccountDeletion`); the names and addresses on support tickets and the emails to them (`HelpdeskAccountDeletion`) | `ACCOUNT_DELETED`, `…_PLACES`, `…_RATINGS`, `…_HELPDESK` |
| A shop is closed (`ShopOwnershipService` → `ShopRetirement`, same transaction; `ClosedShopRetirementJob` for shops closed before) | owner's name (now "Removed"), address line ("Removed"), exact pin (rounded to 2 decimals, about a kilometre), GSTIN, Udyam, the registration document and what was read from it, the owner's reason, the barbers' names (now "Staff"; "Barber" on salons closed before) and photos, the owner's answer about the registration with its number (`salon_registrations`), the photos and video, the addresses and pins asked for in address changes (`address_change_requests`), the phone numbers it was handed over or invited to (`shop_handovers`, `shop_invites`), the owner's closing reason in the timeline (`shop_events`), and for a kirana its FSSAI number and UPI IDs (`KiranaShopChanges`); the same columns in the history (`shops_aud`, `salon_staff_aud`); name, area, city and pincode stay for customers' past bookings, which show the area only (no "Removed") | `SHOP_CLOSED` |
| A business asks to be forgotten (Leads, `POST /admin/leads/{id}/forget`) or nobody worked on a lead for a year (`LeadInactivityJob`: any lead with something in it, a NEW one with a note, call-back or someone on it too); a forgotten business is never tied to a salon later | name, phone, point, note, call-back, assignment, WhatsApp consent, and the notes and numbers in its history | `LEAD_FORGOTTEN_ASKED`, `LEAD_FORGOTTEN_INACTIVE` |

**Files** taken out of use (a photo replaced, a video replaced, an upload deleted, a support file removed, a closed
shop's photos and documents) lose their row at once (nobody can show or link them; a link already handed out works until it expires, at most an hour) and their bytes are queued in
`file_deletions` **due a year later** (`FileRefs.release`/`retire`, `FileService.delete`); `FileDeletionJob` deletes
them then. Uploads never used (a staging key, a video never set, a ticket file never sent) are cleaned as before.

**Erasing after the year**: `RetentionEraseJob` (03:50 in India, one server, in slices of `app.cleanup.batch`)
erases locked copies whose `erase_after` came and security log rows older than a year.

**What a salon sees about a customer**: the name, and the phone only while the booking is ahead or in progress
(CONFIRMED, IN_SERVICE); once it is over (completed, cancelled, missed) the phone is no longer sent (`SalonDayService`).

Not kept a year (a judgement, for the lawyer to confirm): the app's message copies (90 days, SMS rows 7: copies of
what the bookings, kept, already say; about 10 million rows a day at scale), the analytics' daily activity (35 days)
and ended sign-in sessions (30 days; the security log keeps every sign-in for a year). The booking messages already in
a customer's inbox keep the salon's address as it was when sent until their 90 days are up.

## Before going live (checklist)

- **Privacy:** `PRIVACY_VAULT_KEY` on Railway (`openssl rand -base64 32`; keep a copy somewhere safe). The real
  server refuses to start without it. Sign or download each provider's data processing terms
  (`docs/privacy/processors.md`).
- **Real caller IPs:** set `CLIENT_IP_HEADER=X-Forwarded-For` on Railway (the backend takes its last entry, the one
  Railway adds; the real server refuses any other value). Behind Cloudflare, requests that carry the edge secret are
  read from `CF-Connecting-IP` by themselves (see "Cloudflare in front of the API"). Then check one request's IP
  against your phone's.
- **Robot check:** create a Cloudflare Turnstile widget for the app's domain; the app shows it on the sign-in and
  recovery screens and sends its token as `captchaToken`; set `TURNSTILE_SECRET_KEY` on Railway (required by the
  real server). Point an alert at the log line "80% of the daily SMS limit used".
- **Redis Cloud:** set the eviction policy to `noeviction`, so limits and session numbers are never dropped
  under memory pressure. If Redis stops answering, signed-in calls keep working; sign-in codes and start codes
  answer 503 `SERVICE_BUSY` until it is back (`Retry-After: 5`).
- `APP_PRODUCTION=true`, own DLT templates, `SMS_ACCOUNT_MOVED_ENABLED=true` once its DLT template is approved
  (until then false: email and in-app notice only).
- **Play review number (G1):** `PLAY_REVIEW_PHONE` and `PLAY_REVIEW_CODE` only while Google reviews the apps; off
  after approval (see "The Play review number").
- **Alerts (H3):** every super admin has a verified email (else nobody gets the security alerts); Railway monitors on
  `@level:error` and on "Security alert" lines; an uptime check on `/actuator/health` and `/api/v1/auth/me` (401). See
  "Security alerts and JSON logs".
- **WhatsApp tickets (optional):** follow "Support tickets on WhatsApp" (Meta Business verification, a BSP or Tech
  Provider, coexistence onboarding, the webhook, the `WHATSAPP_*` variables, the reply template). Off until then.
- **Salon video:** the R2 bucket's CORS rule for the partner app's address (see "The salon video"); without it the
  phone's upload is refused by the browser and owners can't submit.
- **Address search (optional):** `GOOGLE_GEOCODING_KEY` on Railway, a key restricted to the Geocoding API, with
  the API's daily quota set in Google Cloud (300 a day: v3 requests per day; the v4 ones at 0) and a budget alert.
- **Trade licence check:** `ANTHROPIC_API_KEY` on Railway (and a monthly spend limit in the Anthropic console); one
  licence is read at a time. Without it salons' licences wait as "Checking".
- **Email:** Resend recommended (`RESEND_API_KEY`); with Gmail the real server starts but logs a WARN, since Gmail
  carries a few hundred emails a day. With Resend, `EMAIL_FROM` must be set to an address on your verified domain
  (the real server refuses Resend's test address).
- **Database extensions:** the migrations create `postgis` (V12) and `pg_trgm` (V13), which needs the CREATE
  privilege on the database. On Neon the default owner role (the one in `DB_USER`) has it; a restricted role must have
  them created by the owner first.
- **Salon subscription (Razorpay):** create three monthly plans in INR at exactly ₹499, ₹999 and ₹1,999 (three
  different plan ids, in the same mode as the keys), then set `RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET`,
  `RAZORPAY_PLAN_ID_START`, `RAZORPAY_PLAN_ID_GROW`, `RAZORPAY_PLAN_ID_PRO` and `RAZORPAY_WEBHOOK_SECRET` on Railway
  (with none of the three set, checkout answers 503 `SUBSCRIPTIONS_OFF`; a plan whose id is missing is not offered,
  409 `PLAN_NOT_OFFERED`). `RAZORPAY_PLAN_ID` is now only for kirana's
  payments and the payments import, never sold on. Add a webhook in Razorpay to
  `https://api.clozest.in/api/v1/payments/razorpay/webhook` for the `subscription.*` events plus `order.paid`,
  `payment.authorized`, `payment.captured`, `refund.processed` and `refund.failed` (never the Railway
  address: behind Cloudflare it answers 503). Test keys (`rzp_test_…`) first; live keys once the website is approved.
  Unpaid salons are hidden after the grace once these are set (no `SUBSCRIPTIONS_ENFORCED` any more; `PaymentsReady`
  is only a safety guard), and the website no longer
  takes payments: owners must be able to pay in the Play Store app (Google Play billing live) before trials run out.
- **Kirana stays off:** leave `KIRANA_ENABLED` unset (or `false`) until kirana launches (see "Kirana switch"); salons
  don't need it.
- **Alerts:** on the log lines "80% of the daily SMS limit used", "SMS for new numbers paused", "Daily SMS limit",
  "80% of the daily booking-SMS limit used", "Daily booking-SMS limit" and "A transaction has been open for".
- **Database users:** the backend as `clozest_app`, migrations by GitHub's Migrate job as the owner (see "Database
  users"). Until then:
- **Migrations through the direct URL:** set `DB_URL_DIRECT` to Neon's direct connection string (no `-pooler` in
  the host). The real server refuses to start without it (missing, the same as `DB_URL`, or a `-pooler` address):
  through the pooler, Flyway's own settings may not stay with its connection.
- **Statement limit on Neon's pooled URL:** the backend sets `statement_timeout` on each connection it opens, but
  through Neon's pooler (PgBouncer) a session setting doesn't stay with the app's connection. Once **every** running
  copy of the backend is on this version (older copies' jobs don't raise the limit for themselves and would be cut at
  5 s), run once, in Neon's SQL editor, with the role in `DB_USER`:
  `ALTER ROLE <DB_USER> SET statement_timeout = '5s';`. This is safe for
  migrations: Flyway opens its own connection (`DB_URL_DIRECT`, required above) and runs `SET statement_timeout = 0`
  on it before any migration (`spring.flyway.init-sqls`; a test checks a fresh connection under such a role default ends up with no
  limit). The background jobs raise it for their own transactions with `SET LOCAL`, which works through the pooler:
  each slice is one transaction, and a transaction stays on one server connection, with every statement of the slice
  (also those of the services it calls) inside it. Anything else using that role in Neon (your own SQL editor
  sessions) gets the 5 s limit too; run `SET statement_timeout = 0;` first for a long manual query.
- **Web Push keys:** run `npx web-push generate-vapid-keys` once and set `VAPID_PUBLIC_KEY`, `VAPID_PRIVATE_KEY` (and
  `VAPID_SUBJECT`, e.g. `mailto:` your support address) on Railway. The real server refuses to start without them.
  Keep the pair: a new one silences every saved device until it subscribes again.
- **Google Play (paying in the Play Store app):** see "Paying the subscription in the Play Store app" for
  `GOOGLE_PLAY_SERVICE_ACCOUNT`, `GOOGLE_PLAY_PRODUCT_ID_START`, `_GROW`, `_PRO` and `GOOGLE_PLAY_NOTIFICATION_SECRET`
  (`GOOGLE_PLAY_PRODUCT_ID` only for purchases stored before the plans). Optional: without them
  the app says paying from the app isn't open yet (the website is unaffected).
- **Firebase (the Android apps' notifications):** set `FIREBASE_SERVICE_ACCOUNT` to the Firebase project's
  service-account key file (Project settings → Service accounts → Generate new private key). Optional: without it the
  website is unaffected and the apps can't turn notifications on.

### The city-and-profile round (V298 to V324): the go-live list

One line, one action. Tick it, then the next. **P** = Premanshu. **T** = the team (whoever runs the release; tonight one person, all night). "See" is what must be there before the next line.
**At the first "See" that isn't there: stop, write down the line's number and what you see.** T stops, nobody else is needed for that. P decides: go on, or "Going back" below.
Every "Neon" is the live branch. (Its name is `dev`: check that it is the one with today's bookings.)

**A. In the days before. Without all of these there is no go-live night.**

| # | Who | Do | See |
| --- | --- | --- | --- |
| A1 | done | **The load test for this release** (Siddharth, 27 Dec 2026, `880034fe`): 25,000 made-up salons on one machine with 4 cores: 125 list pages a second held, lists 95% within 47 ms and bookings within 49 ms beside 93 pages a second, no booking lost or doubled, migrations at most 141 ms each on GitHub and through on a Neon copy.<br>**Not tried:** the server together with Neon, more than 4 minutes at a time, migrations while people book. The full one on Neon comes at **1,000 live salons in one city, 10 list pages a second, or before a big campaign**, whichever is first | Nothing to do that night |
| A2 | T | CI on the very commit that will be merged, joined with everything else | Green; write down its first 8 letters |
| A3 | T | In Neon: the four queries **"Did anybody buy Pro?"** below | 1 has no row with `test = false`; 2 and 3 are empty. **A row: stop. P talks to that owner first** (he bought something that goes away) |
| A4 | P | Razorpay, Payments; Play Console, Orders | No payment that query 1 doesn't have. One more: stop, as A3 |
| A5 | T | Keep the answer of query 4 | The list of owners to tell by hand (their ad or link is deleted; the app can't tell them) |
| A6 | T | In Neon: `SELECT shop_code, name, status, latitude, longitude FROM shops WHERE type = 'SALON' AND status <> 'CLOSED' ORDER BY shop_code;` Open each on a map, ask the owner if the pin isn't the door, move it on the admin website | Each pin is at its door |
| A7 | P | Google Cloud: a new key only for the **Routes API**, with a daily quota like our own caps | The key is there, limited to one API |
| A8 | P | Railway, backend, Variables: `GOOGLE_ROUTES_KEY`. Deploy (the server of today doesn't read it) | The deploy is green; https://api.clozest.in/actuator/health says `UP` |
| A9 | T | Railway, backend: write down the number of the deployment that runs now, and how many copies ("replicas") | Both on paper: this is where "Going back" goes |

**B. The night. Start only in a quiet hour (after 11 PM), with two hours ahead of you.**

| # | Who | Do | See |
| --- | --- | --- | --- |
| B1 | T | The salons' day boards: is anybody being served, or a booking in the next hour? | No. Else wait |
| B2 | T | A3's queries 1 to 3 once more | The same answer as in A3. Else stop |
| B3 | T | Railway: one copy of the backend, if there are more | One runs, health says `UP` |
| B4 | T | Neon: a snapshot of the live branch, named with date and time | It is in the list. **It is only for damaged data. Once a booking came in after it, it is no way back: it would wipe that booking.** The way back is part D |
| B5 | P | Neon, SQL editor: `ALTER ROLE <DB_USER> SET jit = off;` (the name in Railway's `DB_USER`) | `SELECT rolconfig FROM pg_roles WHERE rolname = '<DB_USER>';` shows `jit=off` |
| B6 | T | Close every SQL window and report that is open on Neon | None is open. (One that reads `appointments` makes V314 or V323 give up, and a booking wait 3 seconds; one that reads `appointments` or `salon_staff` makes V324 try for a quarter of a minute and then give up) |
| B7 | P | **"Go", or not tonight.** The next line can't be stopped halfway: **merging into `main` starts the Migrate job, and Railway puts the new backend live by itself when it and CI are green** | P's "go" in the chat |
| B8 | P | Merge the backend's PR into `main`. Nothing else: no app, no website | GitHub, Actions: "Migrate" runs |
| B9 | T | Watch "Migrate" | Green, and its log says `Database at version 324`. Then B10. Red: the box **"Migrate is red"** |
| B10 | T | Watch Railway's new deployment | "Active". No deployment 5 minutes after both are green: P starts "Deploy latest commit". It fails: the server before goes on running; stop |
| B11 | T | https://api.clozest.in/actuator/health and https://api.clozest.in/api/v1/auth/me | `UP`, and 401 |
| B12 | T | Wait 2 minutes, then the log | No `ERROR`. "The city list was wrong" isn't there. A price-group line may be |
| B13 | T | Neon: `SELECT s.shop_code FROM shops s WHERE s.type = 'SALON' AND s.status = 'APPROVED' AND NOT EXISTS (SELECT 1 FROM salon_list l WHERE l.shop_id = s.id);` | No row: every live salon is in the new list |
| B14 | T | The customer app of today, on a phone: the live salon is in the list, its page opens with services and free times | Yes |
| B15 | T | With a test account: a booking at the review salon, then cancel it | Booked, on the salon's day board, cancelled |
| B16 | T | **One real email** to support@ from a Gmail address that isn't ours | A reply within 2 minutes, with a number **and the words of the email**. Number only: the box **"The reply has no words"**, and go on |
| B17 | T | Answer that reply | It is on the same ticket |
| B18 | T | Send a picture from the customer app into a chat with support. Admin website, F12, Network: open the picture | The picture's answer has `cache-control: no-store`. Else write it down and go on: R2 doesn't follow the link's wish, tell Arjun |
| B19 | P | Railway, Variables: take out `POLICY_ADS_VERSION`. Deploy | Green, health `UP` |
| B20 | T | Railway: as many copies as before (A9) | All run |

**C. The apps. C1 to C3 the same night, right after B: an installed old partner app still sells "Featured nearby" with Pro, and the server takes that money.**

| # | Who | Do | See |
| --- | --- | --- | --- |
| C1 | T | Merge the partner app into its `main`, the PR's title beginning with `[urgent]` | Its CI is green; admin website, App releases: the new one is `LIVE` and urgent |
| C2 | T | Open the partner app on a phone, close it, open it again | "Featured nearby" is gone; the salon's own page is there |
| C3 | T | Merge the admin website | It opens; "Salon checks" and "Salon cards" show lists |
| C4 | P | Play Console: send the partner app's new version to Google | "In review" |
| | | **The night ends here. That is fine.** Google can take days. Until C6 an old phone that wasn't opened since can still buy Pro: T looks at Razorpay and Play each morning, and we give the money back | |
| C5 | T | Google has approved. Admin website, App releases, partner: the approved version | Saved |
| C6 | T | The same page: the oldest version allowed (`minVersionCode`) = the first one with the new screens, not higher than C5 | An old Play Store app says "Please update to continue" |
| C7 | T | The customer app into its `main`, then the websites with their policy pages | CI green; the list of salons, a salon's page and the policy pages with the new date open |
| C8 | P | Railway, all in one Deploy, all with the policy pages' date (never a later day): `POLICY_CUSTOMER_VERSION`, `POLICY_PARTNER_VERSION`, `POLICY_PUBLIC_NUMBER_VERSION`, `POLICY_SALON_PAGE_VERSION` if it is empty; and `POLICY_NUMBER_NEEDED_FROM`: at least 7 days later, not after the day the public can book | Green, health `UP`, no warning about `POLICY_NUMBER_NEEDED_FROM` in the log |
| C9 | T | Both apps: open them | Each asks once to agree to the new policy; the owner is asked for the number customers can call |

**Migrate is red (B9).** The backend of before goes on, nothing is lost. Look at the last lines of its log:
- `lock timeout` or `deadlock detected`: Actions, this run, "Re-run failed jobs". Nothing of that file is left.
- **`Detected failed migration`**, or it stopped in V302, V306, V317 or V322 (they build indexes, and the next run is refused): P, in Neon's SQL editor: `DELETE FROM flyway_schema_history WHERE success = false;`. Then "Re-run failed jobs".
- Red a third time, or anything else: stop. The old backend works with a database that is halfway: do B14 and B15, and when they work, go to bed and send the log to Arjun.

**The reply has no words (B16).** Nothing unsafe: our reader doesn't know how Cloudflare writes its line, so replies by email don't join their tickets yet. In the support Gmail open that email, "Show original", copy the line `ARC-Authentication-Results: i=1; mx.cloudflare.net; …` and send it to Arjun with the log's "Support email not proven … Shape: …" (`MailProofTest`, `MailProof`).

**D. Going back.** When customers can't book, or data goes wrong. P decides. **Not the snapshot.**

| # | Who | Do | See |
| --- | --- | --- | --- |
| D1 | T | Neon: `SELECT shop_code FROM shops WHERE shown_photo_file_id = '00000000-0000-0000-0000-000000000000';` | No row. A row: approve that salon's next outside photo, or put the safety net there ("Database changes", V320) |
| D1a | T | Neon: `SELECT booking_no FROM appointments WHERE other_person_id = staff_id AND status = 'CONFIRMED';` | Write them down: the older server would count a miss or a late cancel of these; take that strike away by hand |
| D2 | T | The apps first: admin website, App releases, pull back the new screens of both apps (was C6 done: first the oldest version allowed back to what it was). The websites and the admin website: their deployment of before | The old screens are there after opening the app twice |
| D3 | P | Railway: roll back to the deployment of A9, with `MIGRATE_ON_START=false` | Active, health `UP`. **Railway brings the variables of that day back with it** |
| D4 | T | B14 and B15 | They work |
| D5 | T | Tell everybody in the team: **end no lock** ("Unlock") while the older server runs. It would give a kept picture its links back, and it could then be deleted | Everybody answered |

Instead of D3 a revert on `main` works too: an older version migrates this database (proven in CI).

**Going forward again.** From B7 on, and before it:
- Railway's variables, by eye, because D3 brought old ones back: `GOOGLE_ROUTES_KEY`, the five `POLICY_…` of C8 (only if C8 was done), no `POLICY_ADS_VERSION`, `MIGRATE_ON_START` as before D3.
- The clean-ups for "going forward again" in "Database changes" (V310 to V313, V320).
- A lock somebody ended after all: lock it again.
- Salons closed while the older server ran keep names it didn't know of (V324). P, in Neon: `UPDATE salon_staff_former f SET name = 'Staff' FROM salon_staff s JOIN shops p ON p.id = s.shop_id WHERE s.id = f.staff_id AND p.status = 'CLOSED';` and `UPDATE appointments a SET asked_name = 'Staff' FROM shops p WHERE p.id = a.shop_id AND p.status = 'CLOSED' AND a.asked_name IS NOT NULL;`
- A customer who moved to somebody else through the older server may read "You asked for Lakshmi" again. Nothing to do: it errs in her favour (free cancel), and "Keep it" ends it.
- By itself the server puts right which salons were live before the number rule (20 seconds after its start) and the work photos on the web page (within an hour).

**"Did anybody buy Pro?"** Reads only (Neha's four queries). V308 deletes the ads that Pro had, so before the merge.

```sql
BEGIN READ ONLY;
-- 1. Every charge, with what was given back. Look at PRO and at an empty plan; test = true is not real money
SELECT s.shop_code, p.shop_id, p.source, p.plan, p.purpose, p.external_id, p.amount_paise, p.paid_at, p.period_end, p.test,
       (SELECT COALESCE(sum(r.amount_paise), 0) FROM subscription_payments r
         WHERE r.kind = 'REFUND' AND r.charge_id = p.external_id) AS given_back_paise
  FROM subscription_payments p JOIN shops s ON s.id = p.shop_id
 WHERE p.kind = 'CHARGE' ORDER BY p.paid_at;
-- 2. Who has Pro, or will be charged for it (also in a trial, with nothing paid yet)
SELECT shop_id, trial_ends_at, paid_until, plan, paid_plan, razorpay_status, play_plan, play_next_plan, play_state, play_auto_renewing
  FROM salon_subscriptions WHERE 'PRO' IN (plan, paid_plan, play_plan, play_next_plan);
-- 3. A change to Pro on its way
SELECT shop_id, status, amount_paise, paid_at, period_end FROM salon_plan_changes
 WHERE to_plan = 'PRO' AND status IN ('OPEN', 'PAID', 'APPROVED');
-- 4. Who made an ad or put a link on a card: V308 deletes this
SELECT shop_id, kind, is_on, on_since FROM salon_cards WHERE is_current AND (kind = 'NEW_PEOPLE' OR link IS NOT NULL);
ROLLBACK;
```

A payment whose message from Razorpay or Google never came isn't in our tables: that is why A4 is there.

## Uploads: limits and photos

- The **salon video**: 15–45 s, up to 100 MB, MP4/MOV/WebM, 5 upload links a shop a day (see "The salon video").
- At most **100 uploads per shop per day** (India day), then 429 `TOO_MANY_UPLOADS`. A duplicate of an earlier upload
  doesn't count.
- **Shop, owner and barber photos** must be JPEG or PNG. They are drawn again as a JPEG of at most 1280 px on the
  longest side: the phone's hidden details (EXIF: GPS position, phone model) are gone and the file is small. A file
  that only looks like a photo is 400 `UNREADABLE_PHOTO`. Bills and receipts are stored exactly as uploaded.

## Housekeeping

- **Health check:** `GET /actuator/health` answers `{"status":"UP"}` (no details; nothing else of the actuator is
  open). Set it as Railway's Healthcheck Path, and point an outside uptime monitor at it (see "Security alerts and
  JSON logs"). It checks the database only: the app keeps serving while Redis is down.
- **Cleanup, every night (India time)**, on one server at a time (`job_leases`). Sign-ins and messages have weekly
  parts (below): an old week goes whole; rows still deleted one by one go in slices of 10,000 (each its own short
  transaction, allowed 60 s per statement instead of a request's 5 s):
  - 03:30, sign-ins that ended (expired, signed out, swapped) more than 30 days ago: a week once all of its have
    (about 60 days after it: 30 days' lifetime, then 30 kept). Swapped (rotated) tokens stay the whole 30 days on
    purpose: if a thief copied a token and keeps refreshing (r1 → r2 → r3), only the owner's phone presenting r1,
    maybe days later, reveals it and ends every session.
  - 03:40, messages: SMS rows 7 days after they finished (`SMS_MESSAGES_KEEP_DAYS`, one by one), every other row
    once its week goes: when every message of that week finished 90 days ago. A reminder for a booking a month
    ahead keeps its week about a month longer (four months in all); the apps' lists and the bell show only the last
    90 days anyway (`NotificationStore`'s list reads hide older ones).
- **Weekly parts (V88)** of `refresh_tokens` and `notification_jobs`, the two tables that grow fastest: one part per
  week of `created_at` (weeks start Monday 00:00 UTC, named `refresh_tokens_w20261123` after their first day), plus
  a default part (`refresh_tokens_default`). Dropping a week is instant and leaves Postgres nothing to clean up,
  where deleting millions of rows a night would. The nightly cleanups (`WeeklyParts`) make this week and the next 4,
  and drop old weeks with no row they would still keep, one week per transaction (the table is locked only for that
  drop; at most 20 a night). The database does both through two functions that run as the owner
  (`partitions_prepare`, `partitions_drop_old`): the backend's user (`clozest_app`) can call them but still can't
  create or drop any table itself, and they take no table but these two. A week that is busy (a lock not got within
  1 s) is left for the next night (a WARN). Rows of before V88 are in the default part. If the job ever missed a
  month, that week's rows went to the default part too and the week can't get a part any more (Postgres refuses):
  it is skipped with a WARN and the following weeks get theirs, so the parts carry on. The cleanup deletes the
  default part's old rows one by one, so nothing piles up either way. A week still holding a kept row 60 days after it could have gone is a WARN (a
  message stuck waiting?). Keys are `(id, created_at)` (a partitioned table's key must hold `created_at`); ids are
  random UUIDs and `token_hash` a SHA-256 of 32 random bytes, so both stay unique in practice, `token_hash` through
  a plain index.
- **Earlier-slot alert rows** (`earlier_slot_alerts`): deleted a day after their booking's start, by the every-minute
  automatic-end round (`AutoEndJob`), in batches.
- **R2 objects of deleted files**: every 5 minutes, `FileDeletionJob` deletes the objects still queued in
  `file_deletions` (see "Delete" under file handling).
  - Bookings, strikes, events and the `*_aud` history stay.

## Errors

Every error looks like `{"code": "UNSUPPORTED_FILE_TYPE", "message": "...", "details": {}}`.
Sign-in errors use the same shape: `401 NOT_SIGNED_IN`, `401 TOKEN_EXPIRED`, `401 INVALID_TOKEN`, `403 FORBIDDEN`.
`409 TRY_AGAIN` means two requests changed the same thing at the same moment and the database undid this one:
nothing was saved, and sending it again works. `503 SERVICE_BUSY` (with `Retry-After`) means Redis or the database
didn't answer in time (or a statement ran past `DB_STATEMENT_TIMEOUT`); nothing was done, try again in a few seconds.
`429 TOO_MANY_REQUESTS` (with `Retry-After`) means too many salon pages or free-time checks in a minute.

## Built for scale

Written for tens of thousands of shops, lakhs of customers and several copies of the backend at once.

- **Nearby salons (PostGIS, V12).** Each shop's pin is also a PostGIS `geography` point (`shops.location`, computed
  by the database), with a map index on approved shops. One query finds the salons within 2 km
  (`ST_DWithin`), measures each in metres (`ST_Distance`, on a sphere: within 0.3%), leaves out paused ones, sorts
  nearest first and returns one page of 30. The next page starts after the last one's (distance, id) (keyset
  paging), so a dense city with hundreds of salons costs the same as a quiet one. Photos' links come from one read
  for the whole page.
- **Indexes (V13)** for every query that runs all the time: bookings waiting to start (the no-show job), a salon's
  day (overlap on `time_range`, so it reads that day only), a salon's upcoming bookings, finished messages and
  refresh tokens (cleanup), a person's messages (account deletion), shop name search (trigram), and foreign-key
  lookups.
- **Busy time** of barbers is read barber by barber with an overlap test, so the no-overlap index answers it from
  the few rows around that time.
- **Background jobs in batches, one server at a time.** The automatic end and no-show round closes 500 rows per
  short transaction until none are left, skipping rows another server or request holds (`FOR UPDATE SKIP LOCKED`).
  Each round takes a lease in `job_leases` (V14), so with several servers only one does it; a server that dies
  frees it when the lease runs out.
- **Sending messages.** Every 2 s a round claims up to 500 due messages (`FOR UPDATE SKIP LOCKED`; no more than fit
  in 80% of the 3-minute batch deadline at the expected 1 s each) and keeps claiming while batches come back full,
  so a burst of reminders goes out in one round. A batch is sent 64 at a time on virtual threads
  (`NOTIFY_SEND_CONCURRENCY`), at most 32 at once to one push service (FCM, Mozilla, Apple, Microsoft, by host) or to
  MSG91 (`NOTIFY_PER_HOST_CONCURRENCY`), so a slow provider can't take every slot; every device of the batch is read in
  one query (`= ANY(?)`), every phone in one. The sends themselves never touch the database: the batch's thread renews
  the leases of the next group (a quarter of the concurrency) in one statement just before handing them out, and
  outcomes are written together, one statement per 50 (`NOTIFY_RECORD_EVERY`) or at least every quarter second, by one
  thread at a time, and all of them before the round ends or the server stops. So the sender uses at most two
  connections whatever the concurrency (it no longer has to stay under half the pool). Web Push goes through one
  shared HTTP/2 client: the messages to one push service share a few kept-alive connections as parallel streams,
  instead of a TLS handshake each. This job takes no lease: every server runs it, SKIP LOCKED gives each
  different messages, so more servers send more. A send that started is never interrupted (it is bounded: at most
  10 devices, no new device after 60 s, each call with its own timeouts); messages not started by the deadline, or
  when the server is stopping, are given back untried (their attempt isn't counted) and the round ends. Duplicates:
  a message's lease is renewed just before sending only if it is still this server's, and its outcome only counts
  under that lease, so normally it goes out once; a server dying between the provider accepting messages and their
  outcomes being written (at most that quarter second) can send those twice.
- **Batch picks are `MATERIALIZED` CTEs** (`WITH pick AS MATERIALIZED (SELECT id … LIMIT n) UPDATE/DELETE … WHERE id IN
  (SELECT id FROM pick)`): as a plain `IN (SELECT … LIMIT n)` Postgres may run the sub-select again and touch more
  than n rows.
- **Unread count** stops at 100 (`count(*)` over a `LIMIT 100` sub-select), so a busy salon's bell never counts
  thousands of rows.
- **Connections and threads:** 20 database connections per server (`DB_POOL_SIZE`), 4 scheduler threads
  (`SCHEDULER_THREADS`), so a long cleanup can't hold up the no-show job. Servers × `DB_POOL_SIZE` must stay under
  the database's connection limit (use Neon's pooled URL).
- **Field-team search** (admin visit lists) looks up shop name, owner name, shop code and owner phone with one
  indexed lookup each (trigram indexes, V13), joined with `UNION`, instead of one `OR` that reads every shop.
- **Suspending a salon** cancels all its upcoming bookings in one statement (with their history rows), then queues
  each customer's message: a salon with hundreds of bookings is still one short transaction.
- **Job leases use the database's clock**, so servers whose clocks differ can't both think a lease has run out. The
  automatic-end batch size is `app.jobs.auto-end-batch` (default 500; the tests use 1 to exercise the loop).
- **Salon paging**: `afterDistance` must be a number of metres from 0 to 1,000,000 and comes with `afterId`, else
  400 `VALIDATION_FAILED`. The cursor isn't tied to the point: an app that moves the pin must start again from page 1
  (the customer app does).
- **Migrations V12 and V13** build their indexes with plain `CREATE INDEX`, which blocks writes to that table while it
  builds: a few seconds at today's size. On a much larger database, build such indexes `CONCURRENTLY` in a separate
  migration.
- **The field team's lists** come 50 a page, longest waiting first: `GET /api/v1/admin/shops?type&group[&q]` and
  the next page with `afterSince` and `afterId` (the last shop's `statusSince` and `id`; both or neither, else 400
  `VALIDATION_FAILED`). When a shop entered its status and whether it was ever approved are columns (V16, kept by a
  trigger on `shop_events`, so a copy of the backend still on the old version keeps them too), so every page of every
  group is one index range and the dashboard counts read no history. The older `?status=` form is gone (no app used
  it; without `type` and `group`, 400 `VALIDATION_FAILED`).
- **Many messages at once are written together**: a suspended salon's cancellations, a no-show round's strikes,
  history rows and messages, and a salon's moved-location reminders are batched statements, not one per booking
  (`Notifications.queueAll`, `cancelPendingAll`, `replacePendingAll`).
- **Photo links in lists stay the same for most of an hour** (`app.files.photo-link-minutes`, default 60, was 5; a
  link is given again while 15 minutes are left; up to 20,000 per server in memory). A copied link, the owner photos
  in the field team's lists included, so works for up to an hour. The phone shows photos it already has
  instead of downloading them again; stored files say `Cache-Control: private, max-age=3600`.
- **Unchanged answers cost no data**: every `GET /api/v1/**` answer has an `ETag`; the apps send it back as
  `If-None-Match` when they refresh and get `304` with no body if nothing changed (`EtagConfig`). Answers are still
  `Cache-Control: no-store` (a shared phone keeps nothing after sign-out): the apps keep the last answer in memory.
  CORS allows `If-None-Match` and exposes `ETag`. EtagConfig still builds the answer and fingerprints it, so it saves
  the phone's data and redraw, not the server's work; it stays for every other GET (the bell, the field team's pages,
  salon lists), and is skipped for the two answers below, which set their own tag.
- **The day board and upcoming list without database work when nothing changed** (V17). Each salon has a change
  counter (`salon_versions`): database triggers on every table those answers read (appointments and their services,
  barbers, hours, barbers' services, services, settings, pauses, members, walk-in access) move it, so every writer
  does, even a copy of the backend still on the previous version. A customer's name, phone or account deletion writes
  their appointment rows again (nothing in them changes, in id order, before the person's row is locked:
  `PersonDetailsListener`, and the salon's account-deletion step), so their salons' counters move at that commit and
  the rows come in the day boards' deltas with the new name. Every writer takes its locks in one order: the
  customer's booking lock, then booking rows (by id), then the person's row (a message to them checks it), and the
  counters at commit; so they can wait for each other but never deadlock. A rename or phone move that changes nothing
  writes nothing. The
  two endpoints read the counter first (one primary-key read) and answer `304` before any other query when the app's
  `If-None-Match` still matches (see "ETags of the day board and upcoming list"). The counter is moved once per
  transaction, at its commit (V21): the statement triggers (`FOR EACH STATEMENT`, with transition tables) only note
  which salons changed, in a setting that lives as long as the transaction, and one deferred trigger moves each of
  them once when it commits, in shop id order. A round of the automatic end closing 500 appointments in 100 salons
  moves 100 counters once each. The row is locked only for the moment between that update and the commit, so two
  writes in one salon (two barbers' bookings, a walk-in and a cancel) no longer wait for each other on it (until V21
  they did, for the whole of the first one's transaction). A writer takes the counters last of all its locks and
  then waits for nothing else, so it can't deadlock. The counter still becomes visible with the change it reports
  (the boards read it first and the rows after, so an answer can only be newer than its tag, never older). Numbers
  come from one sequence for all salons, so a number is never given out twice. A second number, `setup_version`,
  moves only with the setup (barbers, hours, their services, services, settings, and since V21 who works there and
  who may add walk-ins).
- **Free times, bookings, moves and walk-ins read the setup from memory.** Each server keeps the setup of the salons
  asked about most recently (`SALON_SETUP_CACHE_WEIGHT`, default 2,000,000 units, in a Caffeine cache bounded by size:
  an entry weighs 1 + its barbers, their services and hour blocks, and the salon's services, so the default holds about
  50,000 typical salons in about 100 MB; without one lock for the whole map): active barbers with their names, what they do, their weeks, the active services and the booking
  settings, used only while `setup_version` is the one they were read under (safe on several servers: the number is
  in the database). The pause is read in the same query as the counters. A free-time check is then three reads (the
  salon, its counters with its pause, that day's busy time) instead of seven; booking, moving a booking, walk-in
  suggestions, adding a walk-in and reassigning use the same setup with the same checks (the barber chosen is still
  checked in the database when his row is locked: that he is active, and, if the setup changed meanwhile, that he still
works at that time and does those services: `SalonCalendar.stillFits`). Bookings coming in don't throw the setup away. Salon pages, service lists and free-time checks together are limited
  to 60 a minute per person (`SALON_READS_PER_MINUTE`; then 429 `TOO_MANY_REQUESTS` with `Retry-After`; if Redis
  doesn't answer, they go ahead).
  **The barbers' busy time of a day** is kept in memory too, per salon and day, used only while the salon's change
  counter is the one it was read under (`SALON_BUSY_CACHE_ROWS`, 500,000 rows, Caffeine): customers checking free times
  all day cost two reads (the salon, its counters) until the next booking, cancel or walk-in. The busy-time read itself
  takes 4 columns per row instead of 20.
- **Hours or services saved while a booking is on its way.** Saving a barber's hours or services locks his row; booking,
  moving (his own barber too), reassigning and walk-ins lock it (shared) before writing and then read `setup_version`
  again: changed, the barber is checked against the setup as it is now (else the next barber, or 409 `TRY_AGAIN` for
  the salon's own screens), so nothing lands outside the new hours or services.
- **Pausing online bookings** locks the shop's row against bookings (`FOR NO KEY UPDATE`): a booking in progress
  finishes before the pause, one after it sees it.
- **A booking's messages** are three statements: the customer's name, the salon's members, and every message in one
  batch (names and the barber's sign-in come from the setup in memory). The owner gets them by push and in the app
  only; `OWNER_BOOKING_SMS=true` adds the SMS (barbers keep theirs when the template is set).
- **Closing or suspending a busy salon** marks it CLOSED / SUSPENDED (and, closing, ends memberships) in one short
  request; `SalonClosingJob` (every 10 s, 500 a slice, `FOR UPDATE SKIP LOCKED`, under a job lease) cancels its
  bookings and tells customers. A suspended salon reinstated before the job is done: the job stops and drops it, the
  bookings not cancelled yet stay (the field team reinstated it, so they are wanted).
- **Someone leaving a salon:** their salon messages are hidden from their list at once (the inbox reads their
  `salon_message_purges` row) and deleted by `SalonMessagePurgeJob` every minute, 1,000 rows a statement, at most
  100,000 a minute, walking their rows in id order (a salon owner can have lakhs). Their waiting salon messages are
  cancelled at once.
- **Photo links** are signed with the time rounded down to the hour, valid until 60 minutes after the hour ends
  (`PHOTO_LINK_MINUTES`): every copy gives the same link all hour, so phones keep their downloaded photos and list
  ETags hold; each copy keeps 20,000 links (Caffeine).
- **Sign-in refresh** is 6 round trips (the token's owner with the database's clock, the person's lock, the token with
  the clock, the swap in one UPDATE, the membership with the shop's type in one query, a plain INSERT). The table still
  gets a row per refresh: see "Refresh tokens at scale" below.
- **Refresh tokens at scale (not changed in this version).** `refresh_tokens` gets one row per refresh (a swapped
  token is kept 30 days so a copied one coming back after a chain of rotations still raises "signed out everywhere").
  Keeping that rule with one row per sign-in needs a new token format (sign-in id + generation + MAC, recent swap times,
  per-generation alarm flags, old-format rows side by side for 30 days): a protocol change for its own reviewed PR. Until
  then the nightly cleanup deletes ended rows in slices; at 50 lakh customers expect tens of lakhs of rows a day.
- **No statement runs for minutes.** Every connection gets `statement_timeout` = `DB_STATEMENT_TIMEOUT` (5 s): a
  request's statement that takes longer (a missing index, a lock held too long) is stopped by Postgres and the request
  answers 503 `SERVICE_BUSY` with `Retry-After: 5`, instead of holding a connection and the person. The background
  jobs (automatic end and no-shows, message cleanup, sign-in cleanup, account wipes) run each slice in its own
  transaction with `SET LOCAL statement_timeout` = `DB_JOB_STATEMENT_TIMEOUT` (60 s) (`LongStatements`); the
  notification sender keeps 5 s (its statements are already small: at most 500 rows, a lease renewal, an outcome).
  Flyway runs on its own connection with no limit, so a migration is never cut. On Neon's pooled URL see the
  checklist (a session setting doesn't stay with the app's connection there).
- **R2 calls are bounded** (5 s a try, 15 s in all; uploads 60 s a try, 120 s in all), and deleting a file deletes
  its bytes only after the row's transaction committed and its connection went back to the pool. The key is queued in
  that transaction (`file_deletions`, V19), so a failed R2 delete is retried by `FileDeletionJob` until it works,
  never an error for the person and never forgotten.
- **Lists come in pages, never cut short** (see "Pages"): the salon's upcoming list (100 a page; was a silent 200),
  the history (100 a page with `next`; was 500 with a "pick fewer days" note), a customer's past bookings (30 a page;
  was 50) and a shop's timeline for the field team (50 a page; was all of it). Every page is one index range. A
  customer's list reads the salons and their pauses of the whole page in one query each, not once per salon.
- **A salon that moves** rewrites the pending reminders of all its bookings still to come in one SQL statement: the
  database puts in each booking's time, start code and held-until time (India time) and the backend the salon's new
  name and address, cut to the message sizes exactly as every other message (`MessageText`). Thousands of bookings
  ahead are never loaded into memory. Only reminders still waiting change, as before.
- **Closed days** are listed grouped in the database (one row per day, not one per barber, through a new index on the
  salon's CLOSED rows), and a barber added or switched back on joins all of them with one query for the days, one for
  what of his is in the way, and one statement each to remove his breaks inside them and to add his CLOSED rows.
- **Mark all read** goes 5,000 messages per statement until none is left (each slice its own short statement), so a
  salon owner with lakhs of unread messages never makes one huge update; the API is unchanged.
- **Smaller reads**: a barber's own day board reads only his own appointments (filtered in SQL); switched-off barbers
  are left out in SQL wherever only active ones count (the free times, salon page, services, walk-ins, day board; the
  day board still shows a switched-off barber who had appointments that day, and history and upcoming lists keep their
  names); support's strike lookup reads all the salons it names in one query.
- **Indexes (V18)**: a barber's photo (deleting a file checks it isn't one), the admins among users, every barber's
  hours by barber (the no-overlap rule's index can't answer `staff_id IN (...)`), and a salon's closed days. The
  migration lists every foreign key checked and why the others need nothing.
- **The field team's search** needs 3 letters (a shop number or phone digits work at any length): one or two letters
  would match most shops by name. The dashboard counts are kept 30 seconds in Redis for every server, and cleared by a
  field-team decision.
- **Photos are cleaned a few at a time per server** (`app.files.photo-cleaning-at-once`, default 4, about 30 MB
  each): more wait up to 10 seconds, then get `503 PHOTOS_BUSY` with `Retry-After: 60`.
- **Deleting an account** empties the messages others got about the person at once, and queues their own messages
  (`account_wipes`, V16): `AccountWipeJob` empties them every minute in slices of 1,000, at most 100,000 rows a run,
  carrying on next run from the last message it emptied,
  so a salon owner with lakhs of messages never makes one huge update inside the delete request.
- **Tests** run on the PostGIS image of Postgres 16 (`postgis/postgis:16-3.4-alpine`), the same extensions as Neon.
- **The day board in deltas** (V21, see "Day board deltas"): a busy salon's phones poll with `since` and get only
  what changed, found through `(shop_id, change_xid)`, one index range per salon.
- **A booking number already taken** (they are random) no longer fails the booking: the insert runs in a savepoint and
  is tried again with a new number, up to 5 times, in the same transaction.
- **The history's totals** (counts per status, completed amount) are worked out for the first page only: each is a
  scan of the whole range (a 50-barber salon has 60,000 appointments in 31 days), and they are the same on every page.
- **Migrations V21 to V24 never block reads or writes for long**: V21 and V22 only add nullable columns without a
  default, triggers, a new empty table and checks marked `NOT VALID` (no row is read or rewritten: each table's lock
  lasts a moment); V23 checks the existing shop rows against the new checks under a lock that lets reads and writes
  go on; V24 builds the indexes on `appointments`, `shops` and `shop_events` `CONCURRENTLY`. Existing appointment rows
  need no filling in (see V21).
- **Known vulnerabilities in our libraries** are checked on every pull request (CI job `dependencies`: Trivy reads
  `pom.xml` and everything it pulls in, and fails on a High or Critical finding that has a fixed version). A finding
  looked at and accepted goes into `.trivyignore` with the reason and when to look again.

## Email

Codes (email verification, account recovery) and notices (email changed, account moved) go through **Resend**
(resend.com) once `RESEND_API_KEY` is set; until then through Gmail SMTP as before, so nothing breaks before the
account exists. A code email is sent while the request waits (3 s to connect, 5 s for Resend's answer, usually well
under a second): `send-code` answers 202 only after Resend accepted it, so the code arrives within seconds, and
`503 EMAIL_FAILED` if Resend didn't answer or failed (5xx, our key or domain refused), so the app asks the person to
try again. Too many at once (429) is tried once more after Resend's `Retry-After` (at most 2 s). An address Resend
can't send to (422 `validation_error`) answers `400 INVALID_EMAIL`; Resend's other 422s are our request's fault (503). Only the HTTP status and Resend's error name are logged, never the
address, the text or the key. Codes are never written to the database or the log (a queue in Postgres would keep
live codes in plain text in every backup). The recovery code email goes out just after the reply (so the reply
doesn't reveal whether the email has an account); if the in-memory line is full it is dropped (the person asks
again). The security notices (email changed, account moved: SMS and email) are never dropped: with the line full,
the request sends them itself. Queued jobs still run on a normal stop; only a crash in that second loses one.

Setting up Resend:
1. Create an account at resend.com and an API key (Sending access is enough).
2. For testing, send from `onboarding@resend.dev` (the default `EMAIL_FROM`): it only delivers to the email address
   of your own Resend account. For real customers, add your domain under Domains, put the DNS records Resend shows
   (SPF, DKIM) at your DNS provider, wait until it says Verified, and set `EMAIL_FROM`, e.g.
   `Clozest <no-reply@clozest.in>`. Production must set `EMAIL_FROM`: the real server (`APP_PRODUCTION=true`)
   refuses to start with the test address.
3. On Railway: Variables → add `RESEND_API_KEY` (the key, starting `re_`) and `EMAIL_FROM`, then redeploy. The Gmail
   variables can be removed afterwards. Never commit the key.

### When Redis is gone (`common/config/RedisSettings`, `RedisGap`)

A command without a connection is refused **at once** (`REJECT_COMMANDS`), not after its 500 ms; a request sends several, and an answer took 2 to 3 seconds (F1 of the load test, 27 Dec 2026).

| Who asks Redis | Without it |
| --- | --- |
| Limits on reading, booking, reporting, inviting; the sign-out check; counts kept for speed | let through or worked out again, as before |
| Codes (send and check), directions, address search, a search by a customer's number, an edit code, Google for the email, a licence sent for checking, a new device for push | 503 `SERVICE_BUSY` with `Retry-After: 5`. Nothing was done, no SMS or Google call went out |
| Booking SMS (`NotificationSendJob`) | wait, no try counted, and go out when it is back; push messages go on. **One already sent is never sent again** because it couldn't be counted |
| Jobs and their locks | not touched: they are in Postgres (`JobLeases`) |

- **A moment's break is no error.** A command that finds no connection, or whose connection breaks on the way, is tried again for half a second after the first refusal (`RedisGap`). After that everybody is refused at once, until
  one gets through. One on its way may so be carried out twice (the client did that by itself before): a count is then one too high, and a code is still used up only once, the second is refused. One that got no answer in time isn't repeated.
- After an outage the client is connected again within about 2 seconds of Redis being there (by itself it would wait up to 30).
- Redis there but hanging: each command still waits its 500 ms.
- After a restart without its data (as in the test): codes sent before are gone (ask for a new one), limits start from 0, sign-outs of the last 15 minutes may be forgotten.

## Configuration for scale

All optional (environment variables on Railway; defaults in `application.properties`):

| Variable | Default | What |
| --- | --- | --- |
| `RESEND_API_KEY` | (empty: Gmail SMTP) | Resend API key; email goes through Resend when set |
| `EMAIL_FROM` | `Clozest <onboarding@resend.dev>` | Sender for Resend (a verified domain in production) |
| `DB_POOL_SIZE` | 20 | Database connections per server (`DB_POOL_MIN_IDLE` 5, `DB_CONNECTION_TIMEOUT_MS` 10000) |
| `SCHEDULER_THREADS` | 4 | Threads for the background jobs |
| `SMS_DAILY_LIMIT` | 50000 | Code SMS per day, everyone together (the budget; raise it as sign-ins grow). New numbers wait from 80% |
| `SMS_HOURLY_LIMIT` | 10000 | Code SMS per hour, everyone together; past it only people who signed in within 30 days get codes |
| `SMS_BOOKING_DAILY_LIMIT` | 100000 | Booking SMS per day, everyone together |
| `IP_SENDS_PER_HOUR` / `IPV6_SENDS_PER_HOUR` | 200 / 20 | Codes requested per hour per IPv4 address / IPv6 /64 |
| `IP_VERIFIES_PER_HOUR` / `IPV6_VERIFIES_PER_HOUR` | 600 / 60 | Codes tried per hour per IPv4 address / IPv6 /64 |
| `SMS_STAFF_PER_PERSON_DAILY_LIMIT` | 1000 | Booking SMS per salon owner or barber per day (customers: 10) |
| `NOTIFY_BATCH_SIZE` / `NOTIFY_SEND_CONCURRENCY` / `NOTIFY_SEND_DELAY_MS` | 500 / 64 / 2000 | Message sender (sends at once, on virtual threads; independent of `DB_POOL_SIZE` now) |
| `NOTIFY_PER_HOST_CONCURRENCY` | 32 | Sends at once to one push service (by host) or to MSG91 |
| `NOTIFY_RECORD_EVERY` | 50 | Outcomes written per statement (at least every 0.25 s anyway) |
| `SMS_MESSAGES_KEEP_DAYS` | 7 | Finished SMS rows kept |
| `REFRESH_GRACE_SECONDS` | 30 | A swapped refresh token still gets a new pair this long, while its successor is unused (0 = off) |
| `ADMIN_CODE_HOURS` | 12 | How long an admin's device keeps admin access after the email step (1 to 24) |
| `MIGRATE_ON_START` | true | The server runs the migrations when it starts; `false` once GitHub's Migrate job does (see "Database users") |
| `DB_MIGRATION_USER` / `DB_MIGRATION_PASSWORD` | (`DB_USER` / `DB_PASSWORD`) | Who runs the migrations when the server does them itself (GitHub's job has its own secrets) |
| `DB_STATEMENT_TIMEOUT` | `5s` | Longest a request's statement may run (Postgres `statement_timeout`, set on each connection); then 503 `SERVICE_BUSY` |
| `DB_JOB_STATEMENT_TIMEOUT` | `60s` | The same for the background jobs' slices (`SET LOCAL` in their own transactions) |
| `R2_ATTEMPT_TIMEOUT` / `R2_CALL_TIMEOUT` | `5s` / `15s` | One try of an R2 call / the whole call with retries (links are signed locally; deletes) |
| `R2_UPLOAD_TIMEOUT` | `60s` | One try of an upload to R2 (up to 10 MB); the whole upload with retries at most twice that |
| `SALON_READS_PER_MINUTE` | 60 | Salon pages, service lists and free-time checks per person per minute (then 429) |
| `CARD_CHECK_ON`, `CARD_CHECK_AI_KEY` | false, none | The check of own card pictures and words; its own key. Off: new ones are refused (409 `CARD_CHECK_OFF`) |
| `CARD_CHECK_USD_PER_DAY` | 2 | What it may cost a day |
| `CARD_CHECK_FIRST_MODEL`, `CARD_CHECK_SECOND_MODEL` | claude-haiku-5-5, claude-sonnet-5-6 | The same name twice: only that one is asked. With other models also `CARD_CHECK_{FIRST,SECOND}_{INPUT,OUTPUT}_USD_PER_MTOK` (0.10, 0.50, 2, 10) and `CARD_CHECK_{FIRST,SECOND}_EFFORT` (none, low) |
| `SALON_LIST_AT_ONCE`, `SALON_LIST_SECONDS` | 10, 1 | `GET /salons/list`: reads at once on one server, and the longest one may take (then 503) |
| `SALON_LIST_PAGES_PER_MINUTE`, `SALON_LIST_PAGES_PER_DAY` | 60, 100 | Its pages for one person (then 429) |
| `SALON_PAGES_PER_DAY` | 200 | Different salons' own pages one person opens a day (then 429) |
| `POLICY_PUBLIC_NUMBER_VERSION` | none | The partner policy's date from which every customer sees the number the owner chose, once he agreed and chose; none: as before. The same date as `POLICY_PARTNER_VERSION` on the day those words go live, and left so afterwards |
| `GOOGLE_ROUTES_KEY` | (`GOOGLE_GEOCODING_KEY`) | Google's key for directions, restricted to the Routes API |
| `DIRECTIONS_WALKS_PER_DAY`, `DIRECTIONS_TWO_WHEELERS_PER_DAY` | 2200, 225 | Most ways asked of Google a day, all customers together; 0: that kind is off |
| `SUPPORT_EMAIL_TICKETS_PER_DAY` | 200 | Tickets that new emails to support may make in 24 hours, each with one automatic reply; 0: none, as in round 2026-12 |
| `SUPPORT_OWN_ADDRESSES` | `clozestnetwork@gmail.com` | Mailboxes of ours outside clozest.in, comma-separated: never answered automatically |
| `POLICY_NUMBER_NEEDED_FROM` | none | The day (YYYY-MM-DD) from which a salon that was live before needs a number customers can call to take online bookings: at least 7 days after `POLICY_PUBLIC_NUMBER_VERSION`, never later than the day the public can book; none: those go on without |
| `POLICY_SALON_PAGE_VERSION` | none | The partner policy's date from which a salon's address, closed days, level, brand and praise are on its web page, once its owner agreed; none: on no page. Its free times don't wait for it. The same date as `POLICY_PARTNER_VERSION` on the day those words go live |
| `SALON_WEB_PAGE_ENABLED`, `SALON_WEB_PAGE_SECRET` | true, none | The salon web page's data; off without the secret (then 503 `WEB_PAGE_OFF`) |
| `SALON_WEB_PAGE_PER_MINUTE` | 1200 | Pages worked out a minute, all together (then 429). The website keeps answers 1 to 5 minutes, so this is far more people |
| `SALON_WEB_PAGE_DAYS_PER_MINUTE` | 1200 | Days of free times worked out a minute, all together, apart from the pages (then the page without times) |
| `SALON_WEB_PAGE_READS_AT_ONCE` | 3 | How many of them one server works out at the same moment (then 503) |
| `PUBLIC_PHOTOS_BUCKET`, `_ACCESS_KEY`, `_SECRET_KEY`, `_BASE_URL` | none | The public photo bucket; any missing: no photos on the web page |
| `SALON_SETUP_CACHE_WEIGHT` | 2000000 | Salons' setups each server keeps for free-time checks, by size (1 unit per salon, barber, service and hour block; about 50,000 salons, 100 MB). Replaces `SALON_SETUP_CACHE_SIZE` |
| `SALON_BUSY_CACHE_ROWS` | 500000 | Rows of salons' busy time per day each server keeps (about 100 bytes a row) |
| `OWNER_BOOKING_SMS` | false | The owner also gets an SMS per booking, move and cancel (barbers keep theirs) |
| `PHOTO_LINK_MINUTES` | 60 | Minutes a photo link stays valid after the hour it was signed in ends |
| `SIGN_OUT_CHECK_CACHE_SECONDS` | 5 | How long each server remembers a person's sign-out number (0 to 60; 0 = Redis every request) |
| `READ_DB_URL` / `READ_DB_POOL_SIZE` | (empty: off) / 10 | A read copy for the salon list (see "Read copy") |
| `OLD_TRANSACTION_WARN` | `10m` | A transaction open longer than this (holding back the oldest snapshot) is logged as a WARN, checked every minute |

## Read copy

Off unless `READ_DB_URL` is set. Then the customer's salon list and its search (the nearby page, PostGIS, and its
cards' ratings, services, hours and offers) are read from that address, through a pool of its own
(`READ_DB_POOL_SIZE`, 10; read-only: a write by mistake fails; the same 5 s limit per statement; the same `DB_USER`
and `DB_PASSWORD`). Everything else, every booking and change included, stays on `DB_URL`. A copy is usually under a
second behind, so a salon that just paused or was renamed may show the old way in the list that long, never in a
booking (a booking reads the main database). The cards' busy labels (`load`) are never from the copy: they come from
the main database's change counters (see "How busy salons are"). The list holds no connection of the main database
meanwhile.
If the copy can't answer (down, no connection within 2 s, or a query cancelled by the copy's replay), that read is
done again on the main database, with a WARN at most once a minute: the list keeps working (after a failed
connection, the next 30 s skip the copy, so lists don't each wait its 2 s). A statement that ran
out of its 5 s is not repeated (that would double the load when things are slow). The cards' photo links are
still read from the main database.

To turn it on, on Neon: the project's branch, **Add a read replica** (a compute of its own, billed by the hour it
runs, like the main one), then set `READ_DB_URL` on Railway to its **pooled** connection string (host with
`-pooler`), in JDBC form like `DB_URL`. A copy that is down when the backend starts doesn't stop it (the main
database answers the list meanwhile). Worth it once the main database's CPU is
mostly the salon list (Neon's Monitoring page).

## Database users

The backend has **two** database users, so a leak of the server's variables (Railway's October 2026 breach) can't
change or drop tables:

| User | Who uses it | May |
| --- | --- | --- |
| The owner (`neondb_owner` on Neon) | GitHub's **Migrate** job only (`.github/workflows/migrate.yml` → `MigrateOnly`), its password in GitHub's secrets | everything: migrations |
| `clozest_app` (V87) | the backend on Railway (`DB_USER`) | read, add, change and delete rows; use sequences. **Not** create, change, drop or empty tables, nor change Flyway's history |

V87 makes `clozest_app` (without a password), gives it those rights on every table, and makes every table a later
migration creates get them by itself (`ALTER DEFAULT PRIVILEGES`), so no migration has to remember a `GRANT`. It also
sets its 5 s statement limit as the user's own default (it holds on Neon's pooled URL too). A test
(`AppDatabaseRoleIntegrationTest`) migrates a new database as GitHub's job does, starts the whole app as
`clozest_app`, signs in, and checks it can't change a table.

How it runs on every merge to main: the **Migrate** job runs the migrations as the owner, and Railway's **Wait for CI**
holds the deploy until it (and CI) finished, so the new version starts on a database that already has its tables.
Until the three secrets below are set, the job only says so and passes, and the server keeps migrating itself
(`MIGRATE_ON_START`, default true): nothing changes until you switch over.

**Switching over (owner steps, once):**
1. Merge and deploy this version (V86–V87 run as today, as the owner).
2. Neon → SQL editor, as `neondb_owner`: `ALTER ROLE clozest_app WITH LOGIN PASSWORD '<a new long random password>';`
   (in SQL, not Neon's Roles page: a role made there joins `neon_superuser` and could change tables).
3. GitHub → apni-dukan-backend → Settings → Secrets and variables → Actions → New repository secret, three times:
   `DB_MIGRATION_URL` (Neon's **direct** connection string, jdbc form, no `-pooler`), `DB_MIGRATION_USER`
   (`neondb_owner`: the same user that ran V87 on deploy, since V87's default rights cover the tables *that user*
   makes; on Neon it is the only owner, so this holds), `DB_MIGRATION_PASSWORD` (the owner's password: reset it in Neon first, the old one may have
   leaked). Then Actions → Migrate → Run workflow: it should say "Database at version 87".
4. Railway → backend → Settings → Source: turn on **Wait for CI**.
5. Railway → backend → Variables: `DB_USER=clozest_app`, `DB_PASSWORD=<step 2's password>`, `DB_URL` = Neon's pooled
   URL for `clozest_app`, `MIGRATE_ON_START=false`; **delete** `DB_URL_DIRECT` (only migrations used it). Deploy.
6. Check: the backend starts (Hibernate checks the tables as `clozest_app`), sign-in works.

From then on `ALTER ROLE neondb_owner SET statement_timeout` is no longer needed (the app doesn't use that user).
`OldSnapshotWatch` sees only `clozest_app`'s own transactions (Postgres shows other users' only to privileged users);
a long migration of the owner isn't reported, which is fine.

## Database changes

Only through new Flyway files in `src/main/resources/db/migration` (next: `V106__...`; V66–V82 are
kirana's, merged into `main` with it, so a salon change after them takes the next number too, as V83–V84 did). `users.admin` (replaced
by `admin_role` in V9) is no longer read and can be dropped in a later migration.
A table whose entity has `@Audited` also needs its `*_aud` history table in the same migration (Envers doesn't
create tables, because Hibernate only validates).
Never edit a migration that has already run. Hibernate is set to `validate`.

Migrations from V17 on start with `SET LOCAL lock_timeout = '3s'`: on the live database a copy of the backend still
running keeps writing to the tables a migration changes (adding a trigger or an index locks the table). Instead of
waiting behind those writes, and making every write after it wait too (bookings answering 503), the migration gives up
after 3 s and the new version doesn't start; the old one keeps serving. **If a deploy fails with "canceling statement
due to lock timeout", just deploy again** (at a quieter moment if it keeps happening). Nothing of the failed migration
stays (it is one transaction).

**Indexes on large tables** go in a migration of their own with `CREATE INDEX CONCURRENTLY` (V24 is the example):
reads and writes go on while it builds. Postgres can't build one inside a transaction, so Flyway runs such a file
without one (`spring.flyway.mixed=true` lets it start with `SET lock_timeout = 0;`, plain `SET`, not `SET LOCAL`:
no limit, because a concurrent build blocks nobody but waits for every older transaction to end, such as a job's 60 s
slice, and a timeout there would leave a failed migration;
Flyway's own lock is a session lock, `spring.flyway.postgresql.transactional-lock=false`, or the build would wait for
it forever;
a test checks this, and that such a file builds nothing without `CONCURRENTLY`). Each `CREATE` comes after a
`DROP INDEX CONCURRENTLY IF EXISTS` of the same index. **If such a migration fails** (the deploy stopped mid-build), Postgres keeps a half-built (INVALID) index and Flyway records the migration as failed, and
the next start refuses with "Detected failed migration". **Repair (no Flyway CLI needed):** in Neon's SQL editor run
`DELETE FROM flyway_schema_history WHERE success = false;` and deploy again; the file drops the half-built index and builds it again. A new check
on a large table is added `NOT VALID` and validated in the next migration, as V22 and V23 do.

**V29** (test emails) adds the empty `test_emails` table and widens the `admin_events` event check (a few rows): quick.

**V30–V32** (field agents): V30 adds nullable columns to `users` and `shops` (no rewrite), turns every `ADMIN` into a
field agent, drops the one-super-admin index, and adds the empty `admin_pincodes` and `shop_assignments` tables; its
checks and the new foreign key are `NOT VALID`. V31 builds the two `shops` indexes CONCURRENTLY (see above if it
fails). V32 validates V30's checks and key. **After deploying:** add each field agent's pincodes on the Team page;
that picks up the businesses already waiting there, and until then every new business is Unassigned. During the
rolling deploy a copy still on the old version can't add or remove an admin (V30's designation check refuses its
write: 500) until every copy runs this version; deploy at a quiet moment.

**V34–V36** (salon registration, opening hours, ratings, follow-ups): V34 adds `return_after_days` to
`salon_services` (a constant default: no rewrite; its check `NOT VALID`), the nullable `registration_doc_type` and
`registration_doc_file_id` to `shops` (their check and foreign key `NOT VALID`), and the new tables `salon_hours` (with
its history table), `salon_ratings`, `salon_rating_totals`, `visit_follow_ups` and `salon_customer_prefs` (their indexes
built in the migration: new, empty). It fills `salon_hours` for salons registered before: each weekday from the
earliest start to the latest end of their working barbers' hours, so every working barber's hours are inside the
salon's, as the new rule wants, and customers don't see days open that nobody works (a switched-off barber's hours are
cut to the salon's when he is switched on again); a salon whose working barbers have no hours gets none (the partner
app asks for them). It creates `salon_closed_days` and fills it from the closed days already there (one row per
closure id of the barbers' CLOSED blocks; a second id for the same salon and day is merged into the first). It also adds `shops.registration_doc_checked_at` and `salon_staff.removed_at` (nullable; their
checks `NOT VALID`). The new tables and the backfill come first, and everything that locks a busy existing table
(`shops`, `salon_services`, `salon_staff`, and `revinfo` through the new tables' keys) last, so those locks are held
only until the commit right after. V35 builds the `shops` indexes for the document CONCURRENTLY (see above if it
fails) and drops `ix_appointments_shop_closures` (V18) CONCURRENTLY, no longer read now that closed days have their own table; V36 validates V34's checks and key.

**V318, V319** (reported photos stay until we decide; words taken off): two nullable or constant columns, a check and an index on the still empty
`salon_work_photos`, one nullable column on `salon_pages`. Rolled back, an older server shows its owner a photo he took away while we were deciding (never
a customer: it stays hidden), and removing it there takes it from our team's list.

**V325 to V335: the next round (27 Dec 2026).** Each only adds, so an older server works with any part of them. The server runs them itself at its start (GitHub's "Migrate" does nothing
until its secrets are set). Every one that takes a lock gives up after 3 seconds and leaves nothing: deploy again. Timed by Siddharth on 5,000 salons and 630,000 appointments.
**The new server doesn't start:** "lock timeout" or "deadlock detected": deploy again. "Detected failed migration" (V326, V330 or V334 was cut off while it built an index), in Neon's SQL editor:
`DELETE FROM flyway_schema_history WHERE success = false;`, then deploy again: the file drops the half-built index and builds it anew. The old server serves meanwhile.

- **V325, V326** (loyalty off and on): nullable columns on `loyalty_settings` and `loyalty_rewards`, two functions and the cancel trigger's
  function; no rewrite. V325 also moves the running 30 days of salons that left Pro to the end of that India day (one row a salon). V326 builds two
  indexes CONCURRENTLY.
- **V327** (a booking that reached no phone): a new, empty table; its keys wait for writes to `appointments` and `users`. It also writes the event check of `admin_events` anew with
  `CUSTOMER_NUMBER_SHOWN` (some hundred rows).
- **V328, V329, V330** (booked by phone): `appointments.by_phone` with a constant default, no rewrite, a check added NOT VALID and validated in V329, and the cancel trigger's function
  again, now that it can ask for the column. V328 takes `appointments` for a moment: an SQL window that reads it makes V328 give up, and bookings wait up to 3 seconds. V330 builds an index CONCURRENTLY.
- **V331** (30 more free days): a new table, and the check of `payment_attention` (a few rows) anew with `PAID_FOR_FREE_DAYS`.
- **V332** (a paused number): a new, empty table.
- **V333, V334** ("Tell me when one opens"): a column with a constant default on `tickets`, no rewrite; V334 builds its index CONCURRENTLY.
- **V335** (the apps' lists show every message): no new column. One `UPDATE` marks the messages of the six words that were in no list as read, reading `notification_jobs`
  once; it waits at most 3 seconds for a row that is being sent. Rolled back, an older server doesn't list them again; nothing else changes.

**Going live, this round:**

| # | When | Do | See |
| --- | --- | --- | --- |
| G1 | Before | A Neon branch from `dev`, and write down today's deployment: the way back. The branch is only for damaged data | |
| G2 | Before | One copy of the server. Every SQL window on Neon closed | |
| G3 | Before | `PRIVACY_VAULT_KEY` stays as it is (a new one ends the pauses kept on numbers) | |
| G4 | Merge | GitHub's "Migrate" does nothing; the server does it at its start | Neon: newest version 335, none failed; health `UP` |
| G5 | If it doesn't start | See above | |
| G6 | Once the old server is gone, also after going forward again | V325's own `UPDATE loyalty_settings SET pro_until …` once more: an old server that noted the end of Pro meanwhile wrote the clock time, and that reward would end during its "last day". Safe to repeat | `UPDATE` and a number |
| G7 | After | `SELECT indexrelid::regclass FROM pg_index WHERE NOT indisvalid;`, and a test booking at the review salon, looked at on its day | No row. The booking has no line left in `booking_alerts` |
| G8 | **Going back** | First the new screens of the three apps, then the server: the old one refuses `byPhone`, prices without a number, `readyWords` and the loyalty switch. Before it: the query for switched-off salons ("Loyalty off and on"), and tell those owners | |
| G9 | **Forward again** | `DELETE FROM booking_alerts WHERE NOT decided;`, then G6. Away for more than 3 days: the numbers of callers who didn't come meanwhile, with the statement below this table | `DELETE` and `UPDATE` with a number, and `numbers_gone` |
| G10 | Giving free days | Nothing to look up any more: the server asks Razorpay itself. Google Play can't be asked: ask the owner not to pay in the app now, and look at By hand the next day | |

**For G9, in Neon's SQL editor** (safe to repeat; it takes name and number off phone bookings that were taken off, missed or cancelled before today, as the server does each night):

```sql
WITH gone AS (
    DELETE FROM walk_in_contacts WHERE appointment_id = ANY (ARRAY(
        SELECT a.id FROM appointments a
        WHERE a.by_phone AND a.status IN ('NO_SHOW', 'CANCELLED_BY_SALON', 'CANCELLED_BY_CUSTOMER')
          AND a.starts_at < date_trunc('day', now() AT TIME ZONE 'Asia/Kolkata') AT TIME ZONE 'Asia/Kolkata'))
    RETURNING appointment_id, shop_id, phone, whatsapp_ok, created_at
),
withdrawn AS (
    UPDATE walk_in_contacts w SET whatsapp_ok = false, whatsapp_ok_at = NULL, whatsapp_ok_by = NULL, wa_words = NULL, wa_language = NULL
    FROM gone g
    WHERE NOT g.whatsapp_ok AND w.whatsapp_ok AND w.shop_id = g.shop_id AND w.phone = g.phone
      AND (w.created_at, w.appointment_id) < (g.created_at, g.appointment_id) AND w.appointment_id NOT IN (SELECT appointment_id FROM gone)
    RETURNING 1
),
unnamed AS (
    UPDATE appointments SET guest_name = NULL WHERE id IN (SELECT appointment_id FROM gone) AND guest_name IS NOT NULL RETURNING 1
)
SELECT count(*) AS numbers_gone FROM gone;
```

**V324** (which person a profile is): a new, empty table, a column with a constant default on `salon_staff`, nullable ones on its history and on `appointments`; no rewrite. It takes both busy tables at once or neither, a fifth of a second at a time, so an open read holds no booking up. Rolled back, an older server ignores
them: a name changed there doesn't move the number, so after going forward ask the owners who changed a name meanwhile.

**V323** (somebody else under a chosen woman's profile): two nullable columns on `appointments`, no rewrite; it waits 3 seconds for the table, as V314. Rolled back, an older server
ignores them: such a booking then looks as if it were with the one they asked for, and a miss or a late cancel counts. Look before a rollback:
`SELECT booking_no FROM appointments WHERE other_person_id = staff_id AND status = 'CONFIRMED';` and take such a strike away by hand.

**V321, V322** (kept out of use; locks for every picture): two columns on `files` with constant defaults, three on `salon_card_locks`, three on the still empty
`salon_work_photos`, and two partial indexes on `files` CONCURRENTLY (as V24). Rolled back, an older server treats a kept picture as locked: no link, no deleting, and
nothing erases it until the new one runs again. **End no lock there:** it only sets `locked = false`, so a picture that was up gets its links back and loses its 180 days; lock it again
after going forward. Locks of files in tickets don't appear in its "Locked" list; they hold all the same. Two things fail there: the field team's page of a salon whose locked or kept photo it compares with an older one, and putting back
a card we took off (409 `PICTURE_LOCKED`).

**V320** (a work photo told of by email, phone or chat): a new key, three columns and a check on the reports of work photos, still empty at go-live. No column for a
salon's own photo taken off: `shops.shown_photo_file_id` is then `00000000-0000-0000-0000-000000000000`, no file. Rolled back, an older server answers an error for
the page of such a salon until our team approves its next outside photo: before a rollback look for
`SELECT shop_code FROM shops WHERE shown_photo_file_id = '00000000-0000-0000-0000-000000000000';`.
It fails on the safe side: an empty column instead would make the older server show the photo we took off, or his unchecked next one. **The safety net**, when a rollback can't
wait for that approval (Siddharth; the database takes such a row, tried; nobody reads it but the older server): put a neutral picture into the R2 bucket as
`catalogue/no-photo.jpg`, then
`INSERT INTO files (id, purpose, storage_key, content_type, size_bytes, sha256, created_at) VALUES ('00000000-0000-0000-0000-000000000000', 'CATALOGUE_PHOTO',
'catalogue/no-photo.jpg', 'image/jpeg', <its size>, 'no-photo', now());`. Going forward again: `DELETE FROM files WHERE id = '00000000-0000-0000-0000-000000000000';`.

**V303** (the salon's page): new, empty tables, and three functions of the list made anew with `women_staff` (V299's others stay).
Rolled back, an older server ignores the tables; someone it switches off keeps her tick and loses it from sight (the list and the page ask
whether she works).

**V307** ("Did you pay more?"): two new, empty tables. Rolled back, an older server refuses a rating that sends `paidMore` (400), so the
customer app goes back first.

**V305, V306** (work photos): two new, empty tables, and an index on `files` CONCURRENTLY (as V24). Rolled back, an older server ignores
them; it can't read a file of the purpose `WORK_PHOTO`, so a shop's own file list and a closing on it would fail for a salon that has some:
go forward again rather than leave it there.

**V304** (the number for customers): one new, empty table. Rolled back, an older server ignores it and shows no number.

**V298–V302** (price groups, the city list, small photos): V298 and V299 make new tables and functions, nothing in use is touched
but `users` and `salon_services` for the new keys (a moment). V300 puts triggers on `shops` and `salon_versions` (a moment each, at most
3 s of waiting; if it gives up, deploy again). V301: two columns with constant defaults on `files` (no rewrite); V302: its index,
CONCURRENTLY. Then `R__India_places` runs again and its `SalonCityList` fills `city_pincodes` and makes every live salon's row, 500 at a time, each
batch its own transaction (2 to 3 ms a salon the first time, 0.3 ms again). It runs again whenever the pincode data changes.
The first hour after the deploy: `PriceGroupJob` works out every live salon's group 45 seconds after the start (until then all are in
All, no tabs), and `SmallPhotoJob` makes the old small photos.
**Rolled back** to a server from before: the triggers stay and keep `salon_list` right for it too; price groups stand still (the
night after going forward again finds what changed); new photos get their small copy later. An app that calls `/salons/list` gets 404
`NOT_FOUND`, so the apps go back first.
A failing trigger refuses the salon's own change (chosen on purpose). To take the list out of the way in an emergency: `DROP TRIGGER
tr_salon_versions_list_upd ON salon_versions; DROP TRIGGER tr_salon_versions_list_ins ON salon_versions;`, and make them again with
V300's last two statements and a `SELECT salon_list_fill(...)` walk (as `SalonCityList` does).

**V296, V297** (a walk-in from a missed booking): an empty, nullable column with a key on `appointments` (no rewrite, no scan), then
its unique index CONCURRENTLY (as V24). An older server ignores the column: bookings linked meanwhile read "No-show undone" there.
Rolling back with a partner app out that sends `lateBookingId`: that walk-in is refused (400), so the partner app goes back first.

**V295** (walk-ins with an invitation): a column with a constant default on `shop_invites` (no rewrite). An older server ignores it:
invitations accepted while it runs give no walk-in access. **Rolling back** to a server from before V295 with a partner app out that
sends `walkIns`: every invitation sent with it is refused (400), so the partner app goes back first.

**V310 to V313** (directions, "I can't find the salon", telling owners about the number, work photos on the web): four new, empty tables, and
triggers on `salon_work_photos` and `policy_consents` (a moment each). An older server ignores the tables: while it runs, or after a
rollback, a miss counts though nobody answered, and an account deleted there leaves its rows. After going forward again: `DELETE FROM
directions_yes d USING users u WHERE u.id = d.user_id AND u.deleted_at IS NOT NULL;` and the same for `salon_cant_find` and
`salon_cant_find_free` by `customer_id`. The apps go back first.

**V309** (a number for customers): a new table with the salons approved so far, and an index on the few refused work photos. An older server
ignores both, so while it runs, or after a rollback, a salon without a number takes bookings.

**V308** (no ads, no link or Call on cards): empties `salon_ad_seen` and `salon_ad_hides`, deletes the cards of kind `NEW_PEOPLE` with
their reports and checks (a refusal goes on counting), empties the links, and narrows the kinds in a check on `salon_cards` (a small
table). **There is no way back for the data.** An older server, meanwhile or after a rollback, runs on: it finds no ads, and saving one there
fails (500). The two tables, `salon_cards.link*`, `services` and `salon_card_sends.link_at`, `called_at` stay for it, and are dropped in the release after
(what an older server wrote into them meanwhile goes then).
`POLICY_ADS_VERSION` in Railway does nothing any more: take it out.

**V294** (reports on cards): nullable columns and one with a constant default on `salon_card_sends` and `salon_ad_seen` (no rewrite),
one update of the rows with a report, a column with a constant default on `salon_cards`, indexes on the few hidden cards and the few reports. An older server ignores them.

**V293** (ads): two new, empty tables, a wider check on `salon_cards` and a column with a constant default. Rolled back to a server from
before V290, everything here is ignored, but an account deleted meanwhile leaves its rows. Right after going forward again:
`DELETE FROM salon_ad_seen d USING users u WHERE u.id = d.user_id AND u.deleted_at IS NOT NULL;` and the same for `salon_ad_hides`,
and for `salon_card_sends` (V290). **Never let a server that knows V291 but not V293 meet an ad:** it can't read the kind
`NEW_PEOPLE`, and answers 500 for that salon's cards and our team's list. So V290 to V294 go live, and are rolled back, together.

**V292** (hidden cards): a nullable column and one trigger made anew on `salon_cards`. A server from before V290 shows no cards, so none that is
hidden; one that knows V291 but not V292 would show it again.

**V291** (own pictures and words): three new, empty tables, columns with a constant default on `salon_cards` (empty until this
release) and `files` (no rewrite), an index on `files` of rows there are none of yet, two triggers on `salon_cards`. Rolled
back, an older server ignores them: a card waiting for its check stays unseen, since it is never the current one, and a locked
picture's row can't be deleted by it either; but it would give its owner a link by the file's id. Never use V289: Flyway refuses
a number below the newest one applied.

**V290** (salon cards): the new, empty `salon_cards` and `salon_card_sends`; their keys take a short lock on `shops` and `users`.
Rolled back, an older server ignores both tables: messages go without cards, and an
account it deletes keeps its rows for at most 90 days (`DELETE FROM salon_card_sends d USING users u WHERE u.id = d.user_id AND
u.deleted_at IS NOT NULL` right after going forward again).

**Rolling back below V288:** an older server has no job for the public photo store, so photos of a salon suspended or closed
meanwhile stay open at their links. Take the custom domain off the public bucket first; put it back once a newer server runs.
**A new public bucket** (`PUBLIC_PHOTOS_BUCKET` changed): `UPDATE public_photos SET put_at = NULL;` and `INSERT INTO
public_photo_checks (shop_id, due_at) SELECT id, now() FROM shops WHERE type = 'SALON' AND status = 'APPROVED' ON CONFLICT DO
NOTHING;` then empty the old bucket by hand. **V288 itself** holds writes to `shops` from its first statement (a second with
20,000 shops), and a request that read `shops` before may be cancelled as a deadlock: run it in a quiet hour.

**V288** (salon web page): the new `public_photos` and `public_photo_checks` (filled with the live salons, one row each),
`shops.link_code`, and triggers on `shop_photos` and `shops`. The new column writes `shops` once anew, each row with its own
code, under its lock: 20,000 rows took under half a second (measured on a laptop-sized Postgres); with far more shops than
that, deploy it at night. An older server during the deploy, or after a rollback, needs nothing: the triggers and the
column's default work for it too, and what it changes is copied or deleted once a new server runs.

**V287** (rounds of offer messages): a nullable column and a wider check on the new `salon_offer_messages`; and the offers sent
in the 8 days before are written into `salon_message_turns`, so they count for "one a week".

**V286** (registration): the new, empty `salon_registrations`; its keys take a short lock on `shops` and `users`.

**V283** (offer messages): the new, empty `salon_offer_messages` and `salon_message_turns`. An older server during the deploy
still sends an offer's message at once and takes nobody's turn: right after the deploy, V287's `INSERT INTO
salon_message_turns` can be run once more (it is safe to repeat).

**Rolling V283–V287 back, and forward again** (the tables stay; an older server ignores them):
- **Offers held for 9:00 are not sent** while the older server runs, though their owners were told "tomorrow at 9". After
  going forward again they go in the next allowed hour, if the offer still runs. Who was told:
  `SELECT offer_id, shop_id, due_at FROM salon_offer_messages WHERE due_at IS NOT NULL;`
- **What an older server doesn't delete:** it closes a salon, hands one over or deletes an account without touching the new
  tables. A left-over registration is never shown (only the present owner's answer is read), but it holds a number, and
  the lists hold a person. So right after going forward, in this order, once:

```sql
DELETE FROM salon_registrations r WHERE NOT EXISTS (SELECT 1 FROM shop_members m
    WHERE m.shop_id = r.shop_id AND m.user_id = r.answered_by AND m.role = 'OWNER');
DELETE FROM salon_saves s USING users u WHERE u.id = s.user_id AND u.deleted_at IS NOT NULL;
DELETE FROM salon_message_turns t USING users u WHERE u.id = t.user_id AND u.deleted_at IS NOT NULL;
```

  A salon closed meanwhile then has no copy of its registration in the locked copy (there it was never known).
- Then V287's `INSERT INTO salon_message_turns` once more: the older server's offers took nobody's turn.

**V284** (stop one salon's messages): two columns with constant defaults and a check on the small `salon_offer_mutes`; no
row is rewritten. An older server during the deploy (or after a rollback) reads every row as "no offers", so a stop
still holds for offers there, but not for reminders and wishes; and its "offer messages on" deletes the row, the stop
with it.

**V285** (saved salons): the new, empty `salon_saves`; its keys take a short lock on `users` and `shops`.

**V282** (the lowest price before an offer): adds the empty `salon_offer_prices` (its keys to `salon_services` and
`salon_offers` last, checked at once on an empty table), `salon_offers.prices_fixed_at` (nullable, no default: no rewrite)
and a partial index on the small `salon_offers`. No row is changed: `OfferPricesJob` fills the running and coming offers
after the start. A rolling deploy and a rollback are fine: an old copy ignores the table (it prices offers by percentage,
as before), and an offer it publishes is fixed by the job.

**V37–V39** (salon offers): V37 adds the empty `salon_offers`, `salon_offer_services` and `salon_offer_mutes` (their
keys to shops, users and services added NOT VALID at the end, as in V34), the setup_version triggers on
`salon_offers`, `salon_customer_prefs.salon_offers` (a constant default: no rewrite), and `appointment_services.offer_id`
and `list_price_paise` (nullable, with a check and a key NOT VALID), the keys before the two busy tables so nothing
waits on them while their locks are held; V38 builds `ix_appointment_services_offer` and
`ix_appointments_completed_customers` CONCURRENTLY (see above if it fails); V39 validates V37's checks and keys. **Deploying V37–V39:** a rolling deploy is
fine. While an old copy serves next to a new one, bookings made through it are at the normal price even inside an
offer, its moves keep the booked price, and its `PUT /me/salon-preferences` still needs `comeBackReminders`.

**Deploying V34–V36: one copy at a time is not enough, run a single instance for the switch-over.** While an old copy
and a new one run side by side: an old copy completes bookings without follow-up rows (those visits get no rating
request or reminder; they can still be rated from the booking's page), accepts barber hours outside the salon's
hours, and writes `shops_aud` rows without the document columns (the field team's "what changed" may then show a
document change that didn't happen, history only), and closes days with blocks only and no `salon_closed_days` row
(the day then isn't listed or shown to customers, though nobody can book it; it can still be opened again by its id). An old partner app can't submit a salon (it has no screens for
services and hours).

**V40** (customers' saved places) only creates the empty `customer_places` table with its two indexes and a key to
`users` (a short lock on `users`, nothing to check). A rolling deploy is fine. It comes after V37–V39 (salon offers):
merge and deploy that first.

**V33** (earlier-slot alerts, 10-minute late allowance) adds the empty `earlier_slot_alerts` table with its two
indexes (built in the migration: the table is new and empty) and no foreign key (appointments are never deleted, and
one would lock `appointments`). It also rewrites the "Held until" time of every reminder still waiting (in the text
and the SMS variables) to start + 10 minutes, in one statement. Only the time changes; for a 12:45 start the new time
is one character longer ("12:55 PM" for "1:00 PM"), so a text already at the column's 500 characters is cut back to
500 ending in "…", as every cut message is. **Deploy it when no booking starts within the next 75 minutes** (late at
night): a reminder already sent (60 minutes before) said "Held until" start + 15, and the customer would be marked a
no-show at + 10; and during the rolling deploy an old copy still writes 15-minute reminders for bookings made through
it. A booking moved through an old copy keeps its alert's old start (it is skipped until the customer switches the
alert on again, which puts it right).

**Deploying this version.** Run the migrations with **one copy** first (scale Railway to 1 replica for the deploy, then
back up): V24 builds indexes CONCURRENTLY and can take minutes on a big `appointments`. A second copy starting meanwhile
waits for Flyway's lock (`spring.flyway.lock-retry-count=900`: up to 15 minutes) instead of crash-looping. V25 only adds
three empty tables. V21 takes the strongest lock on the busiest table first, while holding nothing else, and the
commit-time triggers on the busiest tables last, so its locks are held for milliseconds.
**Don't close a shop until every copy runs this version:** an older copy can't read status `CLOSED` (its `ShopStatus`
doesn't know it) and would answer 500 for that shop's pages; and only new copies run `SalonClosingJob` and
`SalonMessagePurgeJob` (queued rows simply wait for them).

**During a rolling deploy** (old copies still serving next to new ones): a customer renaming themselves through an old
copy moves their salons' counters but doesn't write their appointment rows again, so a day board polling with `since`
shows the old name until its next whole-day answer (a setup change, a cursor older than an hour, midnight). Acceptable
for those minutes; once every copy runs this version, renames reach the deltas.

**V103–V105 (privacy, DPDP).** V103 adds three new empty tables (`policy_consents`, `retained_personal_data`,
`security_events`), two nullable columns on `leads` and one on `shops` (no rewrite; their checks are on new or empty
columns, `shops`' added `NOT VALID`), and widens `lead_events`' field check (a small table): short locks. V104 builds two
partial indexes concurrently (V24's rules). V105 validates the `shops` check (no row is retired yet). **Before merging,
set `PRIVACY_VAULT_KEY` on Railway** if `APP_PRODUCTION=true` there, or the new version won't start. During a rolling
deploy an old copy closing a shop doesn't retire it; `ClosedShopRetirementJob` does within 10 minutes.

**V124 (release note, Siddharth's F5).** V124 gives every walk-in yes from before V123 its words (`UPDATE
walk_in_contacts SET wa_words = 'V1' WHERE whatsapp_ok AND wa_words IS NULL`) in one statement: row locks only, and at
today's volume (thousands of rows) it takes well under a second, so it is accepted as it is. **If production has more
than 1 million such "yes" rows when it is deployed** (`SELECT count(*) FROM walk_in_contacts WHERE whatsapp_ok AND
wa_words IS NULL`), don't deploy it as one statement: replace it before merging with a batched backfill (a job, or
repeated `UPDATE ... WHERE ctid = ANY (ARRAY(SELECT ctid ... LIMIT 10000))` slices), so no long transaction holds those
rows against the counter.

**admin_events' allowed list (release note, Sneha's R2: decided, no migration).** The re-check asked for one more
migration setting the whole list again, in case a database had run an older V160 that dropped V154's M13 events. None
did: production is at V121, and the performance test branch got V122–V152 only, so every database that runs V160 runs
the merged one, which keeps them. Nothing to do; if a database is ever found with V160 applied from before
`49818b2`, set the list again there (V160's list) before going on.

**V220 (Pooja's G3)** builds the partial index `ix_appointments_walk_in_named` (walk-ins whose name is still kept,
by start) CONCURRENTLY (V24's rules). The first retention round after the deploy clears the names of all walk-ins
without a number older than 12 months, in batches of 1,000.

**V184 and V38 (note for Siddharth).** V184's `ix_appointments_customer_done` (shop, customer, start; completed visits
with a customer) can also serve what V38's `ix_appointments_completed_customers` (shop, customer; completed online
bookings) was built for: the offer messages' recipients. Both are kept for now (each write of a completed booking
updates both); whether to drop V38's in a later migration, after checking `SalonOfferStore.RECIPIENTS`' plan on
production data, is Siddharth's call.

**V170 (re-check round, Siddharth's F1)** adds the new, empty `job_marks` table (one row per job: how far it has got).
`WalkInRetentionJob`'s 12-month delete keeps its mark there (`walk-in-keep`), so each hour it reads only the walk-in rows
that crossed 12 months since its last finished round (from 4 days before that line: the unfinished-walk-in purge's
3-day look-back and a day); the first round after the deploy
reads every old row once, as every round did before. Quick; nothing existing is locked.
