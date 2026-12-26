set -euo pipefail
cd load
export JWT_SECRET=$(cat /tmp/jwt)
L="java -Xmx1g -cp /tmp/load Load"
q() { psql -qAt -c "$1"; }
stop() { kill $(cat /tmp/pid-8080); while kill -0 $(cat /tmp/pid-8080) 2>/dev/null; do sleep 0.5; done; }
nohup $L google > /tmp/google.log 2>&1 &
echo 125 > ramp.txt; B=93
q "ALTER ROLE clozest_app SET jit = off"
echo "== the number rule"; 
bash server.sh /tmp/server.jar 8080 /tmp/s0.log --app.policy.public-number-version=2026-12-25 --app.policy.number-needed-from=2027-02-01
sleep 65; q "VACUUM ANALYZE"; $L a "number needed: new salons"
stop
q "BEGIN; ALTER TABLE policy_consents DISABLE TRIGGER USER; INSERT INTO policy_consents (user_id, side, version, adult, accepted_at) SELECT owner, 'PARTNER', '2026-12-26', true, now() FROM lt.s; ALTER TABLE policy_consents ENABLE TRIGGER USER; COMMIT"
bash server.sh /tmp/server.jar 8080 /tmp/s0b.log --app.policy.public-number-version=2026-12-01 --app.policy.number-needed-from=2026-12-08
sleep 5; $L a "number needed: everybody"
stop
bash server.sh /tmp/server.jar 8080 /tmp/s1.log; sleep 50; date +%T
$L run "warming up, not counted" 40 60 > /dev/null
$L run "bookings alone" 90 0
(for i in 1 2; do timeout 122 bash -c 'while :; do :; done' & done; wait) & sleep 1
$L run "bookings alone, two of the four cores kept busy by something else" 120 0; wait %2 2>/dev/null || true
for r in 10 30 60; do $L run "bookings beside a few list pages" 120 $r; done
$L run "B again" 180 $B
stop; date +%T
echo "== F with the fix tried"
bash server.sh /tmp/server-fix.jar 8080 /tmp/s2.log; sleep 50
$L run "warming up, not counted" 40 60 > /dev/null
$L run "F, with the fix" 165 $B directions=2 "at=45:docker stop -t 1 $REDIS_BOX" "at=105:docker start $REDIS_BOX"
date +%T
