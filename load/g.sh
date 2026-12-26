set -uo pipefail
cd load
export JWT_SECRET=$(cat /tmp/jwt)
q() { psql -qAt -c "$1"; }
kill $(cat /tmp/pid-8080) 2>/dev/null; sleep 4
echo "== G: two servers"
java -cp /tmp/load Load jpeg /tmp/p.jpg
q "SELECT storage_key FROM files WHERE storage_key LIKE 'lt/work/%' ORDER BY id LIMIT 100" > /tmp/keys
for b in private-files public-photos; do curl -s -o /dev/null -X PUT http://127.0.0.1:9090/$b; done
while read k; do curl -sf -o /dev/null -T /tmp/p.jpg -H 'Content-Type: image/jpeg' "http://127.0.0.1:9090/private-files/$k" || echo "not stored $k"; done < /tmp/keys
echo "objects in the public store before: $(curl -s "http://127.0.0.1:9090/public-photos?list-type=2&max-keys=1000" | grep -o '<Key>' | wc -l)"
q "DELETE FROM public_photos WHERE file_id IN (SELECT id FROM files WHERE storage_key LIKE 'lt/work/%' ORDER BY id LIMIT 100)"
q "DELETE FROM salon_number_grace WHERE shop_id IN (SELECT id FROM lt.s WHERE n % 50 = 4)"
echo "live before: $(q 'SELECT count(*) FROM salon_number_grace') of 25000 left"
q "SELECT now()" > /tmp/g-start
q "SELECT 'told already: ' || count(*) FROM salon_number_notices"
S="--app.policy.public-number-version=2026-12-25 --app.policy.number-needed-from=2027-02-01 --app.public-photos.bucket=public-photos --app.public-photos.access-key=made-up --app.public-photos.secret-key=made-up-made-up --app.public-photos.base-url=http://127.0.0.1:9090/public-photos"
bash server.sh /tmp/server-g.jar 8081 /tmp/g1.log $S & bash server.sh /tmp/server-g.jar 8082 /tmp/g2.log $S & wait
B=$(( $(cat ramp.txt 2>/dev/null || echo 20) / 2 ))
BASES=http://127.0.0.1:8081,http://127.0.0.1:8082 java -Xmx1g -cp /tmp/load Load run "G (two servers, half the pages of the ramp)" 90 $B
s=$(date +%s)
while [ $(( $(date +%s) - s )) -lt 330 ]; do
  [ "$(q "SELECT count(*) FROM salon_number_notices")" -ge 2500 ] && [ "$(q "SELECT count(*) FROM notification_jobs WHERE type = 'SALON_NUMBER_NEEDED' AND status = 'PENDING'")" = 0 ] && break; sleep 5; done
sleep 5
echo "live before, now: $(q 'SELECT count(*) FROM salon_number_grace')"
echo "public copies of the 100: $(q "SELECT count(*) FROM public_photos WHERE put_at IS NOT NULL AND file_id IN (SELECT id FROM files WHERE storage_key LIKE 'lt/work/%' ORDER BY id LIMIT 100)"); objects in the public store: $(curl -s "http://127.0.0.1:9090/public-photos?list-type=2&max-keys=1000" | grep -o '<Key>' | wc -l)"
q "SELECT 'owners told: ' || count(*) || ', salons without a number: ' || (SELECT count(*) FROM lt.s WHERE n % 10 = 4) FROM salon_number_notices"
q "SELECT 'messages to them: ' || count(*) || ', to different people: ' || count(DISTINCT user_id) || ', states: ' || string_agg(DISTINCT status, ',') FROM notification_jobs WHERE type = 'SALON_NUMBER_NEEDED'"
cat /tmp/g1.log /tmp/g2.log | grep -o 'message to subscription [0-9a-f-]*' | sort | uniq -c | awk '{n[$1]++} END {for (k in n) print n[k] " devices got " k " message(s)"}'
q "SELECT 'messages these owners were due, by the database: ' || count(*) || ' (' || string_agg(DISTINCT type, ', ') || '), to people with a made-up browser' FROM notification_jobs j JOIN push_subscriptions p ON p.user_id = j.user_id WHERE j.status = 'SENT' AND j.finished_at > '$(cat /tmp/g-start)'"
q "SELECT 'of those, people due more than one: ' || count(*) FROM (SELECT 1 FROM notification_jobs j JOIN push_subscriptions p ON p.user_id = j.user_id WHERE j.status = 'SENT' AND j.finished_at > '$(cat /tmp/g-start)' GROUP BY j.user_id HAVING count(*) > 1) x"
for f in /tmp/g1.log /tmp/g2.log; do echo "$f sent $(grep -c 'would send' $f)"; grep -ho '[0-9]* salons were live before[^"]*\|Public photos: [^"]*\|Number for customers: [^"]*told' $f | sort | uniq -c | head; done
q "SELECT 'booking messages written twice: ' || count(*) FROM (SELECT 1 FROM notification_jobs WHERE ref_id IS NOT NULL GROUP BY user_id, type, ref_id, channel HAVING count(*) > 1) x"
