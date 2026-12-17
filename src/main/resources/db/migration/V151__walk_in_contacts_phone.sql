SET LOCAL lock_timeout = '3s';

-- M11: support finds the salons holding one walk-in number (POST /admin/salon/walk-in-numbers/lookup), across salons
-- (ix_walk_in_contacts_shop_phone starts with the salon, so it can't serve this).
CREATE INDEX ix_walk_in_contacts_phone ON walk_in_contacts (phone);

-- M11: every lookup and delete of a walk-in number is logged in the team's change log (who, when, how many found or
-- deleted; never the number nor which salons), so a support login used to track a person shows up.
ALTER TABLE admin_events DROP CONSTRAINT admin_events_event_check;
ALTER TABLE admin_events ADD CONSTRAINT admin_events_event_check CHECK (event IN ('ADMIN_ADDED', 'ADMIN_REMOVED',
    'ADMIN_EDITED', 'TEST_PHONE_ADDED', 'TEST_PHONE_REMOVED', 'TEST_EMAIL_ADDED', 'TEST_EMAIL_REMOVED',
    'TEST_MODE_ON', 'TEST_MODE_OFF', 'APP_RELEASE_PULLED', 'APP_RELEASE_RESTORED', 'APP_SETTINGS_CHANGED',
    'ANALYTICS_SETTINGS_CHANGED', 'APP_RELEASE_URGENT', 'APP_RELEASE_NOT_URGENT', 'WALK_IN_NUMBER_LOOKUP',
    'WALK_IN_NUMBER_DELETED')) NOT VALID;
ALTER TABLE admin_events VALIDATE CONSTRAINT admin_events_event_check;
