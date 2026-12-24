-- On a live database: wait at most 3 s for each table's lock (see V17 and "Database changes" in the README).
SET LOCAL lock_timeout = '3s';

-- hidden_at: customers told us this card isn't right to show, and nobody sees it until our team has looked (CardHides). Its
-- messages go on with words only.
ALTER TABLE salon_cards ADD COLUMN hidden_at TIMESTAMPTZ;

-- The public copy of an own picture goes meanwhile (see V291)
DROP TRIGGER tr_salon_cards_public_put ON salon_cards;
CREATE TRIGGER tr_salon_cards_public_put AFTER UPDATE ON salon_cards
    FOR EACH ROW WHEN (NEW.design = 0 AND (OLD.is_current, OLD.is_on, OLD.taken_off_at, OLD.in_plan, OLD.hidden_at)
        IS DISTINCT FROM (NEW.is_current, NEW.is_on, NEW.taken_off_at, NEW.in_plan, NEW.hidden_at))
    EXECUTE FUNCTION public_photo_check_card();
