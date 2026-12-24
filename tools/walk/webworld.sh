#!/bin/bash
# The apps, the website and the server together on this machine: webworld.sh policy | page
cd "$(dirname "$0")"; R=${ROOT:?}; export OUT PSQL BACKEND_LOG WEB=1 BEPORT=58090 PHOTOS_URL=https://photos.clozest.in; mkdir -p $OUT /tmp/tls; openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/tls/key.pem -out /tmp/tls/cert.pem -days 5 -subj /CN=clozest.in 2>/dev/null
nohup python3 store.py 59000 > $OUT/store.log 2>&1 & nohup node front.mjs /tmp/tls 59000 58090 local-edge 8443=8788 > $OUT/front.log 2>&1 &
bash sites.sh; [ "$1" = page ] && export PAGEV=2026-12-24; bash server.sh backend || exit 1
python3 seed.py; python3 webseed.py
(cd $R/site/customer; WRANGLER_SEND_METRICS=false CI=1 nohup npx --prefix $R/wr wrangler pages dev . --port 8788 --inspector-port 9331 --ip 127.0.0.1 --persist-to /tmp/w1 --compatibility-date 2026-12-01 --binding SALON_WEB_PAGE_SECRET=local-sample-local-sample-local-sample EDGE_SECRET=local-edge SALON_WEB_PAGE_API=http://localhost:58090 > $OUT/wrangler.log 2>&1 &)
for k in $(seq 60); do [ "$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' 127.0.0.1:8788/)" = 200 ] && break; sleep 1; done; [ $k = 60 ] && { echo SITE NOT UP; tail -5 $OUT/wrangler.log; exit 1; }
if [ "$1" = page ]; then timeout 2400 python3 web.py b 8443 || echo "##STOPPED web"; else timeout 2400 python3 policy.py || echo "##STOPPED policy"; fi
