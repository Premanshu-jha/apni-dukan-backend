SET LOCAL lock_timeout = '3s';

-- M13: support deletes an account on a verified request (from its ticket, in two steps): each check and each deletion
-- goes in the team's change log (who, when, the ticket, the account, the shop; never a phone number or an email).
ALTER TABLE admin_events DROP CONSTRAINT admin_events_event_check;
ALTER TABLE admin_events ADD CONSTRAINT admin_events_event_check CHECK (event IN ('ADMIN_ADDED', 'ADMIN_REMOVED',
    'ADMIN_EDITED', 'TEST_PHONE_ADDED', 'TEST_PHONE_REMOVED', 'TEST_EMAIL_ADDED', 'TEST_EMAIL_REMOVED',
    'TEST_MODE_ON', 'TEST_MODE_OFF', 'APP_RELEASE_PULLED', 'APP_RELEASE_RESTORED', 'APP_SETTINGS_CHANGED',
    'ANALYTICS_SETTINGS_CHANGED', 'APP_RELEASE_URGENT', 'APP_RELEASE_NOT_URGENT', 'WALK_IN_NUMBER_LOOKUP',
    'WALK_IN_NUMBER_DELETED', 'ACCOUNT_DELETION_CHECKED', 'ACCOUNT_DELETED_BY_SUPPORT')) NOT VALID;
-- (validated in V155, outside this file's transaction)
