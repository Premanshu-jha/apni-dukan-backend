SET LOCAL lock_timeout = '3s';

-- Work photos (V305), after the security review:
--
--   taken_at   the owner tapped Remove, or left the salon, or closed it, while something serious was said of the photo (nude or faked,
--              under 18) and nobody had decided: it is gone from his page, and stays, with its file, for our team until we decide.
--              Such a one is HIDDEN, or REFUSED afterwards, and removed_at comes with our decision or 30 days after it
--   fine_nude  our team looked at a report of nudity or a fake and found the photo fine: the next such report hides it at once only from
--              somebody who had a booking there and was never wrong before. Else after two hours, if we haven't decided by then
ALTER TABLE salon_work_photos
    ADD COLUMN taken_at TIMESTAMPTZ,
    ADD COLUMN fine_nude BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_salon_work_photos_taken CHECK (taken_at IS NULL OR removed_at IS NOT NULL OR state IN ('HIDDEN', 'REFUSED'));

-- Everything hidden is on our team's list, also when the person who told us has deleted their account
CREATE INDEX ix_salon_work_photos_hidden ON salon_work_photos (id) WHERE state = 'HIDDEN' AND removed_at IS NULL;
