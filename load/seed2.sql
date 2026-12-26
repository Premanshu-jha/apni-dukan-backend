-- What V298 to V323 brought: price groups, women on the staff, numbers for customers, work photos, price answers, public copies.
\set ON_ERROR_STOP on
SET statement_timeout = 0;
SET synchronous_commit = off;
SELECT setseed(0.43);
-- 500 salons a transaction: each salon changed takes a lock kept to the end, and a whole city in one runs out of them
DO $$ BEGIN
FOR k IN 0..49 LOOP
    INSERT INTO salon_price_groups (shop_id, price_group, follows_until, checked_at)
      SELECT id, CASE WHEN dear < 1 THEN 1 WHEN dear < 1.8 THEN 2 ELSE 3 END, now(), now() FROM lt.s WHERE n % 10 < 6 AND n > k * 500 AND n <= k * 500 + 500;
    INSERT INTO salon_pages (shop_id, updated_by, updated_at) SELECT id, owner, now() FROM lt.s WHERE n > k * 500 AND n <= k * 500 + 500;
    INSERT INTO salon_women_staff (staff_id, shop_id, said_yes_at, told_by)
      SELECT lt.id('staff', n * 10 + 1), id, now(), owner FROM lt.s WHERE n % 10 IN (1, 3, 5, 8) AND n > k * 500 AND n <= k * 500 + 500;
    COMMIT;
END LOOP;
END $$;
INSERT INTO salon_public_numbers (shop_id, owner_id, same, answered_at) SELECT id, owner, true, now() FROM lt.s WHERE n % 10 <> 4;
-- 160,000 work photos
CREATE TABLE lt.w AS SELECT g, lt.id('work', g) AS file_id, s.id AS shop_id, s.owner, ((g - 1) / 25000)::int AS place
  FROM generate_series(1, 160000) g JOIN lt.s s ON s.n = 1 + (g - 1) % 25000;
INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, uploaded_by, created_at, has_small)
  SELECT file_id, shop_id, 'WORK_PHOTO', 'lt/work/' || g || '.jpg', 'image/jpeg', 200000, md5(g::text) || md5('w' || g), owner, now(), true FROM lt.w;
CREATE INDEX ON lt.w (shop_id);
DO $$ BEGIN
FOR k IN 0..49 LOOP
    INSERT INTO salon_work_photos (id, shop_id, owner_id, file_id, print, service_id, place, state, check_id, agreed_at, created_at)
      SELECT lt.id('photo', w.g), w.shop_id, w.owner, w.file_id, md5('p' || w.g), f.id, w.place, 'ON', gen_random_uuid(), now(), now()
      FROM lt.s s JOIN lt.w w ON w.shop_id = s.id JOIN lt.first_service f ON f.shop_id = s.id WHERE s.n > k * 500 AND s.n <= k * 500 + 500;
    COMMIT;
END LOOP;
END $$;
UPDATE files SET has_small = true WHERE NOT has_small AND storage_key LIKE 'lt/%';
INSERT INTO salon_price_answers (appointment_id, shop_id, customer_id, answer, at)
  SELECT id, shop_id, customer, CASE WHEN g % 50 = 0 THEN 'YES' ELSE 'NO' END, starts + interval '1 hour' FROM lt.a WHERE NOT coming AND g <= 200000;
-- Every public copy is there already
INSERT INTO public_photos (file_id, shop_id, object_key, put_at)
  SELECT lt.id('front', n), id, 'salons/' || lt.id('front', n) || '.jpg', now() FROM lt.s UNION ALL
  SELECT file_id, shop_id, 'salons/' || file_id || '.jpg', now() FROM lt.w ON CONFLICT DO NOTHING;
DELETE FROM public_photo_checks;
-- One customer who can't find salon 1000 right now
INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, ends_at, status, created_by, client_request_id, created_at, updated_at)
  SELECT lt.id('lost', 1), s.id, lt.id('staff', s.n * 10 + 2), 'BOOKING', lt.id('cust', 20000), 'L99999999', '1234', date_trunc('minute', now()) + interval '5 minutes',
         date_trunc('minute', now()) + interval '65 minutes', 'CONFIRMED', lt.id('cust', 20000), gen_random_uuid(), now(), now() FROM lt.s s WHERE n = 1000;
INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, price_paise, price_is_from)
  SELECT lt.id('lost', 1), 0, f.id, f.name, f.duration_min, f.price_paise, f.price_is_from FROM lt.first_service f JOIN lt.s s ON s.id = f.shop_id WHERE s.n = 1000;
INSERT INTO salon_cant_find (appointment_id, starts_at, shop_id, customer_id, sent_at, last_sent_at)
  SELECT id, starts_at, shop_id, customer_id, now(), now() FROM appointments WHERE id = lt.id('lost', 1);
INSERT INTO directions_yes (user_id, since) SELECT lt.id('cust', n), now() FROM generate_series(1, 2000) n;
-- A made-up browser for each owner without a number, so that the server's stand-in for the push service logs each message to him
INSERT INTO push_subscriptions (id, user_id, endpoint, p256dh, auth, created_at)
  SELECT lt.id('push', n), owner, 'https://push.invalid/' || n, 'x', 'x', now() FROM lt.s WHERE n % 10 = 4;
VACUUM ANALYZE;
\copy (SELECT s.n, s.id, s.owner, f.id, f.price_paise, h.latitude, h.longitude FROM lt.s s JOIN lt.first_service f ON f.shop_id = s.id JOIN shops h ON h.id = s.id WHERE s.n % 100 <> 7 AND s.n % 50 <> 9 ORDER BY s.n) TO 'salons.tsv'
