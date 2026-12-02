-- Built CONCURRENTLY, without a transaction and with no lock timeout, for the reasons given in V24: writes to shops
-- and leads go on while each builds. If a build fails, see V24 and "Database changes" in the README (each DROP lets the
-- file run again).
SET lock_timeout = 0;

-- Closed salons whose personal data hasn't gone into the locked copy yet (ClosedShopRetirementJob's work list).
DROP INDEX CONCURRENTLY IF EXISTS ix_shops_closed_unretired;
CREATE INDEX CONCURRENTLY ix_shops_closed_unretired ON shops (updated_at)
    WHERE status = 'CLOSED' AND personal_data_retired_at IS NULL;

-- Leads holding anything about a business, not forgotten, by when someone last worked on them (LeadInactivityJob: a
-- year without work; LeadStore.HOLDS_DETAILS).
DROP INDEX CONCURRENTLY IF EXISTS ix_leads_inactive;
CREATE INDEX CONCURRENTLY ix_leads_inactive ON leads (updated_at)
    WHERE forgotten_at IS NULL
        AND (status <> 'NEW' OR note <> '' OR assigned_to IS NOT NULL OR follow_up_on IS NOT NULL);

-- A closed shop's hand-overs and invitations, whose phone numbers go when its personal data does (ShopRetirementStore)
DROP INDEX CONCURRENTLY IF EXISTS ix_shop_handovers_shop;
CREATE INDEX CONCURRENTLY ix_shop_handovers_shop ON shop_handovers (shop_id);
DROP INDEX CONCURRENTLY IF EXISTS ix_shop_invites_shop;
CREATE INDEX CONCURRENTLY ix_shop_invites_shop ON shop_invites (shop_id);
