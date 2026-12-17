SET LOCAL lock_timeout = '3s';

-- The Grow and Pro features, stream B (docs/grow-pro/split.md): a barber's leave requests (docs/grow-pro/api.md §3.2).
-- A barber with his own sign-in asks for whole days off; the owner approves (the same leave block as Add leave, whose
-- id is kept in block_id) or says no; the barber may take it back while it waits. A request still waiting when its last
-- day has ended (India time) LAPSES; one waiting when the salon's plan drops to Start is CLOSED (LeaveRequestJob).
-- A new table only: nothing existing is rewritten.
CREATE TABLE leave_requests (
    id          UUID         PRIMARY KEY,
    shop_id     UUID         NOT NULL,
    staff_id    UUID         NOT NULL,
    from_day    DATE         NOT NULL,
    to_day      DATE         NOT NULL,
    status      VARCHAR(10)  NOT NULL
        CHECK (status IN ('WAITING', 'APPROVED', 'DECLINED', 'TAKEN_BACK', 'LAPSED', 'CLOSED')),
    asked_by    UUID         NOT NULL,
    asked_at    TIMESTAMPTZ  NOT NULL,
    decided_by  UUID,
    decided_at  TIMESTAMPTZ,
    block_id    UUID,
    CHECK (to_day >= from_day),
    -- Answered requests say when; only an approved one has the leave block
    CHECK ((status = 'WAITING') = (decided_at IS NULL)),
    CHECK ((status = 'APPROVED') = (block_id IS NOT NULL))
);
-- One waiting request per barber: two asks at the same moment can't both wait (the second gets LEAVE_REQUEST_WAITING)
CREATE UNIQUE INDEX ux_leave_requests_waiting ON leave_requests (staff_id) WHERE status = 'WAITING';
-- Barbers' week: the salon's waiting requests, oldest first
CREATE INDEX ix_leave_requests_shop ON leave_requests (shop_id, status, asked_at);
-- The job: waiting requests whose last day has ended...
CREATE INDEX ix_leave_requests_lapse ON leave_requests (to_day) WHERE status = 'WAITING';
-- ...and the salons with any waiting, a page at a time (their plans are checked: Start closes them)
CREATE INDEX ix_leave_requests_waiting_shop ON leave_requests (shop_id) WHERE status = 'WAITING';
-- A barber's latest request (GET /salon/leave-requests/mine)
CREATE INDEX ix_leave_requests_staff ON leave_requests (staff_id, asked_at DESC);
