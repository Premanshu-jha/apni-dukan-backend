SET LOCAL lock_timeout = '3s';

-- M11: support finds the salons holding one walk-in number (POST /admin/salon/walk-in-numbers/lookup), across salons
-- (ix_walk_in_contacts_shop_phone starts with the salon, so it can't serve this).
CREATE INDEX ix_walk_in_contacts_phone ON walk_in_contacts (phone);
