set -euo pipefail
cd load
export JWT_SECRET=$(cat /tmp/jwt)
L="java -Xmx1g -cp /tmp/load Load"
q() { psql -qAt -c "$1"; }
nohup $L google > /tmp/google.log 2>&1 &
bash server.sh /tmp/server.jar 8080 /tmp/s1.log
echo "== the first round of price groups"; s=$(date +%s); sleep 46
while [ "$(q "SELECT locked_until > clock_timestamp() FROM job_leases WHERE name = 'price-groups'")" = t ]; do sleep 2; done; echo "over $(( $(date +%s) - s )) s after the start"
q "SELECT 'groups: ' || string_agg(coalesce(g::text, 'none') || '=' || n, ' ') FROM (SELECT price_group g, count(*) n FROM salon_list GROUP BY 1 ORDER BY 1) x"
q "VACUUM ANALYZE"
echo "jit is $(q 'SHOW jit')"
$L a "jit on"
q "ALTER ROLE clozest_app SET jit = off"
docker restart "$PG_BOX" >/dev/null; until pg_isready -q; do sleep 0.2; done; sleep 1
echo "== after a restart of the database (its own memory empty, the machine's not)"
$L first || true
$L a "jit off, as go-live sets it"
echo "== how much this machine holds"; date +%T
$L ramp
R=$(cat ramp.txt); [ "$R" -ge 10 ] || R=10
B=$(( R * 3 / 4 )); C=$(( B * 4 / 3 ))
echo "B: $B list pages a second (three quarters of what it held), C: $C (a third more, as 200 to 150)"; date +%T
$L run "bookings alone, before" 120 0
$L run B 240 $B
$L run "bookings alone, after" 90 0
$L run C 120 $C
$L run D 210 $B two=45-165:$(( B * 20 / 150 > 2 ? B * 20 / 150 : 2 ))
$L run "D with all 20 two-service searches a second" 60 $B two=10-50:20
$L run F 165 $B directions=2 "at=45:docker stop -t 1 $REDIS_BOX" "at=105:docker start $REDIS_BOX"
date +%T
