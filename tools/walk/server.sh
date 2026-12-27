#!/bin/bash
# Starts one build of the backend: server.sh <folder>
set -e; R=${ROOT:?}; OUT=${OUT:?}
R2='http://localhost:59000'; PV=${POLV:-2026-12-25}
env -u JAVA_TOOL_OPTIONS PORT=${BEPORT:-58080} DB_URL=jdbc:postgresql://localhost:5432/walk DB_USER=walk DB_PASSWORD=walk REDIS_URL=redis://localhost:6379 \
  R2_ENDPOINT=$R2 R2_BUCKET=files R2_ACCESS_KEY=local R2_SECRET_KEY=local PUBLIC_PHOTOS_BUCKET=photos PUBLIC_PHOTOS_ACCESS_KEY=local PUBLIC_PHOTOS_SECRET_KEY=local PUBLIC_PHOTOS_BASE_URL=${PHOTOS_URL:-$R2/photos} \
  JWT_SECRET=local-only-sample-value-local-only-sample-value PRIVACY_VAULT_KEY="$(head -c 32 /dev/zero | base64)" SMS_PROVIDER=log MAIL_ENABLED=false MAIL_FROM=local@example.com \
  CORS_ALLOWED_ORIGINS=http://localhost:5301,http://localhost:5302,http://localhost:5303 POLICY_CUSTOMER_VERSION=$PV POLICY_PARTNER_VERSION=$PV POLICY_ADS_VERSION= POLICY_PUBLIC_NUMBER_VERSION=${PUBV-} POLICY_NUMBER_NEEDED_FROM=${NEEDV-} POLICY_SALON_PAGE_VERSION=$PAGEV ${BEPORT:+SALON_WEB_PAGE_SECRET=local-sample-local-sample-local-sample EDGE_SECRET=local-edge} \
  ${WA:+WHATSAPP_PROVIDER=msg91 WHATSAPP_INTEGRATED_NUMBER=919000000001 WHATSAPP_AUTH_VALUE=local-sample WHATSAPP_MSG91_URL=http://127.0.0.1:59100/send/ WHATSAPP_WEBHOOK_SECRET=local-sample-local-sample-local-sample WHATSAPP_WALK_IN_TEMPLATES=THANK_YOU=clozest_thank_you} \
  IP_SENDS_PER_HOUR=100000 IP_VERIFIES_PER_HOUR=100000 SALON_READS_PER_MINUTE=100000 SALON_SEARCHES_PER_MINUTE=100000 SALON_CUSTOMER_READS_PER_MINUTE=100000 DASHBOARD_READS_PER_MINUTE=100000 SALON_LIST_PAGES_PER_MINUTE=100000 SALON_LIST_PAGES_PER_DAY=100000 SALON_PAGES_PER_DAY=100000 \
  nohup java -jar "$R"/$1/target/*-SNAPSHOT.jar >> "$OUT/backend.log" 2>&1 < /dev/null &
for n in $(seq 90); do curl -fsS localhost:${BEPORT:-58080}/actuator/health >/dev/null 2>&1 && echo backend up after ${n}x2s && exit 0; sleep 2; done
echo backend did not start; grep -vE '"level":"(INFO|DEBUG)"' "$OUT/backend.log" | cut -c1-900 | tail -40; exit 1
