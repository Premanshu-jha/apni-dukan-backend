-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- G1: every sign-in with the Play review number's fixed code is logged in the team's change log (PlayReviewNumber).
-- The list keeps every event added before it, V154's M13 events included (the two branches each rewrote it).
ALTER TABLE admin_events DROP CONSTRAINT admin_events_event_check;
ALTER TABLE admin_events ADD CONSTRAINT admin_events_event_check CHECK (event IN ('ADMIN_ADDED', 'ADMIN_REMOVED',
    'ADMIN_EDITED', 'TEST_PHONE_ADDED', 'TEST_PHONE_REMOVED', 'TEST_EMAIL_ADDED', 'TEST_EMAIL_REMOVED',
    'TEST_MODE_ON', 'TEST_MODE_OFF', 'APP_RELEASE_PULLED', 'APP_RELEASE_RESTORED', 'APP_SETTINGS_CHANGED',
    'ANALYTICS_SETTINGS_CHANGED', 'APP_RELEASE_URGENT', 'APP_RELEASE_NOT_URGENT', 'WALK_IN_NUMBER_LOOKUP',
    'WALK_IN_NUMBER_DELETED', 'ACCOUNT_DELETION_CHECKED', 'ACCOUNT_DELETED_BY_SUPPORT', 'PLAY_REVIEW_SIGN_IN')) NOT VALID;
-- (validated in V161, outside this file's transaction)
