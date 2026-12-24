#!/bin/bash
# Starts everything on this machine only: file store, backend (codes are written to its log, nothing is sent), the three sites
set -e; cd "$(dirname "$0")"; R=${ROOT:?}; export OUT=${OUT:-$PWD/out}; mkdir -p "$OUT"
nohup python3 store.py 59000 > "$OUT/store.log" 2>&1 &
R2='http://localhost:59000'
env -u JAVA_TOOL_OPTIONS PORT=58080 DB_URL=jdbc:postgresql://localhost:5432/walk DB_USER=walk DB_PASSWORD=walk REDIS_URL=redis://localhost:6379 \
  R2_ENDPOINT=$R2 R2_BUCKET=files R2_ACCESS_KEY=local R2_SECRET_KEY=local PUBLIC_PHOTOS_BUCKET=photos PUBLIC_PHOTOS_ACCESS_KEY=local PUBLIC_PHOTOS_SECRET_KEY=local PUBLIC_PHOTOS_BASE_URL=$R2/photos \
  JWT_SECRET=local-only-sample-value-local-only-sample-value PRIVACY_VAULT_KEY="$(head -c 32 /dev/zero | base64)" SMS_PROVIDER=log MAIL_ENABLED=false MAIL_FROM=local@example.com \
  CORS_ALLOWED_ORIGINS=http://localhost:5301,http://localhost:5302,http://localhost:5303 POLICY_CUSTOMER_VERSION=2026-12-24 POLICY_PARTNER_VERSION=2026-12-24 POLICY_ADS_VERSION=2026-12-24 \
  IP_SENDS_PER_HOUR=100000 IP_VERIFIES_PER_HOUR=100000 SALON_READS_PER_MINUTE=100000 SALON_SEARCHES_PER_MINUTE=100000 SALON_CUSTOMER_READS_PER_MINUTE=100000 DASHBOARD_READS_PER_MINUTE=100000 \
  nohup java -jar "$R"/backend/target/*-SNAPSHOT.jar > "$OUT/backend.log" 2>&1 &
i=5301; for a in customer partner admin; do (cd "$R/$a"; nohup npx vite preview --port $i --strictPort > "$OUT/$a.log" 2>&1 &); i=$((i+1)); done
for n in $(seq 90); do curl -fsS localhost:58080/actuator/health >/dev/null 2>&1 && echo backend up after ${n}x2s && exit 0; sleep 2; done
echo backend did not start; grep -vE '"level":"(INFO|DEBUG)"' "$OUT/backend.log" | cut -c1-900 | tail -40; exit 1
