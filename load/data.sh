set -euo pipefail
cd load
q() { psql -qAt -v ON_ERROR_STOP=1 -c "$1"; }
q "ALTER SYSTEM SET shared_preload_libraries = 'pg_stat_statements'"
q "ALTER SYSTEM SET shared_buffers = '1GB'"
q "ALTER SYSTEM SET log_lock_waits = on"
q "ALTER SYSTEM SET max_wal_size = '4GB'"
docker restart "$PG_BOX" >/dev/null; until pg_isready -q; do sleep 0.5; done; sleep 2; until pg_isready -q; do sleep 0.5; done
q "CREATE EXTENSION pg_stat_statements"
if [ "$(q 'SELECT pg_jit_available()')" != t ]; then
  docker exec "$PG_BOX" bash -c "apt-get update -qq && apt-get install -y -qq postgresql-18-jit" >/dev/null 2>&1 || echo "no jit package"
fi
q "SELECT version() || ', PostGIS ' || postgis_lib_version() || ', jit there: ' || pg_jit_available()" || q "SELECT version() || ', jit there: ' || pg_jit_available()"
export DB_MIGRATION_URL=jdbc:postgresql://127.0.0.1:5432/apnidukan DB_MIGRATION_USER=owner DB_MIGRATION_PASSWORD=throwaway
echo "== the live version's migrations"
java -cp "/tmp/live/target/classes:$(cat /tmp/cp-live.txt)" in.apnidukan.config.MigrateOnly 2>&1 | tail -2
echo "== made-up people, part 1"; date +%T; psql -q -f seed1.sql >/dev/null; date +%T
echo "== V298 to V323 on a full city, and the first filling of the list"
s=$(date +%s); java -cp "/tmp/new-classes:$(cat /tmp/cp.txt)" in.apnidukan.config.MigrateOnly 2>&1 | tail -1; echo "$(( $(date +%s) - s )) s in all"
q "SELECT coalesce(version, description) || ': ' || execution_time || ' ms' FROM flyway_schema_history WHERE installed_rank > (SELECT max(installed_rank) FROM flyway_schema_history WHERE version = '297') ORDER BY installed_rank" | paste -sd' '
echo "== made-up people, part 2"; psql -q -f seed2.sql >/dev/null; date +%T
q "ALTER ROLE clozest_app WITH LOGIN PASSWORD 'throwaway'"
q "SELECT 'salons listed ' || (SELECT count(*) FROM salon_list) || ', services ' || (SELECT count(*) FROM salon_services) || ', barbers ' || (SELECT count(*) FROM salon_staff) || ', bookings ' || (SELECT count(*) FROM appointments) || ', work photos ' || (SELECT count(*) FROM salon_work_photos) || ', price answers ' || (SELECT count(*) FROM salon_price_answers) || ', database ' || pg_size_pretty(pg_database_size(current_database()))"
openssl rand -hex 16 > /tmp/jwt
