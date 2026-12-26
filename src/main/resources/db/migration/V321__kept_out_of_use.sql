-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- Pictures nobody may see any more, but which we must not delete yet (README, "Where a photo's bytes are").
--
--   files.locked      as before (V291): no link for anybody, and the row can't be deleted, so neither can the bytes
--   files.kept_until  locked because our team took it off after it was up: kept as evidence until then, then erased by itself
--                     (KeptPictures). NULL on a locked one: locked away by hand or by the check, until a super admin ends it
--   files.key_moved   since then its bytes lie under a new key, so that every link given before is dead (LockedFileMover)
-- Constant defaults: no rewrite. An older server knows locked only, and treats a kept one as locked.
ALTER TABLE files
    ADD COLUMN kept_until TIMESTAMPTZ,
    ADD COLUMN key_moved  BOOLEAN NOT NULL DEFAULT false;

-- Locks are no longer only of cards' and work photos: also of the salon's own photos and of files in support tickets.
--   kind           CARD, WORK, SHOP, CHAT. A lock of an older server is of a card
--   ticket_number  of CHAT, which has neither salon nor owner: whoever sent it may be the one who was wronged
--   kept_until     how long it must be kept at least; after an earlier unlock it stays out of use until then
ALTER TABLE salon_card_locks
    ALTER COLUMN shop_id DROP NOT NULL,
    ALTER COLUMN owner_id DROP NOT NULL,
    ADD COLUMN kind          VARCHAR(5)  NOT NULL DEFAULT 'CARD',
    ADD COLUMN ticket_number BIGINT,
    ADD COLUMN kept_until    TIMESTAMPTZ,
    ADD CONSTRAINT ck_salon_card_locks_kind CHECK (CASE kind WHEN 'CHAT' THEN ticket_number IS NOT NULL AND shop_id IS NULL AND owner_id IS NULL
        WHEN 'CARD' THEN shop_id IS NOT NULL AND owner_id IS NOT NULL WHEN 'WORK' THEN shop_id IS NOT NULL AND owner_id IS NOT NULL
        WHEN 'SHOP' THEN shop_id IS NOT NULL AND owner_id IS NOT NULL ELSE false END);

-- Work photos:
--   version   moves with each decision of our team, so a screen opened before it can't decide again
--   told_for  what its owner was told it is hidden for; NULL: he wasn't told (nude, faked or under 18: our team decides when)
--   quiet     our team decided, or locked it, and he isn't told yet
ALTER TABLE salon_work_photos
    ADD COLUMN version  BIGINT      NOT NULL DEFAULT 0,
    ADD COLUMN told_for VARCHAR(20),
    ADD COLUMN quiet    BOOLEAN     NOT NULL DEFAULT false;
UPDATE salon_work_photos SET told_for = hidden_for WHERE state = 'HIDDEN';
