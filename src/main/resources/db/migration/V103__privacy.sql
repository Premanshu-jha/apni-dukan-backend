SET LOCAL lock_timeout = '3s';

-- Privacy (Digital Personal Data Protection Act 2023 and its Rules, 2025). See "Privacy (DPDP)" in the README.

-- 1. Consent to the privacy policy, per side of Clozest (the customer app's policy, the partner app's), per version.
--    A person agrees once per version; the app asks again when the policy's version changes (app.policy.*-version).
--    adult: they confirmed they are 18 or older (Clozest is for adults only; there is no consent without it).
CREATE TABLE policy_consents (
    user_id      UUID         NOT NULL REFERENCES users (id),
    side         VARCHAR(10)  NOT NULL CHECK (side IN ('CUSTOMER', 'PARTNER')),
    version      VARCHAR(20)  NOT NULL CHECK (version ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    adult        BOOLEAN      NOT NULL CHECK (adult),
    accepted_at  TIMESTAMPTZ  NOT NULL,
    ip           VARCHAR(64),
    PRIMARY KEY (user_id, side, version)
);

-- 2. The locked copy: personal data taken out of use (an account deleted, a salon closed, a lead forgotten) is kept
--    here, encrypted (AES-256-GCM, PRIVACY_VAULT_KEY), for one year as the DPDP Rules (rule 8(3)) require, then
--    erased by RetentionEraseJob. Nothing in the apps or the admin website reads it; only a lawful request does
--    (docs/tools/vault_read.py).
--      subject_kind/subject_id: whose data (a user's id, a shop's id, a lead's Mapbox id).
--      reason: why it was taken out of use (ACCOUNT_DELETED and its _PLACES, _RATINGS, _HELPDESK parts,
--              SHOP_CLOSED, LEAD_FORGOTTEN_ASKED, LEAD_FORGOTTEN_INACTIVE).
--      key_id: which key encrypted it (the first 16 hex characters of the key's SHA-256), so the key can change.
--      payload: 12-byte nonce, then the ciphertext and its 16-byte tag.
CREATE TABLE retained_personal_data (
    id            BIGSERIAL    PRIMARY KEY,
    subject_kind  VARCHAR(10)  NOT NULL CHECK (subject_kind IN ('USER', 'SHOP', 'LEAD')),
    subject_id    VARCHAR(200) NOT NULL,
    reason        VARCHAR(30)  NOT NULL,
    key_id        VARCHAR(16)  NOT NULL,
    payload       BYTEA        NOT NULL,
    kept_at       TIMESTAMPTZ  NOT NULL,
    erase_after   TIMESTAMPTZ  NOT NULL,
    CHECK (erase_after > kept_at)
);
CREATE INDEX ix_retained_erase ON retained_personal_data (erase_after);
CREATE INDEX ix_retained_subject ON retained_personal_data (subject_kind, subject_id);

-- 3. The security log: who did what and when (sign-ins, codes sent, account changes, consents, deletions, every
--    change made on the admin website), kept one year (rule 8(3): logs of processing), then erased by
--    RetentionEraseJob. No foreign key to users: writing a line never waits for a person's row.
CREATE TABLE security_events (
    id       BIGSERIAL    PRIMARY KEY,
    at       TIMESTAMPTZ  NOT NULL,
    user_id  UUID,
    kind     VARCHAR(30)  NOT NULL,
    ip       VARCHAR(64),
    client   VARCHAR(20),
    detail   JSONB
);
CREATE INDEX ix_security_events_at ON security_events (at);
CREATE INDEX ix_security_events_user ON security_events (user_id, at) WHERE user_id IS NOT NULL;

-- 4. A closed salon's personal data (the owner's name and photo, the address line, GSTIN, Udyam, the licence, photos,
--    video, the barbers' names and photos) goes into the locked copy and out of the row (ClosedShopRetirementJob);
--    this says when. Its index is built concurrently in V104.
ALTER TABLE shops ADD COLUMN personal_data_retired_at TIMESTAMPTZ;
ALTER TABLE shops ADD CONSTRAINT ck_shops_retired_only_closed
    CHECK (personal_data_retired_at IS NULL OR status = 'CLOSED') NOT VALID;

-- 5. Leads: a business that asked us to forget its details (ASKED), or one nobody worked on for a year (INACTIVE).
--    Its name, phone, point, note, call-back and WhatsApp consent go into the locked copy; the lead stays (keyed by
--    Mapbox's id, no personal data) so the team sees "don't contact" (ASKED) instead of finding it again as new.
ALTER TABLE leads ADD COLUMN forgotten_at TIMESTAMPTZ;
ALTER TABLE leads ADD COLUMN forgotten_reason VARCHAR(10) CHECK (forgotten_reason IN ('ASKED', 'INACTIVE'));
ALTER TABLE leads ADD CONSTRAINT ck_leads_forgotten CHECK ((forgotten_at IS NULL) = (forgotten_reason IS NULL)
    AND (forgotten_at IS NULL OR (name IS NULL AND phone IS NULL AND latitude IS NULL AND note = ''
        AND NOT whatsapp_ok AND follow_up_on IS NULL))) NOT VALID;
-- NOT VALID: added without reading every row under the table's lock; V105 checks the existing rows (lead_events grows
-- with every save, so reading it all under an exclusive lock would hold up the field team)
ALTER TABLE lead_events DROP CONSTRAINT lead_events_field_check;
ALTER TABLE lead_events ADD CONSTRAINT lead_events_field_check
    CHECK (field IN ('STATUS', 'NOTE', 'ASSIGNED', 'FOLLOW_UP', 'WHATSAPP', 'PHONE', 'SIGNED_UP', 'FORGOTTEN')) NOT VALID;
