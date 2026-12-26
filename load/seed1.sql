-- Made-up data only. Phones start with 00, which no Indian number does; emails end in .invalid, which no mail can reach.
-- Runs on the tables as they are live today (V297), so that V298 and later meet a full city.
\set ON_ERROR_STOP on
SET statement_timeout = 0;
SET synchronous_commit = off;
SELECT setseed(0.42);
CREATE SCHEMA lt;
CREATE FUNCTION lt.id(kind text, n bigint) RETURNS uuid LANGUAGE sql IMMUTABLE AS $$ SELECT md5('lt-' || kind || '-' || n)::uuid $$;

CREATE TABLE lt.pins AS SELECT row_number() OVER (PARTITION BY city ORDER BY pincode) AS k, count(*) OVER (PARTITION BY city) AS many, *
  FROM (SELECT c.city, p.pincode, p.latitude::float8 AS lat, p.longitude::float8 AS lng, split_part(p.places, ',', 1) AS area
        FROM india_pincodes p JOIN india_city_districts c ON c.district = p.district AND c.district_state = p.state
        WHERE c.city IN ('Hyderabad', 'Pune') AND p.latitude IS NOT NULL AND NOT p.location_doubtful) x;

CREATE TABLE lt.s AS
  SELECT n, lt.id('shop', n) AS id, lt.id('owner', n) AS owner, city, 1 + floor(random() * 1e9)::bigint AS r,
         2 + floor(random() * 4)::int AS staff, 6 + floor(random() * 7)::int AS services,
         (ARRAY['MENS_SALON','MENS_SALON','BEAUTY_PARLOUR','UNISEX_SALON','SPA_WELLNESS'])[1 + floor(random() * 5)::int] AS category,
         0.6 + random() * random() * 4 AS dear,
         (ARRAY['Raju','Glow','Style','Sri Sai','Lakshmi','Royal','Looks','Ravi','Naveen','Green','Star','New','City','Classic','Venus','Sunder','Anu',
                'Kiran','Modern','Elite','Bharat','Priya','Mirror','Sharp','Golden','Urban','Balaji','Asha','Roop','Lotus'])[1 + floor(random() * 30)::int]
         || ' ' || (ARRAY['Hair Salon','Salon','Beauty Parlour','Hair Studio','Unisex Salon','Mens Parlour','Beauty Care','Cuts','Hair & Beauty','Spa'])[1 + floor(random() * 10)::int]
         || CASE WHEN n % 3 = 0 THEN ' ' || n ELSE '' END AS name
  FROM (SELECT n, CASE WHEN n <= 20000 THEN 'Hyderabad' ELSE 'Pune' END AS city FROM generate_series(1, 25000) n) g;
ALTER TABLE lt.s ADD PRIMARY KEY (n);
CREATE UNIQUE INDEX ON lt.s (id);

INSERT INTO users (id, phone, name, email, email_verified_at, admin, created_at, updated_at)
  SELECT owner, '00' || lpad(n::text, 8, '0'), 'Owner ' || n, 'o' || n || '@test.invalid', now(), false, now() - interval '200 days', now() FROM lt.s;
INSERT INTO users (id, phone, name, email, email_verified_at, admin, created_at, updated_at)
  SELECT lt.id('cust', n), '01' || lpad(n::text, 8, '0'), 'Customer ' || n, 'c' || n || '@test.invalid', now(), false, now() - interval '100 days', now()
  FROM generate_series(1, 20000) n;
INSERT INTO policy_consents (user_id, side, version, adult, accepted_at)
  SELECT owner, 'PARTNER', '2026-12-25', true, now() FROM lt.s UNION ALL
  SELECT lt.id('cust', n), 'CUSTOMER', '2026-12-25', true, now() FROM generate_series(1, 20000) n;

-- 80 of them in one building
INSERT INTO shops (id, name, owner_name, address_line, area, city, pincode, latitude, longitude, status, type, version, created_at, updated_at,
                   ever_approved, category)
  SELECT s.id, s.name, 'Owner ' || s.n, 'Shop ' || s.n || ', Main Road', left(p.area, 100), s.city, p.pincode,
         CASE WHEN s.n <= 80 THEN 17.448000 ELSE round((p.lat + (random() - 0.5) * 0.03)::numeric, 6) END,
         CASE WHEN s.n <= 80 THEN 78.391000 ELSE round((p.lng + (random() - 0.5) * 0.03)::numeric, 6) END,
         'APPROVED', 'SALON', 0, now() - interval '200 days', now(), true, s.category
  FROM lt.s s JOIN lt.pins p ON p.city = s.city AND p.k = 1 + s.r % p.many;
INSERT INTO shop_members (id, shop_id, user_id, role, created_at) SELECT lt.id('member', n), id, owner, 'OWNER', now() FROM lt.s;
INSERT INTO shop_events (id, shop_id, at, by_user, by_admin, event)
  SELECT lt.id('event', n), id, now() - interval '190 days', NULL, true, 'APPROVED' FROM lt.s;
INSERT INTO salon_settings (shop_id, min_lead_min, max_days_ahead, version, updated_at) SELECT id, 30, 7, 0, now() FROM lt.s;
INSERT INTO salon_hours (id, shop_id, weekday, open_min, close_min, updated_at)
  SELECT gen_random_uuid(), id, d, 540, 1260, now() FROM lt.s, generate_series(1, 7) d;

-- 6 to 12 services, drawn at random from 36, the common ones far more often
CREATE TABLE lt.pool (name text, icon text, price int, minutes int, weight float8);
INSERT INTO lt.pool VALUES ('Haircut','HAIRCUT',150,30,60),('Beard trim','BEARD',80,15,30),('Shave','SHAVE',70,15,20),('Facial','FACIAL',500,45,30),
  ('Eyebrow threading','THREADING',50,15,30),('Hair color','HAIR_COLOR',600,60,20),('Full arms waxing','WAXING',300,30,20),('Hair spa','HAIR_SPA',700,45,15),
  ('Head massage','MASSAGE',150,20,15),('Pedicure','PEDICURE',450,45,10),('Manicure','MANICURE',400,45,10),('Face clean-up','FACIAL',350,30,15),
  ('Bridal makeup','MAKEUP',5000,120,5),('Party makeup','MAKEUP',1500,60,5),('Keratin treatment',NULL,3000,120,4),('Hair smoothening',NULL,3500,150,4),
  ('Body massage','MASSAGE',1200,60,5),('Mehendi',NULL,300,30,5),('Kids haircut','HAIRCUT',120,20,15),('Hair wash',NULL,100,15,15),('Bleach',NULL,250,30,8),
  ('Dandruff treatment',NULL,600,45,5),('Head shave',NULL,120,20,6),('Upper lip threading','THREADING',30,10,15),('Full legs waxing','WAXING',450,45,12),
  ('Blow dry',NULL,250,20,6),('Hair straightening',NULL,2500,120,5),('Saree draping',NULL,400,30,3),('Nail art',NULL,500,45,3),('De-tan pack',NULL,350,30,6),
  ('Gold facial','FACIAL',900,60,8),('Fruit facial','FACIAL',600,45,8),('Moustache trim','MOUSTACHE',40,10,8),('Perm',NULL,2000,120,1),
  ('Dreadlocks',NULL,4000,180,0.05),('Hair extensions',NULL,6000,180,0.5);
UPDATE lt.pool SET icon = NULL WHERE icon IS NOT NULL AND position('''' || icon || '''' in
  (SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'ck_salon_services_icon')) = 0;
INSERT INTO salon_services (id, shop_id, name, duration_min, price_paise, price_is_from, active, sort_order, version, created_at, updated_at, icon)
  SELECT gen_random_uuid(), s.id, x.name, x.minutes, 100 * 10 * greatest(1, round(x.price * s.dear * (0.8 + random() * 0.4) / 10))::bigint, random() < 0.15,
         true, x.o, 0, now(), now(), x.icon
  FROM lt.s s, LATERAL (SELECT p.*, row_number() OVER ()::int AS o FROM (SELECT * FROM lt.pool WHERE s.n > 0 ORDER BY -ln(1 - random()) / weight) p
                        LIMIT s.services) x;

INSERT INTO salon_staff (id, shop_id, name, active, version, created_at, updated_at)
  SELECT lt.id('staff', s.n * 10 + k), s.id, 'Barber ' || k, true, 0, now(), now() FROM lt.s s, LATERAL generate_series(1, s.staff) k;
-- The first does everything, the others most of it
INSERT INTO staff_services (id, shop_id, staff_id, service_id)
  SELECT gen_random_uuid(), s.id, lt.id('staff', s.n * 10 + k), v.id
  FROM lt.s s JOIN salon_services v ON v.shop_id = s.id, LATERAL generate_series(1, s.staff) k WHERE k = 1 OR random() < 0.75;
INSERT INTO staff_hours (id, staff_id, weekday, start_min, end_min)
  SELECT gen_random_uuid(), lt.id('staff', s.n * 10 + k), d, 600, 1200 FROM lt.s s, LATERAL generate_series(1, s.staff) k, generate_series(1, 7) d
  WHERE k = 1 OR d <> 2;

-- 1% paused, 2% not paid
INSERT INTO salon_pauses (shop_id, paused_until, updated_by, updated_at) SELECT id, now() + interval '3 days', owner, now() FROM lt.s WHERE n % 100 = 7;
INSERT INTO subscription_enforcement (id, started_at) VALUES (1, now() - interval '30 days') ON CONFLICT DO NOTHING;
INSERT INTO salon_subscriptions (shop_id, trial_ends_at, bookable_until, plan, created_at, updated_at)
  SELECT id, now() + interval '60 days', CASE WHEN n % 50 = 9 THEN now() - interval '1 day' ELSE now() + interval '63 days' END, 'PRO', now(), now()
  FROM lt.s ON CONFLICT (shop_id) DO UPDATE SET trial_ends_at = EXCLUDED.trial_ends_at, bookable_until = EXCLUDED.bookable_until, plan = EXCLUDED.plan;

-- The one-time notice of December is behind them
INSERT INTO plan_launch_notices (shop_id, sent_at) SELECT id, now() FROM lt.s ON CONFLICT DO NOTHING;

-- A front photo each. The files themselves aren't in the storage: the list only signs links to them
INSERT INTO files (id, shop_id, purpose, storage_key, content_type, size_bytes, sha256, uploaded_by, created_at)
  SELECT lt.id('front', n), id, 'SHOP_PHOTO', 'lt/front/' || n || '.jpg', 'image/jpeg', 200000, md5(n::text) || md5('f' || n), owner, now() FROM lt.s;
UPDATE shops SET shop_photo_file_id = lt.id('front', s.n), shown_photo_file_id = lt.id('front', s.n) FROM lt.s s WHERE s.id = shops.id;

-- 240,000 visits of before and 40,000 bookings to come
CREATE TABLE lt.first_service AS SELECT DISTINCT ON (shop_id) shop_id, id, name, duration_min, price_paise, price_is_from FROM salon_services ORDER BY shop_id, sort_order;
ALTER TABLE lt.first_service ADD PRIMARY KEY (shop_id);
CREATE TABLE lt.a AS
  SELECT g, lt.id('appt', g) AS id, s.id AS shop_id, lt.id('staff', s.n * 10 + 1) AS staff_id, -- Those to come are other people than the ones who book in the test (1 to 10,000): two at a time is the most
         lt.id('cust', CASE WHEN g > 240000 THEN 10001 + g % 10000 ELSE 1 + (g * 7919) % 20000 END) AS customer,
         g > 240000 AS coming,
         CASE WHEN g <= 240000 THEN date_trunc('day', now() AT TIME ZONE 'Asia/Kolkata') AT TIME ZONE 'Asia/Kolkata' - make_interval(days => (1 + (g - 1) / 25000)::int * 6) + interval '14 hours'
              ELSE date_trunc('day', now() AT TIME ZONE 'Asia/Kolkata') AT TIME ZONE 'Asia/Kolkata' + make_interval(days => 1 + ((g - 240001) / 25000)::int) + interval '10 hours' END AS starts
  FROM generate_series(1::bigint, 280000) g JOIN lt.s s ON s.n = 1 + (g - 1) % 25000;
INSERT INTO appointments (id, shop_id, staff_id, kind, customer_id, booking_no, start_code, starts_at, ends_at, status, started_at, created_by,
                          client_request_id, created_at, updated_at)
  SELECT id, shop_id, staff_id, 'BOOKING', customer, 'L' || lpad(g::text, 8, '0'), lpad((g % 10000)::text, 4, '0'), starts, starts + interval '30 minutes',
         CASE WHEN coming THEN 'CONFIRMED' ELSE 'COMPLETED' END, CASE WHEN coming THEN NULL ELSE starts END, customer, gen_random_uuid(), starts - interval '1 day', now()
  FROM lt.a;
INSERT INTO appointment_services (appointment_id, position, service_id, name, duration_min, price_paise, price_is_from)
  SELECT a.id, 0, f.id, f.name, f.duration_min, f.price_paise, f.price_is_from FROM lt.a a JOIN lt.first_service f ON f.shop_id = a.shop_id;
ANALYZE;
