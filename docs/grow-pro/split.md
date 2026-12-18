# Grow and Pro backend: three streams

Arjun (backend lead), 17 Dec 2026. The contract all three build to: `docs/grow-pro/api.md`.

## Branches and merging (founder's rule, 17 Dec 12:20)

- `feat/grow-pro` is the team branch, stacked on `feat/remove-switches` (`8507a98`). It goes into the round's release
  branch as one piece; nothing goes to `main` directly.
- Associates branch from the **latest** `feat/grow-pro` (`git fetch origin +feat/grow-pro:refs/remotes/origin/feat/grow-pro`,
  check `git ls-remote`), open a normal PR with **base `feat/grow-pro`**, and never merge it themselves.
- Arjun reviews each PR, merges it into `feat/grow-pro` locally with a merge commit (`git merge --no-ff`; merges
  through the GitHub API are refused for agents), pushes, and waits for full CI on `feat/grow-pro` to be green before
  the next merge. A red merge is fixed on the associate's branch and merged again, never patched on `feat/grow-pro`.
- Before opening a PR an associate merges the latest `feat/grow-pro` into the branch (a merge, never a rebase:
  force-pushes are refused) and reruns CI.

## Stream A — Arjun (built: `e1b038c`, tests and the rest in progress)

WhatsApp queue, provider interface (`WhatsAppTemplates`, test double in tests), STOP/START (`WhatsAppReplies`), the
monthly cap, the walk-in tick's words and language, the number state, walk-in and app birthdays and the 10:00 wishes,
kept-time reminders (T1), walk-in come-back reminders (T2) with the own-gap rule (also for app customers), M5 (12-month
delete), M10 (birthdays go with the number), M11 (support's delete).

- Flyway: **V123–V129** (V123 is in).
- Owns: `salon/repo/WalkInWhatsAppStore`, `BirthdayStore`, `VisitFollowUpStore`, `CustomerStore` (walk-in part),
  `salon/service/WalkInWhatsApp`, `BirthdayJob`, `SalonWhatsApp`, `SalonFeatures`, `VisitFollowUpJob`,
  `salon/api/SalonWhatsAppController`, `common/notify/WhatsAppTemplates`, `common/context/WhatsAppReplies`,
  `helpdesk/service/ClozestTemplates`, the STOP/START hook in `helpdesk/service/WhatsAppInbox`.

## Stream B — associate 1: Barbers' week and leave requests

`GET /salon/week` (hours, breaks, leave, closed days for 7 days; the busy line from the Dashboard's busy hours),
leave requests (ask, take back, approve with today's leave rule and `BLOCK_CONFLICTS`, decline, lapse at the end of
the last day, `CLOSED` when the salon drops to Start), the four `SALON_LEAVE_` messages. api.md §3.

- Flyway: **V130–V139**. Starting point for V130 (the table as designed):

```sql
CREATE TABLE leave_requests (
    id UUID PRIMARY KEY, shop_id UUID NOT NULL, staff_id UUID NOT NULL,
    from_day DATE NOT NULL, to_day DATE NOT NULL,
    status VARCHAR(10) NOT NULL CHECK (status IN ('WAITING','APPROVED','DECLINED','TAKEN_BACK','LAPSED','CLOSED')),
    asked_by UUID NOT NULL, asked_at TIMESTAMPTZ NOT NULL, decided_by UUID, decided_at TIMESTAMPTZ, block_id UUID,
    CHECK (to_day >= from_day));
CREATE UNIQUE INDEX ux_leave_requests_waiting ON leave_requests (staff_id) WHERE status = 'WAITING';
CREATE INDEX ix_leave_requests_shop ON leave_requests (shop_id, status, asked_at);
CREATE INDEX ix_leave_requests_lapse ON leave_requests (to_day) WHERE status = 'WAITING';
```
- Owns new files only: `salon/repo/LeaveRequestStore`, `salon/service/BarbersWeek`, `salon/service/LeaveRequests`,
  `salon/service/LeaveRequestJob` (lapse and close), `salon/api/BarbersWeekController`.
- Uses, doesn't change: `SalonFeatures` (A), `SalonCalendar.setupDays`, `DashboardStore` busy hours.
- One shared touch: approving calls the leave path in `SalonDayService.addBlock`. Add a package-private method
  `addLeaveForRequest(...)` next to `addBlock` that reuses it, in one small commit; no other change to that file.

## Stream C — associate 2: loyalty, Pro insights, Monday summary, priority support, Due lists

Loyalty (settings, counting from the day the salon is on Pro, rewards, pricing hook, 30-day honour), "Did my offer
work?", the Monday summary (`WEEKLY`), priority support (Pro tag, call me back), and the own-gap rule in the
Dashboard's "Due this week" and the Customers "Due" filter (the reminder side is A's: reuse
`VisitFollowUpStore.ownGapAt`). api.md §4–§6.

- Flyway: **V140–V149**. Starting point (as designed):

```sql
CREATE TABLE loyalty_settings (shop_id UUID PRIMARY KEY, every_visit SMALLINT NOT NULL DEFAULT 6
    CHECK (every_visit BETWEEN 4 AND 10), percent SMALLINT NOT NULL DEFAULT 50 CHECK (percent BETWEEN 10 AND 100),
    pro_from TIMESTAMPTZ, pro_until TIMESTAMPTZ, updated_by UUID, updated_at TIMESTAMPTZ NOT NULL);
CREATE TABLE loyalty_visits (appointment_id UUID PRIMARY KEY, shop_id UUID NOT NULL, who VARCHAR(40) NOT NULL,
    day DATE NOT NULL, counted_at TIMESTAMPTZ NOT NULL);
CREATE UNIQUE INDEX ux_loyalty_visits_day ON loyalty_visits (shop_id, who, day);
CREATE TABLE loyalty_rewards (id UUID PRIMARY KEY, shop_id UUID NOT NULL, who VARCHAR(40) NOT NULL,
    percent SMALLINT NOT NULL, status VARCHAR(6) NOT NULL CHECK (status IN ('EARNED','HELD','USED')),
    earned_at TIMESTAMPTZ NOT NULL, appointment_id UUID, off_paise BIGINT, staff_id UUID, used_at TIMESTAMPTZ,
    CHECK ((status = 'EARNED') = (appointment_id IS NULL)));
CREATE UNIQUE INDEX ux_loyalty_rewards_open ON loyalty_rewards (shop_id, who) WHERE status <> 'USED';
-- salon_summary_sent / salon_summary_done kind CHECK gains 'WEEKLY'; salon_summary_settings ADD weekly BOOLEAN
-- tickets ADD pro BOOLEAN NOT NULL DEFAULT false, callback_at, callback_done_at; one waiting call-back per person
```
  (`who` = `'P'` + the 10-digit phone, or `'U'` + the user id, as `birthday_sent`.)
- Owns new files: `salon/repo/LoyaltyStore`, `salon/service/Loyalty`, `LoyaltyJob`, `salon/api/LoyaltyController`,
  `salon/service/OfferResults`, the weekly part of `SalonDaySummaryJob` / `SalonSummaries` / `SalonSummaryStore`,
  `helpdesk` call-back files (`CallbackService`, its controller), and the Pro tag via a new
  `common/context/ProSalons` interface implemented in salon (helpdesk can't read salon or shops).
- Shared touches (small, separate commits, flagged in the PR): the pricing hook in `SalonDayService.addWalkIn`
  (right after `SalonOffer.price(...)`: one call `loyalty.price(...)`) and `BookingService`'s booking price; the Due
  queries in `CustomerStore` (list part) and `DashboardStore`; `TicketService` ticket creation (the Pro tag).

## Shared files and who owns them

| File | Owner | Others |
|---|---|---|
| `SalonDayService` | A | B adds `addLeaveForRequest` only; C adds the loyalty price call only |
| `CustomerStore` | A (walk-in part) | C: the Due filter query only |
| `DashboardStore` | — | C: the Due query only |
| `README.md`, `docs/scenarios.md` | A (merges) | B and C each add their own section; A resolves conflicts at merge |
| `application.properties` | A | B and C add their own lines in their own block |
| `src/test/.../support/TestData.java` (`clean` table list) | A | each adds its new tables to the list |
| `notices/*.properties` | A | new keys at the end of each file, all six languages |

## Combining in the release

1. Merge order into `feat/grow-pro`: A's tests and remaining parts first, then B, then C (C's pricing hook needs A's
   walk-in code settled). Full CI after each merge.
2. `feat/grow-pro` (one PR, base `feat/remove-switches`, then `main` once #111 is in) goes into `release/<date>` with
   the apps' PRs; the contract check runs the apps' `e2e/mockApi.ts` against api.md and the backend.
3. Flyway ranges never overlap, so merge order can't break the migrations; a range not used up is simply skipped.
