# Backend on `main` — scenario list (salon and shared)

What a person (or a job) can run into, with what the API answers and which test proves it. The kirana rounds keep their
own lists (`scenarios-kirana*.md`); this one holds what `main` adds since salons and kirana are on one branch.
Verdicts: **OK-tested**, **OK-untested**, **GAP**, **N/A-v1**, **INCONVENIENCE** (works, but annoying; with the fix).
Tests: `KSO` = `KiranaSwitchOffIntegrationTest`, `KSF` = `KiranaSwitchFilterTest`, `CDT` = `ConfigurationDefaultsTest`.

## 1. Kirana switched off (`KIRANA_ENABLED` unset or `false`, the default until kirana launches)

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 1.1 | The server starts without `KIRANA_ENABLED` | Kirana is off (`app.kirana.enabled=false`) | — | CDT kiranaIsSwitchedOffUnlessKiranaEnabledIsSet | OK-tested |
| 1.2 | Any call under `/api/v1/kirana/**`, `/api/v1/admin/kirana/**`, `/api/v1/payments/razorpayx/**`, signed out | 404 `KIRANA_OFF` with `message` and `details` (not 401: the filter runs before the token is read) | Kirana screens aren't on `main`'s apps | KSO everyKiranaPathAnswers404KiranaOffSignedInOrNotAdminOrNot | OK-tested |
| 1.3 | The same, signed in as a customer, a field agent (admin), a salon owner, or with a broken token | 404 `KIRANA_OFF`, the same body for everyone (says nothing more about the path) | — | same | OK-tested |
| 1.4 | A path under them that doesn't exist (`/kirana/no-such-page`) or the bare `/kirana` | 404 `KIRANA_OFF` | — | same; KSF theKiranaPrefixesAndEverythingUnderThemMatch, offAKiranaPathAnswers404KiranaOffAndGoesNoFurther | OK-tested |
| 1.5 | The path written another way (`%6Birana`, `//kirana/`, `;x`, `/./`, `/x/../kirana`, upper case) | Read as the controllers would: still 404 `KIRANA_OFF` | — | KSF pathsWrittenDifferentlyAreReadAsTheControllersWouldReadThem, theContextPathIsLeftOut | OK-tested |
| 1.6 | A near name (`/api/v1/kiranaX`) or any salon / shared path | Goes on as always (401 `NOT_SIGNED_IN` signed out, its own 404 signed in) | — | KSF onlyWholeSegmentsMatch, salonAndSharedPathsDontMatch, offAnyOtherPathGoesOnAsBefore; KSO everyKiranaPath… | OK-tested |
| 1.7 | A browser calls a kirana path from the app's site | The CORS headers are on the 404 (the filter sits after CORS), so the app can read `KIRANA_OFF` | — | (filter order in SecurityConfig) | OK-untested |
| 1.8 | `POST /shops` with `type: KIRANA`, or with no `type` (which means a kirana) | 400 `KIRANA_OFF`; no shop or membership written | Salon apps send `SALON` | KSO noShopRegistersAsAKiranaOrChangesToOneButASalonDoes | OK-tested |
| 1.9 | `POST /shops` with `type: SALON` | 201, a salon DRAFT as always | Unchanged | same | OK-tested |
| 1.10 | A salon draft `PUT /shops/me/type` to `KIRANA` | 400 `KIRANA_OFF`; it stays a salon. To `SALON` (the same): 200, nothing changes | — | same | OK-tested |
| 1.11 | A kirana row made before the switch went off submits for its visit | 409 `KIRANA_OFF`; it stays DRAFT, no field-team work | — | KSO aKiranaMadeBeforeTheSwitchWentOffIsntSubmittedForItsVisit | OK-tested |
| 1.12 | `POST /files` with purpose `BILL` or `PRODUCT_PHOTO` (a kirana's bills and packs) | 400 `KIRANA_OFF`; nothing stored | — | KSO aKiranasBillAndPackPhotosArentUploaded | OK-tested |
| 1.13 | A customer looks for kiranas, a kirana's products, items nearby | Empty lists (the paths are 404 in front anyway) | — | KSO razorpayEventsArentAKiranasAndTheCustomerListIsEmpty | OK-tested |
| 1.14 | The kirana jobs fire (`ReadJob`, `FssaiCheckJob`, `Gs1Job`, `OrderJobs` timeouts, expiry, refunds, payouts) | Nothing: no `kirana-*` lease taken, no call to the AI, GS1 DataKart, Razorpay or RazorpayX | — | KSO theKiranaJobsDoNothingAndCallNothingOutside | OK-tested |
| 1.15 | A Razorpay `payment.*` / `refund.*` event arrives | Never a kirana's (the kirana handler passes); the subscriptions' webhook goes on as before | — | KSO razorpayEventsArentAKiranas… | OK-tested |
| 1.16 | A kirana's licence waits for its check; a salon's is due later | Only the salon's is taken; the kirana's stays `PENDING` with no try counted (read once kirana is on) | — | KSO aKiranasLicenceIsntReadOrRemindedAboutButASalonsIs | OK-tested |
| 1.17 | A kirana's and a salon's licence near their last day | Only the salon is reminded; with the switch on, both (as before) | — | same | OK-tested |
| 1.18 | A kirana's owner hands the shop over while off | No kirana UPI ID or FSSAI cleared (`KiranaShopChanges` does nothing) | — | (switch check in `memberRemoved`) | OK-untested |
| 1.19 | A salon is found, set up and booked, the owner sees the day board | Exactly as before | Unchanged | KSO aSalonIsFoundAndBookedAsAlways; every Salon*IntegrationTest (run with kirana on) | OK-tested |
| 1.20 | The admin website opens shop lists and pages | As before; existing kirana rows, if any, still show | Unchanged | (no switch check on admin shop pages) | OK-untested |
| 1.21 | Kirana switched on (`KIRANA_ENABLED=true`, Railway redeploys) | Every kirana path, job and call as in the kirana sections of the README | Kirana apps | KSF onEveryPathGoesOnAsBefore; all kirana tests run with it on (`TestContainers.register`) | OK-tested |
| 1.22 | Switched off again after kirana was live | Its shops' data stays; paths 404, jobs idle; orders in flight wait (no timeouts or refunds run) until it is on again | — | — | INCONVENIENCE (only switch it off before launch; after launch, drain orders first) |

## 2. Messages in the reader's language and the field team's fixed reasons (V83–V84)

Tests: `LIT` = `LanguagesIntegrationTest`, `NTT` = `NoticeTextsTest`, `RLT` = `ReadersLanguageTest`, `RTT` = `ReviewTextsTest`, `TET` = `TicketEmailsTest`, `HIT` = `HelpdeskIntegrationTest`, `SSIT` = `SalonScaleIntegrationTest`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 2.1 | `PATCH /auth/me {"language": "hi"}` | 200 with `language: "hi"`; `GET /auth/me` says `hi` | Partner and customer apps send it once after a choice | LIT aPersonSavesTheirLanguageAndAnythingElseIsRefused | OK-tested |
| 2.2 | Every one of `en`, `hi`, `te`, `mr`, `ta`, `kn` | 200, saved as sent | — | same | OK-tested |
| 2.3 | Anything else (`fr`, `HI`, `hindi`, `""`) | 400 `VALIDATION_FAILED` `details.language`; nothing changes | The apps send only their six codes | same | OK-tested |
| 2.4 | A wrong language sent with a name | 400; the name isn't saved either (all or nothing) | — | same | OK-tested |
| 2.5 | `"language": null` | 200, `language: null`: English again | — | same | OK-tested |
| 2.6 | The name alone (as before) | 200; the language stays | Unchanged | same | OK-tested |
| 2.7 | An empty body (neither field) | 400 `details.name`, as before | — | same | OK-tested |
| 2.8 | A value the database refuses (written around the API) | `ck_users_language` (V83, validated in V84) refuses it | — | same | OK-tested |
| 2.9 | A new account with no email or name sends only its language (right after the first sign-in) | 200 (no `PROFILE_INCOMPLETE`) | Saved at once | LIT aNewAccountWithoutEmailOrNameCanSaveItsLanguage | OK-tested |
| 2.10 | Deleting the account | `language` cleared with the rest of the person's details | — | (`User.anonymise`) | OK-untested |
| 2.11 | A shop sent back; the owner reads Hindi | `SHOP_NOT_APPROVED` title and body in Hindi, the salon's name and the team's words as they are | Inbox and push in Hindi | LIT aShopSentBackIsToldInTheOwnersLanguageAndInEnglishWhenNoneIsChosen | OK-tested |
| 2.12 | The same for an owner who chose no language | The English, word for word as before | As before | same | OK-tested |
| 2.13 | A batch (`queueAll`) to people in Hindi, Telugu and none | Each in theirs; **one** lookup of the readers' languages for the whole batch | — | LIT aBatchIsWrittenInEachReadersLanguageWithOneLookup | OK-tested |
| 2.14 | A batch whose notices carry no text | No lookup at all; as written | — | same | OK-tested |
| 2.15 | A language lacking a message's body (or a piece, or a blank's value) | Title **and** body in English, never one of each | — | RLT aBodyThatCantBeWrittenInTheLanguageKeepsItsTitleInEnglishToo, withEveryValueBothAreInTheLanguage | OK-tested |
| 2.16 | A translation missing a text, or with other blanks than English | The build's tests fail | — | NTT everyLanguageHasEveryTextWithTheSameBlanks | OK-tested |
| 2.17 | The code's English drifts from `en.properties` | Tests (strict) fail; production sends the code's English unchecked | — | RLT theEnglishIsCheckedAgainstTheTextsOnlyWhenStrict; NTT englishSaysWhatTheCodeAlwaysSaid | OK-tested |
| 2.18 | Dates and times inside a message for a Telugu reader | Day and month names in Telugu, digits 0-9, the time "4:30 PM" as in English; names, codes, amounts as data | — | NTT otherLanguagesGetTheirDayNamesTheSameTimeAndTheirWordsForPieces | OK-tested |
| 2.19 | Many messages with dates at once | One day formatter per pattern and language, made once | — | NTT aDayPatternIsMadeOnceForEachLanguage | OK-tested |
| 2.20 | The SMS of a message to a Hindi reader | Unchanged (the DLT template) | — | SSIT aCustomerWhoChooses… (SMS variables unchanged) | OK-tested |
| 2.21 | A customer changes language with a booking reminder waiting | His waiting reminders rewritten in the new language, in the change's transaction; someone else's untouched; back to none: English again | Push and inbox in the new language | SSIT aCustomerWhoChoosesAnotherLanguageGetsHisWaitingRemindersInItAndOnlyHis | OK-tested |
| 2.22 | A reminder already sent when he changes language | Stays as it went out | — | same | OK-tested |
| 2.23 | A salon renames itself with reminders waiting for readers of several languages | One statement; each reminder in its reader's language | — | (`rewriteReminders` joins `users.language`) | OK-untested (several languages at once) |
| 2.24 | His other booking messages queued just before a change | Go out at once in the language of the moment they were queued | — | — | OK-untested (by design: none waits) |
| 2.25 | Kirana-only messages, and a kirana's reinstatement while it adds products | English | — | — | N/A-v1 (kirana texts later) |
| 2.26 | Send back with `reasonCodes` and words | 200; codes stored in order, words as the note; the owner's message lists the reasons in his language, then the words | Partner: "What to fix:" list with Fix links, "Note from the team" | LIT reasonCodesAreSavedAndShownToTheOwnerAndTheTeam | OK-tested |
| 2.27 | Codes only, no words | 200; `statusReason` null in every answer (stored `''`: still "sent back" for the lists) | Only the list | same | OK-tested |
| 2.28 | The same code twice | Kept once, the order of first appearance | — | same | OK-tested |
| 2.29 | An unknown code, or more than 14 | 400 `details.reasonCodes` | Admin: under the list | same | OK-tested |
| 2.30 | `OTHER` without words | 400 naming the words' field | Admin: "Write what is wrong" | same; RTT aProblemWithTheWordsNamesTheFieldTheyCameIn | OK-tested |
| 2.31 | `OTHER` with words | 200; the words are all the owner is told (`OTHER` never listed) | The note | same | OK-tested |
| 2.32 | `reasonCodes: []` and no words | 400 `details.reason` (the old rule) | — | same | OK-tested |
| 2.33 | An older admin app (`reason` only) | 200; the owner's message exactly what it said before | — | LIT theOldFreeReasonIsStillAcceptedAndSaysExactlyWhatItSaidBefore | OK-tested |
| 2.34 | A row from before V84 | `statusReasonCodes: []`, the old words as `statusReason` | The words in the sentence, as before | same | OK-tested |
| 2.35 | Ask to fix on a live re-check with codes; a declined address with codes | Codes on the shop, the request and the timeline; `requesterLanguage` on the admin's address request | Partner: the list on the re-check card and the address page | LIT aLiveShopAskedForAFixAndADeclinedAddressCarryTheirCodes | OK-tested |
| 2.36 | Decline with the old body `{version, reason}` | 200 as before | — | same | OK-tested |
| 2.37 | Decline with every reason and 199 characters of words | 200; the timeline note holds only "Address change declined: " and the words (fits `VARCHAR(500)`); the reasons in `reason_codes` | Admin timeline: pills then the note | LIT aDeclineWithEveryReasonAndLongWordsFitsTheTimelineAndAProblemNamesTheFieldSent | OK-tested |
| 2.38 | Send back with every reason, 200 characters of words and a 500-character internal note | 200; the timeline keeps the words and the note, the reasons beside them | — | LIT aSendBackWithEveryReasonTheLongestWordsAndNoteFitsTheTimeline | OK-tested |
| 2.39 | Bad words on a decline: sent as `note` / as `reason` | 400 naming `note` / `reason`; nothing decided, the request still waits | Admin: under the note | LIT aDeclineWithEveryReason…AProblemNamesTheFieldSent | OK-tested |
| 2.40 | A reason whose English text is missing (a gap) | The decision still goes; the code's name in the message, a WARN logged | — | RTT reasonsInEnglishAndAReasonWithoutWordsFallsBackToItsName | OK-tested |
| 2.41 | Every reason, licence answer and document type in every language | Each has its text | — | RTT everyReasonLicenceAnswerAndDocumentHasItsTextInEveryLanguage | OK-tested |
| 2.42 | The team sees which language the person reads | `ownerLanguage` on the shop (lists and page), `requesterLanguage` on the address request and the help ticket; null for none | Admin: "Reads: Tamil" | LIT adminPagesShowWhichLanguageThePersonReads | OK-tested |
| 2.43 | A partner app from before 0.29.0 gets a send back with codes only | `statusReason` null | The old app shows no words: release the partner app before the admin app 0.19.0 | — | OK-untested (a release step) |
| 2.44 | A help ticket from someone who reads Hindi | The acknowledgement and the reply's wrapper in Hindi; `[CLZ-1001]` exactly so in the subject (a reply finds the ticket); the support person's reply and the quotes as written | — | HIT ourEmailsAreInTheLanguageOfTheirAccountWithTheTicketNumberAndTheReplyAsTyped; TET everyOtherLanguageKeepsTheNumberTheReplyAndTheQuotesAndHasNoEnglishWords | OK-tested |
| 2.45 | Someone with no account (only emailed), or no language | English, as before | — | HIT same; TET englishIsWhatItAlwaysWas, noLanguageIsEnglish | OK-tested |
| 2.46 | A language missing one of the email's texts | The whole email in English, never half | — | TET noLanguageIsEnglish (every language has every text) | OK-tested |
| 2.47 | Many at once: a message to lakhs of people | One `SELECT … WHERE id = ANY (?)` for the batch's languages; each reminder rewrite one statement per salon; the admin lists read owners' languages in the same query as their phones | — | LIT aBatchIsWritten…WithOneLookup; MessagesAtScaleIntegrationTest (runs through the languages lookup) | OK-tested |
| 2.48 | Two phones change the same person's language at the same moment | The person's row is locked; the last one wins, and his waiting reminders follow it | — | — | OK-untested |

## 3. Salon search (`GET /salons?q=`, V85; customer app 0.27.0)

Tests: `SSI` = `SalonSearchIntegrationTest` (real Postgres), `SST` = `SalonSearchTest`, `SDN` = `ShopDirectoryNearbyTest`. The customer app's rows are in its own `docs/scenarios.md`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 3.1 | No q / q blank or only spaces | Exactly today's list (no extra SQL) | All salons near | SSI `qIsTwoToSixty…` (page("") equals page(null)), SDN `withoutASearch…` | OK-tested |
| 3.2 | Salon name in part, any case ("RAJU", "aju h") | That salon only | Its card | SSI `aSalonIsFoundByItsNameInPartAndInAnyCase` | OK-tested |
| 3.3 | Service name ("facial" → "Gold Facial") | Salons whose active service a working barber does matches | Matching cards, nearest first | SSI `aSalonIsFoundByAServiceItsBarbersDo…` | OK-tested |
| 3.4 | Service picture ("facial" → "Face clean-up" with FACIAL icon; "color" → HAIR_COLOUR; "mehndi" → MEHENDI) | Matched by the icon's name or an alias word (word start only) | Card | SSI same test, SST `aPictureIsNamed…` | OK-tested |
| 3.5 | Small spelling slip from 4 letters ("facal", "mehndi", "threding", "rajoo") | Word by word: each word of 4+ letters is in the name or near one of its words (pg_trgm `similarity` ≥ 0.35 of the two words, and 1 letter more or fewer, 2 from 7 letters); each shorter word must be in the name | Card | SSI `smallSpellingSlipsAreForgiven…` ("mehndi", "threding", "rajoo"), SSI `everyWordMustMatch…` ("facal", "rajoo saloon"); SST `theNameIsMatchedWordByWord…` | OK-tested |
| 3.5a | One common word shared is not a match: "haircut" vs "Raju Hair Salon" / "Hair Spa", "lakme salon" vs "Style Salon", "raju hair salon" vs "Ravi Hair Salon", "head massage" vs "Body Massage", "shave" vs "Shampoo", "face" vs "Gold Facial" | Not found (each word must match on its own) | Not shown | SSI `everyWordMustMatchOnItsOwn…`, SSI `aSalonIsFoundByAService…` ("HAIRCUT", "face") | OK-tested |
| 3.5b | Words in another order ("salon raju") | Found (every word matches) | Card | SSI `everyWordMustMatchOnItsOwn…` | OK-tested |
| 3.5f | A name with a word joined to punctuation ("Raju's Salon", "Eyebrow Threading/Shaping", "Facial/Cleanup") | The name is split at spaces and punctuation, so "rajoo", "threding", "facal" still find them; Indian vowel signs stay in their word | Card | SSI `aNameIsSplitIntoWordsAtPunctuation…` | OK-tested |
| 3.5c | q typed as full-width letters ("Ｒａｊｕ"), the one-character "फ़" (U+095E), a no-break space between words | Tidied as saved names are (`TextCleaner.tidy`: NFKC, any space → one space) before the length check and lower case: matches | Card | SST `theTextIsTidied…`, SSI `whatWasTypedIsTidied…` | OK-tested |
| 3.5d | Hindi: name in part ("राजू", "हेयर सैलून"), a vowel-sign slip ("राजु"), a service typed with "फ़" | Found; the slip needs a UTF-8 character type in the database (pg_trgm sees no Hindi words under `C`) | Card | SSI `whatWasTypedIsTidied…` (postgis image: en_US.utf8); checked on local PG 16 under `C.utf8` (found) and `C` (slip not found) | OK-tested |
| 3.5e | The card of a salon found by a service: which services it names | The matched services first in `topServices` (same field), then the others in the salon's order; found by its name: the salon's order | The card says why it was found | SSI `theServicesASearchMatchedComeFirst…` | OK-tested |
| 3.6 | Same cards as without search | Identical SalonSummary per salon | Same card | SSI compares card maps | OK-tested |
| 3.7 | Switched-off service, service no working barber does, barber switched off, paused salon, salon > 2 km, a kirana | Never matched | — | SSI `aSwitchedOffService…NeverFound` | OK-tested |
| 3.7a | The only barber who does the service has no weekly hours | Not found by that service (nobody can be booked); still found by its name | — | SSI `aServiceOnlyABarberWithoutWeeklyHours…`, SDN (staff_hours in the statement) | OK-tested |
| 3.7b | Subscription lapsed (no switch; hidden while payments are set up, `PaymentsReady`) | With Razorpay's keys and a plan id set: not found by name or service, no new bookings; without them (a server that couldn't take payment): still found and booked | — | SIT `aLapsedSalonIsHidden…`; SSI `whilePaymentsArentSetUpASalonWhoseSubscriptionLapsedIsStillFound`, SBI `whilePaymentsArentSetUpALapsedSalonIsStillFoundAndBooked`, `ShopDirectoryNearbyTest` (both) | OK-tested |
| 3.8 | Nothing matches | 200 `[]` | Empty state (see app) | IT, app e2e | OK-tested |
| 3.9 | Paging with q (35 matches + 5 nearer non-matches, two of them at the same distance across the page break) | 30 then 5, same `afterDistance/afterId`, sorted, none lost or twice (the id breaks the tie); non-matches never cut a page short | "Show more salons" | SSI `searchResultsCome30APage…` | OK-tested |
| 3.10 | q of 1 char, "  f  ", "\", 61 chars | 400 `VALIDATION_FAILED` `details: {q: …}` | App never sends these | IT, SST `oneCharacterOrMoreThanSixty…` | OK-tested |
| 3.11 | 60 chars, or 60 Hindi letters (code points, not bytes) | 200 | — | IT, unit | OK-tested |
| 3.12 | `%`, `_`, `\` in q ("0%", "a_b", "a\b", "%%", "__") | Taken literally (LIKE escaped, no typo matching for non-letters) | — | SSI `percentUnderscoreAndBackslash…`, unit; verified on local PG 16 | OK-tested |
| 3.13 | Many customers searching at once (thousands of salons) | One statement per page: PostGIS radius index first (≤ a few hundred salons within 2 km), each checked via index-only scan on V85 `ix_salon_services_search`; no per-salon reads from Java; cards still 1 query/page | — | A manual EXPLAIN on 20k salons × 15 services locally (~10–25 ms cold, services read index-only), not a test that runs; SDN checks it stays one statement | OK-untested |
| 3.14 | One person searching very often (a stuck key, a script) | With q: 30 searches a minute per person (`app.salon.searches-per-minute`), then 429 `TOO_MANY_REQUESTS` with `Retry-After` (seconds), counted apart from the salon pages' 60; without q never counted; Redis down: let through. No server cache; the app caches per (lat, lng, q) | The app's "wait a few seconds" (see app) | SSI `thirtySearchesAMinuteThenA429…` | OK-tested |

## 4. Support's reply in the apps' "My requests" (`lastReplyAt`)

Tests: `HIT` = `HelpdeskIntegrationTest`. The apps' rows (the "answered" dot) are in their own `docs/scenarios.md`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 4.1 | Support replies and resolves in one step (`POST /admin/tickets/{id}/reply`, `resolve: true`) | The ticket is RESOLVED (never WAITING); `GET /helpdesk/tickets` items and `GET /helpdesk/tickets/{id}`'s `ticket` carry `lastReplyAt` = the time of support's newest message | The apps light "answered" from `lastReplyAt` newer than what was read | HIT `aReplyThatAlsoResolvesSetsLastReplyAt…` | OK-tested |
| 4.2 | No reply yet / the person writes again | `lastReplyAt` null until support writes; the person's own message moves `lastMessageAt`, never `lastReplyAt`; each ticket its own | No false dot | HIT same test | OK-tested |
| 4.3 | Many tickets, many people | One statement for the list (each ticket's newest reply read backwards through `ix_ticket_messages_ticket (ticket_id, seq)`, at most 30 tickets); the single read takes it from the messages it already reads; no new index or migration | — | HIT; plan reasoning | OK-untested (load) |

## 5. The admin website's email step (V86)

Tests: `ACI` = `AdminCodeIntegrationTest`, `RGS` = `RefreshGraceSettingTest`. The website's rows are in the admin
app's `docs/scenarios.md`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 5.1 | An admin signs in with the phone code | Tokens as usual; `user.adminCodeNeeded: true`; the token has no admin access: `/api/v1/admin/**` 403 `FORBIDDEN`; their own account (`/auth/me`) works | Admin website: "Check your email" step | ACI `aPhoneCodeAloneGivesAnAdminNoAdminPages…` | OK-tested |
| 5.2 | They ask for the code, type a wrong one, then the right one | 202; 400 `WRONG_CODE` (nothing recorded); 200 with a new access token that has admin access, `adminCodeNeeded: false` | Into the website | ACI same test | OK-tested |
| 5.3 | The same code again | 400 `CODE_EXPIRED` (works once) | — | ACI same test | OK-tested |
| 5.4 | Refreshes on that device | Each new token keeps admin access, `adminCodeNeeded: false` | No step again | ACI same test | OK-tested |
| 5.5 | A SIM thief signs in on their own phone and tries the code the owner's laptop asked for | 400 `CODE_EXPIRED` (the code is for the laptop's sign-in only); the thief's refreshes stay without admin access | — | ACI `theCodeIsForTheDeviceThatAsked…` | OK-tested |
| 5.6 | 12 hours after the step | The next refresh: no admin access, `adminCodeNeeded: true` | The website asks for a new code | ACI `after12HoursTheStepIsAskedAgain…` | OK-tested |
| 5.7 | Removed from the team after passing the step | Next refresh: `admin: false`, no admin access; `/admin-code/send` 403 `NOT_AN_ADMIN` | "This is for the Clozest team" | ACI same test | OK-tested |
| 5.8 | A customer, salon owner or barber | `adminCodeNeeded: false` always; `/admin-code/*` 403 `NOT_AN_ADMIN` | Apps unchanged | ACI `customersNeverSeeTheStep…` | OK-tested |
| 5.9 | An admin with no verified email | `/admin-code/send` 409 `EMAIL_REQUIRED`, no email sent | The email step first | ACI same test | OK-tested |
| 5.10 | Not signed in / empty code | 401 / 400 `VALIDATION_FAILED` | — | ACI same test | OK-tested |
| 5.11 | `ADMIN_CODE_HOURS` set outside 1 to 24 | The server refuses to start | — | RGS `theAdminEmailStepLasts1To24Hours` | OK-tested |
| 5.12 | Many admins and devices | One row per device sign-in that passed the step; an admin's old rows deleted when they pass it again; one primary-key read per admin sign-in or refresh, none for anyone else | — | plan reasoning | OK-untested (load) |
| 5.14 | A SIM thief changes the admin's email to their own inbox with a phone code, then asks for the admin code | `/auth/email/send-code` and `/verify` 403 `ADMIN_EMAIL` (an admin's email is set on the Team page); the code only ever goes to the team's address | — | ACI `aSimThiefCantMoveTheEmail…` | OK-tested |
| 5.15 | Taken off the team and added back within 12 hours | The old pass doesn't count (`verified_at` before `admin_since`): the step again | The website asks for a code | ACI same test | OK-tested |
| 5.16 | A device signed out, its access token still valid for minutes | `/admin-code/verify` 401 `SIGN_IN_AGAIN` | — | ACI same test | OK-tested |
| 5.13 | Email down | `/admin-code/send` 503 `EMAIL_FAILED` (as every email code) | "Try again" | existing email tests | OK-untested |

## 6. Database users (V87, `MigrateOnly`, GitHub's Migrate job)

Tests: `ADR` = `AppDatabaseRoleIntegrationTest`, `PSC` = `ProductionSafetyCheckTest`.

| # | Scenario | Answer | Test | Verdict |
| --- | --- | --- | --- | --- |
| 6.1 | GitHub's job migrates a database as the owner | Every migration runs, as the app runs them (mixed, no lock transaction, no statement limit) | ADR `migrateOnlyRanEveryMigration…` | OK-tested |
| 6.2 | The job is given Neon's pooled address | Refused before anything runs | ADR same test | OK-tested |
| 6.3 | The app runs as `clozest_app` with `MIGRATE_ON_START=false` | Starts (Hibernate's table check), sign-in and the account work; 5 s statement limit is the user's default | ADR `theAppStartsAsClozestApp…` | OK-tested |
| 6.4 | Someone with `clozest_app`'s password tries to create, drop, change, empty or re-trigger a table, or edit Flyway's history | `permission denied` / `must be owner` | ADR `clozestAppChangesRowsButNeverTables` | OK-tested |
| 6.5 | A later migration adds a table | `clozest_app` can use it at once (default privileges) | ADR same test | OK-tested |
| 6.6 | The secrets aren't set yet | The job passes with a notice; the server migrates itself as before | workflow | OK-untested |
| 6.7 | Production still migrating itself | Starts, with a WARN pointing to "Database users" | PSC `aServerThatStillMigratesItselfIsNotedNotRefused` | OK-tested |
| 6.8 | Production with `MIGRATE_ON_START=false` and no `DB_URL_DIRECT` | Starts (the direct URL is only for migrations) | PSC `productionMigratesOnlyThroughNeonsDirectUrl` | OK-tested |

## 7. Scale round 1: sign-out check memory, weekly parts (V88), read copy

Tests: `SR` = `SessionRevocationsTest`, `ADR` = `AppDatabaseRoleIntegrationTest`, `MU` =
`MigrationUpgradeIntegrationTest`, `WP` = `WeeklyPartsTest`, `AI` = `AuthIntegrationTest`, `MS` =
`MessagesAtScaleIntegrationTest`, `SB` = `SalonBookingIntegrationTest`, `RC` = `ReadCopyTest`, `RCI` =
`ReadCopyIntegrationTest`, `SDN` = `ShopDirectoryNearbyTest`.

| # | Scenario | Answer | Test | Verdict |
| --- | --- | --- | --- | --- |
| 7.1 | The same person makes many requests within 5 s | Redis is asked once; the number is remembered | SR `theCheckIsRememberedForAFewSecondsAndOnlyEverRaised` | OK-tested |
| 7.2 | They sign out everywhere on copy A; old token used on A | Refused at once (A raised its own memory) | SR `endingAllSessionsHereIsKnownHereAtOnce` | OK-tested |
| 7.3 | Same, old token used on copy B that remembered the old number | Refused within 5 s (B reads Redis again then) | SR `anotherCopyRefusesTheOldTokenOnceItsMemoryRunsOut` | OK-tested |
| 7.4 | A late, lower number from Redis (a race) | Ignored: the memory only rises | SR remembered-test | OK-tested |
| 7.5 | `SIGN_OUT_CHECK_CACHE_SECONDS=0` or above 60 | 0 asks Redis every time; above 60 or below 0 refuses to start | SR `zeroSecondsAsksRedisEveryTime`, `theMemoryMayLastAtMostAMinute` | OK-tested |
| 7.6 | Redis down, memory on | As before: requests pass (tokens last 15 min), nothing remembered meanwhile | SR `withTheMemoryOnRedisDown…` | OK-tested |
| 7.6a | A Redis key that expired (31 days without a change) | No copy still remembers it by then; the test forgets it as a restart does | AI `aSessionNumberThatExpired…` | OK-tested |
| 7.7 | V88 on a database with rows | Today's rows in this week's part, older ones in the default part; every column kept; checks and the user link still enforced; this week + 4 made | MU `signInsAndMessagesMoveIntoWeeklyParts…` | OK-tested |
| 7.8 | Hibernate's table check against a partitioned `refresh_tokens` | Passes (`PARTITIONED TABLE` counted) | every integration test starting | OK-tested |
| 7.9 | Nightly: the coming weeks | Made once; asking again makes none | ADR `clozestAppKeepsTheWeeklyParts…` | OK-tested |
| 7.10 | An old week whose sign-ins all ended over 30 days ago | Dropped, one week per call (its own transaction) | ADR same; WP `makesTheComingWeeks…` (called again after each drop) | OK-tested |
| 7.10a | Months of weeks to drop after a long stop | At most 20 a night | WP `aBacklogGoesAtMost20WeeksANight` | OK-tested |
| 7.10b | The job missed a month: a week's rows already in the default part | That week skipped (WARN), the next weeks made; its rows deleted one by one | ADR same | OK-tested |
| 7.11 | An old week with one sign-in ended 10 days ago | Kept (IN_USE) | ADR same | OK-tested |
| 7.12 | An old week of messages, one still waiting | Kept; dropped once it finished 90+ days ago | ADR same | OK-tested |
| 7.13 | This week or a coming one | Never looked at by the drop | ADR same | OK-tested |
| 7.14 | `clozest_app` drops a part itself, or calls the functions for another table, 0 keep days, 500 weeks | `must be owner` / refused | ADR same | OK-tested |
| 7.15 | The table is busy when dropping or making a week | Waits at most 1 s, left for next night (WARN) | SQL `lock_not_available` handler | OK-untested (lock wait) |
| 7.16 | A function call fails outright | Logged, `maintain` returns; the jobs' row cleanup comes after it in the same method | WP `neitherStepFailingStops…` (the jobs' order: by reading) | OK-tested (WP) |
| 7.17 | Ended sign-ins in the default part (before V88, or a week made late) | Deleted one by one after 30 days, as before | AI `endedSignInsAreDeletedAfter30Days…`, `aCopiedTokenRefreshedAlongAChain…` | OK-tested |
| 7.18 | A copied token chain after the nightly cleanup | Still caught (swapped tokens stay 30 days) | AI chain test | OK-tested |
| 7.19 | Finished messages in the default part | SMS after 7 days, others after 90, waiting ones never | MS `cleanupDeletesInSlices…`, SB `finishedMessagesAreDeletedAfter90Days…` | OK-tested |
| 7.20 | A week stuck in use 60 days after it could have gone | WARN naming the part | WP (June week runs the WARN path; the log line isn't asserted) | OK-tested (path) |
| 7.20a | A booking reminder a month ahead keeps its week | The week stays ~4 months; the lists and the bell still show only 90 days | NotificationStore list reads (`send_at > now − 90 days`) | OK-untested |
| 7.21 | No `READ_DB_URL` | The salon list reads the main database, as before | RC, SDN, SB | OK-tested |
| 7.22 | `READ_DB_URL` set, copy down | Backend starts; the list is read from the main database (WARN once a minute) | RC `aCopyThatIsDown…` | OK-tested |
| 7.22a | The copy cancels a query (conflict with its replay) | Read again on the main database, never a 409 | ReadCopy catch (same path as 7.22) | OK-tested (path) |
| 7.23 | A write through the read copy by mistake | Refused (read-only, also outside a transaction) | RCI | OK-tested |
| 7.24 | The read copy a moment behind | The list may show a just-paused or renamed salon the old way for under a second; bookings read the main database | design | OK-untested |

## 8. The Android apps' notifications (FCM, V89, V91)

Tests: `SB` = `SalonBookingIntegrationTest`, `FS` = `FcmSenderTest`, `MU` = `MigrationUpgradeIntegrationTest`.

| # | Scenario | Answer | Test | Verdict |
| --- | --- | --- | --- | --- |
| 8.1 | The app asks whether notifications can be turned on | `GET /push/public-key` → `appPush: true` (Firebase set up) or `false` | SB `theAndroidAppSavesItsToken…`, `withoutFirebaseOnTheServer…` | OK-tested |
| 8.2 | The app saves its token | 204; one `APP` row; saving again (every sign-in) keeps one row | SB `theAndroidAppSavesItsToken…` | OK-tested |
| 8.3 | Something that isn't a token (short, a browser's https address) | 400 `VALIDATION_FAILED` on `token` | SB same (asserts the code and the field) | OK-tested |
| 8.4 | Firebase not set up on the server | 409 `APP_PUSH_OFF`, nothing saved; the app shows "not available yet" | SB `withoutFirebaseOnTheServer…` | OK-tested |
| 8.5 | Signed out (no token) | 401 | SB `theAppsTokenMovesToWhoever…` | OK-tested |
| 8.6 | Someone else signs in and turns notifications on, on the same phone | The token moves to them; the first person gets nothing on that phone | SB same | OK-tested |
| 8.7 | Sign-out removes the token; removing someone else's token | Own: deleted (204); someone else's: nothing deleted (204) | SB same | OK-tested |
| 8.8 | A person with the website on one phone and the app on another | Each message goes to both: Web Push to the browser, FCM to the app (title, text, type, screen) | SB `theAndroidAppSavesItsToken…` | OK-tested |
| 8.9 | The app was uninstalled: FCM 404 `UNREGISTERED`, 400 `INVALID_ARGUMENT` about the registration token, or 403 `SENDER_ID_MISMATCH` | The app's row deleted; the browser kept | SB same; FS `anUninstalledAppIsGone…` | OK-tested |
| 8.9a | FCM refuses our message itself (400 `INVALID_ARGUMENT` about a field) | Never deletes the device: retried, WARN logged | FS same | OK-tested |
| 8.10 | FCM busy or down (429, 5xx, no answer), the app the person's only device | FAILED: retried after 1, 5, 15 minutes like Web Push | FS same | OK-tested |
| 8.10a | FCM down while the person's browser got the message | Retried for the app only (`sent_devices` keeps the browser): the browser never gets it twice; SENT once the app has it, or after the last try | SB `firebaseDownWhileTheBrowserGotIt…` | OK-tested |
| 8.11 | Many sends at once | One Google sign-in for ~55 minutes shared by all; renewed by one send 5 minutes before expiry; per-host limit `fcm-app` caps sends at once | FS `signsInOnceForManySends…`; the per-host limit as MS's per-host test | OK-tested (sign-in), OK-untested (`fcm-app` limit, same code as browsers') |
| 8.12 | The access token is refused (401) | That send fails (retried); the token is dropped and the next send signs in again | FS `aRefusedAccessTokenIsDropped…` | OK-tested |
| 8.13 | The service-account key is wrong or deleted | Every app send FAILED (retried, then FAILED; SENT where a browser got it), WARN "check FIREBASE_SERVICE_ACCOUNT"; devices kept | FS `aRefusedSignInFails…` | OK-tested |
| 8.14 | `FIREBASE_SERVICE_ACCOUNT` isn't a key file | The server refuses to start (as a wrong VAPID pair) | FS `theKeyFileIsRead…` | OK-tested |
| 8.15 | Firebase removed after apps registered | Their messages FAILED after the retries (SENT where a browser got them); rows kept for when it is set again | `AppPushSender.OFF` (by reading) | OK-untested |
| 8.16 | 10 browsers saved, then the app | Still 10: the oldest browser goes, the app stays | SB `anAppAndBrowsersShareTheTenDevicesLimit` | OK-tested |
| 8.17 | Sign out everywhere, change of phone number, delete the account | Every device goes, apps included (same table). A session that just expires leaves the row: the app drops its token (Firebase) when next opened | existing SB and AI tests of `deleteAll` | OK-tested |
| 8.18 | V89 and V91 on a database with saved browsers | They become `WEB` with their keys; the check is validated (V91, its own transaction); a browser without keys, an app with keys, an unknown kind are refused | MU `savedBrowsersBecomeWebDevices…` | OK-tested |
| 8.19 | The token in the logs | Never: only the device id and FCM's status and code | `FcmSender` (by reading) | OK-tested (review) |

## 9. Paying the subscription in the Play Store app (user choice billing, V90)

Tests: `IA` = `InAppSubscriptionIntegrationTest`, `MU` = `MigrationUpgradeIntegrationTest`, `PS` = `PincodeStatesTest`,
`GP` = `GooglePlayTest` (the API client against a local fake).

The app offers paying only once the salon's free or paid time is over (`inAppPayFrom`, 15 minutes before it): Google
Play has no free trial (a trial at Google would repeat the salon's own, once per Google account), and Razorpay from
the app charges at once too. The website is unchanged: an owner can still set up AutoPay there before the end.

| # | Scenario | Answer | Test | Verdict |
| --- | --- | --- | --- | --- |
| 9.1 | The app asks whether and from when it may take payment | `inAppProductId` (null while Google Play isn't set up), `inAppPayFrom` (null then too), `googlePlay` false | IA `theAppSaysPayingInTheAppIsPossible…`; null: SubscriptionStateTest (no Google Play) | OK-tested |
| 9.1a | The app's checkout during the free (or a paid) time | 409 `PAY_IN_APP_LATER` ("You can pay here from …"); the website's checkout still works | IA `duringTheTrialTheAppCantOpenAPayment…` | OK-tested |
| 9.2 | Razorpay picked once the time is over: checkout with Google's token | 200; the token kept with the subscription offered, under the salon's lock | IA `razorpayFromTheApp…` | OK-tested |
| 9.3 | AutoPay approved, then charged; the charge's webhook sent twice | Approving is no payment (nothing queued); the first charge is the first transaction (₹999 on Grow, with the token), queued once; the salon's state from its PIN code | IA same | OK-tested |
| 9.4 | Reporting | The first with the token, RECURRING; each later charge naming it; amounts in micros, INR | IA same | OK-tested |
| 9.5 | A later charge while the first isn't with Google yet | Waits a minute and asks again (Google needs the first first) | PlayReports (by reading) | OK-untested |
| 9.6 | Google down (5xx, 429, no answer) | Tried again after 1, 2, 4 … minutes (at most an hour apart); not sent before its time | IA `googleNotAnswering…` | OK-tested |
| 9.7 | Google already has it (409) | DONE | IA same | OK-tested |
| 9.8 | Google refuses the first (400) | REFUSED, ERROR logged (report by hand); its later charges REFUSED at once, Google not asked, no retry every minute | IA same | OK-tested |
| 9.9 | A report still waiting after 20 hours | ERROR logged each round | PlayReports (by reading) | OK-untested |
| 9.9a | Two servers send reports at the same moment | Each round claims its rows (next try moved in the same statement): one report sent once | IA `twoServersRunningTheReports…` | OK-tested |
| 9.9b | A round that runs long (Google slow) | Stops after 3 minutes; its claimed rows come back after 10 minutes | PlayReports (by reading) | OK-untested |
| 9.10 | The owner opens the app's checkout, then pays on the website within the hour | The website gets a new subscription of its own, the app's is cancelled: nothing of the website's is reported, and the app never reuses the website's | IA `theWebsiteNeverReusesTheAppsCheckout…` | OK-tested |
| 9.11 | Something that isn't a token (spaces, too short) | 400 `VALIDATION_FAILED` (any printable token of 10 to 1000 characters is taken: Google documents no alphabet) | IA `notGooglesTokenIsRefused` | OK-tested |
| 9.12 | Google Play not set up, app sends a token | 503 `IN_APP_PAYMENTS_OFF` | SubscriptionService (by reading) | OK-untested |
| 9.13 | Google Play picked | Checked, paid until its end, AUTOPAY with `googlePlay`, then acknowledged | IA `aGooglePlayPurchaseIsChecked…` | OK-tested |
| 9.13a | Google doesn't take the acknowledgement now (any failure other than "already acknowledged") | No error to the owner (paid shows); the recheck acknowledges it within minutes (Google refunds after 3 days otherwise) | IA `googleNotTakingTheAcknowledgement…` | OK-tested |
| 9.14 | Then the website's checkout | 409 `ALREADY_SUBSCRIBED` (no double charge) | IA same | OK-tested |
| 9.15 | The same purchase sent again | 200, nothing changes | IA same | OK-tested |
| 9.16 | Another salon's purchase, another product, an unknown token, a licence tester's purchase in production | 400 `PLAY_PURCHASE_INVALID`, nothing saved | IA `aPurchaseForAnotherSalon…` | OK-tested |
| 9.17 | A purchase the salon dropped (replaced, or the salon closed) sent again | 409 `PLAY_PURCHASE_TAKEN` | IA `aSecondPurchaseReplacesTheFirst…` | OK-tested |
| 9.17a | A second purchase (another Google account on another phone) | The newest paid one is the salon's; the older one stops renewing (cancelled at Google, tried until done) and is never attached again | IA same | OK-tested |
| 9.17b | An older purchase, cancelled in the Play Store, found later (sent by another phone's app, or by Google) | Never replaces the salon's renewing one, never acknowledged by us (Google refunds it); 200 with the salon's view | IA `anOldCancelledPurchaseFoundLater…` | OK-tested |
| 9.18 | Google Play bought while a Razorpay subscription is live (approved, being retried, or a checkout that could still be approved) | That Razorpay subscription is cancelled | IA `buyingWithGooglePlayStopsAnyLiveRazorpay…` | OK-tested |
| 9.18a | A Razorpay approval arriving while Google Play renews | That Razorpay subscription is cancelled; no "AutoPay is on" (nor "failed", "stopped") message about it | IA same | OK-tested |
| 9.18b | A cancelled Google Play subscription restored in the Play Store after Razorpay AutoPay was set up | Google Play renews again: Razorpay's subscription is cancelled | PlaySubscriptions.apply (by reading; the same call as 9.18) | OK-untested |
| 9.19 | Google's notification: wrong secret | 403 `BAD_SECRET` | IA `googlesNotifications…` | OK-tested |
| 9.20 | Renewal notification | Paid end moves on | IA same | OK-tested |
| 9.21 | Cancelled in the Play Store | Paid time stays; no longer AutoPay (state PAID, then reminders) | IA same | OK-tested |
| 9.21a | A free trial at Google (should one be set up by mistake) or Google's grace period after a failed renewal | Never counted as paid, no "₹999 received"; in the grace period the page says Google Play couldn't take the payment and links to the Play Store | IA `aFreeTrialOrGooglesGracePeriod…` | OK-tested |
| 9.21b | Refunded or revoked (a voided-purchase notification, or not acknowledged in time) | The paid time Google Play gave goes back (unless something paid for later since) | IA `aRefundTakesBack…` | OK-tested |
| 9.21c | Two answers from Google crossing (a notification and the recheck) | The older answer never overwrites the newer one | IA `anOlderAnswerFromGoogle…` | OK-tested |
| 9.22 | Bought but the app never confirmed (closed at the wrong moment) | Found through the salon id in Google's notification; acknowledged. The app also sends it again when the subscription page opens | IA `aPurchaseTheAppNeverConfirmed…` | OK-tested |
| 9.22a | A new purchase after the old one ended, never confirmed by the app | Taken (the old one isn't renewing), acknowledged, paid | IA `aNewPurchaseAfterTheOldOneEnded…` | OK-tested |
| 9.22b | Google's notification and the app's confirm at the same moment | Both end with the purchase once (the salon's row locked); "₹999 received" once | IA `googlesNoticeAndTheAppsConfirm…` | OK-tested |
| 9.23 | A notification lost | Every 5 minutes, the recheck asks Google about purchases not yet acknowledged (after 5 minutes) and those near or past their end (after 6 hours), least recently asked first; an unknown one is not asked again for 6 hours | IA `googleNotTakingTheAcknowledgement…` (unacknowledged); near the end by reading | OK-tested / OK-untested |
| 9.24 | The salon closes or changes hands | Its Google Play purchase stops renewing (tried again until Google takes it) and Google's later notices never bring it back | IA `closingTheSalonStops…` | OK-tested |
| 9.25 | V90 on a database with rows | The salon's row as it was (no purchase, nothing to acknowledge, no token); one salon per purchase; a first report must carry the token | MU `savedBrowsersBecomeWebDevices…AndSalonsGetTheInAppColumns` | OK-tested |
| 9.26 | A PIN code's state | Telangana, Delhi, Maharashtra, Goa, Puducherry…; areas crossing a state line by the full PIN (Moradabad/Kashipur, Saharanpur/Roorkee, Pilibhit/Khatima, Chandigarh/Mohali/Manimajra, Valsad/Daman, Diu; Puducherry's Karaikal, Mahe and Yanam); an unused range: none (ERROR, reported by hand) | PS | OK-tested |
| 9.27 | Many salons at once | Reports in batches of 50 per minute, claimed per row; Google asked outside transactions; one access token shared; each webhook finds the app's subscription by an index | PlayReports, GoogleServiceAccount (by reading); IA `twoServersRunningTheReports…` | OK-tested / OK-untested |
| 9.28 | A Razorpay refund of an in-app payment | Not reported (no refunds by policy) | — | N/A-v1 |
| 9.29 | The Razorpay checkout opens (app or website) | Its colour is the brand navy `#0A1F44` (new brand, 10 Dec 2026), with the name "Clozest" | IA `checkoutMakesOneSubscriptionChargedFromTheTrialsEndAndATapAgainGetsTheSameOne` | OK-tested |

## 10. App updates: screen releases and the update rules (V92)

Tests: `AR` = `AppReleasesIntegrationTest`, `MU` = `MigrationUpgradeIntegrationTest`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 10.1 | CI sends a release: start, PUT the zip, publish | 200 `{build, uploadUrl}`; storage has the exact bytes; publish → `LIVE`; the link a phone gets downloads them | Admin: "Live", "Phones get this one" | AR `ciSendsAReleaseAndItGoesLive` | OK-tested |
| 10.2 | Publish before the zip is in storage (CI stopped, PUT failed) | 409 `UPLOAD_MISSING`; stays `UPLOADING` | Admin: "Not finished" | AR same; admin e2e | OK-tested |
| 10.3 | A retried CI step: publish again, or start again before publishing | Publish: 200, nothing changes. Start: 200, the new details, one row | — | AR `ciSendsAReleaseAndItGoesLive`, `aRetriedStartBeforePublishing…` | OK-tested |
| 10.4 | The same build started after it was published | 409 `RELEASE_EXISTS`; never replaced | — | AR `ciSendsAReleaseAndItGoesLive` | OK-tested |
| 10.5 | No token, a wrong token, another app's name | 401 `BAD_RELEASE_TOKEN`; 404 | — | AR `ciNeedsTheAppsOwnToken…` | OK-tested |
| 10.6 | The app's token isn't set on Railway, or is shorter than 32 characters | 503 `RELEASES_OFF` (CI's step fails, nothing stored); a short one (not an empty one) is also logged at startup | — | AR same (customer's short token); the log line by reading | OK-tested |
| 10.7 | Wrong details (build 0, level 0, a version with spaces, a commit that isn't hex, over 50 MB, a short checksum, a session key without `:`) | 400 `VALIDATION_FAILED` naming the field; nothing written | — | AR same | OK-tested |
| 10.8 | Many at once: 8 runs start the same build, then 8 publish it | Every one 200, one row, `LIVE` | — | AR `twoRunsSendingTheSameBuildAtOnceMakeOneRelease` | OK-tested |
| 10.9 | A phone asks: the newest live release its native part can run | Level 1 skips a level-2 release and gets the one before; level 2 gets the level-2 one | App downloads it, switches at the next start | AR `phonesGetTheNewestReleaseTheirAppCanRun` | OK-tested |
| 10.10 | The app came with screens as new as (or newer than) every live release | `bundle: null` (its own) | Nothing changes | AR same | OK-tested |
| 10.11 | The other app's releases | Never offered | — | AR same | OK-tested |
| 10.12 | A Play Store app while no version is marked approved | `bundle: null` | — | AR same | OK-tested |
| 10.13 | A Play Store app newer than the approved version (in Google's review) | `bundle: null`: the reviewer sees what was submitted | — | AR same | OK-tested |
| 10.14 | A test APK (debug) | Always the newest it can run; never `updateRequired` | — | AR same; `anAppOlderThan…` | OK-tested |
| 10.15 | The super admin pulls back the newest release | 200 `PULLED`; phones get the live one before it (or `null`) at once from this copy (other copies: 10.27) | Admin asks first, naming where phones go; then "Pulled back" | AR `aPulledReleaseSendsPhonesBack…`; admin e2e | OK-tested |
| 10.16 | Pull back twice, put back a live one, an unknown build (both ways) | 409 `RELEASE_NOT_LIVE` / `RELEASE_NOT_PULLED`; 404; two at the very same moment: one changes it (`UPDATE … WHERE status = ?`), the other 409 | Admin: the reason, and the list read again | AR same (one after the other); the same moment by reading; admin e2e | OK-tested |
| 10.17 | CI publishes a build the super admin pulled back | 409 `RELEASE_PULLED`; stays pulled | — | AR same | OK-tested |
| 10.18 | Pull-backs and setting changes are logged | `admin_events` APP_RELEASE_PULLED / RESTORED / APP_SETTINGS_CHANGED with who and what | Admin: "pulled back by Prem, <time>" | AR `aPulledReleaseSendsPhonesBack…`, `settingsAreChecked…` | OK-tested |
| 10.19 | An app older than the oldest allowed version | `updateRequired: true` (only Play Store apps; each app its own numbers) | App: only "Please update to continue" | AR `anAppOlderThanTheOldestAllowedMustUpdate`; app unit tests | OK-tested |
| 10.20 | The oldest allowed above the approved version, or set with no approved version | 400 `MIN_ABOVE_STORE` | Admin checks before sending | AR `settingsAreChecked…`; admin e2e | OK-tested |
| 10.21 | Two super admins save the settings | The second: 409 `SETTINGS_CHANGED`; the first stays | Admin shows the other's numbers | AR same; admin e2e | OK-tested |
| 10.22 | A field agent, a support person, a customer, nobody signed in | 403 `SUPER_ADMIN_ONLY`; 403; 401; nothing changes | Admin: no link, the address goes to the dashboard | AR `onlyASuperAdminSees…`; admin e2e | OK-tested |
| 10.23 | The admin page's answers | Never the storage key, checksum or session key | — | AR same | OK-tested |
| 10.24 | Wrong numbers in the check (level 0, versionCode 0, missing) or another app name | 400; 404 | The app keeps its screens | AR `theCheckRefusesWrongNumbers` | OK-tested |
| 10.25 | Many phones at once: every start asks | From memory (no database read); the download link signed once an hour per bundle; the zip from storage, never through the backend | — | AppUpdates, AppBundleFileService (by reading) | OK-untested |
| 10.25a | The database down when a copy starts (no first read yet) | Every phone: `bundle: null, updateRequired: false` (keep your screens), no database call per phone; read again every 30 s | — | AppUpdates.check (by reading) | OK-untested |
| 10.26 | The database can't be read when refreshing | The copy keeps answering from what it had; tries again in 30 s | — | AppUpdates.refresh (by reading) | OK-untested |
| 10.26a | A 30-second read and a pull-back's read at the same time | One at a time (synchronized): the read after the pull-back always lands last, so the pulled build is never offered again from this copy | — | AppUpdates.refresh (by reading) | OK-untested |
| 10.27 | Two copies of the backend: a pull-back on one | The other follows within 30 s (its refresh) | — | (by reading) | OK-untested |
| 10.28 | V92 on a database with rows | Logged team changes stay; both apps' rows with no rules; a build once per app | — | MU `theTeamsLoggedChangesStay…` | OK-tested |
| 10.29 | Old bundles in storage | Kept, so any can be put back (about 1 MB each) | — | — | N/A-v1 |
| 10.30 | A retried CI run: attempt 1's zip uploaded, attempt 2 starts (new checksum) before attempt 1 publishes; attempt 1's PUT lands late | Attempt 2 gets a new storage key; publishing without its zip: 409 `UPLOAD_MISSING`; once sent, LIVE with attempt 2's zip and checksum; attempt 1's late PUT changes nothing phones get | — | AR `aRetriedStartNeverPublishesTheEarlierAttemptsZip` | OK-tested |
| 10.31 | 60 releases for a newer native part after the last one an older app can run | The older app still gets its newest release (20 kept per native level) | — | AR `anOlderAppStillGetsItsNewestReleaseAfterMany…` | OK-tested |
| 10.32 | Storage (R2) down when CI publishes | 503 `SERVICE_BUSY` with Retry-After; CI tries again; stays `UPLOADING` | — | AppBundleFileService.size (by reading) | OK-untested |
| 10.33 | CI re-run of a run that already published (same run number) | 409 `RELEASE_EXISTS`; CI says "already sent" and stays green | — | AR (the 409); the apps' `release-screens.mjs` | OK-tested |
| 10.34 | A super admin forgets to fill in the Play Store version after Google approves | Play Store phones on that version keep their own screens | Admin: a warning while releases are live and no Play Store version is filled in | admin e2e | OK-tested |
| 10.35 | The super admin marks a live release urgent | 200, `urgent`, the note trimmed; phones on older screens get `urgentBuild`; logged once | Admin: "Urgent" with the note; apps: "A fix for the app is ready" | AR `anUrgentRelease…` | OK-tested |
| 10.36 | Marked again, or with a blank or too long note | Again: 200, the first note stays, not logged again. Blank / over 120: 400 `VALIDATION_FAILED` (`note`) | — | AR same | OK-tested |
| 10.37 | Taken back (marked by mistake) | `not-urgent` 200; `urgentBuild` null again | Banner gone at the next check | AR same | OK-tested |
| 10.38 | A pulled-back release marked urgent | 409 `RELEASE_NOT_LIVE` | — | AR same | OK-tested |
| 10.39 | CI sends an `[urgent]` PR's release | `urgentNote` at start; urgent only once published, by nobody on the team | Admin: "from an [urgent] PR" | AR same | OK-tested |
| 10.40 | A phone already on the urgent build's screens (or newer) | `urgentBuild` null (or not above its screens) | No banner | AR same; apps UD | OK-tested |
| 10.41 | A field agent tries to mark urgent | 403 `SUPER_ADMIN_ONLY` | — | AR same | OK-tested |

## 11. Analytics (V93–V95)

Tests: `AN` = `AnalyticsIntegrationTest`, `AP` = `AnalyticsPartsTest`, `SI` = `SubscriptionIntegrationTest`, `IA` =
`InAppSubscriptionIntegrationTest`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 11.1 | Anyone but a super admin opens analytics | a customer: 403 `FORBIDDEN` (admin paths); removed from the team with an old token: 404; field agent, support: 403 `SUPER_ADMIN_ONLY`; signed out: 401 | Admin: no link, page refused | AN `onlyASuperAdminSeesAnalytics` | OK-tested |
| 11.2 | Razorpay charges a subscription (website) | one `CHARGE` row: payment id, amount, fee, paid time, period end, `WEBSITE`; test keys: `test` | Money counts it (not test ones) | SI `everyChargeAndRefundIsKept…` | OK-tested |
| 11.3 | The same charge sent again (another event id) | still one row | — | SI same | OK-tested |
| 11.4 | A charge without a payment in the event | paid-until moves; no ledger row (logged) | — | SI same | OK-tested |
| 11.5 | A refund of a subscription payment, sent twice | one `REFUND` row, minus, pointing at the charge; `REFUND_RECORDED` | Money: refunded | SI same | OK-tested |
| 11.6 | A refund of a payment that isn't a subscription's (a kirana order) | not recorded here; handled as before | — | SI same | OK-tested |
| 11.7 | A charge on the subscription made in the Play Store app | `APP_RAZORPAY` | Money: "Razorpay (in the app)" | SI `aChargeOnTheAppsSubscription…` | OK-tested |
| 11.8 | Google Play takes a payment, then revokes it | a `GOOGLE_PLAY` charge (order id, price), dated the start of the month it pays for; then its refund | Money: Google Play, fee estimated | `PaymentImportTest` (date); IA (by reading `PlaySubscriptions.apply`) | OK-tested |
| 11.9 | Past payments before the ledger | imported once (live keys only): every subscription on our plan and every stored one; a test-key id (400/404) skipped; Razorpay busy: the next round goes on where it stopped | — | `PaymentImportTest` | OK-tested |
| 11.10 | Each person counted once a day per app or website, many requests at once | one `daily_activity` row each; written every 30 s | People: active today / 7 / 30 days | AN `eachPersonIsCountedOnce…` | OK-tested |
| 11.11 | A customer sends `admin-web` | not counted as the team | — | AN same | OK-tested |
| 11.12 | A call without a sign-in, or from no Clozest page | not counted | — | AN same | OK-tested |
| 11.13 | Activity older than 35 days | deleted by the hourly job; a salon's last active day stays | Salons: "Last opened …" | AN `oldActivityIsDeleted…` | OK-tested |
| 11.14 | Phones per app version | the first check of the day counted (`first=true`), Play Store and test APK apart, many at once | App versions | AN `appVersionsAreCounted…` | OK-tested |
| 11.15 | The hourly job twice in a row | the same rows (each day replaced whole) | — | AN `theJobWorksOut…` | OK-tested |
| 11.16 | Bookings and visits per day, outcome, hour, pincode; blocks left out; test accounts' signups left out | `analytics_daily` rows | Bookings, People | AN same | OK-tested |
| 11.17 | A range back to front, longer than 366 days, a bad date or pincode, a bad sort | 400 `VALIDATION_FAILED` naming the field | Admin: not sent; a warning | AN same; AP `daysFromTheQuery…` | OK-tested |
| 11.18 | Money per month and source; Google's fee estimated, Razorpay's exact, test payments left out | `GET /money` | Money | AN `moneyIsCounted…`; AP `googlesFeeIsEstimated…` | OK-tested |
| 11.19 | The monthly money now when the last charge was refunded in part, or in full | in part: counted at what it kept; in full: not counted | "Coming in each month now" | AN same | OK-tested |
| 11.20 | Two super admins change Google's rates at once | the second: 409 `SETTINGS_CHANGED`; a rate over 30%: 400 | Admin: "Another super admin changed these…" | AN same | OK-tested |
| 11.21 | A month's CSV with a salon name a spreadsheet would run | the cell starts with '; quoted | Downloaded file | AN same; AP `csvCells…` | OK-tested |
| 11.22 | Where each salon stands: trial, paying by source and renewing, 3 days to pay, hidden, payment problems | `GET /subscriptions` | Subscriptions | AN `subscriptionsShowWhereEachSalonStands` | OK-tested |
| 11.23 | A salon with no Razorpay status | "not renewing" (never unknown), so it shows in "trials ending" | — | AN same | OK-tested |
| 11.24 | Many super admins open the page at once | small reads from the read copy (daily totals, one row per salon); never the users or appointments tables | Each section asks at most every 5 minutes | (by reading) | OK-untested |
| 11.25 | The hourly job on a long history | each day its own transaction with the job statement limit; indexes on users, shops and appointments by time (V94, built without locking) | — | AN; MU | OK-tested |
| 11.26 | A refund that arrives before its charge (the charge's webhook still being retried) | kept waiting; recorded the moment the charge is | Money: refunded | SI `aRefundThatArrivesBeforeItsCharge…` | OK-tested |
| 11.27 | Every state a salon can be in: website / in-app Razorpay, 3 days to pay, hidden, AutoPay over a day late, Razorpay gave up; closed and test salons | counted as the salon's own screen says; late AutoPay and HALTED are payment problems; closed and test salons left out | Subscriptions | AN `everyStateASalonCanBeIn…` | OK-tested |
| 11.28 | Made-up version numbers in update checks | not counted (more than 200 above the newest build known) | App versions | AN `madeUpVersionNumbersAreNeverCounted` | OK-tested |
| 11.29 | A customer sends `partner-app` | not counted as a salon's activity | — | AN `eachPersonIsCountedOnce…` | OK-tested |
| 11.30 | A salon whose Google Play subscription ran out, now paying on the website | counted as WEBSITE | — | (by reading STANDING) | OK-untested |
| 10.42 | The backend just started and hasn't read the releases | 503 `SERVICE_BUSY`, Retry-After; nothing counted | Phones keep their screens | `AppUpdatesBeforeLoadTest` | OK-tested |
| 10.43 | Two super admins mark the same release urgent with different notes | the second: 409 `ALREADY_URGENT`; the first note stays | Admin: says so | AR `anUrgentRelease…` | OK-tested |
| 10.44 | The urgent release needs a newer native part than the phone has | `urgentBuild` null for that phone (its bundle doesn't have the fix); an older urgent release inside the bundle is still announced | — | AR `anUrgentReleaseANewerNativePartNeeds…` | OK-tested |

## 12. Leads: salons found on the map (V96–V98)

Tests: `LI` = `LeadsIntegrationTest` (real Postgres and Redis, a fake Mapbox), `LL` = `LeadsLogicTest`; admin: `LS` =
`e2e/leads.spec.ts`, `LT` = `src/features/leads/logic.test.ts`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 12.1 | Anyone but the field team opens Leads | support: 404; a customer: 403 (admin paths); signed out: 401 | Admin: support is sent to Tickets | LI `onlyTheFieldTeamUsesLeads`; LS `support staff…` | OK-tested |
| 12.2 | A field agent asks for the funnel or everyone's follow-ups | 403 `SUPER_ADMIN_ONLY` | No Funnel tab, no "Everyone's" switch | LI same | OK-tested |
| 12.3 | Searching by a city or another name ("hyder", "bangal"), a district ("saharsa"), a post office ("kukat") or a pincode ("500087", "852201") | Cities first, then districts, then areas: an area in a city's district is offered as the city, with `pincode` to tick | Dropdown: "Kukatpally (500072) · Hyderabad", "City · Hyderabad, Medchal Malkajgiri, Ranga Reddy, Sangareddy · 169 areas" | LI `citiesAndDistrictsAreFound…` | OK-tested |
| 12.3a | Every pincode in India | each one is in the table and belongs to a city or district | — | LI `everyPincodeInIndiaIsFound…` | OK-tested |
| 12.3b | A name our list lacks ("Yapral") | `GET /places`: Mapbox's answers with an Indian pincode, once per pincode, as their city or district; one map request counted against the cap; 30/hour per person (429), not counted when refused (MAPBOX_*); 400 q under 3 letters or digits only; MAPBOX_* errors | "Found on the map:" with the place; a look-up per name per session | LI `aPlaceNameOurListLacks…`, `aLookUpTheMapCouldNot…` | OK-tested |
| 12.3c | A city's areas; its funnel | all areas of its districts, its own first, each with its district; 400 kind; 404 for a city name that's a district | Areas show "· Medchal Malkajgiri" | LI `aCityListsTheAreas…` | OK-tested |
| 12.3d | Updating the pincode or city data | Edit the CSV: R__India_places reruns by itself on the next deploy (pincodes updated in place, cities replaced); a broken CSV (wrong column count, duplicate pincode, unknown district) fails the migration and changes nothing (one transaction); a database migrated only part of the way skips it and gets the data when a CSV next changes | — | unit `theCsvReader…`; LI (every test loads it); failure paths by reading | OK-tested |
| 12.3e | India Post locations that are far off | marked doubtful (1,171): a scan uses one only when Mapbox doesn't know the pincode, keeping only businesses that give that pincode; a real far village keeps its point | — | LI `everyPincode…` (500087, 743370); scanner by reading | OK-tested |
| 12.3f | A word inside another ("alwal" / Palwal); a state ("telangana") | post offices match at the start of a word; a state's districts come before areas; areas in a city before villages elsewhere | Alwal (500010) · Hyderabad first | LI `aWordMatchesTheStart…` | OK-tested |
| 12.3g | Old admin website during the deploy | `/districts` without `cities=true`: districts only, area hits as their district | As before | LI `theAdminWebsiteFromBeforeCities…` | OK-tested |
| 12.4 | One letter, or more than 60 typed | empty list; 400 `VALIDATION_FAILED` (q) | Nothing asked under 2 letters | LI same | OK-tested |
| 12.5 | A district that isn't in the list (renamed, typed by hand) | 404 `DISTRICT_NOT_FOUND` | Error with Try again | LI `areasShow…` | OK-tested |
| 12.6 | A field agent's areas | `mine` true on the pincodes they cover | "Yours"; a "My areas" button | LI same; LS first | OK-tested |
| 12.7 | A busy area (more than 25 of a category) | the box searched again as quarters, up to 3 times | All of them listed | LI `aScanFinds…` | OK-tested |
| 12.8 | A mehendi artist, a threading place, a makeup studio not filed as a salon | found by the service words, kept by its name | Listed with its kind | LI same; LL `businessesNotFiled…` | OK-tested |
| 12.9 | Words match a business that isn't a beauty one ("… artist" painter) | left out | — | LI same; LL same | OK-tested |
| 12.10 | A business Mapbox puts in the next pincode | left out of this area (in that area's scan) | — | LI same | OK-tested |
| 12.11 | A business with no pincode on Mapbox | kept, in the scanned area | — | LI same | OK-tested |
| 12.12 | A business that is a Clozest salon (owner's phone, or similar name within 120 m) | `clozest`: name, status; `shopId` for super admins only | "Clozest: Live"; super admin: "Open on Clozest" | LI same; LS first, super admin | OK-tested |
| 12.13 | A Clozest salon no business matched | in `clozestOnly` | Listed under "On Clozest" | LI `aSalonNoBusinessMatched…`; LS first | OK-tested |
| 12.14 | A pincode not in India Post's list, or not a pincode | 404 `AREA_NOT_FOUND` | "This pincode isn't in India Post's list." | LI `aPincodeNobody…` | OK-tested |
| 12.15 | A pincode neither Mapbox nor India Post can place | 404 `AREA_NOT_ON_MAP` | The area is marked; others go on | LS `a search that can't run…` | OK-tested |
| 12.16 | No `MAPBOX_TOKEN` yet | 503 `MAPBOX_OFF` | "Searching the map isn't set up yet…"; search stops | LS same | OK-tested |
| 12.17 | Mapbox refuses the token; Mapbox down and India Post has no point | 503 `MAPBOX_REFUSED`; 503 `MAPBOX_UNAVAILABLE` (Retry-After 60) | "Mapbox refused our key…", search stops; "The map isn't answering…", tried again later | (by reading) | OK-untested |
| 12.18 | The month's cap is reached before or during a scan | before: 429 `MAPBOX_CAP_REACHED`, nothing sent; during: what came back, `capReached` | Search stops, says who raises the cap | LI `theMonthlyCap…` | OK-tested |
| 12.19 | Four scans at once with only 40 requests left | never more than the cap counted or sent | — | LI same | OK-tested |
| 12.20 | Over 60 scans by one person in an hour; a scan refused before searching | 429 `TOO_MANY_REQUESTS` with Retry-After, others unaffected; a refused scan isn't counted | "You have searched many areas this hour…" | LI `tooManyScans…`, `aScanRefusedBefore…` | OK-tested |
| 12.21 | More than 4 scans at once on one server | 503 `SCAN_BUSY`, Retry-After 5 | The area is tried again after the wait | LS same | OK-tested |
| 12.22 | Mapbox fails a request, a box is still full after 3 splits, or a scan passes 60 s (postcode lookup and waiting for a turn included) | what came back, `partial` | "The map didn't answer fully for … search again later" | (by reading `LeadScanner`) | OK-untested |
| 12.23 | Every request counted for the month; the token never in an answer or a log | `mapbox_usage` = requests made | "Map searches this month: n of cap" | LI `aScanFinds…` | OK-tested |
| 12.24 | Saving a lead not contacted yet (a note, a follow-up) | no name, phone or point kept | — | LI `aLeadIsSaved…` | OK-tested |
| 12.25 | Marking it called, then back to not contacted; no answer | name, phone, point kept; back to `NEW` 400 (status); `NO_ANSWER` kept, not counted as contacted, no WhatsApp consent | "No answer" chip | LI same | OK-tested |
| 12.26 | Saving the same thing twice | the lead as it is, no new version or history | — | LI same | OK-tested |
| 12.27 | Someone saved it meanwhile (checked before anything else, so a lead they tried isn't refused as "back to not contacted") | 409 `LEAD_CHANGED` with the lead now | Shows what they saved, keeps your typing, Save again | LI `anOldVersion…`; LS `a lead someone else saved…` | OK-tested |
| 12.28 | Six saves of a new lead at once; six of one version at once | one wins, the rest 409 | — | LI same | OK-tested |
| 12.29 | A field agent takes someone else's lead, or gives one away; the assignee left the team | 403 `ASSIGNED_TO_SOMEONE_ELSE`; they can still change its status and note; a leaver's lead is free to take | "(only a super admin can give it to someone else)" | LI `agentsTakeFreeLeads…`, `aSignedUpLeadKeeps…`; LS `a lead given to someone else…` | OK-tested |
| 12.30 | Assigning a lead to someone not on the field team | 400 `VALIDATION_FAILED` (assignedTo) | Picker lists only the field team | LI same | OK-tested |
| 12.31 | Bad status, note over 500, a new past follow-up (an overdue one kept is fine: LI `anOverdueFollowUp…`), unknown pincode, contacted without a name, bad phone | 400 naming the field | The sheet says what to fix | LI `badFieldsAreNamed` | OK-tested |
| 12.32 | WhatsApp consent before contacting, or without a mobile | 400 (whatsappOk) | Switch off with the reason | LI same; LS first | OK-tested |
| 12.33 | Consent recorded, then the lead changed by someone else; then the phone changed | the first time and person kept; a new or removed phone ends the consent (history: phone, WhatsApp), ticked again on a later save | "Recorded … by Ravi" | LI `whatsappConsent…` | OK-tested |
| 12.34 | A contacted business registers on Clozest later (same phone); one already on Clozest is called | the job ties it once, the assigned person credited, history "signed up", its status frozen (409 `LEAD_SIGNED_UP`); a salon registered before the first contact (or closed) is never credited | "Signed up from this lead"; funnel | LI `aContactedLead…Credit`, `aSalonAlreadyOnClozest…`, `aSignedUpLeadKeeps…` | OK-tested |
| 12.35 | Two leads match one salon | only one is tied (unique) | — | (by reading `LeadStore.link`) | OK-untested |
| 12.36 | Follow-ups due: mine, past ones first; a super admin sees everyone's | due today or earlier, not signed up | Follow-ups tab and the home card | LI `followUpsDue…`; LS first | OK-tested |
| 12.37 | A contacted lead Mapbox no longer lists | shown from its saved details, `onMapbox` false | "saved by the team (not on the map now)" | LI `aContactedLeadMapbox…`; LS super admin | OK-tested |
| 12.38 | Many people scanning and saving at once | scans bounded per server; Mapbox requests counted in one statement; leads saved under a row lock with versions | — | LI cap and saves | OK-tested |
| 12.39 | INCONVENIENCE: results vanish on reload | Mapbox's terms: not stored | Kept while the tab stays open; the team's own work (status, notes) is always saved | — | N/A-v1 |
| 12.41 | A field agent wants the leads they work on without searching areas | `GET /admin/leads/mine`: theirs, tried, not signed up | My leads in the Follow-ups tab | LI `myLeadsList…` | OK-tested |
| 12.40 | INCONVENIENCE: a big city spans districts | Cities (india-cities.csv) cover all their districts | "Hyderabad" gives the whole city; each area says its district | LI `aCityListsTheAreas…` | OK-tested |
| 12.42 | A salon in a searched area signs up (or changes status) while the field agent has the page open | `POST /changes` lists the area; `POST /refresh/{pincode}` matches it to the business shown (name and place, or phone); no map requests | Within about 30 s the row says "Clozest: …", the On Clozest filter and counts follow, no reload | LI `aSearchedAreaHearsOfANewSignup…` (a new salon, then a status change); LS | OK-tested |
| 12.43 | A teammate saves a lead in my area; a contacted lead I don't show yet; the job ties a lead | the refresh answers the lead now; `saved` lists the contacted lead; a refresh never ties a lead (only a scan or the job), the job's tie is listed by the next check (each tie stamped when made) | The row shows their status; the new lead appears | LI `aLeadSomeoneElseWorks…` | OK-tested |
| 12.44 | Checks and refreshes by many people at once; a burst from one person | 6 checks and 60 refreshes a minute per person, counted atomically (12 at once: 6 pass); others unaffected; 429 `TOO_MANY_REQUESTS` | Skipped quietly, tried at the next 30 s | LI `checksAndRefreshesAreLimited…` | OK-tested |
| 12.45 | Redis down during a check or refresh | goes ahead (our database only, costs nothing) | Updates keep coming | unit `LeadChecksRedisDownTest` | OK-tested |
| 12.46 | Bad checks: no body, a null entry, no time, over 300 areas; bad refresh: over 3,000 businesses, a null entry, no id or one over 200, long name, point outside India, half a point; unknown area; support 404, not an admin 403, signed out 401 | 400 areas / 400 shops; 404 `AREA_NOT_FOUND` | — | LI `badChecksAndRefreshes…`, `aSuperAdminGets…` | OK-tested |
| 12.46a | A pincode no longer in the list (the list was updated) among the areas; a time ahead of the server's | skipped, the others still checked (200); counted as now | Updates keep coming for the other areas | LI `badChecksAndRefreshes…` | OK-tested |
| 12.46b | Made-up phone numbers sent to find out whose phone a salon's owner has; another business's key | a phone counts only as the lead's saved one or with the scan's `matchKey` for that business | — | LI `madeUpPhonesNeverMatch…` | OK-tested |
| 12.46c | A busy area (2,500 businesses, over 64 KB) | the refresh path takes up to 1 MB | Updates like any area | LI `madeUpPhones…ABusyArea…` | OK-tested |
| 12.46d | A change stamped before it is committed (the job's batch, a save waiting for a lock) or by a server with a slightly slow clock | `asOf` is 30 s before now; the job stamps each tie when made; a change in the window may be listed twice | — | (by reading `SETTLE`, `LeadMatchJob`) | OK-untested |
| 12.46e | A slow Redis | the count runs outside any transaction: no database connection held | — | (by reading) | OK-untested |
| 12.47 | A super admin's refresh | `shopId` of matched salons (agents: null) | "Open on Clozest" | LI `aSuperAdminGets…` | OK-tested |
| 12.48 | A salon or lead moves to another pincode, a salon becomes a kirana, a salon gets a new owner or the owner a new phone | not noticed by a check of the old area (its rows don't change) | Shown as before until Search again | — | N/A-v1 |

## 13. Explaining the day: summaries, walk-ins kept for later, Get found on Google Maps too, directions (V100–V101)

Tests: `DH` = `SalonDayHelpIntegrationTest` (real Postgres and Redis, a fake Google Places),
`GP` = `GooglePlacesTest`, `SB` = `SalonBookingIntegrationTest`.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 13.1 | 8 am: the salon has bookings today | one "Today: 3 bookings / First at 10:30 AM with Raju" to the owner and each helper (someone who is both owner and barber: one, the salon's); each barber with a sign-in his own ("for you"); in the app only, never an SMS | The message opens Today | DH `theMorningSummary…` | OK-tested |
| 13.2 | Before 8:00, or after 11:00 (a server down all morning) | nothing sent; never sent late | — | DH same, `theEveningSummary…` | OK-tested |
| 13.3 | 8 pm: bookings tomorrow; none tomorrow | "Tomorrow: 1 booking / At 9:30 AM with Raju. Plan your day." opening tomorrow's board; none: nothing | Opens `/salon/day?date=` | DH `theEveningSummary…` | OK-tested |
| 13.4 | The job runs on two servers, or every minute | sent once a day per salon and kind (`salon_summary_sent` primary key, insert-and-return, in the transaction that queues the messages) | — | DH same (second round sends 0); the two-server path by reading | OK-tested |
| 13.4a | Every salon had it by 8:05; the job runs every minute until 11:00 | the first round that finds nobody left marks the day done (`salon_summary_done`): no more searches of the day's bookings; a booking made after that gets no summary that day | — | DH `theEveningSummary…` | OK-tested |
| 13.5 | Many salons due at once | batches of `app.jobs.summary-batch` (200), one query each for salons, barbers' days and people; under a job lease | — | DH (batch 1, one salon); several salons by reading | OK-untested |
| 13.6 | Someone switched a summary off; someone not in a salon changes it | not sent to them, others still get theirs; 404 `NO_SHOP` | You → Booking messages: Morning / Evening switches | DH `someoneWhoSwitched…` | OK-tested |
| 13.7 | A suspended or closed salon; a cancelled booking | nothing sent; not counted | — | DH `aSalonOffTheApp…` | OK-tested |
| 13.8 | An account deleted | its summary settings removed | — | (by reading `SalonAccountDeletion`) | OK-untested |
| 13.9 | A walk-in when the barber is busy: keep his next free time today | `startAt` given: CONFIRMED at that time, the time taken from online booking; event `WALK_IN_KEPT` | "Keep 3:30 PM with Raju" | DH `aWalkInIsKeptForLater…` | OK-tested |
| 13.10 | The salon tells the walk-in customer the kept time; a request with a phone number | nothing is sent to the customer; since Customers (section 18) a walk-in may keep a number (`phone`, checked first: a wrong one is 400 `INVALID_PHONE` and adds nothing); the walk-in SMS stays removed (2026-11-30) | Today: "Kept 4:30 PM with Imran. Tell the customer to come at 4:30 PM." | DH `aLaterWalkInTime…`, CIT `aWalkInKeepsTheNumber…` | OK-tested |
| 13.11 | A later time that just passed; tomorrow or after his hours; just taken | 409 `WALK_IN_TIME_PASSED`; 400 (startAt); 409 `BARBER_BUSY` "Raju isn't free at 4:00 PM any more. Pick another time." | The message, the options read again | DH `aLaterWalkInTime…` | OK-tested |
| 13.12 | A kept walk-in: the customer comes back | started without a code like any walk-in; not started before (`startedAt` empty until then) | Start | DH `aWalkInIsKept…` | OK-tested |
| 13.12a | An offer starts or ends before the kept time | `GET /walk-ins/prices?at=` prices it at that time, as the walk-in is priced | The screen shows that price | DH (prices at) | OK-tested |
| 13.12b | A barber with walk-in access kept it on the wrong column | he can cancel or move the walk-in he added, as one in the chair | — | (by reading `addedInChairBy`) | OK-untested |
| 13.12c | INCONVENIENCE: a kept walk-in cancelled, or added for a barber with his own phone | nobody is messaged (the customer's number isn't kept; the helper is at the salon) | On the board | — | N/A-v1 |
| 13.13 | Retrying the same walk-in (double tap, a lost answer) | the walk-in it added, whatever it became since (started, cancelled), even if the screen's now/later changed | — | SB; DH `aWalkInIsKept…` (retry after Start) | OK-tested |
| 13.14 | An approved salon Google clearly doesn't have near its pin | owner told once "Get found on Google Maps too", rechecked after 7 days, one reminder, then nothing | Today: the card with Google's free page | DH Google tests | OK-tested |
| 13.15 | Google has it, or it's unclear (200–600 m, a common name, a name in Hindi or Telugu), or Google fails | nothing said; a failure retried after a day 5 times, then weekly (a key fixed later still reaches every salon) | — | GP; DH `googleRefusing…` | OK-tested |
| 13.15a | The owner answers while the job asks Google | his answer and its next check stand; no reminder | — | DH `theOwnersAnswer…` | OK-tested |
| 13.15b | A told salon is suspended | no card; its recheck stops | No card | DH same | OK-tested |
| 13.16 | The owner says "I've added it" / "Not now"; a helper tries | answered, card gone (a check 4 days later after "added"); 403 `OWNER_ONLY` | Card gone | DH | OK-tested |
| 13.17 | Many approved salons when this is deployed | at most 20 a round every 30 minutes, salons never asked first (a new salon isn't held up by rechecks) | — | (by reading `SalonGoogleListingJob`) | OK-untested |
| 13.18 | Directions in messages and on screens | `mapLink` = Google Maps directions to the salon's pin (no name to search: a very local salon may not be on Google) | Get directions | customer e2e (mock); backend by reading `SalonNotices.mapLink` | OK-untested |

## 14. Privacy (DPDP): consent, the security log, the locked copy, erasing after a year (V103–V105)

Tests: `PIT` = `PrivacyIntegrationTest`, `VCT` = `VaultCipherTest`, `LIT` = `LeadsIntegrationTest`, `SOI` =
`ShopOwnershipIntegrationTest`, `SBI` = `SalonBookingIntegrationTest`, `FIT` = `FilesIntegrationTest`, `SVI` =
`SalonVideoIntegrationTest`, `FST` = `FileServiceTest`. The apps' rows (the consent step, the policy pages) are in each
app's `docs/scenarios.md`; the Forget button's in the admin app's.

| # | Scenario | API answer | Screen | Test | Verdict |
| --- | --- | --- | --- | --- | --- |
| 14.1 | First sign-in from the customer app | `user.consentNeeded: true`, `policyVersion` the customer version | The consent step | PIT `eachAppAsksForConsent…` | OK-tested |
| 14.2 | The app sends an older version (policy changed while the screen was open) | 409 `POLICY_CHANGED`, `details.version` the one in force; nothing recorded | The app reloads the policy and asks again | PIT same test | OK-tested |
| 14.3 | Agree without confirming 18+ (false or missing) | 400 `VALIDATION_FAILED`, `details.adult` | The tick is required | PIT same test | OK-tested |
| 14.4 | Agree from the admin website or a script (no app) | 400 `UNKNOWN_APP` | — | PIT same test | OK-tested |
| 14.5 | Agree; double tap | 200, `consentNeeded: false`; one row; one `CONSENT_GIVEN` log line | Into the app | PIT same test | OK-tested |
| 14.6 | The same person opens the partner app | `consentNeeded: true` there (its own policy); the website of the same app counts as the same side | The partner app asks | PIT same test | OK-tested |
| 14.7 | The admin website | `consentNeeded: false`, `policyVersion: null` | — | PIT same test | OK-tested |
| 14.8 | The policy's version changes | `consentNeeded: true` again on the next answer (refresh, `/auth/me`) | Asked again | PIT same test | OK-tested |
| 14.9 | An account deleted while agreeing | 401 `NOT_SIGNED_IN` (the person's row locked) | — | code reading | OK-untested |
| 14.10 | Sign-in, code sent, name changed | `security_events`: `CODE_SENT` (last 4 digits), `SIGNED_IN` (last 4 digits, device, new), `NAME_CHANGED` (that it changed, no names), each with address and app | — | PIT `signingInAndChangingTheName…` | OK-tested |
| 14.11 | A change on the admin website (e.g. forgetting a lead) | `ADMIN_REQUEST` with method, path, status, written just after the answer; reads not logged | — | LIT `aBusinessThatAsksToBeForgotten…` | OK-tested |
| 14.12 | An account is deleted | identity, places (and rating comments, ticket names/emails when there are some) in the locked copy, `erase_after` + 366 days; the row and places wiped at once; the payload never readable as text; `ACCOUNT_DELETED` logged | "Account deleted" | PIT `aDeletedAccounts…` | OK-tested (identity, places) / OK-untested (rating comments, ticket names: no test makes them) |
| 14.13 | The owner closes a salon | Same transaction: owner name/address "Removed", pin rounded, barbers "Barber", their history wiped, photos/documents retired (bytes due in a year), locked copy `SHOP_CLOSED` with the owner's details and the barbers | Closed | SOI `closingCancelsUpcomingBookings…` | OK-tested |
| 14.14 | A salon closed before this version | `ClosedShopRetirementJob` retires it 4 minutes after start, then every 10 minutes, once each | — | PIT `aShopClosedEarlier…` | OK-tested |
| 14.15 | Two servers run the retirement job together | Each takes different shops (`FOR UPDATE SKIP LOCKED`), one lease | — | code reading | OK-untested (load) |
| 14.16 | A business asks to be forgotten | 200: lead keeps status, loses name/phone/point/note/call-back/assignment/consent; history's notes and numbers wiped; `FORGOTTEN` event; locked copy | "Don't contact" | LIT same test | OK-tested |
| 14.17 | Forget with an old version / again / then save it | 409 `LEAD_CHANGED` / 409 `LEAD_FORGOTTEN` / 409 `LEAD_FORGOTTEN` | Reload; "Don't contact" | LIT same test | OK-tested |
| 14.18 | Forget a business never saved | Needs its pincode (400 `pincode`); a "don't contact" mark, nothing personal kept | "Don't contact" | LIT `aBusinessNeverSaved…` | OK-tested |
| 14.19 | Support or a customer forgets a lead | 404 | — | LIT `aBusinessThatAsksToBeForgotten…` | OK-tested |
| 14.20 | A lead nobody touched for a year | `LeadInactivityJob` forgets it (`INACTIVE`), once; saving it again starts afresh | Details gone; can be worked again | LIT `aLeadNobodyWorkedOn…` | OK-tested |
| 14.21 | A salon cancels or finishes a booking | `customerPhone` no longer in its answers (name stays) | History shows the name only | SBI `onceABookingIsOver…` | OK-tested |
| 14.22 | A file deleted / a video replaced | Row gone at once (link 404); bytes due in a year, then `FileDeletionJob` deletes them | — | FIT, SVI, FST | OK-tested |
| 14.23 | A year after | `RetentionEraseJob` erases due copies and log lines older than a year, in slices; nothing before | — | PIT `lockedCopiesAndLogLines…` | OK-tested |
| 14.24 | Production without `PRIVACY_VAULT_KEY`, or a wrong-size key | The server refuses to start | — | VCT `productionNeedsARealKey…` | OK-tested |
| 14.25 | A locked copy moved to another person's row | Doesn't decrypt (bound to its subject and reason) | — | VCT `whatIsEncrypted…` | OK-tested |
| 14.26 | Many at once: lakhs of sign-ins a day | One short insert per line (no lock on anyone's row); erased daily in slices (indexed by time) | — | plan reasoning | OK-untested (load) |
| 14.27 | An admin request whose log write fails | The answer is unaffected; an ERROR is logged | — | code reading | OK-untested |
| 14.28 | Old app (before the consent step), a script, or a request claiming to be the admin website | 403 `CONSENT_NEEDED` on everything but `/auth/**` and `/me/push-*` until the person agrees (`ConsentRequiredFilter`); no app and not on the team: the partner side with a shop, else the customer side | The updated apps open the agree screen on it | PIT `eachAppAsksForConsent…` (refused, the admin-web header, no header, open after agreeing) | GAP fixed (OK-tested) |
| 14.29 | Deleted account: the security log | Rows stay a year with the person's id, never a whole number, email or name (`SecurityLog.phone/email`) | — | PIT `signingInAndChangingTheName…` (doesNotContain the number or the name) | GAP fixed (OK-tested) |
| 14.30 | A salon closed after an address change, a hand-over or invitations | `address_change_requests` address "Removed" and pin rounded; `shop_handovers`/`shop_invites` numbers all zeros; all in the `SHOP_CLOSED` copy (indexes `ix_shop_handovers_shop`, `ix_shop_invites_shop`, V104) | — | — | GAP fixed (OK-untested) |
| 14.31 | The owner's closing reason | Cleared on the shop, in `shops_aud` and on the CLOSED timeline event; kept in the locked copy | — | — | GAP fixed (OK-untested) |
| 14.32 | A closed kirana | FSSAI number and UPI IDs into the copy and out of `kirana_online`/`kirana_settings`; FSSAI status NONE (the FSSAI check job leaves it) | — | — | GAP fixed (OK-untested; kirana is off) |
| 14.33 | A customer's past booking at a retired salon | The address reads the area only ("Kompally, Hyderabad 500014"), never "Removed, …"; the map link points at the rounded pin | Booking card | — | GAP fixed (OK-untested) |
| 14.34 | Retiring a salon with many barbers' history | The barbers' history wiped by their ids (the table's key), not by scanning every salon's | — | SOI close (history wiped) | OK-tested |
| 14.35 | A NEW lead with a note, call-back or someone on it, untouched a year | `LeadInactivityJob` forgets it too (ix_leads_inactive's condition widened) | — | — | GAP fixed (OK-untested) |
| 14.36 | A forgotten business later matched to a salon (scan or `LeadMatchJob`) | Never tied: no `shop_id`, no SIGNED_UP | — | — | GAP fixed (OK-untested) |
| 14.37 | `PRIVACY_VAULT_KEY` set to the published development key in production | The server refuses to start | — | VCT `productionNeedsARealKeyOf32Bytes` | GAP fixed (OK-tested) |
| 14.38 | Key changed | Each copy names its key (`key_id`); keep the old key until its copies are erased | — | — | N/A-v1 (procedure in the README) |
| 14.39 | A lawful request for a copy near its year | No hold: read it out first (the job erases daily at 03:50) | — | — | N/A-v1 (procedure) |
| 14.40 | The security log can't be written when a code is sent (no transaction) | The SMS went; the request still answers 202; the gap is logged as an error. In a transaction the change rolls back with it | — | — | OK-untested |
| 14.41 | Leads and lead events checks on a big table | Added NOT VALID (V103) and validated in V105 (no exclusive lock while reading every row) | — | migrations run in CI | OK-tested |
| 14.42 | The policy version moves to 2026-12-09 (the operator is now Clozest Network Private Limited, the data fiduciary) | `app.policy.customer-version` and `app.policy.partner-version` are 2026-12-09: everyone who agreed to 2026-12-04 gets `consentNeeded: true` and `policyVersion "2026-12-09"` once; agreeing records the new version | The apps (customer #46, partner #72) show the 9 December policy and ask again once | PIT `VERSION` 2026-12-09 | OK-tested |
| 14.43 | The policy version moves to 2026-12-10 (OpenStreetMap named as a recipient, for map pictures) | `app.policy.customer-version` and `app.policy.partner-version` are 2026-12-10: everyone who agreed to 2026-12-09 gets `consentNeeded: true` and `policyVersion "2026-12-10"` once; agreeing records the new version | The apps (customer #47, partner #73) show the 10 December policy and ask again once | PIT `VERSION` 2026-12-10 | Replaced by 14.44 before release (same PRs; 2026-12-10 never shipped) |
| 14.44 | The policy version moves to 2026-12-11 (OpenStreetMap and WhatsApp named as recipients: OpenStreetMap for map pictures; Meta (WhatsApp) and 360dialog for support chats on WhatsApp, which Meta may process outside India; support messages stay on the ticket without name, number or email after the account is deleted) | `app.policy.customer-version` and `app.policy.partner-version` are 2026-12-11: everyone who agreed to 2026-12-09 gets `consentNeeded: true` and `policyVersion "2026-12-11"` once; agreeing records the new version; an app still sending 2026-12-10 gets 409 `POLICY_CHANGED` with `details.version` 2026-12-11 | The apps (customer #47, partner #73) show the 11 December policy, with OpenStreetMap and Meta (WhatsApp) in "Who we share it with", and ask again once | PIT `VERSION` 2026-12-11 | OK-tested |
| 14.45 | The policy version moves to 2026-12-17 (Grow/Pro: walk-in WhatsApp, birthdays, loyalty, customers' numbers shown to the salons they book) | Both versions 2026-12-17: everyone gets `consentNeeded: true` once; an app sending 2026-12-11 gets 409 `POLICY_CHANGED` with `details.version` 2026-12-17 | Both apps show the 17 December policy and ask again once | PIT `VERSION` 2026-12-17 | OK-tested |


## 15. Cloudflare in front of the API (`EDGE_SECRET`, `EDGE_ENFORCE`, `EdgeSecretFilter`); the apps' own addresses

Checked against `main` `4b772dd` and this round's branch. Tests: `EFT` = `EdgeSecretFilterTest`, `EIT` =
`EdgeSecretIntegrationTest`, `CAT` = `ClientAddressTest`, `PSC` = `ProductionSafetyCheckTest`, `APT` =
`AnalyticsPartsTest`, `PCS` = `PolicyConsentsSideTest`, worker = `support-email-worker/worker.test.mjs`. The apps'
rows are in each app's `docs/scenarios.md`.

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 15.1 | `EDGE_SECRET` not set (laptop, tests, Railway before Cloudflare) | Everything as before | — | EFT `offWhenNoSecretIsSet` | OK-tested |
| 15.2 | A request through Cloudflare (the Transform Rule adds `X-Clozest-Edge`) | As before; marked as having come through Cloudflare | As before | EFT `theRightSecretPasses`, EIT `withTheHeaderTheApiAnswersAsBefore` | OK-tested |
| 15.3 | Someone calls Railway's own address directly, any path except a preflight, with or without a made-up `CF-Connecting-IP` | 503 `SERVICE_BUSY`, `Retry-After: 30`, `Connection: close`, before CORS, sign-in, Redis or the database | — | EFT `anythingElse…`, `webhooksAndMadeUpIpsNeedItToo`; EIT `withoutTheHeaderEveryApiCallIsRefused` | OK-tested |
| 15.4 | A wrong, partial, longer or differently-cased secret | 503 (every value compared in constant time) | — | EFT | OK-tested |
| 15.5 | Spaces or a newline around the value pasted in Railway or Cloudflare | Ignored on both sides | — | EFT `theRightSecretPasses` | OK-tested |
| 15.6 | Railway's health check (no header) | `GET /actuator/health` passes (cached 10 s); `HEAD`, other methods or paths 503 | — | EFT `railwaysHealthCheckAlwaysPasses`, EIT (the 10 s cache: the property, read in the code) | OK-tested |
| 15.7 | A browser's CORS preflight (OPTIONS with Origin and Access-Control-Request-Method), with or without the header | Passes the check: Spring answers it (200 with the CORS headers for either app's address, PATCH/PUT/DELETE and every header the apps send allowed; no CORS answer for a page that isn't ours) | The apps' PATCH, PUT and DELETE calls work | EFT `aBrowsersPreflightPasses…`; EIT `bothAppsPreflightsAreAllowedWithTheHeader`, `withoutTheHeader…` | OK-tested |
| 15.8 | Razorpay / Google Play webhooks, GitHub's release calls | Through Cloudflare: header added, as before; Cloudflare's own checks skip these paths (README step 3). Without the header: 503 (Razorpay and Pub/Sub retry; a release run is run again) | — | EFT (refused without it); the pass through Cloudflare: README steps 5 and 7, by hand | OK-untested (Cloudflare part) |
| 15.9 | The support-email Worker posts an email | It sends `X-Clozest-Edge` itself once its `EDGE_SECRET` is set, which the README sets before the backend checks it | — | worker `sends the edge secret only when EDGE_SECRET is set` | OK-tested |
| 15.10 | Production with `CLIENT_IP_HEADER` anything but `X-Forwarded-For` (CF-Connecting-IP, True-Client-IP, X-Real-IP) | Refuses to start (a direct caller could write it, or everyone would share one proxy address) | — | PSC `productionReadsTheCallersIpOnlyFromRailwaysHeader` | OK-tested |
| 15.11 | The caller's IP through Cloudflare | The request that carried the secret is read from `CF-Connecting-IP`; any other request from Railway's last `X-Forwarded-For` entry, whatever it writes in `CF-Connecting-IP`. Right at every step, report only included: no window where callers share Cloudflare's addresses | — | CAT `throughCloudflareTheCallerIs…` | OK-tested |
| 15.12 | Many requests at once without the header (a flood at Railway's address) | Each answered 503 from memory and the connection closed afterwards (Tomcat still reads a body up to `max-swallow-size` first); the health check's answer is cached 10 s; each still takes a Tomcat thread briefly | — | — (read in the code: no I/O in the filter) | OK-untested |
| 15.13 | The secret is changed | `EDGE_SECRET=new,old` accepts both, so nothing is refused at any step (README) | — | EFT `twoValuesWhileTheSecretIsChanged`, EIT (old value) | OK-tested |
| 15.14 | A mistyped rule or a secret change gone wrong reaches a token refresh from an app | 503 with `Access-Control-Allow-Origin` for the app's address (its preflight passes), so the app reads SERVICE_BUSY and keeps the session (it signs out only on 401/403/400) | "We're having a short problem", then it tries again | EFT `theRefusalIsReadableByTheAppsButNoOtherPage`; EIT `theAppReadsTheRefusalAsBusy` | OK-tested |
| 15.15 | Report only (`EDGE_ENFORCE=false`) while the rule is proved on api-test.clozest.in | Nothing refused | — | EFT `reportOnlyRefusesNothing` | OK-tested |
| 15.16 | Requests without the header or with a wrong value, in either mode | Logged at most once a minute with counts (never the value), so a rule deleted later shows in the log | — | — (log line read in the code) | OK-untested |
| 15.17 | A malformed request straight to Railway that reaches a filter and becomes an error page | The error dispatch is checked too: 503. A request line Tomcat can't parse at all is answered by Tomcat's own 400 before any filter | — | EFT `errorDispatchesAreCheckedToo` (dispatch only) | OK-tested (dispatch) |
| 15.18 | A big body without the header | The edge check runs first (`RequestSizeLimitFilter` right after it): 503, not 413 | — | — (filter orders in the code) | OK-untested |
| 15.19 | A call from an app's own address without `X-Clozest-Client` | Counted and judged as that app (partner-app. → partner, app. → customer) | — | APT, PCS | OK-tested |
| 15.20 | A slow upload through Cloudflare (its limit is 100 s; R2 tries up to 2 × 60 s) | Cloudflare may answer 524 while the server finishes. A retried `POST /files` of the same file is answered as a duplicate; a retried support-ticket file (`POST /files/ticket`) is stored twice | "Try again" | — | OK-untested |
| 15.21 | Request bodies through Cloudflare (free plan: 100 MB) | API bodies are at most 11 MB; videos go straight to R2 | — | — (limits in application.properties) | OK-untested |
| 15.22 | Refreshing screens through Cloudflare (ETag/304) | Cloudflare may turn the ETag weak when it compresses; the backend compares weakly, so 304 still comes | Nothing redrawn | — | OK-untested (check on api-test, README step 5) |
| 15.23 | A caller configured with the Railway address (an app's `VITE_API_URL`, a webhook, Pub/Sub, the Worker) | 503 from step 6: the README's checks before step 1 make every one api.clozest.in | — | — | OK-untested (procedure) |
| 15.24 | Phones with an old test APK (address clozest.in / partner.clozest.in) | Allowed while the old addresses stay in `CORS_ALLOWED_ORIGINS`; testers uninstall the old APK before the new one | Old app keeps working | — | OK-untested (procedure, README step 2) |

## 16. Support tickets on WhatsApp (V106–V110; `WHATSAPP_ENABLED`, off by default)

Checked against `main` `5a4fc16` and the branch `feat/whatsapp-tickets` (the panel's round included). Tests: `WIT` =
`WhatsAppIntegrationTest` (real Postgres, Redis and MinIO; a fake provider in Meta's Cloud API format on a local HTTP
server), `WWT` = `WhatsAppWebhookTest`, `WTT` = `WhatsAppTextsTest`, `CWT` = `CloudApiWhatsAppTest`, `HIT` =
`HelpdeskIntegrationTest`. The admin website's rows are in its own `docs/scenarios.md` (Support tickets, WhatsApp).

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 16.1 | Signature missing, wrong, not hex, or for another body | 403 `BAD_SIGNATURE`; nothing saved | — | WIT `aBadOrMissingSignatureIsRefused…`, WWT `withMetasAppSecret…` | OK-tested |
| 16.2 | Meta signs (app secret set): a shared-secret header or a 360dialog signature instead | 403 (only the one way configured counts) | — | WIT same, WWT same | OK-tested |
| 16.3 | 360dialog signs (`x-360dialog-signature`, hex, no prefix) / a BSP that doesn't sign sends the shared secret | 200 / 200; anything else 403 | — | WWT `with360dialogsSecret…`, `aProviderThatDoesntSign…` | OK-tested |
| 16.4 | Meta's subscription check with our token / another token | 200 with `hub.challenge` as text / 403 `BAD_VERIFY_TOKEN` | — | WIT `metasSubscriptionCheck…`, WWT | OK-tested |
| 16.5 | `WHATSAPP_ENABLED` off (the default) | 404 on GET and POST; replies exactly as on main (email, `replyVia: EMAIL`, no WhatsApp rows) | As before | WWT `offAnswersNotFound…`, HIT `withWhatsAppSwitchedOff…` | OK-tested |
| 16.6 | Switched on with: no auth value; a short verify token; no webhook secret or two of them; a short shared secret; no sender-key secret; an http base URL (not this machine); Meta's API without a phone-number id | The server refuses to start (deploy fails, the old one keeps running) | — | WWT `switchedOnWithoutWhatItNeeds…` | OK-tested |
| 16.7 | The same webhook twice (Meta retries), also after it was handled | `received: 0`; one ticket, one message, one "Got it" | — | WIT `theSameWebhookTwice…` | OK-tested |
| 16.8 | The inbox's sender key | HMAC of the number under `WHATSAPP_SENDER_KEY_SECRET`: a different secret gives a different key; never the number | — | WWT `theInboxKeyIsKeyed…`, WIT `theSameWebhookTwice…` | OK-tested |
| 16.9 | Another number of the same WhatsApp account; another kind of update; not JSON | Ignored (`received: 0`) / 400 `NOT_JSON` | — | WIT `anotherNumbersChanges…`, WWT `messagesStatusesEchoes…` | OK-tested |
| 16.10 | An unknown number writes (in Hindi) | Guest ticket `source: WHATSAPP`, requester = WhatsApp name, `requesterPhone`; "Got it" in Hindi naming Clozest, "reply here on WhatsApp", their words quoted, the privacy link | List and ticket show the number | WIT `anUnknownNumberIsAGuestTicket…`, WTT `theGotItNamesClozest…` | OK-tested |
| 16.11 | A guest's language from their script: Devanagari, Telugu, Tamil, Kannada; Marathi; romanised Hindi | hi, te, ta, kn; Marathi gets Hindi (same script); romanised gets English | — | WTT `aNumberWithoutAnAccount…` | OK-tested (decision: no guessing beyond the script) |
| 16.12 | A known customer writes | Ticket on their account, `matchedByWhatsApp: true`, in My requests; "Got it" in their saved language; a second message joins it | "Matched by WhatsApp number only" by the profile | WIT `aKnownCustomerGetsTheirOwnTicket…` | OK-tested |
| 16.13 | A partner (in a salon's team) writes, support replies | Partner app notified (`PARTNERHELP_REPLIED`) | Partner app's My requests | WIT `aPartnersWhatsAppTicket…` | OK-tested |
| 16.14 | The account's number quotes their own app ticket "CLZ-1001" | A new WhatsApp ticket; the app ticket stays as it was (no number set, replies by email) | — | WIT `aNumberOnlyJoinsTicketsThatCameByWhatsApp…` | OK-tested |
| 16.15 | "CLZ-…" of their own WhatsApp ticket (resolved 9 days ago) / someone else's | Joins and reopens it / a ticket of their own | — | WIT same | OK-tested |
| 16.16 | Writing again within 7 days of resolved / after 8 days | Reopens it / a new ticket | — | WIT `writingAgainSoonAfterResolved…` | OK-tested |
| 16.17 | Two accounts with the same phone | Can't exist (`users.phone` UNIQUE, V2); if a lookup ever found two, a guest ticket and an ERROR log | — | WIT `phonesAreUnique…` (the constraint); the fallback by code reading | OK-tested / OK-untested (fallback) |
| 16.18 | A number from abroad | Guest ticket, "+447700900123" | — | WIT same | OK-tested |
| 16.19 | A photo, and a document of a kind we don't show (.exe) | Photo cleaned and shown; the .exe kept download-only | Files on the message | WIT `aPhotoAndADocumentAreKept…` | OK-tested |
| 16.20 | Media too big (over 25 MB declared or while reading) | Message kept with a note "…over 25 MB…" | Note | WIT same; CWT `aDownloadOverTheLimit…` | OK-tested |
| 16.21 | Media that can't be downloaded (404) / a download that trickles past 90 s | Message kept with "[A photo couldn't be downloaded…]" / cut off and tried again (3 tries, then the note) | Note | WIT `aMediaDownloadThatKeepsFailing…`; CWT `aDownloadThatTricklesPast…` | OK-tested (404, deadline) / OK-untested (3 tries end to end) |
| 16.22 | A media URL on a host that isn't allowed, http, another port, credentials in it | Refused before any request | — | CWT `mediaIsDownloadedOnlyFromAllowedHosts…` | OK-tested |
| 16.22a | 360dialog answers the media download with a 308 to the file on its own host (relative or absolute `Location`) | Followed once, the key sent again to that same host only, within the same deadline and size limit; the file kept | Files on the message | CWT `aSameHost308IsFollowedOnce…`, `redirectTargetsAreHttpsOnTheSameHost…` | OK-tested |
| 16.22b | The redirect goes to another host (or a look-alike, `//host`, user info, port 8443), to plain http, has no `Location`, or redirects a second time | Refused, not tried again; the key never sent elsewhere; one request (two for the second redirect); message keeps "[A photo couldn't be downloaded…]" | Note | CWT `aRedirectToAnotherHost…`, `aRedirectToPlainHttp…`, `aSecondRedirectIsRefused` | OK-tested |
| 16.23 | Many downloads at once: a worker waits for a slot | Tried again in 15 s; the wait doesn't count as a try | — | code reading (`Later(…, false)`) | OK-untested |
| 16.24 | A reaction; a sticker alone; then (a ticket open) a sticker, a location, a contact card; an unsupported message (131060) | No ticket; no ticket, not downloaded; each joins as a line; opens a ticket with a note asking for it another way | — | WIT `reactionsAndStickersOpenNoTicket…` | OK-tested |
| 16.25 | They delete a message after sending it | WhatsApp doesn't tell the API: it stays on the ticket | — | — | N/A-v1 (decision) |
| 16.26 | Support replies inside the 24 hours | On WhatsApp, signed, not by email; delivered then read, never backwards | "WhatsApp: read" | WIT `supportsReplyGoesOnWhatsApp…`, WTT `aReplyIsSigned…` | OK-tested |
| 16.27 | A reply over 4,096 characters (support may write 5,000) | Several messages in order, the signature on the last, nothing lost | — | WIT `aReplyLongerThanWhatsAppAllows…`, WTT `…GoesAsSeveralMessages…` | OK-tested |
| 16.28 | A reply with a photo, a video and a PDF (to a guest: no `FILES_NEED_APP`) | Image, video, document (with its name), caption only on the first | One line per file | WIT `aReplyWithAPhotoAVideoAndAPdf…` | OK-tested |
| 16.29 | A file too big for WhatsApp: a guest / an account | A text with a link signed when sent for exactly 1 hour / "open it in the app" in their language | — | WIT `aFileTooBigForWhatsAppGoesAsALink…`, `…IsOpenedInTheApp…` | OK-tested (the hour by code: `downloadLinkFor(…, 1 h)`) |
| 16.30 | Outside the 24 hours, template set; a file; a second reply meanwhile | One template (with the quick-reply button, payload SHOW_REPLY); all HELD; tapping Show reply sends them in order | "Waiting for them to tap Show reply or write" | WIT `outsideTheWindowTheTemplateGoesFirst…` | OK-tested |
| 16.31 | The template's language: an account reading Telugu, only English approved | The English template (never an unapproved language: 132001) | — | WIT `theTemplateGoesInEnglish…`, WWT `theInboxKeyIsKeyed…` | OK-tested |
| 16.32 | Outside the 24 hours, template missing | HELD, `WHATSAPP_HELD`, `templateReady: false`; goes when they write | "…waits until they write again" | WIT `withoutATemplateTheReplyIsHeld…` | OK-tested |
| 16.33 | A message arrives while the job is holding | Hold and release take one lock per number; after holding the job re-checks the window and releases | — | code reading (`hold`, `lockPhone`) | OK-untested (race) |
| 16.34 | HELD for 7 days | EXPIRED, `WHATSAPP_EXPIRED` in the history; Try again works after they write | "Expired" | WIT `repliesHeldForAWeekExpire…` | OK-tested |
| 16.35 | Meta refuses the template (not approved) | FAILED `TEMPLATE_META_132001`; after they write, Try again sends it as text; again 409 `NOT_FAILED` | Not delivered, Try again | WIT `aTemplateMetaRefuses…` | OK-tested |
| 16.36 | Provider down or 429 | Retried 30 s, 2, 10, 30, 60 minutes later (each time asserted), then FAILED, `WHATSAPP_FAILED` once; the reply stays | Not delivered + Try again | WIT `aProviderDownOrRateLimiting…`, CWT `refusalsSayWhetherToTryAgain…` | OK-tested |
| 16.37 | A failed status from Meta (131026) | FAILED with the code, in the history | Not delivered | WIT `aFailedStatusFromMeta…` | OK-tested |
| 16.38 | Meta's 131047 (window closed meanwhile), twice | First: sent again (as the template when our clock says closed); second: FAILED (`window_requeues` = 1) | Not delivered | WIT `metasWindowClosedSendsTheTemplateOnce…` | OK-tested |
| 16.39 | A status that arrives before the send is recorded | Tried again 4 times, then dropped | — | WIT `aStatusThatArrivesBeforeTheSend…` | OK-tested |
| 16.40 | The owner types in the Business app on the number's open WhatsApp ticket | Recorded as "Owner, from the WhatsApp Business app", `whatsapp: true`, ticket WAITING | "Owner, from the WhatsApp Business app" | WIT `whatTheOwnerTypes…` | OK-tested |
| 16.41 | An echo on a ticket resolved 2 days ago; a sticker echo; an echo to an account whose ticket came from the app; an unrelated chat | Recorded, stays resolved; "[A sticker sent from the WhatsApp Business app]", nothing changes; not recorded; not recorded | — | WIT `theOwnersEchoesOnlyGoOnTheNumbersWhatsAppTicket…`, `whatTheOwnerTypes…` | OK-tested |
| 16.42 | An echo of our own API message | Not recorded | — | WIT `whatTheOwnerTypes…` | OK-tested |
| 16.43 | The account's phone changes after it wrote on WhatsApp | Queued, held and failed messages to the old number CANCELLED (`HelpdeskPhoneChange`); replies by email (`replyVia: EMAIL`); Try again 409 `RECIPIENT_CHANGED` | Reply box says "emailed to them" | WIT `aPhoneChangeCancels…`, `afterTheAccountsPhoneChanges…` | OK-tested |
| 16.44 | An account recovered onto a new phone (no listener is told) | The send job checks the account's phone before each send and cancels (`RECIPIENT_CHANGED`) | — | WIT `aPhoneChangeCancels…` (phone changed without the listener) | OK-tested |
| 16.45 | A recycled number: search by it after its owner moved | Only the current owner's tickets and that number's guest tickets | — | WIT `aRecycledNumberSearch…` | OK-tested |
| 16.46 | "STOP" (or ఆపు, रोकें…) | No ticket; the number opted out; waiting messages cancelled; a guest's reply 409 `WHATSAPP_OPTED_OUT`, `replyVia: null` | "Don't WhatsApp" on the ticket | WIT `stopMeansNoMoreWhatsApp…` | OK-tested |
| 16.47 | Support sets or clears "Don't WhatsApp" | `POST …/whatsapp/opt-out`; history entry | Switch on the ticket | WIT same | OK-tested |
| 16.48 | A guest asks to be forgotten | Number, name, subject, every message's words and files of that number's guest tickets removed; locked copy (`WHATSAPP_FORGOTTEN_ASKED`); numbers, dates, history stay; an account's ticket 400 `NOT_A_GUEST` | "Forget this number" | WIT `aNumberWithNoAccountIsForgotten…` | OK-tested |
| 16.49 | The account is deleted | Number forgotten on its tickets and that number's earlier guest tickets; waiting messages cancelled and blanked (locked copy); unhandled events dropped; opt-out removed | "Deleted account" | WIT `deletingTheAccountForgetsTheNumber…`, HIT `aDeletedAccountsTickets…` | OK-tested |
| 16.50 | An event already claimed when the account is deleted | Locked after the helpdesk locks and checked still waiting: makes nothing | — | WIT `anEventDroppedByAnAccountsDeletion…` | OK-tested |
| 16.51 | A burst of 100 messages from 100 numbers, 4 workers at once | 100 tickets with distinct numbers, 100 "Got it", sent once each | — | WIT `aBurstOfAHundredMessages…` | OK-tested |
| 16.52 | One number sends 35 messages in a row (same second for some) | Handled in the order written (timestamp, then arrival); past 30 an hour dropped | — | WIT `oneNumbersMessagesAreHandledInOrder…` | OK-tested |
| 16.53 | A flood past the cap with media | Dropped before the media is even looked up | — | WIT `aFloodPastTheCap…` | OK-tested |
| 16.54 | Events that keep failing | FAILED, kept 8 days; count for super admins; requeued by a super admin (support: 403) | Count and "Queue again" | WIT `eventsThatKeepFailing…` | OK-tested |
| 16.55 | Two backend copies handle the inbox and send | Claims one at a time under an advisory lock, one sender at a time; one sender job (lease) at 20 a second | — | WIT burst (4 workers, one copy) | OK-tested (one copy) / OK-untested (two copies) |
| 16.56 | Meta disconnects the number (PARTNER_REMOVED, ACCOUNT_OFFBOARDED; the 13-day rule) | WARN in the log; `GET /admin/tickets/whatsapp` `disconnectedAt`; cleared by the next message or PARTNER_ADDED | Banner "WhatsApp disconnected…" | WIT `metaDisconnectingTheNumber…` | OK-tested |
| 16.57 | A grievance or legal question arrives on WhatsApp | A ticket like any other; the "Got it" is the 24-hour acknowledgement (with their words quoted); due by created + 15 days | Due by | WIT `anUnknownNumber…`, `theGrievancePromise…` | OK-tested |
| 16.58 | Not resolved after 12 / 15 days | `DUE_SOON` / `OVERDUE` views and counts (a support person's own; a super admin's all); resolved: no longer due | Due soon / overdue filter and counts | WIT `theGrievancePromise…` | OK-tested |
| 16.59 | The "Got it" skipped (flood, opted out), cancelled (23 hours late) or not delivered; an email acknowledgement skipped | `notAcknowledged: true` | "Not acknowledged" | WIT `theGrievancePromise…` (not delivered) | OK-tested (not delivered) / OK-untested (skipped, late) |
| 16.60 | WhatsApp switched off with WhatsApp guest tickets open | `replyVia: null`; reply 409 `WHATSAPP_OFF` | "WhatsApp is switched off… call them" | code reading | OK-untested |
| 16.61 | INCONVENIENCE: a WhatsApp customer whose account has no verified email | Their ticket is in My requests, but the apps show My requests only after an email is verified (`HelpButton`) | Can't see it in the app (the reply reaches them on WhatsApp) | — | Decision (the planned in-app "Write to support" round) |
| 16.62 | Rolled back to this version after a newer one saved a ticket with a source it doesn't know (`EMAIL_MANUAL`) | Read as `EMAIL` with one WARN per unknown value; the list and the ticket open (200), no 500 | The ticket shows as an email ticket | HIT `aTicketWithASourceThisVersionDoesntKnow…`; `TicketStoreSourceTest` | OK-tested |
| 16.63 | Several emails due at the same moment (an acknowledgement and a reply queued together; a backlog after an outage) | One round of `TicketEmailJob` sends every one of them, first in, first out (next try, then `seq`, V109); none is left PENDING or claimed | — | HIT `oneRoundSendsEveryEmailDueAndLeavesNoneClaimed`, `emailsDueTogetherAreClaimedInTheOrderQueued`, `aReplyFromTheirNewVerifiedEmailJoinsAndOurAnswersGoThere` | OK-tested |
| 16.64 | A claim of n emails (the job asks for one at a time; another copy may claim at the same moment) | At most n are claimed: the ids are picked once in a `MATERIALIZED` CTE; two claimers at once get different emails (SKIP LOCKED), each attempt counted once; the job sends every email its claim returned | — | HIT `aClaimTakesNoMoreThanItsLimit`, `twoClaimersAtOnceGetDifferentEmails` | OK-tested |
| 16.65 | A copy of the backend dies mid-send (its claim left behind) | The email is left alone while the claim runs (2 minutes) and is sent after it ran out, both by the database's clock (`clock_timestamp()`), whatever clock the copy reads | Waiting, then sent | HIT `aClaimRunsOutByRealTimeWhateverTheAppsClockSays` | OK-tested |
| 16.66a | WhatsApp sends (`WhatsAppSendJob`): the claim | Picked once (CTE), at most n, runs out by the database's clock; per number the first in line only | — | HIT `aWhatsAppSendClaimTakesNoMoreThanItsLimitAndRunsOutByDatabaseTime`; WIT (every send test) | OK-tested |
| 16.66b | WhatsApp inbox events (`WhatsAppInbox`): the claim | One per sender, at most n; a sender's next waits while one is being handled and is taken once that claim ran out by the database's clock | — | HIT `anInboxClaimTakesOnePerSenderUpToItsLimit`, `anInboxSendersBlockLiftsByDatabaseTime`; WIT (every inbox test) | OK-tested |
| 16.66c | An inbox event marked handled (DONE, payload wiped) by a worker while another copy's claim waited for that row | The claim checks again on the row as committed (still PENDING, not claimed) and leaves it: never handled twice | — | HIT `anInboxEventMarkedDoneWhileTheClaimWaitedForItIsNotTakenAgain` | OK-tested |
| 16.66d | Two copies claiming WhatsApp sends at the same moment | Different rows (SKIP LOCKED in the CTE), at most n each, each attempt counted once | — | HIT `twoWhatsAppSendClaimersAtOnceGetDifferentMessages` | OK-tested |
| 16.67 | A database error while recording one claimed row (sent, failed, cancelled, handled) | Logged; the other rows of that claim still go; that row keeps its claim and is tried again when it runs out (an email sent but not recorded goes again with the same Resend idempotency key) | — | HIT `aDatabaseErrorOnOneEmailStillSendsTheOthers` (a real failing UPDATE); `ClaimedRowsTest` (row 2 of 3, for the email job, WhatsApp sends and the inbox) | OK-tested |
| 16.68 | A round stops on an Error (out of memory) with claimed rows not reached | Those rows are given back at once (`claimed_until = NULL`), not left until their claims run out | — | `ClaimedRowsTest` `anErrorOnTheSecond…GivesTheThirdBack` (×3) | OK-tested |
| 16.69 | An email whose send keeps stopping the backend (claimed 6 times, no outcome) | FAILED with `EMAIL_FAILED` in the ticket's history (once); `emailsFailed` counts it on the ticket screen; one claim short of it is still sent | The ticket's failed emails | HIT `anEmailThatKeptStoppingTheSenderIsGivenUpAndShownAsFailed`, `anEmailOneClaimShortOfTheCapIsStillSent` | OK-tested |
| 16.70 | A WhatsApp message whose send keeps stopping the backend (claimed 9 times: 6 tries, one more after 131047, 2 cut off) | FAILED (`NO_OUTCOME`) with `WHATSAPP_FAILED` in the ticket's history (once); `whatsapp.failed` counts it and the delivery shows not delivered with Try again, which starts its count again and sends it; a "Got it" given up leaves the ticket not acknowledged | Not delivered, Try again | WIT `aReplyThatKeptStoppingTheSenderIsGivenUpShownNotDeliveredAndTryAgainSendsIt` | OK-tested |
| 16.71 | A WhatsApp message at the cap, with another queued after it for the same number | Neither is claimed until the first is given up (the number's order is kept); then the next goes | — | HIT `aWhatsAppSendAtTheCapIsNotClaimedAndHoldsBackItsNumbersNext` | OK-tested |
| 16.72 | A WhatsApp event whose handling keeps stopping the backend (claimed 8 times: 6 counted tries, 2 cut off) | Given up before the next claim, in the same transaction (a later event of that sender never goes first): FAILED, logged, kept with its payload; counted for super admins; queuing them again starts the count again | The failed events count (super admins) | WIT `anInboxEventThatKeptStoppingTheWorkerIsGivenUpAndKept`; HIT `anInboxEventAtTheCapIsGivenUpAndKeptForASuperAdmin` | OK-tested |

## 17. New ticket by hand (V111–V113; extra to the automatic email tickets)

Checked on the branch `feat/email-to-manual-ticket` (on `feat/whatsapp-tickets`, on `main` `5a4fc16`). Tests: `HIT` =
`HelpdeskIntegrationTest`, `WIT` = `WhatsAppIntegrationTest` (WhatsApp on, a fake provider), `EAT` =
`EmailAddressTest`, `TET` = `TicketEmailsTest`, `FRT` = `FromEmailRulesTest`. The panel round (phone confirmation, "When it
came in", replies to our emails, the manual acknowledgement, edited resends) is included. The automatic email tickets
(the worker, `/helpdesk/inbound`) are unchanged: their rows are in the "Support tickets" sections and 15.9. The admin website's rows (the form, the reply box) are in its own
`docs/scenarios.md`.

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 17.1 | A field left out or wrong: no address, not one address ("a@b", "Name <a@b.c>", two @), a phone that isn't an Indian mobile, a blank name, a one-letter text, no `requestId`, no "When it came in", one 10 minutes ahead or over 7 days back | 400 `VALIDATION_FAILED` naming the field (`arrivedAt` for the time); nothing saved | The field's message | HIT `aTicketFromAnEmailIsCheckedFieldByField`, EAT, FRT `arrivedAtIsRequired…` | OK-tested |
| 17.2 | The address in capitals with spaces; "+91 98765 43210" or "098765 43210" | Kept trimmed in lower case; the phone as 10 digits (`requesterPhone` "+91 98765 43210") | — | HIT same, `aPhoneThatIsAnAccounts…` | OK-tested |
| 17.3 | Someone who isn't support (a field agent, a customer) | 404 / 403, as every ticket page | — | HIT `aTicketFromAnEmailIsChecked…` | OK-tested |
| 17.3a | A support person types their own account's phone and confirms it | 400 `OWN_TICKET` (it would go to someone else, out of their reach); nothing saved | The backend's words in the banner | HIT `aTicketFromAnEmailIsChecked…` | OK-tested |
| 17.4 | No phone | `EMAIL_MANUAL`, CLZ number, given to whoever made it, `replyVia: BY_HAND`, `notAcknowledged: true` (`ACK_BY_HAND`), `manualAck` in English: `text` for an email ("we've got your request", the number, "We'll resolve it by 27 November 2026", reply keeping the number in the subject) and `callText` for a call or letter (the same without "reply to this email"), Due by = arrival + 15 days, no email or WhatsApp sent | Both texts to copy and "I've sent the acknowledgement" | HIT `anEmailWithNoPhoneIsAnsweredByHand…`, TET `theManualAcknowledgement…`, `theAcknowledgementForACallOrALetter…` | OK-tested |
| 17.5 | Not resolved after 12 / 15 days | In `DUE_SOON` / `OVERDUE` | Due soon / Overdue | HIT same | OK-tested |
| 17.6 | Support replies to a BY_HAND ticket; then "I've sent the acknowledgement" (twice); someone it isn't given to | Kept on the ticket ("to send by hand"), WAITING, still `notAcknowledged` (a reply never clears it), nothing sent; with a file 400 `FILES_NEED_APP` / cleared once, `ACK_SENT_BY_HAND` once, the second 200 with nothing changed / 404 | "Kept here: send it yourself" | HIT same | OK-tested |
| 17.7 | A phone that is a live account's, **confirmed** as the sender's own (WhatsApp off) | Linked (`requesterId`, `matchedByWhatsApp: true`, `phoneConfirmed: true`), the account's name; in their My requests with its words; `replyVia: APP`; the reply in the app with a push, never emailed; their own new-ticket limit untouched | "Matched by the phone number only" | HIT `aPhoneThatIsAnAccounts…`, `aTypedPhoneThatIsntConfirmed…` | OK-tested |
| 17.8 | A phone that is nobody's (WhatsApp off) | No account, the phone shown and searchable; `BY_HAND` | — | HIT `aPhoneThatIsAnAccounts…` | OK-tested |
| 17.8a | An account's phone typed from someone else's email, **not confirmed** (the default) | Not linked (`requesterId` null, `phoneConfirmed: false`, no profile), not in that account's My requests (404), the reply kept here, no push, nothing emailed | "Not confirmed as theirs" by the phone | HIT `aTypedPhoneThatIsntConfirmed…` | OK-tested |
| 17.8b | Not confirmed, WhatsApp on: an account's number / a number with no account | No "Got it", `BY_HAND`, nothing sent. A WhatsApp from that number never joins it by the number alone (the lookups take only `WHATSAPP` or confirmed tickets): the account's message opens its own ticket, the guest's too; only a message naming its CLZ number joins it (the number then wrote in itself), and then `replyVia` becomes `WHATSAPP`. The owner's Business-app echoes never land on it | — | WIT `aPhoneNotConfirmedGetsNothing…` | OK-tested |
| 17.9 | A confirmed phone that can get WhatsApp (on, not opted out) | `replyVia: WHATSAPP`; the "Got it" queued, never quoting the email's words, subject or address (also for a linked account) | "On WhatsApp" | WIT `aTicketFromAnEmailWithAPhone…`, `aConfirmedAccountsGotItNeverQuotesTheEmail` | OK-tested |
| 17.10 | …the window is closed (they never wrote) | The template first; the "Got it" HELD, not cancelled after 23 hours; a reply waits with it (no second template); Show reply sends both in order | "Waiting for them to tap Show reply" | WIT same | OK-tested |
| 17.11 | …they answer on WhatsApp (a confirmed phone; an unconfirmed one only by naming the CLZ number, 17.8b) | Joins this ticket (no new one); the next reply goes on WhatsApp | — | WIT same | OK-tested |
| 17.12 | …no template set | The "Got it" HELD, `WHATSAPP_HELD`, `notAcknowledged: true` | "Not acknowledged" | WIT `withoutATemplateTheGotItWaits…` | OK-tested |
| 17.13 | An account's phone (WhatsApp on) | The "Got it" in the account's language (Telugu) | — | WIT `anAccountsPhoneGetsTheGotIt…` | OK-tested |
| 17.14 | A number that wrote STOP | No "Got it", not acknowledged; no account: `BY_HAND` | "Don't WhatsApp" shown | WIT same | OK-tested |
| 17.15 | Meta's 131047 on that "Got it" | Re-queued once as for a reply (the template) | — | code reading (`whatsAppStatus`) | OK-untested |
| 17.16 | Attachments: a photo and a PDF uploaded by support | On the ticket's first message; the account sees them in My requests | Files on the message | HIT `theEmailsAttachmentsGoWithItsMessage…` | OK-tested |
| 17.17 | A file sent already / someone else's upload | 409 `FILE_ALREADY_SENT` / 400 `FILE_NOT_FOUND`; nothing half-made | The file's message | HIT same | OK-tested |
| 17.18 | The same form sent twice (double tap, retry after a lost answer) / the same `requestId` with an edited text, subject, phone or arrival time | 201 then 200 with the same ticket / 409 `REQUEST_REUSED` naming CLZ-1001; no second ticket | Opens the same ticket / the backend's words | HIT `theSameFormSentTwiceIsOneTicket…`, FRT `theFingerprintChanges…` | OK-tested |
| 17.19 | That form's id from another support person | 404 (not theirs to see) | — | HIT same | OK-tested |
| 17.20 | Many at once: a double tap ×4 at the same moment, two people making 20 together | One ticket for the tap; 20 tickets, distinct numbers, each with whoever made it | — | HIT same | OK-tested |
| 17.21 | An app sends `app: EMAIL`, `EMAIL_MANUAL` or `WHATSAPP` | 400 `VALIDATION_FAILED`; nothing saved | — | HIT `theAppsCantMakeATicketOfAnotherSource` | OK-tested |
| 17.22 | A ticket that came by email (the worker), no account / an account's | As before this round: `replyVia: EMAIL` to the address it came from / to the verified email; the reply emailed with "reply to this email"; files to an address with no account 400 `FILES_NEED_APP` ("They wrote by email and have no Clozest account…") | The "sender not proven" and "wrote by email" banners as before | HIT `theSupportPersonReplies…`, `supportSendsAFile…`, the email intake's tests (as on #97) | OK-tested |
| 17.23 | An old unproven email on an account's ticket / from an address they gave up | Still never in their app / shown as "Someone else…" | — | HIT `anEmailWeCouldNotProve…`, `anEmailFromAnAddressTheyGaveUp…` | OK-tested |
| 17.24 | Our emails (acknowledgement, reply, resolved) to an account or to an emailed ticket | Say "reply to this email" (keep the number in the subject), in all six languages, as before | — | TET, HIT `ourEmailsAreInTheLanguage…`, `theSupportPersonReplies…` | OK-tested |
| 17.25 | A ticket with a phone and no account is forgotten on request / its number was only typed in and never confirmed | The phone, name, address, subject and words go (locked copy) / left alone by "Forget this number" and by deleting the account with that phone (the number may be someone else's) | "Forget this number" | WIT `aNumberWithNoAccountIsForgotten…`, `forgettingANumberLeavesATicketWhereThatNumberWasOnlyTypedIn…`, `deletingAnAccountLeavesATicket…` | OK-tested |
| 17.26 | A ticket with only an address: the person asks to be forgotten | No button; the README runbook (SQL in Neon, then the original emails deleted in the inbox) | — | — | OK-untested (runbook; a "forget" action is a later decision) |
| 17.27 | Someone emails support@ after this round is deployed | A ticket by itself, as before (the worker, its routing rule and `HELPDESK_INBOUND_SECRET` unchanged); its copy in the company inbox (`GMAIL_COPY`) | — | HIT the email intake's tests; worker `node --test` in CI | OK-tested (the copy's address: a Cloudflare setting) |
| 17.28 | INCONVENIENCE: a complaint by phone, letter or in person is typed in by hand | Every field typed or pasted; a letter's photo uploaded | — | — | Decision (no other way for these; emails come in by themselves) |
| 17.29 | "When it came in" 6 days back / 3 minutes ahead (a fast browser clock) | `createdAt` and the first message at the arrival; Due by = arrival + 15 days; history "Made by hand (it came in 6 Nov 2026, 12:00)" / read as now | "Came in …" on the ticket | HIT `emailArrivedAtIsTheTicketsStart…` | OK-tested |
| 17.30 | A pasted email about CLZ-1001 (from the company inbox) from the address on the ticket (any case), the ticket resolved | `POST /{id}/from-email`: an incoming message (`IN`) starting "(Pasted by support from an email: sender not proven)", no author, `senderVerified: false`, never in their app; the ticket OPEN again, `EMAIL_ADDED` "… pasted by …: sender not proven"; the same again within 10 minutes: once | The message with "· sender not proven" | HIT `anEmailAboutATicketIsAdded…` | OK-tested |
| 17.31 | …from another address | Support's note (`NOTE`, "Email from … (not the address on this ticket), arrived …"), author the support person, never in their app, `lastIncomingSeq` unchanged | "Internal note" | HIT same | OK-tested |
| 17.32 | …a bad address / someone it isn't given to | 400 `VALIDATION_FAILED` / 404 | — | HIT same | OK-tested |
| 17.33 | Rolled back to the WhatsApp round (#97) after manual tickets and notes exist | Read as `EMAIL` (one WARN), no 500, and its replies would be emailed to the typed address as for an emailed ticket; a note shows there as incoming on the admin website only (never in the app) | — | HIT `aTicketWithASourceThisVersionDoesntKnow…` (on #97 and here), `TicketStoreSourceTest` | OK-tested (the source) / OK-untested (the note on #97, code reading) |
| 17.34 | They answer, by email to support@, the acknowledgement support sent by hand, with `[CLZ-1001]` in the subject, from the address on the ticket (any case) | Comes in by the worker and joins the ticket (`ADDED`, no second ticket); still `BY_HAND`; nothing emailed back | Their message on the ticket | HIT `anEmailNamingATicketMadeByHandJoinsIt…` | OK-tested |
| 17.35 | A complaint by phone or letter from someone with no email address: a phone alone / not confirmed / confirmed as an account's / neither | 201 with no address / `BY_HAND` (support calls them), nothing emailed / linked, `APP` / 400 `VALIDATION_FAILED` (`email`: "…or their mobile number (at least one)") | The call-them banner / as with an address | HIT `aPhoneAloneIsEnoughForACallOrALetter…`, FRT `theFingerprintChanges…` | OK-tested |

## 18. Customers and walk-ins' phone numbers (V118–V119; partner app "Customers")

Checked on `feat/salon-customers` (on `main` `1251c62`). Tests: `CIT` = `SalonCustomersIntegrationTest`, `SCT` =
`SalonCustomersTest`. Rules (Premanshu didn't object; defaults): Regular = 3+ completed visits here; New = first visit
in the last 30 days; Haven't come lately (`AWAY`) = longer since the last visit than the shortest come-back interval of
their 2 usual services (`return_after_days`, 0 ignored), else 60 days. Visits = COMPLETED appointments only.

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 18.1 | The owner opens Customers | `GET /salon/customers`: latest visit first, 30 a page, `counts {all, regular, newCustomer, away}`, `unnamedWalkInVisits`, `next` | The list, "N customers", chips | CIT `customersAreGrouped…` | OK-tested |
| 18.2 | A helper / a barber / another salon's owner / signed out | 200 / 403 `NOT_ALLOWED` (as History and Ratings) / 404 `CUSTOMER_NOT_FOUND` for this salon's id, his own list empty / 401 | Barbers have no Salon tab | CIT `onlyTheSalonsOwnerAndHelpers…` | OK-tested |
| 18.3 | No-shows, cancellations, breaks, another salon's visits | Not counted, not shown | — | CIT `customersAreGrouped…` | OK-tested |
| 18.4 | A walk-in typed "Raju", " raju ", "RAJU" | One customer (trimmed, case ignored); the latest typed name shown; two different Rajus look like one (said in the PR) | One row | CIT same | OK-tested |
| 18.5 | A walk-in with a number, typed with different names | One customer by the number; the latest name; the number shown | Row with the number | CIT same, `aWalkInByNameOrNumber…` | OK-tested |
| 18.6 | The same name once with a number and once without | Two customers (the number groups apart) | Two rows | CIT `aWalkInByNameOrNumber…` | OK-tested (INCONVENIENCE noted: the owner may see "Raju" twice) |
| 18.7 | Walk-ins with neither a name nor a number | Only `unnamedWalkInVisits` | "Walk-ins without a name: N visits" | CIT same | OK-tested |
| 18.8 | (was: an online customer's number with the setting off) | Removed with `CUSTOMERS_SHOW_PHONES`: see 18.9. The partner app's "Phone numbers aren't shown here." line no longer appears for online customers with a number | — | — | N/A |
| 18.9 | An online customer on the list (no `CUSTOMERS_SHOW_PHONES` since 17 Dec 2026) | The owner: their number in `phone`; a helper: `phone` null (walk-ins' typed numbers still shown, 18.x); a barber: 403 `NOT_ALLOWED` (security review of #111, decided) | The number with Call (owner) | SCT `theOwnerSeesAnOnlineCustomersNumberAndAWalkIns`, `aHelperSeesAWalkInsTypedNumberButNoOnlineCustomersNumber`; CIT `anOnlineCustomersNumberIsForTheOwnerOnlyWhileHelpersSeeWalkInsTypedNumbers`, `customersAreGroupedCountedAndFilteredWithEveryonesPhone` | OK-tested; the agreement, policies and booking-screen line must ship in the same release |
| 18.10 | A customer deleted their account | `name: null`, `phone: null`, visits kept | "Customer" | CIT `aDeletedAccount…` | OK-tested |
| 18.11 | Filters Regular / New / Haven't come lately; a regular who hasn't come lately is in both | Each list and count; a day later someone passes 60 days | Chip lists | CIT same | OK-tested |
| 18.12 | Search "  RED " / a name that matches nobody / 61 characters | Part of the name, any case, counts follow / empty, counts 0 / 400 `VALIDATION_FAILED` | Rows / "No customer named …" / — (the field stops at 60) | CIT same | OK-tested |
| 18.13 | More than one page; two customers whose last visit is the same moment, at places 30 and 31 (older than the rest, so across the page end); exactly 30 | Keyset (`afterAt`, `afterId`): one of the tie on each page, no gaps or repeats; exactly 30: `next: null` | Show more | CIT `theListIsPaged…` | OK-tested |
| 18.14 | Half a cursor / a filter that doesn't exist | 400 | — | CIT same, `customersAreGrouped…` | OK-tested |
| 18.15 | A customer's visits, 32 of them | `GET /salon/customers/{id}/visits`: newest first, services as booked, the barber's name, 30 a page; `customer` on the first page only | Detail with Show more | CIT `aCustomersVisits…` | OK-tested |
| 18.16 | An id that is a no-show, an unnamed walk-in or random | 404 `CUSTOMER_NOT_FOUND` for each | "No visits to show for this customer now." | CIT `onlyTheSalonsOwner…` (all three) | OK-tested |
| 18.17 | Many at once: one person 61 times a minute (typing fast, many tabs) | 429 `TOO_MANY_REQUESTS` "Too many customer pages at once. Wait a few seconds and try again." with `Retry-After` 1 to 60 | The app's words for it with Try again | CIT `aBurstOfReads…` | OK-tested |
| 18.18 | A whole city at 6 pm | Each call one statement on the read copy over one salon's completed visits (ix_appointments_shop_completed, index-only; services by their key inside the scan). Measured warm on Postgres 16 with 1.5 M other visits, 1.6 M service rows and 500,000 other walk-in numbers: list 7 ms (1,500 visits) to 0.5–1.0 s (60,000; depends on the plan); one walk-in by number 0.5 ms, their visits 0.3 ms; online customer 0.4 ms; walk-in by name 6 ms. Nothing written, no locks; the app debounces search and doesn't poll; at most 3 lists at once per server (18.30) | — | measured by hand (CustomerStore comment) | OK-untested in CI |
| 18.19 | The read copy is behind by a second | A visit that ended a moment ago may come a second later | — | ReadCopy | N/A |
| 18.20 | A walk-in with "+91 98480 12345" and the WhatsApp tick | Stored as 9848012345 (the same 10-digit form as `users.phone`, so a later sign-up with that number can be joined: not built), `whatsapp_ok` with the time and who ticked it; not on the day board's answer | The walk-in form | CIT `aWalkInKeepsTheNumber…`, SCT | OK-tested |
| 18.21 | A number without the tick / no number | `whatsapp_ok: false`, no time / no row | — | CIT same | OK-tested |
| 18.22 | "12345", a landline, the tick without a number | 400 `INVALID_PHONE` (the message never repeats the number) / 400 `VALIDATION_FAILED` (`whatsappOk`); nothing added | The field's message | CIT `aWrongNumberOr…`, SCT | OK-tested |
| 18.23 | The same walk-in sent twice (lost answer) | The same walk-in, one number row | — | CIT `theSameWalkInSentTwice…` | OK-tested |
| 18.24 | The salon closes for good (ShopRetirement) | The walk-ins' numbers and WhatsApp yeses to the locked copy, then deleted | — | CIT `aClosedSalonsWalkInNumbers…` | OK-tested |
| 18.25 | A walk-in customer asks the salon or us to forget their number | No button yet: support raises it and an engineer runs the README runbook (one transaction: find the salon, see the rows, DELETE … RETURNING, check the count, COMMIT); across all salons and from a closed salon's locked copy: open; Neon's restore history keeps it until that ages out | — | — | GAP (manual runbook; the button and across-salons removal are open) |
| 18.26 | A walk-in says no to WhatsApp later | No way to take the tick back in this round (nothing is sent yet) | — | — | GAP (needed before any WhatsApp sending) |
| 18.27 | An older partner app (no phone field) | Sends no `phone`: as before | — | the 4-field `WalkIn` | OK-tested |
| 18.28 | The new partner app against the old backend | `phone`/`whatsappOk` are unknown fields: 400 `UNKNOWN_FIELD`; Customers 404 | — | — | N/A (backend goes live first) |
| 18.29 | Phone numbers in logs and analytics | Never in an error message (tested); a refused write logs only the SQL state and the database's first line, never "Failing row contains" (tested); never in a URL (ids are visit ids) and not in analytics events (ActivityFilter records paths only) | — | CIT `aWrongNumberOr…`, GlobalExceptionHandlerTest `aRefusedWrite…`; URL and analytics by code reading | OK-tested (messages, refused writes) / OK-untested (URL, analytics: read) |
| 18.30 | Many at once: a burst of lists of very big salons on one server | At most 3 lists run at once per server (`SALON_CUSTOMER_LISTS_AT_ONCE`); one more is 503 `SERVICE_BUSY` "We're having a short problem. Try again in a few seconds." with `Retry-After: 2`, at once (no waiting for a connection) | The app waits out Retry-After and tries again (client.ts, SERVICE_BUSY); never a sign-out | SCT `aBurstOfListsOnOneServer…` | OK-tested |
| 18.31 | Paging while a customer completes a visit (their last visit moves above the cursor) | They are not on the later pages of this load (keyset); accepted | A reload, or coming back after a minute (refetch), shows them at the top | — | Accepted (by design) |
| 18.32 | The WhatsApp yes for a number: yes at one walk-in, the tick left out at a later one (yes kept), taken off at the next (no), yes again; a "no" row deleted (cancel or purge) | Only the latest row for (salon, number) counts (`CustomerStore.whatsAppYes`, as the leads' consent: 12.33); a walk-in without `whatsappOk` copies the latest row, `false` is a no; another salon's yes never counts. Deleting a row whose tick was no first turns that salon's older yes rows for the number into no (a no counts as taking the yes back; the privacy side wins), so a delete never brings an older yes back; deleting a yes leaves older rows as they were | — | CIT `onlyTheLatestWalkInWithANumber…`, `deletingANoNeverBringsBackAnOlderYes` | OK-tested |
| 18.33 | A walk-in with a number is cancelled by the salon | Its number row is deleted in the same transaction | — | CIT `aCancelledWalkInTakesItsNumber…` | OK-tested |
| 18.34 | A walk-in with a number ends without becoming a visit: a no-show, or cancelled (a no-show undone closes it as cancelled) | Hourly WalkInContactPurgeJob deletes it once its day is over (status NO_SHOW, CANCELLED_BY_SALON or CANCELLED_BY_CUSTOMER, started before today in India), 1,000 a slice by primary key; a completed one, today's, and one still in the chair past midnight (it will be completed) stay. Limitation: it looks only at rows added in the last 3 days (LOOK_BACK), so a walk-in closed more than 3 days after it was added keeps its number (rare: walk-ins are for the day they're added) | — | CIT `numbersOfWalkInsThatNeverBecame…`, `aWalkInStillInTheChairPastMidnight…` | OK-tested |
| 18.35 | The same Idempotency-Key again with another number, a yes not given before, or no number | 409 `IDEMPOTENCY_KEY_REUSED`, nothing changed (the recorded number and yes stay as they were) | The backend's words | CIT `theSameKeyWithAnotherNumber…` | OK-tested |
| 18.36 | The rules at their edges: Haircut (21) + Beard trim (7), last visit 10 days ago; no interval, 60 days ± 1 hour; first visit 29 d 23 h / 30 d 1 h ago | Away (the shortest, 7, counts); away / not; new / not | Chips | CIT `theShortestComeBackInterval…` | OK-tested |
| 18.37 | A walk-in (by number) later signs up and books on Clozest with the same number | Two customers: the account and the number (the numbers are stored in the same form as `users.phone`, so joining is possible later) | Two rows | — | Decision (joining not built) |
| 18.38 | (was: `CUSTOMERS_SHOW_PHONES` off) | Removed with the switch: online numbers are always read for the salon's list | — | — | N/A |

## 19. Dashboard and the salon's plan (V120; partner app "Dashboard"; always on, no switch since 17 Dec 2026)

Checked on `feat/salon-dashboard` (stacked on `feat/salon-customers`). Tests: `DIT` = `SalonDashboardIntegrationTest`, `DT` = `SalonDashboardTest`, `BHT` = `BusyHoursTest`. Rows 19.1 to 19.32 are the design's 32 scenarios
(round 2b, Riya and Fatima); 19.33 on are the backend's own. Screens: the partner app's scenario rows D1 on.

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 19.1 | Go back in time on Visits | `week=` a Monday, 12 weeks back or the week of approval if nearer (`visits.earliestWeek`); past weeks have no `booked` | ‹ › on Visits | DIT `anEarlierWeekAndWhereThePagerStops`, DT `theWeekIsAMonday…` | OK-tested |
| 19.2 | Go back on Busy hours | No: always the last 4 open days of each weekday | "in the last 4 weeks" | DIT `busyHoursCount…` | OK-tested |
| 19.3 | Go back on Your customers / Due / Who comes back | No: customers and due are "now"; who comes back has 3 months | — | DIT Grow tests | OK-tested |
| 19.4 | Go back on Recorded income | 6 months in one answer, no arrows | — | DIT `recordedIncome…` | OK-tested |
| 19.5 | Last month on Best services / Each barber | `month=` this month or up to 5 back; others 400 | One month bar | DIT `bestServicesAndEachBarber…`, DT `theMonthIs…` | OK-tested |
| 19.6 | Tap a day on Visits | Each day carries its `date` | Opens Today on that day | partner D-rows | OK-tested (partner) |
| 19.7 | One barber vs everyone on Visits / Busy hours | Everyone only (recommended: Pro's Each barber covers it) | — | — | Decision |
| 19.8 | This month vs last | `income.lastMonthByNowPaise`; services and barbers by `month=` | Sentence | DIT `recordedIncome…` | OK-tested |
| 19.9 | Monday morning | This week is from that Monday; booked from now to Sunday's end | "N visits so far…" | DT `mondayMorningIsThisWeeksFirstDay` | OK-tested |
| 19.10 | The 1st of a month | Income compared with last month's 1st up to the same clock time; services and barbers `ready: false` | Wait text, ‹ for last month | DT `theFirstOfAMonthComparesWithLastMonthsFirstAtTheSameTime`, DIT `bestServices…` (November not ready) | OK-tested |
| 19.11 | 31st vs a 30-day month | Capped at last month's end (31 Mar compares with all of February) | — | DT `lastMonthByThisDayIsCappedAtItsEnd` | OK-tested |
| 19.12 | Midnight | Everything on India dates; the kept core is per India day, so Due runs from the new day at once; `readAt` | "Updated …" | DT `crossingMidnightInIndiaReadsDueFromTheNewDay`, DIT `aVisitNearMidnightInIndia…` | OK-tested |
| 19.13 | Closed on Sundays | Busy: the Sunday row all null; Visits: this week's Sunday `closed`; a past week's Sunday shows its visits as they were (the weekly hours keep no history) | Hatched "Closed"; "—" this week | DIT `thisWeeksVisits…`, `aPastWeekIsNeverClosedByTodaysWeeklyOff`, BHT `columnsRun…` | OK-tested |
| 19.14 | A holiday week | Visits: the day `closed`. Busy: each weekday's last 4 open days, up to 8 weeks back, so a closed Tuesday is never an empty Tuesday | "—" | DIT `busyHoursCountEachWeekdaysLastFourOpenDays…` (closed 8 Dec skipped, 10 Nov counted) | OK-tested |
| 19.15 | A barber on leave for a week | Counted as it was (fewer visits) | — | — | OK-untested (true numbers, nothing special) |
| 19.16 | A new barber mid-month | `barbers[].from` = the day he was added | "from 10 Dec" | DIT `bestServices…` (Imran) | OK-tested |
| 19.17 | A barber removed | Stays for the months he worked | His row | DIT `bestServices…` (Suresh) | OK-tested |
| 19.18 | A visit given to another barber | Counts for `appointments.staff_id`, the barber it ended with | — | — | OK-untested (by design) |
| 19.19 | A day with only walk-ins | Counted in visits, busy, income, services; in customers only with a name or number | — | DIT `thisWeeksVisits…`, `yourCustomers…` (the unnamed walk-in) | OK-tested |
| 19.20 | The salon never taps Start | Those become no-shows and count nowhere | "done in the app" | DIT `thisWeeksVisits…` (NO_SHOW not counted) | OK-tested |
| 19.21 | A booking moved to another day | It moves with it (this week is read fresh) | Booked bars change | DIT `thisWeekIsReadFresh…` | OK-tested |
| 19.22 | A booking cancelled | It leaves `booked` | — | DIT `thisWeeksVisits…` (cancelled not counted) | OK-tested |
| 19.23 | A service's price changed or renamed | Income keeps the booked price; services show the name now | — | DIT `bestServices…` (renamed) | OK-tested |
| 19.24 | A service switched off | Still listed for the months it was done | — | DIT `bestServices…` (Shave) | OK-tested |
| 19.25 | Weeks before approval | `beforeApproval` days; `week=` before the week of approval is 400 | "—" | DIT `anEarlierWeek…` | OK-tested |
| 19.26 | Offline, then ‹ | (no call) | The usual offline message; the kept graphs stay | partner D-rows | OK-tested (partner) |
| 19.27 | The plan changed to a lower one | Only the plan's sections are sent (others null), at once even inside the 5 minutes (the plan is in the kept core's key) | Previews of the rest | DT `theDefaultPlanSendsOnlyItsSections…`, `aLowerPlanOnAWarmCacheDropsTheHigherSectionsAtOnce` | OK-tested |
| 19.28 | A helper or barber | `/status` `enabled: false`; the dashboard 403 `NOT_ALLOWED` | No tab | DIT `onlyTheOwnerHas…`, DT `onlyTheOwner…` | OK-tested |
| 19.29 | A walk-in added while the Dashboard is open | This week's Visits read on every call; the rest kept 5 minutes | Re-read on Today's change signal, at most every 30 s | DIT `thisWeekIsReadFresh…`, DT `thisWeeksVisitsAreReadEveryTime…` | OK-tested |
| 19.30 | Tap a future day this week | Its `date` (not closed, not before approval) | Today on that day | partner D-rows | OK-tested (partner) |
| 19.31 | 130% text in Tamil at 360 px | — | Tab labels wrap, 4 px apart | partner D-rows | OK-tested (partner) |
| 19.32 | A barber added mid-month | As 19.16 | "Suresh · 31 visits · from 10 Dec" | DIT `bestServices…` | OK-tested |
| 19.33 | The default settings (no switch any more) | The owner's `/status` `{enabled: true, plan}`; the Dashboard answers | The tab | over HTTP: SalonCustomersIntegrationTest `theDashboardIsOnByDefaultOverHttp` | OK-tested |
| 19.34 | A salon without a subscription yet (not approved) and no plan row | START: visits and busy only (an approved salon has its subscription's plan: 20.34) | "More graphs" lists Grow and Pro | DIT `theDefaultPlanSends…`, DT `withoutAPlanStart…` | OK-tested |
| 19.35 | A week that isn't a Monday, in the future, before the furthest week, or not a date; a month out of range | 400 `VALIDATION_FAILED` naming `week` / `month`, checked before anything is read or cached (only "before the week of approval" reads the approval day) | (the app only sends valid ones) | DIT, DT, DT `aWeekOrMonthOutOfRangeReadsAndCachesNothing` | OK-tested |
| 19.36 | A salon with nothing yet, then its first booking | `hasAny` false, then true at once (this week is fresh) | Empty state, then the graphs | DIT `aSalonWithNothingYet…`, DT `aFirstVisitThisWeek…` | OK-tested |
| 19.37 | Many owners at once on one server | Two bulkheads: at most 2 core reads at once (`DASHBOARD_HEAVY_READS_AT_ONCE`) and 5 light ones (this week, past weeks, month: `DASHBOARD_LIGHT_READS_AT_ONCE`), else 503 `SERVICE_BUSY`, `Retry-After: 2`; two for the same salon share one read; a salon whose core is cached reads this week while every heavy permit is held | The app waits it out | DT `aBurstOnOneServer…` (heavy), `theLightPoolHoldsFiveReadsAtOnce`, `thisWeekIsReadWhileEveryHeavyPermitIsHeld` | OK-tested |
| 19.38 | 61 reads in a minute | 429 `TOO_MANY_REQUESTS` with `Retry-After` | — | DIT, DT | OK-tested |
| 19.39 | Busy hours before 4 weeks since approval or 100 visits | `ready: false`, `visits` = the visits on the days counted (never before approval) | `dash.waitBusy` | DIT `busyHoursWait…` | OK-tested |
| 19.40 | Due: the reminder's own day; already booked; a walk-in kept for later by number; reminders off | Due on the visit's end date + its shortest interval; left out; left out; listed without "Gets Clozest's reminder" | Due card | DIT `dueThisWeek…` | OK-tested |
| 19.41 | Who comes back at exactly 60 days and at 61 | Back / not back; a month shows once its last day + 60 days has passed | Rows "3 of 4" | DIT `whoComesBack…` | OK-tested |
| 19.42 | Every active service still on 14 days | `default14: true` (Grow and Pro) | The 14-day line on Your customers | DIT `theFourteenDayLine…` | OK-tested |
| 19.43 | Load: a salon with 60,000 visits | Busy 8 weeks: index-only scan; income 6 months 55 ms warm; services a month 4 ms (each visit's services by key) | — | Measured locally (README) | OK-untested in CI (measured) |
| 19.44 | A visit at 11:50 PM or 12:10 AM India time | On its India day and month (Visits, income) | — | DIT `aVisitNearMidnightInIndiaCountsOnItsIndiaDayAndMonth` | OK-tested |
| 19.45 | A week across the new year (28 Dec–3 Jan) | One week; this week with booked, then a past week without; months Dec and Jan | "28 Dec–3 Jan" | DIT `aWeekAcrossTheNewYear` | OK-tested |
| 19.46 | A visit booked in an offer's hours | Income at the offer price saved with it (`appointment_services.price_paise`), not the list price | — | DIT `anOfferPricedVisitCountsAtItsOfferPrice` | OK-tested |
| 19.47 | Two salons' owners one after the other within 5 minutes | Each answer is that salon's own (cache keys hold the salon) | — | DIT `twoSalonsReadWithinFiveMinutesEachGetTheirOwnNumbers` | OK-tested |
| 19.48 | Due: who gets Clozest's reminder | Only the count (`due.auto`); no item says who, so nobody learns a customer turned reminders off | "N of them get Clozest's reminder…" | DIT `dueThisWeek…` | OK-tested |
| 19.49 | Due: "N more" | `GET /salon/customers?filter=DUE`: the same people as the card (same rule, days and "still to come"), latest visit first, paged and searched as the chips, `counts.due`; the other lists' answers unchanged (no `due`) | Customers on the due people | DIT `dueThisWeek…` | OK-tested |
| 19.50 | Due: a customer in the chair right now | Not due (IN_SERVICE counts as still to come, even past its planned end); not on the DUE list either | Not listed | DIT `dueThisWeek…` (Hari) | OK-tested |
| 19.51 | Due: a booking left CONFIRMED after its time (never marked) | Not "still to come": that customer is still due (card and DUE list) | Listed | DIT `aStaleConfirmedBookingDoesNotHideACustomerWhoIsDue` | OK-tested |
| 19.52 | Due: more than one page on the DUE list | 30 a page by (last visit, id), `next`, the 31st on page 2, none twice; `counts.due` the whole count | Show more | DIT `theDueListIsPagedLikeTheChips` | OK-tested |
| 19.53 | Due: tap a person | Each item has `id`, their id on Customers (first completed visit), which opens their page | CustomerDetail, Back to the Dashboard | DIT `dueThisWeek…` (ids match the DUE list, their visits answer 200) | OK-tested |
| 19.54 | Due: "the next 7 days" | Today and the 6 days after (7 in all, `CustomerFilter.DUE_DAYS`); the words say "next 7 days" counting today | "Due in the next 7 days" | DIT `dueThisWeek…` (the 22nd is the last day, the 23rd too late) | OK-tested |
| 19.55 | Due: a walk-in known by number with no name typed last time | Named as on Customers (the latest name typed) | "Ramu" | DIT `aWalkInIsNamedOnDueAsOnCustomers` | OK-tested |

## 20. The three plans: Start ₹499, Grow ₹999, Pro ₹1999 (V121; always on, no switch since 17 Dec 2026)

Checked on `feat/salon-plans` (stacked on `feat/salon-dashboard`, #108). Design: partner `design/plans` (`1a21afa`),
`design/plans/spec.md` sections 2, 5, 6 (rows 1 to 52) and 7. Tests: `PCIT` = `PlanChangeIntegrationTest` (fake
Razorpay), `PPIT` = `PlayPlansIntegrationTest` (fake Google Play), `SIT` = `SubscriptionIntegrationTest`, `PQT` = `PlanQuoteTest`, `PRT` = `PlanRulesTest`, `GLT` = `GooglePlayLineItemsTest`. "Spec n" names the
design's scenario row. Screens are the partner app's (not built yet: the app work comes after), so every verdict here
is about the backend's answer.

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 20.1 | The plans are always on (no `PLANS_ENABLED`, no single ₹500 plan) | View `plans` with the three prices, `pricePerMonth` the salon's plan's (999 in the trial); the plan picked at checkout is the one sold; `?app=play` remembered | Plans | SIT `thePlansAreAlwaysOn…`, the rest of SIT and `InAppSubscriptionIntegrationTest` (on Grow) | OK-tested |
| 20.2 | A plan whose Razorpay plan id (or Play product) isn't set | Not in `plans.prices` / `inAppProducts`; checkout or change to it 409 `PLAN_NOT_OFFERED`; nothing fails | Not offered | PCIT config (all three set); `PlanCatalog.offered` | OK-untested (missing-id path) |
| 20.3 | Spec 1: before approval | `state: NONE`, `plans.plan` START, prices from ₹499 (`pricePerMonth` = the cheapest) | Plans to read | `SubscriptionService.view` (row null) | OK-untested |
| 20.4 | Spec 2, 3: in the trial | `plans.plan` GROW (trial plan), `changeBlocked: PLAN_CHANGE_NEEDS_AUTOPAY`; checkout `{plan}` makes the subscription on that plan's Razorpay plan, first charge the trial's end; the same pick within the hour reopens it; another pick cancels it and makes a new one | Radios, Grow preselected | PCIT `theTrialIsGrowAndSettingUpAutoPayPicks…` | OK-tested |
| 20.5 | Spec 3, 42: trial with AutoPay set for Start | Grow until the trial ends (`plan` GROW, `scheduledPlan` START from the trial's end), then Start | "From … Start" | PRT `theTrialGivesGrowWhicheverPlan…`; view `scheduledPlan` | OK-tested (rule) |
| 20.6 | Spec 14, 16: change in the trial with AutoPay set | `kind: TRIAL`, nothing to pay, new AutoPay from the trial's end; the old one cancelled once the new one is authenticated | Nothing to pay now | Same code path as 20.10 | OK-untested (trial variant) |
| 20.7 | Spec 5: trial ends unpaid (website) | Start's features in the grace, data kept; any plan can be paid | Grace banner | PRT `anUnpaidTrialDropsToStart…` | OK-tested |
| 20.8 | Spec 5, D7: trial ends unpaid, Play Store app | Grow through the 3-day grace (the app sent `?app=play`: `play_app_seen_at`), Start after | Screen 05 | PRT `…PlayStoreAppKeepsGrowThroughTheGrace`, PPIT `theAppIsToldEachPlansProduct…` | OK-tested |
| 20.9 | Spec 6: unpaid after the grace | Start, hidden while payments are set up (`enforced` true; 3.7b) | Screen 07 | PRT, SIT `withPaymentsSetUpTheViewSaysUnpaidSalonsAreHidden` | OK-tested |
| 20.10 | Spec 7, 15, 23: upgrade mid-month (UPI) | `POST /plan {PRO}`: `kind UPGRADE`, `step PAY_DIFFERENCE`, `amountRupees` 419 (`exact` "419.35", 13 of 31 days), an order for 41900 paise; `POST /plan/difference` (signed): Pro now (`plans.plan` PRO, Dashboard PRO), ledger DIFFERENCE row; `POST /plan` again: `step APPROVE_AUTOPAY`, a new subscription on Pro from the old next date; `POST /plan/confirm`: `change.status APPROVED`, the old AutoPay untouched; `subscription.authenticated`: the new one is the salon's, the old one cancelled only now | Screens 11, 36, 37, 23 | PCIT `anUpgradePaysTheDifferenceNow…` | OK-tested |
| 20.11 | Spec 37: checkout opened 11:58 pm, paid 12:03 am | The quote kept with the change (13 days), the same order reused within the hour; the amount paid equals the amount shown | Amount as shown | PCIT `anUpgrade…` (23:58 → 00:03), PQT `daysCountInIndiaTime…` | OK-tested |
| 20.12 | Spec 11, 13: rounding | Rounded down to the rupee; the month its own length (28–31); spec rows ₹433, ₹216, ₹650, ₹66 | Sum line | PQT (all four rows, 31- and 28-day months, never rounds up) | OK-tested |
| 20.13 | Spec 8, 24: downgrade | `kind DOWNGRADE`, nothing now, a new AutoPay on Start from the next payment date; Grow stays until then (`scheduledPlan` START, `scheduledFrom`), `pricePerMonth` 499; nothing refunded | Screens 12, 24 | PCIT `twoServersGettingTheApproval…` | OK-tested |
| 20.14 | Double webhooks: authenticated and activated, each twice, at once (two servers) | One promotion (salon row lock); the same event id: `DUPLICATE`; the old AutoPay cancelled once | — | PCIT `twoServersGettingTheApprovalAtOnce…` | OK-tested |
| 20.15 | Out-of-order webhooks: the new AutoPay's first charge before its authenticated event | The charge proves the approval: promoted, credited (Start from then), old cancelled; the older authenticated event later: `OLD` | — | PCIT `theNewAutoPaysChargeBeforeItsApprovalEvent…` | OK-tested |
| 20.16 | Two AutoPays charged the same month | The second refunded in full at once (`subscription_refunds_due` SAME_MONTH, `POST /payments/{id}/refund`), an ERROR logged; replayed: once only | — | PCIT `…ASecondChargeForTheMonthGoesBack` | OK-tested |
| 20.17 | Spec 16, 17, 18: approval abandoned (closed, declined, Back) | Nothing changed (`change.status OPEN`, the old AutoPay as before); the same pick within the hour reopens the same checkout; later, or another pick, makes a new one and cancels the unfinished one | Screen 17 | PCIT `anApprovalLeftUnfinished…` | OK-tested |
| 20.18 | Spec 50: difference paid, new AutoPay never approved | Pro until the old next date; 25 hours before it the job drops the change and cancels the new AutoPay; an approval after that is cancelled (`UNKNOWN`); the old AutoPay charges ₹999 and the salon is on Grow from then; nothing refunded (the difference paid for Pro's days) | Screen 37's "if you don't" | PCIT `theDifferencePaidButTheNewAutoPayNeverApproved…` | OK-tested |
| 20.19 | Spec 10, 38: a second change replacing a waiting one | A different pick replaces a change nothing happened on (its AutoPay cancelled) | Screen 15 | PCIT `aSecondChangeReplacesAWaitingOne…` | OK-tested |
| 20.20 | Spec 21, screen 20: a change in progress (difference paid, or new AutoPay approved and not yet confirmed) and another phone picks another plan | 409 `PLAN_CHANGE_WAITING` with `details.plan` and `details.startedAt` (the payment's or approval's time); a first-AutoPay checkout over it refused too; the same pick goes on to its next step | "A change to Pro was made at 4:12 PM on another phone…" | PCIT `anUpgrade…`, `aSecondChange…` | OK-tested |
| 20.21 | A difference paid for a change replaced meanwhile (another phone, the Razorpay sheet left open) | Refunded in full (LATE_DIFFERENCE); the plan doesn't change | — | PCIT `aSecondChange…` | OK-tested |
| 20.22 | Spec 12, screen 38: within 25 hours of the next charge, or that charge not in yet | 409 `PLAN_CHANGE_TOO_CLOSE` with `chargeOn` and `changesFrom` (a day after); view `changeBlocked`, `changesFrom`; after the charge a full new month (31 of 31 days) | "You can change your plan after that payment, from …" | PCIT `noChangeStartsWithin25Hours…`, PRT `noChangeStartsWithin25Hours…` | OK-tested |
| 20.23 | An approval arriving within 25 hours of the next charge (the job not run yet) | `CHANGE_TOO_LATE`: the new AutoPay cancelled, the old one kept (never two for one month) | — | PCIT `noChangeStartsWithin25Hours…` | OK-tested |
| 20.24 | Spec 19, 20: approved, Razorpay's webhook lost | The 5-minute job asks Razorpay after 5 minutes and promotes it | Screens 21, 22 (`change.status APPROVED`) | PCIT `anApprovalWhoseWebhookIsLost…` | OK-tested |
| 20.25 | Spec 40: AutoPay failed (unpaid month) | 409 `PLAN_CHANGE_UNPAID`; the plan kept through the grace | Pay first | PRT `aFailedAutoPay…`, `anUnpaidMonthKeepsItsPlan…` | OK-tested |
| 20.26 | A card's AutoPay | Changed in place (`PATCH /subscriptions/{id}`, `schedule_change_at: cycle_end`, after cancelling a scheduled change): a downgrade `step DONE` at once, an upgrade pays the same difference then the card moves by itself; no new approval, nothing cancelled | No PIN step | PCIT `aCardsAutoPayIsChangedInPlace…` | OK-tested |
| 20.27 | Spec 41: paid one month, AutoPay stopped since | A change is allowed (an upgrade pays the difference; the new AutoPay from the paid month's end) | Set up AutoPay + Change plan | PRT `aFailedAutoPayOrNoAutoPay…` (allowed) | OK-untested end to end |
| 20.28 | Spec 26: Google Play upgrade (CHARGE_PRORATED_PRICE) | A new token naming the old (`linkedPurchaseToken`): taken even with the same end; the old one retired (never cancelled at Google); ledger: Google's own order total (`orders.get`), the plan; Google's notice that the old one expired takes nothing back | Google's sheet | PPIT `anUpgradesNewPurchaseNamesTheOldOne…`, GLT | OK-tested |
| 20.29 | Spec 26: Google Play downgrade (DEFERRED), two line items | Every line item read: Pro to its end, `autoPayPlan`/`scheduledPlan` START; renewing (not only `lineItems[0]`) | Google's sheet | PPIT `aDeferredDowngrade…`, GLT | OK-tested |
| 20.30 | A Google Play subscriber tries a Razorpay change | 409 `PLAN_CHANGE_IN_GOOGLE_PLAY` | Screens 25, 33 | PPIT `aDeferredDowngrade…` | OK-tested |
| 20.31 | Any of the three products bought | Accepted (all three, and the single one of before); acknowledged and cancelled under its own product | — | PPIT `theAppIsToldEachPlansProduct…` | OK-tested |
| 20.32 | Spec 51, 52: Razorpay picked in the Play Store app, then a plan change | The difference reported as a new purchase `d-<payment>` with the change's token (no initial id); the new AutoPay carries the token once promoted and its charges are `p-<payment>` naming `d-` (sent only once `d-` is DONE); a downgrade's first charge is the first with its token | — | PCIT `aChangeMadeInThePlayStoreAppIsReportedToGoogle…`, `theDifferencesWebhookAfterItsSignedAnswerQueuesOneReport` | OK-tested |
| 20.33 | Spec 36: the plan never shown to customers or in search order | No customer API reads `salon_subscriptions.plan`/`paid_plan`; search unchanged | — | Code: only `shops.service` and `SubscriptionPlanSource` (Dashboard) read them | OK-untested (by reading) |
| 20.34 | The Dashboard follows the plan in effect | `SalonPlanStore` asks the subscription first; trial GROW, Pro after a paid difference | Dashboard sections | PCIT `theTrialIsGrow…`, `anUpgrade…` (`/salon/dashboard/status`) | OK-tested |
| 20.35 | Two taps at once on Change plan | The second waits (`PAYMENT_STARTING`, Retry-After 5) or gets the same change; at most one change waits per salon (unique index) | — | Code (salon row lock, `ux_salon_plan_changes_waiting`) | OK-untested |
| 20.36 | The salon closes or changes hands with a change waiting | The change dropped, its new AutoPay cancelled | — | `PlanChanges.dropWaiting` from `stopAutoPay` | OK-untested |
| 20.37 | An upgrade on UPI (one step with an add-on?) | Always two steps: the difference as a one-off order, then the new AutoPay. The one-step path (`PLANS_UPI_UPFRONT`) was removed: Razorpay's help says add-ons aren't available on UPI; it comes back only if ticket #22411531 says otherwise | Screens 10, 11 | PCIT (the two steps) | OK-tested |
| 20.38 | The single ₹500 plan once the plans are on | Gone: nothing is offered or priced at ₹500 (no salon ever paid it; Premanshu replaced it); a row without a plan counts as the trial's plan at its price; only the three products are accepted. The ₹500 fallback is gone with the switch | — | PRT `aPaidMonthHasThePlan…`, PPIT | OK-tested |
| 20.39 | Owner messages (approval, AutoPay on, payment failed, received, ending, ended, hidden) | Name the salon's own plan and its price ("Clozest Grow, ₹999 a month"; AutoPay's plan, else the trial's), never "from ₹499"; other languages: the `_PLAN` texts (the single-price texts are removed) | — | PCIT `theTrialIsGrow…` (approval), `anUpgrade…` (AutoPay on, received); NoticeTextsTest (every language, same blanks) | OK-tested (English); GAP: hi, te, kn, mr, ta words |
| 20.40 | A refund Razorpay refuses (not enough balance, a dispute, another operation in progress) | Stays due (`subscription_refunds_due.refunded_at` null), an ERROR; tried again after 10 minutes, never by two at once (claimed); marked done only when the payment shows `amount_refunded` ≥ its amount, or our receipt was taken | — | PCIT `aRefusedRefundStaysDue…` | OK-tested |
| 20.41 | `refund.failed` for one of our refunds | Due again at once; the job sends it (same receipt) | — | PCIT `aRefusedRefundStaysDue…` | OK-tested |
| 20.42 | Two charges for one month, 2 hours apart; the stale AutoPay's first or second | The one that isn't the salon's subscription's is refunded; a refunded charge pays for nothing (no paid-up move, no "received"), also when replayed | — | PCIT `theNewAutoPaysCharge…`, `whenTheStaleAutoPaysChargeCameFirst…` | OK-tested |
| 20.43 | The difference's signed answer for a payment of another amount or order, or not captured | 400 `PAYMENT_NOT_CONFIRMED` (the payment read from Razorpay); an authorized one is captured; `payment.authorized` for a plan order: captured | — | PCIT `anUpgrade…` | OK-tested |
| 20.44 | A change dropped unfinished (not approved in time, approved too late, cancelled at Razorpay, Google Play renews) | One message to the owner: `PLAN_CHANGE_DROPPED`; about 48 hours before it closes, one reminder: `PLAN_CHANGE_REMIND` (not for cards) | Notifications | PCIT `theDifferencePaidButNeverApproved…`, `noChangeStartsWithin25Hours…` | OK-tested (English); GAP: hi, te, kn, mr, ta words |
| 20.45 | A Razorpay plan made wrong (another amount, yearly, the same id twice) | Not offered (`PLAN_NOT_OFFERED`, not in `prices`), an ERROR | Not offered | `PlanCheckTest` | OK-tested |
| 20.46 | A card update Razorpay refuses for now | Tried again (the change kept); a new AutoPay only when Razorpay says the subscription can't be updated (`PlanChanges.cantUpdate`) | — | Code | OK-untested (Razorpay's real wording unknown) |
| 20.47 | Google Play: an expired purchase without a refund or revoke | Paid time kept; taken back only on a voided notice or SUBSCRIPTION_REVOKED (12) | — | `InAppSubscriptionIntegrationTest` `aRefundTakesBack…` (voided), PPIT (old token expired) | OK-tested |
| 20.48 | Google Play upgrade charged at once | Recorded as DIFFERENCE (Google's own total), not a month | — | PPIT `anUpgradesNewPurchase…` | OK-tested |
| 20.49 | An approval while Google Play renews the salon | The new Razorpay AutoPay cancelled, the change dropped (webhook and job alike); buying on Google Play drops a waiting change | — | Code (`onSubscriptionEvent`, `stopRazorpayForPlay`) | OK-untested |
| 20.50 | Plans switched off with changes waiting | Known orders and subscriptions still handled; the job still runs; drain before rolling back (README) | — | Code | OK-untested |
| 20.51 | The app shows "Approve by …" for step 2 | `approveBy` (the next charge − 25 hours) in `POST /plan`'s answer, in the view's `change`, and in `PLAN_CHANGE_WAITING`'s details | "Approve by 9 Jan, 9:00 AM" | PCIT `anUpgrade…`, `aSecondChange…` | OK-tested |
| 20.52 | Another phone while step 1 is paid (or the AutoPay approved) | `PLAN_CHANGE_WAITING` details: `plan`, `status` (PAID: offer "finish step 2" with the same pick; APPROVED: being confirmed), `startedAt`, `approveBy` | Screen 20 / finish step 2 | PCIT `anUpgrade…` (APPROVED), `aSecondChange…` (PAID) | OK-tested |
| 20.53 | A two-step (UPI) upgrade less than an hour before the cutoff | 409 `PLAN_CHANGE_TOO_CLOSE` (a waiting change kept); a downgrade or a card change can still start until the cutoff | "You can change your plan after that payment" | PCIT `noChangeStartsWithin25Hours…` | OK-tested |
| 20.54 | A card's AutoPay changed in place | The notice is "AutoPay is on: {plan}, ₹… a month"; nothing says the old AutoPay stopped (it didn't); `change.card` / `step DONE` tell the app to use its card text | Card Done text | PCIT `aCardsAutoPay…` | OK-tested (backend); the app's Done text is the app's |
| 20.55 | A refund whose answer was lost, retried | The same key (receipt and `X-Refund-Idempotency`, `<payment>-1`): "Duplicate receipt", our refund found pending in the payment's refunds: done, never a second refund; after `refund.failed` a new key (`-2`) | — | PCIT `aRefundWhoseAnswerWasLost…` | OK-tested |
| 20.56 | Google Play: an expired purchase, the refund or revoke notice lost | The recheck takes the time back (as before this round), unless Google says it was replaced (`canceledStateContext.replacementCancellation`): then it waits a day for the successor | — | `InAppSubscriptionIntegrationTest` `anExpiredPurchaseWhoseRefundNoticeWasLost…`, `…ReplacedByAPlanChange…` | OK-tested |
| 20.57 | Google Play: a new token naming the salon's but bought for another salon | Not attached by the linked token (its account must be blank or this salon) | — | Code (`PlaySubscriptions.refresh`) | OK-untested |
| 20.58 | Google Play: an answer with no new order | The month keeps its plan (raised only for a new order Google charged now, total above 0) | — | PPIT `aDeferredDowngrade…` (same order again) | OK-tested |
| 20.59 | Eleven plan picks in an hour (change, or checkout for a plan) | 429 `TOO_MANY_REQUESTS`, Retry-After, plain words; Redis down lets it through | The usual "wait" message | PCIT `elevenPlanPicksInAnHour…` | OK-tested |
| 20.60 | Messages' words (Lakshmi's review) | AutoPay on: "…will be paid each month by itself, until you stop it." (UPI and card alike); dropped: "…wasn't finished. Your plan and payments go on as before…" (with or without AutoPay); Google Play: `PLAN_CHANGE_DROPPED_PLAY`; reminder with or without AutoPay (`PLAN_CHANGE_REMIND_NOAUTOPAY`) | Notifications | PCIT | OK-tested (English); 2 new texts to translate |
| 20.61 | The view's `autoPayCard` | `true` (card: one step), `false` (UPI, netbanking: two), `null` (no Razorpay AutoPay, or Razorpay hasn't said) | One step or two shown before the tap | PCIT `aCardsAutoPayIsChangedInPlace…`, `aSecondChangeReplaces…` | OK-tested |
| 20.62 | The view's `dropped`: `KEPT` | A change dropped with its difference paid in time: Pro to `until`, nothing goes back | "Kept" line | PCIT `theDifferencePaidButTheNewAutoPayNeverApproved…` | OK-tested |
| 20.63 | The view's `dropped`: `REFUNDING` then `REFUNDED` | A difference paid after its change was dropped (or replaced): refunded in full; `REFUNDING` while the refund is still due (Razorpay refused a try), `REFUNDED` once taken; a replaced change's shows too, next to the change waiting | "Going back" / "Refunded" | PCIT `aDifferencePaidAfterItsChangeWasDroppedShowsRefundingThenRefunded`, `aReplacedChangesLatePaymentShowsItsRefund` | OK-tested |
| 20.64 | The view's `upgradeBlocked` / `upgradesUntil` | UPI: until the cutoff less an hour; a card's: the cutoff itself; `upgradeBlocked` is `changeBlocked` otherwise (in the trial without AutoPay `PLAN_CHANGE_NEEDS_AUTOPAY`); `upgradesUntil` null in the trial, on Pro, or when blocked | Upgrade greyed with its reason | PCIT `noChangeStartsWithin25Hours…`, `aCardsUpgradesUntilIsTheCutoffItself`, `theTrialIsGrow…` | OK-tested |
| 20.65 | A token that isn't Google's (spaces, too long) | 400 `VALIDATION_FAILED`, `details.externalTransactionToken` "is not Google's token"; nothing made | The usual error | PCIT `aChangeMadeInThePlayStoreApp…` | OK-tested |
| 20.66 | A token sent without `?app=play` (the website) | Ignored: the change has no token, nothing is reported to Google | — | PCIT `aTokenWithoutAppPlayIsIgnored` | OK-tested |
| 20.67 | A token from the app while Google Play isn't set up on the server | 503 `IN_APP_PAYMENTS_OFF` (as the checkout); no change made | "Not available yet" | SIT `aPlanChangeFromThePlayStoreAppIsRefusedWhileGooglePlayIsntSetUp` | OK-tested |
| 20.68 | A token used already (another change, any salon's subscription, a report to Google), or two changes taking one token at once | 400 `VALIDATION_FAILED` "was used already"; nothing replaced, no order made; the same token again on its own change is kept (`ux_salon_plan_changes_app_token`, V150, for the race) | The usual error | PCIT `aTokenUsedAnywhereElseIsRefusedAndChangesNothing` (the race: the unique index, untested) | OK-tested |
| 20.69 | A card's AutoPay upgraded in the Play Store app | Changed in place; the difference `d-` with the change's token; the subscription carries the token, so its later charges are `p-` naming `d-` | — | PCIT `aCardsUpgradeMadeInTheAppReportsTheDifferenceAndItsLaterCharges` | OK-tested |
| 20.70 | A card's AutoPay downgraded in the Play Store app | Nothing now; its next charge is the first purchase with the change's token (`s-<sub>`, or `d-<payment>` when the subscription has its own `s-` already) | — | PCIT `aCardsDowngradeMadeInTheAppIsReportedWithItsToken` | OK-tested |
| 20.71 | A change made in the app (difference paid, `d-` reported) then dropped unfinished | The old AutoPay's charges name its own `s-`, never the dropped change's `d-` | — | PCIT `aDroppedAppChangeLeavesTheOldAutoPaysChargesNamingItsOwnFirst` | OK-tested |
| 20.72 | A token another salon reported | Never named by this salon's charges (the first of a token is looked up within the salon) | — | PCIT `aTokenAnotherSalonReportedNeverNamesThisSalonsPayments` | OK-tested |
| 20.73 | Google refuses a first report (`s-` or `d-`) | Kept REFUSED (ERROR, report by hand); the salon's subscription and changes lose the token, so later charges aren't queued; the token is never taken again | `originalExternalTransactionId` null | PCIT `googleRefusingAChangesFirstReportTakesTheAppsBillingOffTheSalon` | OK-tested |
| 20.74 | The view's `originalExternalTransactionId` | Only with `?app=play` and only for a Razorpay AutoPay the app opened: its own `s-`, or for a promoted one or a card changed in place in the app the change's first; null for the website's, without `?app=play`, before a first report | Passed to Google on a plan change | PCIT `aCardsUpgradeMadeInTheApp…`, `aDroppedAppChange…`, `theDifferencesWebhook…`, `aWebsiteAutoPayNeverHasAnOriginalExternalTransactionId` | OK-tested |
| 20.75 | Many checkout answers for plan changes (a script) | At most 20 an hour per owner across `/plan/difference` and `/plan/confirm`, then 429 `TOO_MANY_REQUESTS` with Retry-After; Redis down lets them through | The usual "wait" message | PCIT `theCheckoutAnswersForPlanChangesAreLimitedPerOwner` | OK-tested |
| 20.76 | Two servers starting at once, hiding beginning (payments set up) | Every salon's trial counted from then once (`subscription_enforcement`); a later start changes nothing; a server without payments set up starts nothing | — | SIT `twoServersStartingAtOnceMoveTheTrialsOnce`, `switchingHidingOn…` | OK-tested |
| 20.77 | Step 2 in the app brings a different token after the difference was paid and reported (`d-` with the first) | 200; the change keeps the first token (the new one is never stored or reported), so the new AutoPay's charges name the `d-` | Step 2 as usual | PCIT `aNewTokenAtStep2AfterTheDifferenceWasReportedKeepsTheFirstSoTheChargesNameItsReport` | OK-tested |

## 21. Grow and Pro, stream A: WhatsApp to walk-ins, birthdays, own gap, keeping (V123)

Contract `docs/grow-pro/api.md` §1, §2, §7. Tests: `WWIT` = `WalkInWhatsAppIntegrationTest` (a fake provider), `CIT` = `SalonCustomersIntegrationTest`, `SVIT` = `SalonVisitsIntegrationTest`. Screens are the partner app's design (`design/features/spec.md`, row names W/C), not built yet.

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 21.1 | A walk-in with a number and the tick (current words), kept for later today >75 min ahead | 201; `whatsAppReminderAt` = an hour before; at that time T1 goes once, the first message with the notice form; the month count rises | W07's line on the walk-in | WWIT `aKeptTimeWithAYesGetsItsReminder…` | OK-tested |
| 21.2 | Kept within 75 minutes, or the kept time cancelled | No reminder queued / the queued one `CANCELLED`, nothing sent | No line | WWIT `aTimeKeptWithin75MinutesOrCancelled…` | OK-tested |
| 21.3 | The tick left out at a later walk-in / taken off (`false`) / old words (`V1`) with a birthday / unknown `waWords` | Yes kept / `NO` / 400 `VALIDATION_FAILED` (`birthdayMonth`) / 400 (`waWords`); `V1` shows `YES_OLD_WORDS` | W12, W13, W01 | WWIT `aYesStaysUntilAnUntick…`; CIT `onlyTheLatestWalkInWithANumber…` | OK-tested |
| 21.4 | The number's state on typing it (`POST /salon/walk-ins/number`) | `whatsApp`, `since` (when the yes was given), `birthday`, `available`, `capUsedUp` | Tick shown or not | WWIT `aKeptTimeWithAYes…` (`since`), `onStartNothingIsQueued…` | OK-tested |
| 21.5 | The salon on Start | No reminder queued; `available: false`, `capUsedUp: null`; month cap 0 | No tick | WWIT `onStartNothingIsQueued…` | OK-tested |
| 21.6 | The month's cap used up (Grow 150) | `capUsedUp: true`; a due message `SKIPPED` `CAP`, not counted | W04 | WWIT `theCapStopsMessages…` | OK-tested |
| 21.7 | 360dialog not set up yet (no templates named) | Due messages `SKIPPED` `NOT_SET_UP`; nothing counted, nothing fails | Screens work | WWIT `notSetUpYet…` | OK-tested |
| 21.8 | STOP from the number, then START | STOP: waiting messages `CANCELLED` `STOPPED`, birthdays at every salon deleted, state `STOPPED`, no ticket; START: the yes back, T4 once, no ticket | W05 | WWIT `stopCancelsWaitingMessages…` (T4 once asserted) | OK-tested |
| 21.9 | Birthdays on the day (walk-in with a yes; app customer with a visit in the last 12 months) | From 10:00 India time: T3 on WhatsApp for the walk-in, `BOOKING_BIRTHDAY` in the app; once a year | "Wished on" | WWIT `birthdaysAreWishedOnce…` | OK-tested |
| 21.10 | Birthday on the customer's page: 30 Feb; 29 Feb; removed; the number's yes gone | 400; 200; 200 `birthday: null`; 409 `BIRTHDAY_NEEDS_YES` | C-screens | WWIT `aBirthdayOnTheCustomersPage…` (the 409 and its code asserted) | OK-tested |
| 21.11 | Walk-in come-back on Grow with an own gap / on Start | Own gap (10 days) on Grow, T2 then; on Start the own gap dropped, the services' time kept, no WhatsApp | — | WWIT `aRegularIsRemindedAfterTheirOwnGap…`, `onStartTheOwnGapIsNotUsed…` | OK-tested |
| 21.12 | App customer's come-back on Grow with 3 visit days / on Start | `own_gap_at` = 10:00 after their median gap; one `BOOKING_COME_BACK` then (earlier visits' dropped); on Start only at the services' days | — | SVIT `onGrowAnAppCustomersComeBack…`, `onStartAnAppCustomersComeBack…` | OK-tested |
| 21.13 | M5: a number's last visit at a salon 12 months ago | Its walk-in rows, yes and birthday there deleted; another number's kept; the STOP list kept | — | WWIT `aNumberGoes12Months…` | OK-tested |
| 21.14 | M11: support deletes one number at one salon | 200 `{walkIns, birthday}`; its rows, birthday, come-back rows deleted, waiting messages cancelled | Admin | WWIT `aNumberGoes12Months…` | OK-tested |
| 21.15 | M10: the salon closes | Numbers and birthdays to the locked copy, then deleted; come-back rows deleted; waiting messages `CANCELLED` `DELETED` | — | CIT `aClosedSalonsWalkInNumbersGoToTheLockedCopy` | OK-tested |
| 21.16 | App customer deletes the account | Their birthday deleted at once | — | WWIT `aDeletedAccountsBirthdayAndLoyaltyGoAtOnce` | OK-tested |
| 21.17 | Two servers at once / a server dies mid-send | One server sends (job lease); a row claimed by a stopped server is taken again after 10 minutes, so a message the provider took just before the stop can go twice | — | — | OK-untested |
| 21.18 | STOP arrives while a message is being sent | Checked just before each send; one already past the check can still go | — | — | OK-untested |
| 21.19 | The kept time's reminder line (`whatsAppReminderAt`) when it can't go: the month used up, STOP, the yes ended at a later walk-in; a new kept time for a STOPPED number | `null` on every screen while it couldn't go (back when the month's count allows again); STOP and the untick write the walk-in's row again (day ETag and deltas move); the 150th message of the month moves the salon's waiting reminders too; a STOPPED number's kept time queues nothing | W07's line only when it will go | WWIT `theReminderLineShowsOnlyWhileTheReminderWouldGo`, `theOneMessageThatUsesTheMonthUp…`, `untickingAtALaterWalkIn…` | OK-tested |
| 21.20 | W13: a yes under the first words, the new tick left unticked | `whatsappOk` left out: the old reminders-only yes stays (`YES_OLD_WORDS`); `false` only when a yes is unticked | W13 | WWIT `aYesStaysUntilAnUntick…` | OK-tested |
| 21.21 | `waWords` without `whatsappOk: true` | A known version: ignored (nothing stored); an unknown one: 400 `VALIDATION_FAILED` (`waWords`) | — | WWIT `aYesStaysUntilAnUntick…` (unknown with true) | OK-untested (the ignored case) |
| 21.22 | The plans' WhatsApp caps for the app | Subscription view `plans.whatsAppCaps` `{START: 0, GROW: 150, PRO: 300}`, the same numbers the sending counts against | Plan cards | PCIT `aWebsiteAutoPayNever…`, `PlanCapsTest` | OK-tested |
| 21.23 | M11: support looks up a walk-in's number (they don't know the salon) | 200 `[{shopId, shopCode, salonName, walkIns, birthday, loyalty}]` by name, at most 50: only salons holding it (walk-in rows, a birthday or Pro loyalty; `walkIns: 0` for a birthday or loyalty only; a loyalty-only salon listed with `loyalty: true`); `+91`/`0`/spaces taken off; after the delete that salon is gone from it | Admin, ticket | WWIT `supportFindsEverySalonHoldingAWalkInsNumberAndOnlyThose` | OK-tested |
| 21.24 | M11: a number no salon holds | 200 `[]` | "No salon has this number" | WWIT `supportFinds…` | OK-tested |
| 21.25 | M11: lookup or delete by a field agent (or anyone not support) | 403 `SUPPORT_ONLY`, nothing read or deleted; a super admin may | — | WWIT `onlySupportAndSuperAdminsMayLookUpOrDeleteAWalkInsNumber…` | OK-tested |
| 21.26 | M11: not an Indian mobile number (lookup or delete); a salon id that is no salon's (delete) | 400 `INVALID_PHONE` (the answer never repeats it); 404 `SHOP_NOT_FOUND`, nothing deleted | The usual error | WWIT `onlySupportAndSuperAdmins…` | OK-tested |
| 21.27 | M11: many lookups (a script, a stolen support login) | 30 an hour per person, then 429 `TOO_MANY_REQUESTS` with Retry-After; each person their own count; Redis down: 503 `SERVICE_BUSY` (never let through) | "Wait" | WWIT `lookupsAreLimitedPerSupportPerson`, `SalonSupportServiceTest.lookupsAreRefusedWith503WhileRedisIsDown` | OK-tested |
| 21.28 | M11: every lookup and delete | A row in `admin_events` (`WALK_IN_NUMBER_LOOKUP` "salons found: n", `WALK_IN_NUMBER_DELETED` "walk-in rows: n, birthday: yes/no"; the delete's in its transaction); never the number or salons; a refused one writes nothing | — | WWIT `supportFinds…`, `onlySupportAndSuperAdmins…` | OK-tested |
| 21.31 | N4: the provider never answers a send (or a claim runs out after it was asked) | `UNKNOWN` (`NO_ANSWER`): never sent again, the month's count kept; a clear refusal is tried again and not counted | — | WWIT `aSendWithNoAnswerIsNeverSentAgainAndKeepsItsCount…`, `aBatchStillBeingSentIsNotTakenAgainByAnotherServer` | OK-tested |
| 21.32 | S1: a slow provider while another server's round starts; a server stops after claiming | One message claimed at a time (claimed at its own moment, round ≤ 4 min): another server never takes it; one never asked goes once after 10 minutes, not before | — | WWIT `aBatchStillBeingSent…`, `aMessageClaimedByAStoppedServerGoesOnceAfterTenMinutesNotBefore` | OK-tested |
| 21.33 | S2: STOP after the message was claimed | The check just before it goes skips it (`STOPPED`); nothing sent | — | WWIT `aStopAfterTheMessageWasClaimedStillStopsIt` | OK-tested |
| 21.34 | F3: a second message the same India day, or a fifth that month, from one salon to one number (T1–T3) | `SKIPPED` `LIMIT`, not counted; STOP is checked first | — | WWIT `aSalonSendsOneNumberAtMostOneMessageADayAndFourAMonth`, `theStopCheckComesBeforeTheNumbersLimit` | OK-tested |
| 21.35 | N5, A6: STOP and START again and again the same day | One T4 a number an India day (one cancelled by a STOP doesn't count), in the language of its latest yes | — | WWIT `aStopGetsItsPlainReplyOnce…` | OK-tested |
| 21.36 | A3: the number writes STOP (twice) | One plain reply (T5's words) a day, never counted against a salon; not sent if START came since | — | WWIT `aStopGetsItsPlainReplyOnce…`, `stopCancelsWaitingMessages…` | OK-tested |
| 21.37 | P10: support marks a ticket "Don't WhatsApp"; STOP from a number past 30 messages an hour | As STOP for the salons (waiting cancelled, birthdays deleted, lines dropped), no STOP reply; STOP and START are handled before the hourly limit (also in the inbox, before media) | Ticket | WWIT `supportsDontWhatsAppDoesWhatStopDoes…` | OK-tested |
| 21.38 | P5: a new yes from an app without the current words (none, `V1`) | 400 `VALIDATION_FAILED` (`waWords`), nothing added; yeses kept under `V1` keep working | The app's error | WWIT `aYesStaysUntilAnUntick…` | OK-tested |
| 21.39 | A1: the first message to a number | Its template's `_FIRST` form with two more values: `clozest.in/?from=<shops.shop_code>`, `clozest.in/privacy?lang=<lang>#walk-in` | — | WWIT `aKeptTimeWithAYes…`, `birthdaysAreWished…`, `aRegularIsReminded…` | OK-tested |
| 21.40 | M11 and M10 with loyalty (stream C's rows keyed by the walk-in's number) | Support's delete and a closed salon remove the number's counted visits and unused rewards; rewards given stay without the number (`who` 'D' + id) | — | WWIT `aNumberGoes12Months…`, CIT `aClosedSalonsWalkInNumbersGoToTheLockedCopy` | OK-tested |
| 21.41 | The customer app's free times with an earned reward / none / not on Pro | `reward {percent}`, each start's `rewardTotalPaise` (the booking costs that); null when none; nothing held or written | Struck price | LIT `theCustomerAppsFreeTimesShowTheRewardsTotalAndHoldNothing` | OK-tested |
| 21.42 | A first-time walk-in kept for later; a queued message whose number's only visit is gone | No reminder (nothing queued, line null); when due: `SKIPPED` `NO_VISIT` (messages only to numbers with a completed walk-in here: F2) | No W07 line | WWIT `aFirstTimeWalkInKeptForLater…` | OK-tested |
| 21.43 | A wish's name with digits, a link or signs | Letters and spaces only, at most 30; nothing left: the no-name wish | — | `BirthdayJobTest` | OK-tested |
| 21.44 | Typing a number that STOPPED, at a salon where it never came / one where it has a completed walk-in; 121 numbers in an hour | `NO` with `since` null / `STOPPED`; 429 `TOO_MANY_REQUESTS` (one count with `/salon/loyalty/number`: 21R.5) | W01 / W05 | WWIT `aStopShowsOnlyAtASalonThatHoldsTheNumber…` | OK-tested |
| 21.45 | A helper opens an online customer's page | `birthday` null (owner only, as the number) | No birthday row | WWIT `anOnlineCustomersBirthdayIsShownToTheOwnerOnly` | OK-tested |
| 21.46 | M5/M11/M10 take the walk-in's name, wish records, every message (any status; one being sent emptied), the first-notice record once no salon holds the number | As said; the M11 audit row names the salon, never the number; 30 deletes an hour. Which test proves which: the name, wish records and messages for M5 and M11 `aNumberGoes12Months…`, for M10 CIT `aClosedSalonsWalkInNumbers…`; the first-notice record for M11 `aNumberGoes12Months…`, for M5 `theTwelveMonthDeleteTakesTheFirstNoticeRecord…` and for M10 CIT `aClosedSalonsNumbersLoseTheirFirstNoticeRecords…` (before the re-check round, M5 never took it and M10 only for numbers with a message less than 90 days old: GAP fixed, 21R.2–21R.3) | — | WWIT and CIT as named | OK-tested |
| 21.47 | A number with a visit 400 days ago and one 10 days ago | Both rows kept (12 months after the last visit) | — | WWIT `aNumberWithAnOldAndARecentVisitIsKept` | OK-tested |
| 21.48 | An account deleted | Its birthday and loyalty rows go at once | — | WWIT `aDeletedAccountsBirthdayAndLoyaltyGoAtOnce` | OK-tested |
| 21.49 | 29 February in a common year; the next year; an app customer without a visit in 12 months | Wished on 28 February; wished again the next year; not wished | — | WWIT `aBirthdayOn29February…`, `aBirthdayIsWishedAgain…`, `anAppCustomerWithout…` | OK-tested |
| 21.50 | S8: the month's count at midnight India time on the 1st | 11:59 PM on 31 Dec: December's (150 of 150); 12:01 AM: January's, 0 | Month line | WWIT `theMonthsCountStartsAgainAtMidnightIndiaTimeOnTheFirst` | OK-tested |
| 21.51 | A salon's message whose salon row is gone (Rahul's review of #122) | `SKIPPED` `NO_SALON` right after the STOP check, not counted; never sent, so never a first message with `clozest.in/?from=0` | — | WWIT `aMessageWhoseSalonRowIsGoneIsSkippedNeverSentWithFromZero` | OK-tested |
| 21.52 | Sneha's S1: a server checked its claim, paused, and another server took the message over | It carries on but `asking()` finds the claim not its own: nothing sent, nothing counted, the row left to the other server; `stillClaimed` false too | — | WWIT `aServerWhoseClaimWasTakenOverCarriesOnButNeverSends` | OK-tested |
| 21.53 | Neha's L3: two START (or STOP) replies queued at once on two servers, both past the "already today?" check | One row (unique `phone, kind, answer_day`, V191/V192); a cancelled one doesn't hold the day; the next day another | — | WWIT `theStartAndStopRepliesAreOneANumberADay…` | OK-tested |
| 21.54 | Neha's L4: 360dialog's gateway answers 502 or 504 | No clear answer: `UNKNOWN`, never sent again (as no answer and a 200 without an id); 400/429/500/503 stay clear answers | — | `ClozestTemplatesTest` | OK-tested |
| 21.55 | Nikhil's F5a: a support person's 31st walk-in number delete in an hour | 429 `TOO_MANY_REQUESTS`, nothing deleted; lookups counted apart | "Wait" | WWIT `aSupportPersonDeletesAtMost30WalkInNumbersAnHour` | OK-tested |


### 21R. Re-check panel (Arjun's part, `fix/recheck-arjun` from `feat/grow-pro` `49818b2`; V170)

Findings of Neha, Nikhil, Sneha and Siddharth's re-check of `49818b2`. Tests: `WWIT`, `CIT` as above, `BJT` =
`BirthdayJobTest`, `NRLT` = `NumberReadsLimitTest`, `CDT` = `ConfigurationDefaultsTest`, `CBDT` = `CallbackDueTest`,
`SSIT` = `SalonScaleIntegrationTest`, `SADIT` = `SupportAccountDeletionIntegrationTest`, `PIT` = the privacy tests.

| # | Scenario | API answer / what happens | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 21R.1 | N2: the salon is suspended (or sent back for a check, or closed) with a kept time's reminder queued, a birthday today and a new kept walk-in | Nothing goes and nothing is queued: the waiting reminder `SKIPPED` `SALON_NOT_LIVE` when due, not counted; the new kept time queues nothing (`whatsAppReminderAt` null, and the lines of waiting ones drop); today's birthday isn't queued or marked wished, so it goes if the salon is live again the same day. Come-backs were already left out while not live | W07 line | WWIT `aSalonThatIsNotLiveSendsNothingAndQueuesNothing` | OK-tested |
| 21R.2 | N4: the 12-month delete takes a number's last salon (its first message's record kept 380 days; the messages gone after 90) / a number another salon still holds | Its first-notice record goes in the same statement / kept | — | WWIT `theTwelveMonthDeleteTakesTheFirstNoticeRecordOnceNoSalonHoldsTheNumber` | OK-tested |
| 21R.3 | N4: a salon closes holding numbers whose messages are long gone | Their first-notice records go where no other salon holds the number (found from the numbers it held, not its messages) | — | CIT `aClosedSalonsNumbersLoseTheirFirstNoticeRecordsThoughTheirMessagesAreLongGone` | OK-tested |
| 21R.4 | N4, M1: support deletes the number (M11) while its first message is with the provider; the same for a closing (M10); the 12-month delete at that moment | The delete first holds the number's waiting and sending messages (FOR UPDATE): the send finishes, finds its row `CANCELLED` `DELETED` (emptied) and writes no first-notice record; one finishing first is then deleted with its record. The first-notice record is written only while a salon still holds the number. For the 12-month delete, which takes no such hold: a send whose last walk-in row goes in the same instant can still leave a record behind (it needs the delete's statement to start between the send's check and its commit) | — | WWIT `aSendThatFinishesAfterSupportsDeleteLeavesNoFirstNoticeRecord` (M11); M10 and the 12-month case by reading the code | OK-tested (M11); OK-untested (M10, M5 race) |
| 21R.5 | Lookups at the counter: 60 WhatsApp states and 60 loyalty numbers in an hour, then one more of either | One count per person for both (`number-reads:`): the 121st is 429 `TOO_MANY_REQUESTS` with Retry-After on either path | "Wait" | WWIT `theWhatsAppStateAndTheLoyaltyNumberShareOneCountOf120AnHour`; NRLT `bothLookupsCountOnThePersonsOneKey` | OK-tested |
| 21R.6 | Redis down for the number reads (`/salon/walk-ins/number`, `/salon/loyalty/number`) | 503 `SERVICE_BUSY`, Retry-After 5, never let through (before: unlimited) | The screen waits and tries again | NRLT `numberLookupsAreRefusedWith503WhileRedisIsDown` | OK-tested |
| 21R.7 | N5: a STOPPED number typed after adding a walk-in with it (in the chair, or cancelled and left until its day is over) | `NO`, `since` null: STOPPED shows only where the number has a completed walk-in | W01 | WWIT `aStopShowsOnlyAtASalonThatHoldsTheNumber…` | OK-tested |
| 21R.8 | F1: the 12-month delete's last, empty round each hour on a big table | Reads only rows that crossed the 12 months since its last finished round (from a day before its mark, `job_marks` `walk-in-keep`, V170), about an hour of rows, not every old row of the regulars; the mark moves only after a round finished; the first round after the deploy reads all once. A number whose latest row is older than the mark less a day is never looked at again (only possible if the job was off for more than a day after its mark: deleting `job_marks`' row makes the next round read everything) | — | WWIT `theTwelveMonthDeleteReadsOnlyTheRowsThatCrossedSinceItsLastRound` | OK-tested |
| 21R.9 | L1: the month's cap and a number's day and month limits at 12:01 AM on 1 Jan India time (UTC still 31 Dec), December used up, the number's 4th message at 11:00 PM on the 31st | 11:59 PM: no reminder line (December's cap, `capUsedUp`); 12:01 AM: the line is back and the reminder goes, counted in January's row; December's stays 150 | W07 line | WWIT `theIndiaMonthAndDayDecideTheCapAndTheNumbersLimitsOnTheSendPath` | OK-tested |
| 21R.10 | L2: a 29 February birthday in a leap year (2028) | Not on the 28th; on the 29th; not on 1 March | — | WWIT `aBirthdayOn29FebruaryIsWishedOnThe29thInALeapYearNotThe28th` | OK-tested |
| 21R.11 | L4: a long Telugu or Hindi name in a wish | At most 30 letters as read (grapheme clusters, not UTF-16 units); never cut inside one or right after a virama or joiner (క్ష, क्ष are not split: the cut moves back a letter); a zero-width non-joiner inside a word stays | — | BJT `aLongNameIsCutBetweenLettersAsTheyAreReadNeverInsideOneOrAConjunct` | OK-tested |
| 21R.12 | L3: the scale test's check that a stuck transaction is gone once it ended | Asked again for up to 10 s (jobs queued behind the test's lock end a moment after it), then says what is still open | — | SSIT `aTransactionOpenTooLongIsReportedWithItsProcess` | OK-tested |
| 21R.13 | Two tickets for one account, deleted by two support people at the same moment (M13) | One lock per account: one deletes; the other, from the other ticket, answers 200 `alreadyDeleted: true` (Kiran's change in #126: any support deletion of that account counts, `deletedBySupport`); deleted once, logged once. See M13.3 | Admin ticket | SADIT `theSamePersonOnTwoTicketsIsDeletedOnceAndTheOtherTicketSaysAlreadyDeleted` (one after the other) with `twoTapsAtOnceDeleteTheAccountOnce` (at once, one ticket) | OK-tested |
| 21R.14 | A job's round runs past its lease (5 min for WhatsApp and birthdays, 10 for keeping) | Another server may start a round meanwhile; the late one's release doesn't free the new lease (it names its holder). Safe to overlap: messages claimed one at a time with SKIP LOCKED and checked still claimed, birthdays marked once (`birthday_sent`), come-backs taken FOR UPDATE SKIP LOCKED, deletes and the keeping mark (only forward) idempotent. The WhatsApp send loop stops itself at 4 min; its come-back queueing and the birthday round have no time bound | — | — | OK-untested |
| 21R.15 | A call-back asked at 12:05 AM India time (still the day before in UTC) | Due 10:00 that same India morning; "after 10 AM" (not in call hours) | Admin Call-backs waiting | CBDT `aCallBackAskedAtFivePastMidnightIsDueAtTenThatSameIndiaMorning` | OK-tested |
| 21R.16 | A completion committed more than 30 minutes after its stamp (Pro loyalty) | LoyaltyJob re-reads only 30 minutes before its last position (`RESCAN`): that visit is never counted. Needs a transaction open 30+ minutes (requests stop at 5 s, jobs' statements at 60 s; OldSnapshotWatch warns at 10 minutes) | Visit count one short | — | GAP (accepted: can't happen within the limits) |
| 21R.17 | Old apps vs the policy bump (backend on `2026-12-17`, an app still on the old screens) | Everyone on that app gets `consentNeeded: true`, and is shown the old text; agreeing to the old date answers 409 `POLICY_CHANGED` (`details.version` 2026-12-17) until the new screens arrive; signed-in calls 403 `CONSENT_NEEDED` meanwhile. So the backend and both apps' mains go live in one window (README, Privacy) | Agree screen loops | PIT (409 and 403 as in 14.2, 14.28) | OK-tested (the answers); INCONVENIENCE (the window is the fix) |
| 21R.18 | The release day moves | `POLICY_CUSTOMER_VERSION` / `POLICY_PARTNER_VERSION` in Railway set both versions without a build (default 2026-12-17; not a date: the server doesn't start) | — | CDT `thePolicyVersionsAre17DecemberUnlessTheEnvironmentSetsThem` | OK-tested |
| 21R.19 | A backend rolled back under apps that send this round's new fields | 400 `UNKNOWN_FIELD` (`fail-on-unknown-properties`) on those calls: so a rollback pulls back the app screens first, then the backend | The app's error | `GlobalExceptionHandler` and the existing UNKNOWN_FIELD tests | OK-tested (the 400); the order is a release rule |

## Grow/Pro stream B. Barbers' week and leave requests (V130; Grow and Pro; no switch)

Checked on `feat/grow-pro-b` (with `feat/grow-pro` `d12b872` merged in). Contract: `docs/grow-pro/api.md` §3. Design: partner
`design/plan-features` `7479d12`, `design/features/spec.md` rows 21–32, 31a, 48, 50 (numbers below in brackets). Tests:
`BWIT` = `BarbersWeekIntegrationTest` (real Postgres and Redis, the real sign-in tokens, a clock the test moves).

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| B.1 | Open Barbers' week (owner or helper) | `GET /salon/week`: this week from Monday 00:00 India time, a card per day, a line per active barber (hours, `off`, `leave`, `breaks`), `closedReason` `WEEKLY_OFF` / `HOLIDAY` | R01 | BWIT `theWeekShowsEachBarbersHoursOffLeaveBreaksAndTheClosedDays`, `ownerAndHelpersSee…` | OK-tested |
| B.2 | A barber or Start opens it | 403 `NOT_ALLOWED` (barber); 409 `PLAN_FEATURE` (Start); 401 signed out | No Salon tab; no row on Start | BWIT `ownerAndHelpersSeeTheWeekBarbersAndStartDont` | OK-tested |
| B.3 | ‹ back many weeks (21) | 12 weeks back (`earliestMonday`); further 400 `VALIDATION_FAILED` (`monday`) | Arrow greyed | BWIT `weeksGoBack12…` | OK-tested |
| B.4 | › forward (22) | Up to the week of today + 90 days (`latestMonday`); further, a day that isn't Monday or not a date: 400 (`monday`) | Arrow greyed | BWIT `weeksGoBack12…` | OK-tested |
| B.5 | A past week (R05) | `past: true`, `hours` and `off` `null` (not known); `leave`, `breaks` from the dated blocks; holidays closed; the weekly closed day not put on it (weekly hours keep no history); no busy line | Off, Leave, breaks only | BWIT `aPastWeekShowsOnlyOffLeaveAndBreaks…` | OK-tested |
| B.6 | A week across the year (24) | `monday` 2026-12-28, `sunday` 2027-01-03 | "28 Dec – 3 Jan" | BWIT `weeksGoBack12…` | OK-tested |
| B.7 | Sunday 11:59 PM, then Monday 12:01 AM IST (24a) | This week moves at Monday 00:00 India time; the old week is `past` | "This week" is the new one | BWIT `thisWeekStartsAtMondayMidnightIndiaTime` | OK-tested |
| B.8 | No barbers / a barber switched off "Working here" (25, 26) | Not listed; none: every `barbers` `[]`, `busy` null | Today's empty state | BWIT `aBarberWhoSwitchedOffWorkingHere…` | OK-tested |
| B.9 | Two shifts a day (27) | `hours` two entries, earliest first | Times wrap under the name | BWIT `theWeekShows…` (Raju) | OK-tested |
| B.10 | A removed break or leave | Not counted | — | BWIT `theWeekShows…` (removed break) | OK-tested |
| B.11 | Leave ending at midnight | Shown on its days only (a block ending at 00:00 doesn't touch the next day) | — | BWIT `theWeekShows…` (Sunday), `approvingMakesTodaysLeave…` | OK-tested |
| B.12 | The busy line | The Dashboard's busiest 2-hour window (same counting and "ready" rule), on its weekday of the week shown: `working` of `total` listed barbers whose hours cover it with no leave in it; only when fewer than all | One line, plural by `working` | BWIT `theBusyLineShowsWhenFewerThanAllBarbersWork…` | OK-tested |
| B.13 | Busy hours not ready yet / everyone works then / that day closed / a past week | `busy: null` | No line | BWIT `noBusyLineBeforeTheDashboardsBusyHoursAreReady`, `theBusyLine…` | OK-tested |
| B.14 | A barber asks (L02, L04) | 201 `WAITING`; the owner gets `SALON_LEAVE_REQUESTED` "{name} asked for leave" / "{when}. Open Barbers' week to answer." (push and inbox, no SMS) opening `/salon/week`; the request at the top of the week (oldest first) and in `GET …/mine` | Waiting card | BWIT `aBarberAsksTheOwnerIsTold…` | OK-tested |
| B.15 | Asks 31+ days (28, L03) | 409 `LEAVE_TOO_LONG`; 30 days is fine | `day.leaveTooLong` | BWIT `askingChecksTheDaysAndTheLength` | OK-tested |
| B.16 | Last day before the first, first day past, more than 90 days ahead, a reason sent | 400 `VALIDATION_FAILED` (`to` / `from` / `to`); a `reason` field 400 `UNKNOWN_FIELD` (no reason asked, legal D6) | Field errors | BWIT `askingChecksTheDaysAndTheLength` | OK-tested |
| B.17 | Asks twice; double tap (29) | 409 `LEAVE_REQUEST_WAITING` with `details.id`; at the same moment exactly one waits (partial unique index, `ON CONFLICT DO NOTHING`) | `askLeaveOne` | BWIT `oneRequestAtATimeEvenWhenAskedTwiceAtOnce` | OK-tested |
| B.18 | The owner or a helper asks; Start | 403 `NOT_ALLOWED`; 409 `PLAN_FEATURE` | No button | BWIT `onlyABarberWithHisOwnSignInAsks…` | OK-tested |
| B.19 | Takes it back | 204; `TAKEN_BACK`; another barber's 404; not waiting 409 `WRONG_STATUS` | Card goes | BWIT `theBarberTakesItBack…` | OK-tested |
| B.20 | The owner approves after it was taken back (30, R06) | 409 `WRONG_STATUS` `details.status: TAKEN_BACK`; nothing saved | R06 line | BWIT `theBarberTakesItBack…` | OK-tested |
| B.21 | Approve (R02, R04) | Today's leave, whole days: `from` 00:00 to the day after `to` 00:00 India time, made by the owner; `APPROVED`; the barber gets `SALON_LEAVE_APPROVED` opening `/salon/leave`; helpers and barbers 403 `OWNER_ONLY` | Leave on its days | BWIT `approvingMakesTodaysLeaveForThoseWholeDays…` | OK-tested |
| B.22 | Customers booked those days while it waited (32, R03) | 409 `BLOCK_CONFLICTS`, `details.appointments` as today's leave; nothing saved, still `WAITING`; approve again after moving them | Today's in-the-way words | BWIT `bookingsInTheWayStopTheApproval…` | OK-tested |
| B.23 | Say no | `DECLINED`; the barber gets `SALON_LEAVE_DECLINED` opening `/salon/leave`; answered once (`WRONG_STATUS`) | — | BWIT `decliningTellsTheBarber…` | OK-tested |
| B.24 | Another salon's owner answers it | 404 `NOT_FOUND` | — | BWIT `decliningTellsTheBarber…` | OK-tested |
| B.25 | Its days passed while waiting (31) | Lapses at the end of its last day (job every 5 minutes); the barber gets `SALON_LEAVE_LAPSED` "Leave request not answered" / "{when}. Ask the owner." (once, never "got a no"), opening `/salon/leave`; before the job it already answers as `LAPSED` (mine; approve/decline/take back 409 `WRONG_STATUS` `LAPSED`) and isn't on the week | "Wasn't answered in time" | BWIT `aRequestStillWaitingAfterItsLastDayLapses…` | OK-tested |
| B.26 | Asks again while a lapsed one still says waiting | The old one lapses there and then (told once); the new one waits | — | BWIT `askingAgainLapsesOne…` | OK-tested |
| B.27 | The salon drops to Start while it waits (31a, 48) | The job closes it (`CLOSED`), the barber gets `SALON_LEAVE_CLOSED` "Ask the owner." (once); mine still shows it; answering 409 `PLAN_FEATURE` | Card goes | BWIT `waitingRequestsCloseWhenTheSalonDropsToStart…` | OK-tested |
| B.28 | Many salons with requests waiting (many at once) | The job reads the salons a page at a time (200), each plan once a round, each change its own short transaction; one server at a time (job lease) | — | BWIT `theJobGoesThroughManySalonsAPageAtATime` | OK-tested |
| B.29 | His first time on the leave screen | `GET …/mine`: 200, `application/json` body `null` (no request yet) | Ask for leave | BWIT `mineIsNullBeforeTheFirstRequest` | OK-tested |
| B.30 | The barber left or lost his sign-in while it waited | Approve: today's leave refuses a barber who isn't active (404 `STAFF_NOT_FOUND`); messages only to a sign-in he still has | — | — | OK-untested (today's rule) |
| B.31 | Many owners open the week at once | Four small reads by salon and date range (indexes: `ix_appointments_shop_time`, `ix_leave_requests_shop`), the setup from memory; the busy window's 8-week read kept 5 minutes per salon and week | — | — | OK-untested (load reasoning) |
| B.32 | Approved on its first day, a break or walk-in earlier that day (decided 17 Dec: as the owner's own Add leave) | The leave starts at 00:00 of its first day, so what was earlier that day is in the way: 409 `BLOCK_CONFLICTS` listing it, nothing saved, still `WAITING` | Today's in-the-way words | BWIT `approvingOnItsFirstDayIsTodaysLeaveFromMidnight…` | OK-tested |

## 22. Grow and Pro, stream C: loyalty, offer results, the Monday summary, priority support, own-gap Due (V140–V141)

Checked on `feat/grow-pro-c` (from `feat/grow-pro`). Design: partner `design/plan-features` `7479d12`,
`design/features/spec.md` §4 rows 33–47; contract `docs/grow-pro/api.md` §2, §4–§6. Tests: `LIT` =
`LoyaltyIntegrationTest`, `LT` = `LoyaltyTest`, `PIIT` = `ProInsightsIntegrationTest`, `PSIT` =
`PrioritySupportIntegrationTest`, `DQIT` = `DueQueryIntegrationTest`, `SCT` = `SalonCustomersTest`, `RLDT` =
`ReadLimitDefaultsTest`, `DT` = `SalonDashboardTest`, `WWIT` = `WalkInWhatsAppIntegrationTest`, `SIT` = `SubscriptionIntegrationTest`, `ORT` = `OfferResultsTest`, `SFT` = `SalonFeaturesTest`, `HIT` = `HelpdeskIntegrationTest`. `LIT` here is `LoyaltyIntegrationTest` only (in §2 it is `LanguagesIntegrationTest`, in §14 `LeadsIntegrationTest`). (The section number may change when stream A merges the scenario list.)

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 22.1 | Every 6th visit 50% off (the default) | 5 counted visits earn the reward; the 6th visit is priced with it: `pricedAs: LOYALTY`, `loyaltyPercent: 50`, ₹150 → ₹75 | W08–W11 | LIT `everySixthVisitIsHalfOff…` | OK-tested |
| 22.2 | A visit counts once it is done | Counted by LoyaltyJob after the visit completes (up to ~2 minutes later); a visit in the chair, kept for later, cancelled or missed counts nothing | "visit {count} of {every}" | LIT `everySixth…` (counted only after `finish`), `aRewardVisitCancelled…` | OK-tested |
| 22.3 | Visits before Pro (F2), Grow → Pro on the 18th | A visit while on Grow never counts; counting from the first moment the salon is seen on Pro (`proFrom`) | Y01 "Visits count from the day your salon is on Pro" | LIT `everySixth…` (17th on Grow, 18th on Pro) | OK-tested |
| 22.4 | Spec 35: two visits the same day; across midnight IST | One counts per India day of the visit's start; 11:40 PM and the next 12:50 AM are two days | — | LIT `everySixth…` (18th 10:00 + 23:40 = one; 19th 00:50 = next) | OK-tested |
| 22.5 | Spec 36: reward visit cancelled or no-show | The reward goes back to EARNED (LoyaltyJob); kept walk-in cancelled, booking no-show, booking cancelled by the customer | — | LIT `aRewardVisitCancelledOrMissedGivesTheRewardBack` | OK-tested |
| 22.6 | Spec 37: 100% reward | Every line ₹0 (`pricedAs: LOYALTY`); "free" only at 100% (other percents never below ₹1) | "That visit is free" | LIT `theOfferWins…A100PercentRewardIsFree`, LT `theRewardPriceIs…` | OK-tested |
| 22.7 | Spec 38: offer and reward the same day | Each service the lower of offer and reward (equal: the offer); the reward is used when it lowers one; lowers none → offer lines, `loyaltyKept: true`, the reward stays EARNED | W10 | LIT `theOfferWins…`, `theWalkInFormsPrices…`, LT `eachServiceTakesTheLower…`, `theSameTotalKeeps…` | OK-tested |
| 22.8 | The screen's total without the reward | 409 `PRICE_CHANGED`, `details.pricePaise` = the reward total; nothing saved, the reward stays | Today's PRICE_CHANGED | LIT `theOfferWins…` (stale total) | OK-tested |
| 22.9 | Spec 34: change 6 → 8 with customers at 5; % changed | Visits stay; the earned reward keeps its % (50); the other customer now needs 7; 8 → 4 with 3 counted: reward due at once at the new % | Y06 `changeNote` | LIT `aChangeOfTheRule…` | OK-tested |
| 22.10 | Spec 33: 3, 12, 5 %, 120 % | 400 `VALIDATION_FAILED`, `details.every` / `details.percent` (both when both); unknown field 400 `UNKNOWN_FIELD` | `badEvery`, `badPercent` | LIT `theOwnerChangesTheRule…`, LT `theOwnersRuleIs…` | OK-tested |
| 22.11 | Spec 39: salon leaves Pro (Pro → Grow on 10 Jan, a new year) | The hourly check writes `pro_until`; no new counting; `number` → `available: false`, the earned `reward` still shown and used for 30 days, then list price; Loyalty screen `available: false`; PUT 409 `PLAN_FEATURE` | Loyalty row goes | LIT `leavingProGives…`, LT `onProTheRowSaysSo…` | OK-tested |
| 22.12 | Back on Pro later | A new `proFrom` (now); earned rewards and visits kept | — | LIT `leavingProGives…` (end) | OK-tested |
| 22.13 | Helper / barber | Helper reads (200), PUT 403 `OWNER_ONLY`; barber GET 403 `NOT_ALLOWED`; the counter's number lookup: anyone with walk-in access | Y-screens read-only for helpers | LIT `theOwnerChangesTheRule…` | OK-tested |
| 22.14 | Rewards given: more than one page | 30 a page, newest first, `rewardsNext` → `GET /salon/loyalty/rewards?afterAt&afterId`; who, %, ₹ off, the visit's day, barber | Y05 | LIT `rewardsGivenComeThirtyAPage…` (31) | OK-tested |
| 22.15 | Two walk-ins at once with the same number (many at once) | The reward's row is locked while priced: one visit gets it, the other list/offer price | — | LIT `twoWalkInsAtOnce…` | OK-tested |
| 22.16 | Visits count for 12 months after the last | A gap of more than 365 days starts the count again; exactly 365 still counts | Y01 terms | LT `visitsCountForTwelveMonths…` | OK-tested |
| 22.17 | A walk-in without a number / name only (C09) | Never counted, never a reward | "count only with their number" | Code (`who` null; follow-up rows only with a number) | OK-untested |
| 22.18 | A free service only (₹0 list) | Not counted (no priced service), no reward earned or held | — | LIT `aFreeServiceOnlyVisitCountsNothing` | OK-tested |
| 22.19 | An online customer's booking | Priced with their reward in the booking's answer (`totalListPricePaise` shows the struck total); a booking moved to another time keeps the reward when still lower, else gives it back | Customer app (not drawn) | LIT `aRewardVisitCancelled…` (booking), `aMovedBookingKeepsTheRewardWhenStillLowerElseGivesItBack` (move) | OK-tested |
| 22.20 | The customer deletes their account | Their counted visits and unused rewards go; rewards given stay in the salon's list (nameless) | — | Code (`LoyaltyAccountDeletion`) | OK-untested |
| 22.21 | A customer with no visit for 12 months (M5) | Nightly at 3 AM India time their loyalty rows go (walk-ins' numbers kept no longer than the walk-in rows) | — | Code (`LoyaltyStore.forgetOld`) | OK-untested |
| 22.22 | Support deletes one walk-in number (M11) | The number's counted visits and unused rewards at that salon go; rewards given keep their row without the number (`who` = 'D' + id); a closed salon's loyalty the same (M10). Done by Arjun in `cecafee` | — | WWIT `aNumberGoes12MonthsAfterItsLastVisit…SupportCanDeleteOneSooner` | OK-tested |
| 22.23 | Spec 40: offer from the salon's first weeks (O02) | `usual: null` when the salon was approved after the comparison period began; approved exactly at its start: a number | `resultTooNew` | PIIT `noUsuallyWhenTheSalonWasnt…` | OK-tested |
| 22.24 | Spec 41: offer ended early | Counted for the hours it ran (to the end moment); usually: the same hours moved back by the days it ran | O01 | PIIT `anOfferEndedEarly…` | OK-tested |
| 22.25 | Offer with hours (2–5 PM) over 3 days | Visits whose start is in [2 PM, 5 PM) those days; usually the 3 days before, same hours; cancelled ones never | O01 `resultCount` | PIIT `anEndedOffersVisitsInItsHours…` | OK-tested |
| 22.26 | Offer across the new year (1–2 Jan) | Usually 30–31 Dec | — | PIIT `acrossTheNewYear…` | OK-tested |
| 22.27 | A running offer / another salon's / barber / Grow | 409 `WRONG_STATUS` (last day not over, not ended); 404 `OFFER_NOT_FOUND`; 403 `NOT_ALLOWED`; 409 `PLAN_FEATURE` | Line shown only on ended offers | PIIT `onlyEndedOffers…` | OK-tested |
| 22.28 | Monday summary, Monday 8:00 IST | Once per Pro salon per Monday (`salon_summary_sent` WEEKLY), to the owner (not helpers): "Last week: {visits} visits" (one: "Last week: 1 visit", `SALON_WEEK_SUMMARY_ONE`) / "The week before: {before}. ₹{income} recorded, {newCustomers} new customers." (rupees grouped the Indian way, ₹12,450), opens `/salon/dashboard`; values `visits`, `before`, `income`, `newCustomers` | N01 | PIIT `mondayAtEight…` | OK-tested |
| 22.29 | Midnight Sunday → Monday; the week across the new year | A visit at 00:05 Monday is that week; 23:50 Sunday is last week; 00:10 this Monday is not; 28 Dec–3 Jan counts both years | — | PIIT `mondayAtEight…`, `aWeekAcrossTheNewYear…` | OK-tested |
| 22.30 | Spec 42: salon closed all last week | Not sent; Grow salons not sent; owner switched it off: not sent; then the search stops for the day (`salon_summary_done`) | — | PIIT `notSentWithoutVisits…` | OK-tested |
| 22.31 | Before 8 / on a Tuesday | Nothing | — | PIIT `mondayAtEight…` | OK-tested |
| 22.32 | The Monday choice | `weekly` in `GET/PUT /salon/summaries`: a Pro owner's true/false; null for helpers, barbers and below Pro; helper PUT 403 `OWNER_ONLY`; Grow owner PUT 409 `PLAN_FEATURE` | N02 `summaryWeekly` | PIIT `theMondayChoiceIs…`, `SalonDayHelpIntegrationTest` (barber: null) | OK-tested |
| 22.33 | The summary's numbers match the Dashboard | Visits = completed by start, income = booked prices, new customers keyed as on Customers | — | PIIT (counts by hand); code (same predicates as DashboardStore) | OK-tested |
| 22.34 | Tickets from a Pro salon | `pro: true` when made (owner, helper, barber), not for Grow or customers; stays when the salon drops later; new tickets then aren't; `GET /admin/tickets?pro=true` | Admin (not read here) | PSIT `ticketsFromAProSalon…` | OK-tested |
| 22.35 | Spec 43: Call me back twice | 409 `CALLBACK_WAITING` with the waiting one's `askedAt`, `phone`, `inCallHours`; one ticket | P02 | PSIT `theOwnerAsksOnce…`, `onlyTheOwner…TwoTapsAtOnce…` | OK-tested |
| 22.36 | Spec 44: 6:59 PM / 7:01 PM / 2 AM | `inCallHours` true from 10:00 to 18:59, false from 19:00 to 09:59 (India) | P02/P03 | PSIT `callHoursAreTenToSeven…` | OK-tested |
| 22.37 | Support marks it called | `POST /admin/tickets/{id}/called` → `callbackDoneAt`; again: 409 `WRONG_STATUS`; the owner may ask again | Button back | PSIT `theOwnerAsksOnce…` | OK-tested |
| 22.38 | Helper / Grow owner / a customer asks | 403 `OWNER_ONLY` / 409 `PLAN_FEATURE` / 409 `PLAN_FEATURE`; Grow → Pro mid-month: allowed from then | Card only on Pro | PSIT `onlyTheOwner…` | OK-tested |
| 22.39 | Owner without a verified email asks | 403 `PROFILE_INCOMPLETE` (as Need help) | Today's Help text | Code (`TicketService.ask`) | OK-untested |
| 22.40 | Due this week / Customers Due on Grow and Pro (own gap) | A customer with 3+ visit days is due after their own usual gap (median of the last up to 5 gaps, 7–180 days), as their come-back reminder; Start: the services' days; both lists the same people and count | Due | DQIT `growAndProUseTheCustomersOwnGap…`, SCT `theDueChipUsesTheOwnGap…` | OK-tested |
| 22.41 | Spec 20a: a service with 0 days | Never due, own gap included | V01 | DQIT (Farid) | OK-tested |
| 22.42 | Due across midnight IST | The week moves at 00:00 India time; a visit ending after midnight counts from its India end date | — | DQIT `theOwnGapMovesWithMidnightInIndia` | OK-tested |
| 22.43 | Siddharth: Due's due day once per customer | `d AS MATERIALIZED`: the same rows, counts and order as inlined (pages 1, 3, 100; own gap on and off; an empty range) | — | DQIT `theMaterializedDueDayGivesTheSameRows…` | OK-tested |
| 22.44 | Siddharth: read limits | 2 Customers lists and 1 heavy Dashboard read at once per server (properties and code defaults); the 3rd list is 503 `SERVICE_BUSY` | The usual wait | RLDT | OK-tested |
| 22.45 | Many at once: LoyaltyJob on two servers, a burst of completions, a long AutoEnd round | One server at a time (job lease) and the read position under its row lock; 500 visits a batch by (completed, id). Each round re-reads the last 30 minutes before the position and skips visits already read (`loyalty_seen`, kept 2 days), so a visit stamped early but committed late (AutoEnd's one `now` for all its batches) is still counted, once | — | LIT `aVisitCompletedLateInALongAutoEndRoundIsStillCounted` | OK-tested |
| 22.46 | The walk-in form with a number typed | `POST /salon/walk-ins/prices`: every service priced by the backend for that number (`pricedAs`, `reward`); the chosen services' sum is the total `POST /salon/walk-ins` accepts; the number never in a URL; 400 `INVALID_PHONE` | W08–W11 prices | LIT `theWalkInFormsPrices…` | OK-tested |
| 22.47 | The counter's "visit N of 6" | `count` = visits already counted, not this one: this visit is `count + 1`; with `reward` set it is the reward visit and `count` is 0 | W08 | LIT `everySixth…` (1 → … → 4, then reward with 0) | OK-tested |
| 22.48 | A customer's page: loyalty | `GET /salon/customers/{id}/loyalty`: `{countsForLoyalty, count, every, percent, reward, given}`; name-only walk-in: `countsForLoyalty: false`; helper reads; unknown id 404; Grow 409 `PLAN_FEATURE` | C08, C09 | LIT `aCustomersPageShowsTheirLoyalty…` | OK-tested |
| 22.49 | The offers list with many ended offers (no request storm) | One call `GET /salon/offers/results?ids=…` (1–30), in the order asked, running/unknown left out; 31 ids 400; Grow 409 | O01 lines | PIIT `theOffersListAsksForItsEndedOffersInOneCall` | OK-tested |
| 22.50 | A visit priced with a reward, read later | `loyaltyPercent` stays on its `LOYALTY` lines on every read (the day, history, the customer's booking): read from the reward it holds or used | "loyalty reward" line | LIT `everySixth…` (history), `aRewardVisitCancelled…` (booking, day) | OK-tested |
| 22.51 | Due's "Clozest reminds N" with walk-ins | Online customers whose reminder is still to go, plus walk-ins whose number's latest row has a WhatsApp yes, not STOPPED, with that visit's reminder still to go; a later "no" at the counter takes them out | Due | DQIT `walkInsClozestRemindsOnWhatsApp…`, DT `dueSaysClozestReminds…` | OK-tested |
| 22.52 | `GET /help/callback` with none | JSON `null`, `application/json` | Card without "asked" | PSIT `theOwnerAsksOnce…` | OK-tested |
| 22.53 | Deploying V140 on a busy database | V140 adds the checks NOT VALID; V142 validates them on its own (SHARE UPDATE EXCLUSIVE: bookings go on) | — | `MigrationLockTimeoutTest`; code | OK-untested (by reading) |
| 22.54 | Cancel a booking holding a reward and book again at once (N1) | The reward is given back in the cancel's own transaction (a trigger on every move to CANCELLED or NO_SHOW, any path), so the new booking uses it without waiting for LoyaltyJob | Customer app | LIT `cancelAndAddAgainAtOnceUsesTheRewardWithoutWaitingForTheJob` | OK-tested |
| 22.55 | The owner lowers the rule and a customer already has enough visits (N2a, S4) | The reward is made in the same save: the free times show it at once and the booking charges the same | Free times, booking | LIT `theFreeTimesShowARewardDueAtOnceAfterTheRuleIsLoweredAndTheBookingChargesIt` | OK-tested |
| 22.56 | A salon back on Pro long after it left (N2b) | An earned reward from before is shown and charged | Free times, booking | LIT `aSalonBackOnProLongAfterItLeftShowsAndChargesTheEarnedReward` | OK-tested |
| 22.57 | Free times while moving a booking that holds a reward (N2c) | `moving=` shows the held reward and each start's `rewardTotalPaise` as the move charges it | Customer app | LIT `aMovedBookingKeepsTheReward…` | OK-tested |
| 22.58 | The price changed between the free times and the tap (N3) | `POST /bookings` with a different `expectedPricePaise`: 409 `PRICE_CHANGED`, `details.pricePaise`; nothing booked | "Check the new price" | LIT `theFreeTimesShowARewardDueAtOnce…` | OK-tested |
| 22.59 | Free times vs booking within a minute of a completion | Both read the same earned reward; a completion is counted for both by LoyaltyJob about a minute later (`LAG`), never by one first | — | Read from the code (both read the same `loyalty_rewards` row; only LoyaltyJob counts a completion). LIT `cancelAndAddAgain…` tests a cancel and a new booking, not a completion between the free times and the tap (Sneha's L6) | OK-untested |
| 22.60 | No visit for 12 months, and a regular (S5) | The gone customer's visits and rewards go at the 3 AM run; a regular keeps theirs | — | LIT `aCustomerWithNoVisitFor12MonthsLosesTheirLoyaltyAndARegularKeepsOldVisits` | OK-tested |
| 22.61 | A regular's visits before their latest reward (D6, Siddharth) | Deleted at the 3 AM run once a week old; the count and rewards given unchanged | — | LIT `aRegularsVisitsBeforeTheirLatestRewardGoOnceAWeekOldAndTheCountIsTheSame` | OK-tested |
| 22.62 | A deleted account (S5) | Its birthday, counted visits and unused rewards go in the deletion's transaction | — | LIT `aDeletedAccountsBirthdayAndLoyaltyGoAtOnce` | OK-tested |
| 22.63 | A Pro call-back asked at 14:00 / at 09:30 (D2) | Due 10:00 the next morning / 10:00 the same day (`callbackDueAt`); in Due soon, then Overdue, and their counts; resolving or auto-closing sets `callbackDoneAt` | Admin helpdesk | PSIT `aCallBackIsDueTheNextCallHoursMorningAndResolvingItCountsAsCalled` | OK-tested |
| 22.64 | Customers Due on a 60k-visit Pro salon (D1, Siddharth) | The last visit's LATERAL kept from the pull-up (`OFFSET 0`): 16.9 s → ~1 s measured; same rows, order, count | Customers Due | DQIT `theCustomersDueListKeptFromPullingUpTheLastVisitGivesTheSameRows` | OK-tested |
| 22.65 | Offer results for 30 long offers (D3, Siddharth) | 3 reads (offers by `id = ANY`, first approval, all windows' visits grouped by set) instead of ~91; each offer's numbers its own | O01 | ORT `thirtyOffersAreThreeReadsAndEachKeepsItsOwnNumbers`, PIIT `theOffersListAsks…` | OK-tested |
| 22.66 | LoyaltyJob's hourly plan check and count over many Pro salons (D6, Siddharth) | Each page's / batch's plans in one read per source (`SalonFeatures.Cache.load`) | — | SFT `aBatchsPlansAreOneReadAndASalonWithoutOneIsOnStart` | OK-tested |
| 22.67 | A super admin stops a salon's AutoPay (D5) | Reason 3–300 characters; Razorpay cancelled after the commit; timeline note; 409 `NO_AUTOPAY` / `SUBSCRIPTION_NOT_STARTED`; field agents 403 | Admin salon page | SIT `aSuperAdminStopsAutoPayWithAReasonOnTheTimelineAndRazorpayIsAskedToCancel` | OK-tested |
| 22.68 | A charge whose webhook was lost (D7) | "Check payment again" applies the missed charge as its webhook would (paid time, message, ledger), once; a late webhook changes nothing; Razorpay down 503 | Admin salon page | SIT `aSuperAdminChecksAPaymentAgainAndAChargeWhoseWebhookWasLostIsApplied` | OK-tested |
| 22.69 | Refunds that don't go through (D6) | Listed (failed, or 3 tries) newest first, counted for the alert, ERROR each try; settled by hand with a note; 409 `NOT_FAILING` | Admin payments | SIT `refundsThatDontGoThroughAreListedCountedForTheAlertAndSettledByHand` | OK-tested |
| 22.70 | A Pro ticket older than a page of others | First on page 1 ("we reply to Pro salons first"); the cursor (pro, lastMessageAt, id) gives the rest, nothing twice, with or without `beforePro` | Admin ticket list | PSIT `proTicketsComeFirstOnEveryPageAndTheCursorCarriesPro` | OK-tested |
| 22.71 | The admin "Call-backs waiting" view | Waiting ones, oldest due first, with salon name, the owner's number, due time and overdue; called ones leave; not support: no page | Admin helpdesk | PSIT `callBacksWaitingAreListedOldestDueFirstWithTheSalonAndTheNumberForSupportOnly` | OK-tested |

## Panel round: message words (`fix/panel-rahul`, from `feat/grow-pro` `7a3cd1c`)

The backend panel's findings A7, A10–A12, P11 and the service names' "and". English final; hi, te, kn, mr, ta
checked by Lakshmi (language reviewer, `lakshmi/grow-pro-notices`; the `_NEWONE` and `_ONE_NEWONE` keys in
`lakshmi/grow-pro-notices-2` `c444f9d`), no draft markers left in any notices file. Tests: `PNT` = `PanelNoticeTextsTest`, `SWNT` =
`SalonWeekNoticeTest`, `VRT` = `VisitRulesTest`, `SIT` = `SubscriptionIntegrationTest`, `PCIT` =
`PlanChangeIntegrationTest`, `WWIT` = `WalkInWhatsAppIntegrationTest`, `BIT` = `SalonBookingIntegrationTest`, `BWIT`, `PIIT`.

| # | Scenario | Message | Test | Verdict |
|---|---|---|---|---|
| P.1 | A customer's birthday wish in the app (A7) | `BOOKING_BIRTHDAY` "Happy birthday!" / "Wishes from {salon}, on Clozest." from notices/*.properties, so a Hindi or Telugu reader gets theirs | PNT `theAppBirthdayWish…`, WWIT `birthdaysAreWished…` | OK-tested |
| P.2 | Monday summary, many visits / one visit (A10) | "Last week: 23 visits" / "Last week: 1 visit" (`_ONE`); body "The week before: 18. ₹12,450 recorded, 4 new customers." | SWNT, PNT, PIIT `mondayAtEight…` | OK-tested |
| P.3 | Monday summary with 1 new customer | "…recorded, 1 new customer." (`_NEWONE`, and `_ONE_NEWONE` with one visit too), in all six languages (checked by Lakshmi) | SWNT `oneNewCustomer` | OK-tested |
| P.4 | Leave messages (A11) | Owner "{name} asked for leave" / "{when}. Open Barbers' week to answer."; barber: declined "Your leave request wasn't approved" / "{when}", closed "Leave request closed" / "{when}. Ask the owner.", lapsed "Leave request not answered" / "{when}. Ask the owner." | PNT `leaveRequests…`, BWIT | OK-tested |
| P.5 | Salon hidden (A12) | "…takes no new online bookings. Pay for {plan} (₹{price} a month) in Clozest to show it again. Bookings already made stay." | PNT, SIT `ownersAreToldAWeekBefore…` | OK-tested |
| P.6 | AutoPay stopped (A12) | "AutoPay for your salon has stopped. Your salon stays on Clozest until {day}; open Clozest to pay and keep taking online bookings." | PNT, SIT (halted) | OK-tested |
| P.7 | A week before a trial ends, no plan picked (no Razorpay AutoPay made, no Google Play) (A12) | `SUBSCRIPTION_ENDING` with the words of `SUBSCRIPTION_ENDING_PICK`: "Pick your plan and set up AutoPay in Clozest so customers can keep booking you. Nothing is taken before {day}." A salon with a plan's AutoPay made keeps "Set up AutoPay (Clozest Grow, ₹999 a month)…" | PNT, SIT `ownersAreToldAWeekBefore…` | OK-tested (the picked case: OK-untested) |
| P.8 | Prices over ₹999 (P11) | Indian grouping everywhere a message names a price or takings: ₹1,999; ₹12,450; ₹1,00,000 (AutoPay on, paid, failed, ended, hidden, the approval's trial line, the Monday summary) | PNT `rupeesAreGrouped…`, PCIT (₹1,999) | OK-tested |
| P.9 | A walk-in's WhatsApp come-back with several services | The names joined with the walk-in's language's "and" (list.and: hi "और", te ", "), not the English "and" | VRT | OK-tested |
| P.10 | A customer opens clozest.in/?from=1001 (a walk-in's first WhatsApp message) | `GET /salons/by-code/1001` → `{"id": …}`, then the salon's page; the link itself carries the numeric shop_code, never the UUID (Kiran's `fix/panel-kiran`, WWIT checks the exact URL) | BIT `aSalonsNumberFindsItsIdForTheCustomerApp` | OK-tested |
| P.11 | A wrong number in the link (letters, 1000 or below, 13+ digits) | 400 `VALIDATION_FAILED` (`code`) | BIT same | OK-tested |
| P.12 | An unknown number, a kirana's, a suspended salon's | 404 `SALON_NOT_FOUND` | BIT same | OK-tested |
| P.13 | The salon is hidden for not paying, then pays | 404 `SALON_NOT_FOUND` while hidden; found again once paid | SIT `aLapsedSalonIsHidden…` | OK-tested |
| P.14 | Signed out; a script trying numbers | 401; counted with the salon page reads (429 past 60 a minute) | BIT `aSalonsNumberCountsAsASalonRead` | OK-tested |

## M13. Support deletes an account on a verified request (Google Play's delete without the app)

Checked on `feat/grow-pro` `eb6229d`. `SADIT` = `SupportAccountDeletionIntegrationTest` (real Postgres and Redis).

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| M13.1 | A customer asks on their ticket to delete their account | Check: `kind CUSTOMER`, name, `shop null`; delete with that `userId`: 200, the app's own deletion (devices signed out, details wiped) | Ticket buttons | SADIT `aCustomersAccountIsDeleted…` | OK-tested |
| M13.2 | A salon owner on a paid plan (Razorpay AutoPay on, Google Play renewing) | Check: `SHOP_OWNER` with the shop, `autoPay`/`googlePlay` true; delete: the shop closed first by the owner's own close (AutoPay cancelled at Razorpay, Play stopped renewing, members out), then the account | Ticket buttons | SADIT `anOwnersSalonOnAPaidPlanIsClosed…` | OK-tested |
| M13.3 | The same delete tapped again; two taps (or two people) at once; the same person's other ticket (Sneha's L6) | 200 `alreadyDeleted: true` (the other ticket's check `deleted: true`), deleted once (a lock per account), one log row | — | SADIT `aCustomersAccountIsDeleted…`, `twoTapsAtOnceDeleteTheAccountOnce`, `theSamePersonOnTwoTicketsIsDeletedOnce…` | OK-tested |
| M13.4 | A field agent; a support person on a ticket not theirs; an unknown ticket | 403 `SUPPORT_ONLY`; 404; 404 | — | SADIT `onlySupportOnTheirOwnTickets…` | OK-tested |
| M13.5 | An email whose sender wasn't proven (may be forged) | 409 `REQUEST_NOT_VERIFIED` (check and delete), nothing deleted | "Ask them to write from the app" | SADIT `onlySupportOnTheirOwnTickets…` | OK-tested |
| M13.6 | The ticket names no live account; a team member's account | 404 `ACCOUNT_NOT_FOUND`; 409 `TEAM_MEMBER` | — | SADIT `onlySupportOnTheirOwnTickets…` | OK-tested |
| M13.7 | Step 2 with another account than step 1 named | 409 `ACCOUNT_CHANGED`, nothing deleted | "Check again" | SADIT `onlySupportOnTheirOwnTickets…` | OK-tested |
| M13.8 | Many checks or deletions (a stolen support login) | 30 an hour per person, then 429 with Retry-After; Redis down: 503 `SERVICE_BUSY` | "Wait" | SADIT `checksAndDeletionsAreLimitedPerSupportPerson`, `SupportAccountDeletionTest.redisDownAnswers503AndDeletesNothing` | OK-tested |
| M13.9 | The change log | `admin_events` per check and deletion: who, when, `ticket CLZ-…, user <id>[, shop <id>]`; never a phone or email; the ticket's history `ACCOUNT_DELETED` | Team log, ticket | SADIT `aCustomersAccountIsDeleted…`, `anOwnersSalon…` | OK-tested |
| M13.10 | The app would refuse now (a booking about to start) | Its own 409 unchanged (`BOOKING_SOON`), for a customer and for an owner; nothing closed or deleted (one transaction) | — | SADIT `aBookingAboutToStartGetsTheAppsOwnRefusalAndNothingIsClosedOrDeleted` | OK-tested |
| M13.11 | N1: a ticket made by hand (`EMAIL_MANUAL`) with "phone confirmed" ticked, no code read back | Check and delete 409 `CODE_NEEDED`, nothing deleted (the tick is never enough) | "Send a code" | SADIT `aRequestMadeByHandIsVerifiedOnlyByTheCodeReadBack…`, `SupportAccountDeletionTest.aTicketMadeByHandIsNeverVerified…` | OK-tested |
| M13.12 | N1: send-code, then a wrong code, the code for another account, the right code, the same code again, 31 minutes later | 202 `sentTo "ending 06"` (SMS to the account's own phone); 400 `WRONG_CODE`; 409 `ACCOUNT_CHANGED`; 200 `verifiedUntil`; 400 (used); `CODE_NEEDED` again; within 30 minutes check and delete 200; ticket history `ACCOUNT_CODE_SENT`, `ACCOUNT_CODE_VERIFIED` (no number, no code) | Code box | SADIT `aRequestMadeByHand…` | OK-tested |
| M13.13 | N1: send-code on a ticket from the app | 409 `CODE_NOT_NEEDED` | — | SADIT `aRequestMadeByHand…` | OK-tested |
| M13.14 | N1: code tries and sends | The login code's limits (5 tries a code, 10 wrong a day, 3 sends to a phone in 10 minutes, the SMS budget), and 30 an hour per support person | "Wait" | code (`OtpService`, `ticket()`) | OK-untested |
| M13.15 | N1(b): any support deletion | The super admins emailed (`SUPPORT_ACCOUNT_DELETION`, 30 an hour): the ticket's number, ids, the source; no phone, email, name or 10-digit run | Email | SADIT `aRequestMadeByHand…` | OK-tested |
| M13.16 | Neha's L1: an owner's AutoPay cancel not yet confirmed by Razorpay | `autoPayStopped: true, autoPayStopPending: true`; no refund queued or waiting | "AutoPay stop pending" | SADIT `anOwnersSalonOnAPaidPlanIsClosed…` | OK-tested |

## 23. Security alerts and JSON logs (H3 and M7 of the pre-launch audit; no migration)

Checked on `feat/security-alerts` (from `feat/grow-pro` `7a3cd1c`). Tests: `SAIT` = `SecurityAlertsIntegrationTest`,
`SAT` = `SecurityAlertsTest`, `JLFT` = `JsonLogFormatTest`. (The section number may change when other rounds merge
the scenario list.)

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 23.1 | An admin passes the admin website's email step | 200 as before; the super admins get "Clozest security: <name> (<role>) signed in to the admin website" with India's time | Email | SAIT `anAdminSignInEmails…` | OK-tested |
| 23.2 | An admin signs in with the phone code only (no email step) | As before; no alert (no admin access yet) | — | SAIT `anAdminSignInEmails…` | OK-tested |
| 23.3 | A super admin adds someone to the team | As before; "an admin was added": who did it, who, the role | Email | SAIT `addingChanging…` | OK-tested |
| 23.4 | A member's role or designation, phone or email changes | As before; "an admin's access was changed": what changed, never the old or new number or email | Email | SAIT `addingChanging…` | OK-tested |
| 23.5 | Only a member's name or pincodes change | As before; no alert | — | SAIT `addingChanging…` (name) | OK-tested |
| 23.6 | A member is removed | As before; "an admin was removed" with the role they had | Email | SAIT `addingChanging…` | OK-tested |
| 23.7 | A copied refresh token comes back (not on the team) | 401 `REFRESH_TOKEN_REUSED` as before; "a sign-in was copied" with the account id only (no phone, no token) | Email | SAIT `aCopiedRefreshToken…` | OK-tested |
| 23.8 | The same copied token comes back again | 401 `INVALID_REFRESH_TOKEN`; no second alert (the sessions ended once) | — | SAIT `aCopiedRefreshToken…` | OK-tested |
| 23.9 | A copied token of a team member | As 23.7, "a team member's sign-in was copied" with name and role | Email | code (`TeamAlerts.tokenReused`) | OK-untested |
| 23.10 | A retry within 60 s, or the reload grace | As before ("sign in again" or a new pair); no alert | — | AuthIntegrationTest (existing rows) | OK-tested |
| 23.11 | One support person: 20 walk-in lookups in an hour | As before; no alert | — | SAIT `moreThan20WalkInLookups…` | OK-tested |
| 23.12 | The 21st lookup within that hour, and more after it | As before (429 past 30); one alert for the hour, without the number | Email | SAIT `moreThan20WalkInLookups…` | OK-tested |
| 23.13 | One support person: 3 walk-in deletes within an hour, then a 4th | As before; one alert at the 3rd, none at the 4th; no number, no salon | Email | SAIT `aBurstOfWalkInDeletes…` | OK-tested |
| 23.14 | Two support people, 15 lookups each | Each person has their own count: no alert | — | code (key per person) | OK-untested |
| 23.15 | A flood: many alerts of one kind in an hour | At most 10 (token, walk-ins) or 20 (sign-in, team) emails of that kind an hour across servers; the rest only as warn log lines; other kinds still sent | Email | SAIT `aFloodSends…` | OK-tested |
| 23.16 | Redis down while alerts come | Each server counts its own hourly allowance (no unlimited emails); walk-in alerts skipped (lookups are 503 then; deletes still in `admin_events`) | — | SAT `withRedisDown…` | OK-tested |
| 23.17 | A caller writes a phone number into an alert by mistake | Hidden as "(number hidden)" in subject and body (+91, spaces, a leading 0); ids, counts and times kept | Email | SAT `phoneNumbers…`, SAIT `aNumberAnyCaller…` | OK-tested |
| 23.18 | The email provider down, or no super admin with a verified email | The action goes through; error / warn log line ("reached no super admin"); not retried | — | code (`SecurityAlerts.queue`, `TeamEmailSender`) | OK-untested |
| 23.19 | The change being alerted about rolls back | No email (sent after commit only) | — | code (`SecurityAlerts.send`) | OK-untested |
| 23.20 | Any log line | One JSON object on one line: time, level (debug/info/warn/error), logger, message, requestId (in a request), thread, error (stack trace) | — | JLFT | OK-tested |
| 23.21 | A message containing line breaks, quotes or control characters | Escaped; the line stays one line (no forged lines) | — | JLFT `aLineHas…`, `controlCharacters…` | OK-tested |
| 23.22 | Every reply | `X-Request-Id`: 16 hex characters, new for each request, made by the server | — | SAIT `theUptimeCheck…` | OK-tested |
| 23.23 | An outside uptime check on `/actuator/health` | 200 `{"status":"UP"}` (plus the probe group names) only, no token, no details; 503 DOWN when the database doesn't answer | — | SAIT `theUptimeCheck…`; AuthIntegrationTest | OK-tested |
| 23.24 | Many sign-ins at once (a morning of admins) | Each alert is one Redis count and a queued email (the bounded background line; the caller's thread only when it is full); the sign-in never waits on the email provider | — | code | OK-untested |

## 24. The Play review number (G1 of the Play launch plan; V160–V161: `admin_events` takes PLAY_REVIEW_SIGN_IN)

Tests: `PRIT` = `PlayReviewIntegrationTest`, `PRNT` = `PlayReviewNumberTest`, `BIT` = `SalonBookingIntegrationTest`.

| # | Scenario | API answer | Screen | Test | Verdict |
|---|---|---|---|---|---|
| 24.1 | `PLAY_REVIEW_PHONE` and `PLAY_REVIEW_CODE` unset (the default) | That number signs in with an SMS code like any other | As always | PRNT `offUnless…` | OK-tested |
| 24.2 | Only one set, a code not 6 digits or easy (111111, 123456, 654321), a number that isn't Indian mobile | The server refuses to start (IllegalStateException naming the variable) | — | PRNT `oneWithoutTheOther…` | OK-tested |
| 24.3 | The reviewer asks for a code | 202; no SMS sent, none counted against the SMS budget | Code screen | PRIT `theReviewerSignsIn…` | OK-tested |
| 24.4 | The reviewer types the fixed code | 200; a test account (first time) or their test account; security log, `admin_events` PLAY_REVIEW_SIGN_IN, the super admins emailed (no number, no code) | Signed in | PRIT `theReviewerSignsIn…` | OK-tested |
| 24.5 | A refresh days later, OTP test mode off | 200: the review account stays signed in | — | PRIT `theReviewerSignsIn…` | OK-tested |
| 24.6 | A wrong code; 10 tries in an hour then the right one | 400 `WRONG_CODE`; 429 `TOO_MANY_REQUESTS` from the 11th (right or wrong), one "being guessed" email; nothing created | "Wrong code" / "Wait" | PRIT `aWrongCode…` | OK-tested |
| 24.7 | That number belongs to a real account (not a test account), or an admin (even one marked as a test account) | 400 `WRONG_CODE`; no alert, no sign-in logged | "Wrong code" | PRIT `neverARealAccount…` (real), `neverAnAdminEvenOneMarkedAsATestAccount` (admin) | OK-tested |
| 24.8 | The review account made a member of a salon with a real owner | Its refresh 401 `TEST_MODE_OFF`; sign-in 400 `WRONG_CODE` | Signed out | PRIT `neverARealSalon…` | OK-tested |
| 24.9 | Its own test salon's edit code | 202, no SMS; the fixed code unlocks editing (wrong: 400); counts as a try | Edit unlocked | PRIT `itsOwnTestSalons…` | OK-tested |
| 24.10 | Another number typing the review code | 400 (the normal SMS code check); the SMS code works; a real account | As always | PRIT `everyOtherNumber…` | OK-tested |
| 24.11 | The variables taken off after approval | Next refresh 401 `TEST_MODE_OFF` (within 15 minutes); the number gets SMS codes again | Signed out | code (`requireLive`) | OK-untested |
| 24.12 | Redis down while the code is typed | 503 `SERVICE_BUSY`, never let through | "Try again" | code (`PlayReviewNumber.check`) | OK-untested |
| 24.13 | The reviewer books at a salon whose owner isn't a test account (a real salon); at a test salon (the review salon) | 409 `REVIEW_TEST_SALONS_ONLY`, nothing booked; at a test salon 201 as usual; every other customer as before (no read while the number is off) | "This review account can book only at the review salon" | BIT `thePlayReviewAccountBooksOnlyAtATestSalon` | OK-tested |
| 24.14 | N6: `PLAY_REVIEW_PHONE` is a live real (not test) account's number when the server starts | The server refuses to start: "PLAY_REVIEW_PHONE is the phone number of a real Clozest account…"; a test account's or nobody's: starts | — | PRNT `aNumberARealAccountHas…` | OK-tested |
| 24.15 | N7: the device name in the review sign-in email and its change-log row | Letters (with their vowel signs), digits and spaces only, at most 40; nothing left: "unknown device" | Email | SAT `aDeviceNameKeepsOnly…` | OK-tested |
| 24.16 | N3: a salon handed over to the Play review number, a test phone or a test account; a request accepted after the taker became a test account | 409 `HANDOVER_NOT_ALLOWED`, nothing asked or changed; the owner stays | "Can't be handed over to this number" | SOIT `neverHandedToThePlayReviewNumber…` | OK-tested |
