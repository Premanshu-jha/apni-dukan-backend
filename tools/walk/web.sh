#!/bin/bash
# The web page's checks, all on this machine: today's page and the new one, on today's server and the new one, state a and b
cd "$(dirname "$0")"; R=${ROOT:?}; export OUT PSQL BACKEND_LOG; mkdir -p $OUT /tmp/tls; openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/tls/key.pem -out /tmp/tls/cert.pem -days 5 -subj /CN=clozest.in 2>/dev/null
python3 store.py 59000 & node front.mjs /tmp/tls 59000 58090 local-edge 8443=8788 8444=8789 8445=8790 & 
(cd "$R/customer"; npx vite preview --port 5301 --strictPort >/dev/null 2>&1 &)
server() { # jar, salon page version
  [ -f /tmp/be.pid ] && kill $(cat /tmp/be.pid) && sleep 4
  env PORT=58090 DB_URL=jdbc:postgresql://localhost:5432/walk DB_USER=walk DB_PASSWORD=walk REDIS_URL=redis://localhost:6379 R2_ENDPOINT=http://localhost:59000 R2_BUCKET=files R2_ACCESS_KEY=local R2_SECRET_KEY=local \
    PUBLIC_PHOTOS_BUCKET=photos PUBLIC_PHOTOS_ACCESS_KEY=local PUBLIC_PHOTOS_SECRET_KEY=local PUBLIC_PHOTOS_BASE_URL=https://photos.clozest.in JWT_SECRET=local-only-sample-value-local-only-sample-value PRIVACY_VAULT_KEY="$(head -c 32 /dev/zero | base64)" SMS_PROVIDER=log MAIL_ENABLED=false MAIL_FROM=local@example.com \
    CORS_ALLOWED_ORIGINS=http://localhost:5301,http://localhost:5302,http://localhost:5303 POLICY_CUSTOMER_VERSION=2026-12-24 POLICY_PARTNER_VERSION=2026-12-24 POLICY_SALON_PAGE_VERSION="$2" SALON_WEB_PAGE_SECRET=local-sample-local-sample-local-sample EDGE_SECRET=local-edge \
    IP_SENDS_PER_HOUR=100000 IP_VERIFIES_PER_HOUR=100000 SALON_READS_PER_MINUTE=100000 SALON_SEARCHES_PER_MINUTE=100000 SALON_CUSTOMER_READS_PER_MINUTE=100000 java -jar "$1" >> "$OUT/backend.log" 2>&1 & echo $! > /tmp/be.pid
  for n in $(seq 60); do curl -fsS localhost:58090/actuator/health >/dev/null 2>&1 && echo "server up: $(basename $(dirname $(dirname $1))) [$2]" && return; sleep 2; done; echo NOT UP; tail -5 "$OUT/backend.log" | cut -c1-600; exit 1; }
sites() { # one after the other, a fresh cache each time; stops if one isn't up
  pkill -f "pages dev" ; pkill workerd; sleep 2; round=$((round+1)); insp=9330
  for s in site:8788: oldsite:8789: site:8790:true; do IFS=: read d port listed <<< $s; insp=$((insp+1))
    (cd $R/$d/customer; WRANGLER_SEND_METRICS=false CI=1 npx --prefix $R/wr wrangler pages dev . --port $port --inspector-port $insp --ip 127.0.0.1 --persist-to /tmp/w$port-$round --compatibility-date 2026-12-01 --binding SALON_WEB_PAGE_SECRET=local-sample-local-sample-local-sample EDGE_SECRET=local-edge SALON_WEB_PAGE_API=http://localhost:58090 ${listed:+SALON_WEB_PAGE_PLAY_LISTED=true} > $OUT/wrangler-$port.log 2>&1 &)
    for k in $(seq 40); do [ "$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' 127.0.0.1:$port/)" = 200 ] && break; sleep 1; done
    [ $k = 40 ] && { echo "SITE NOT UP $port"; tail -5 $OUT/wrangler-$port.log; exit 1; }; done; echo sites up; }
JOLD=$(ls $R/backendold/target/*-SNAPSHOT.jar); JNEW=$(ls $R/backend/target/*-SNAPSHOT.jar)
server $JOLD ""; python3 seed.py; python3 webseed.py; sites; timeout 300 python3 web.py look-old-old 8444; timeout 300 python3 web.py look-new-old 8443
server $JNEW ""; sites; timeout 300 python3 web.py look-old-new 8444
python3 - <<'P'
import json, os, difflib
from lib import emit
a, b = (json.load(open(f"{os.environ['OUT']}/{n}.json")) for n in ('look-old-old', 'look-old-new'))
same = 0
assert all(x[k]['status'] == 200 and 'Haircut' in x[k]['text'] or 'Facial' in x[k]['text'] for x in (a, b) for k in x), 'not salon pages'
for k in a:
    if a[k] == b[k]: same += 1; continue
    d = [l for l in difflib.unified_diff(a[k]['text'].split('\n'), b[k]['text'].split('\n'), lineterm='', n=0) if not l.startswith(('---', '+++', '@@'))]
    emit('LOOKDIFF', page=k, status=[a[k]['status'], b[k]['status']], imgs=[a[k]['imgs'], b[k]['imgs']], text=d[:12], links=[x for x in set(a[k]['links']) ^ set(b[k]['links'])][:4])
emit('LOOK', pages=len(a), same=same)
P
timeout 1500 python3 web.py a 8443 || echo "##STOPPED a"
timeout 120 python3 web.py look-listed 8445
server $JNEW 2026-12-24; sites; timeout 300 python3 web.py look-old-b 8444; timeout 1500 python3 web.py b 8443 || echo "##STOPPED b"
psql "$PSQL" -c "DELETE FROM policy_consents WHERE side ILIKE 'partner' AND user_id = (SELECT id FROM users WHERE phone = '9000000021')"
server $JNEW 2026-12-24; curl -s -H 'X-Clozest-Web-Page: local-sample-local-sample-local-sample' -H 'X-Clozest-Edge: local-edge' "localhost:58090/api/v1/web/salons/$(psql "$PSQL" -Atc "SELECT id FROM shops WHERE name='Corner Cuts'")" | python3 -c "import sys, json; d = json.load(sys.stdin); print('##NOTE', json.dumps({'owner_not_agreed': {k: d.get(k) for k in ('address', 'level', 'brand', 'praise', 'holidays')}}))"
