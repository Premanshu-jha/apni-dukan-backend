set -euo pipefail
cd load
export JWT_SECRET=$(cat /tmp/jwt)
L="java -Xmx1g -cp /tmp/load Load"
q() { psql -qAt -c "$1"; }
stop() { kill $(cat /tmp/pid-8080); while kill -0 $(cat /tmp/pid-8080) 2>/dev/null; do sleep 0.5; done; }
nohup $L google > /tmp/google.log 2>&1 &
echo 125 > ramp.txt; B=93
q "ALTER ROLE clozest_app SET jit = off"
bash server.sh /tmp/server.jar 8080 /tmp/s1.log
$L run "straight after a start, as after a deploy" 60 30
stop
echo "== F with the fix tried"
bash server.sh /tmp/server-fix.jar 8080 /tmp/s2.log; sleep 50
$L run "warming up, not counted" 40 60 > /dev/null
$L run "F, with the fix" 165 $B directions=2 "at=45:docker stop -t 1 $REDIS_BOX" "at=105:docker start $REDIS_BOX"
date +%T
