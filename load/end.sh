q() { psql -qAt -c "$1"; }
echo "== afterwards"
q "SELECT 'list rows wrong: ' || count(*) FILTER (WHERE wrong) || ' of ' || count(*) FROM salon_list_compare('00000000-0000-0000-0000-000000000000', 100000)"
q "SELECT 'bookings made: ' || count(*) FROM appointments WHERE created_at > now() - interval '2 hours' AND booking_no NOT LIKE 'L%'"
q "SELECT 'two bookings of one barber at once: ' || count(*) FROM appointments a JOIN appointments b ON a.staff_id = b.staff_id AND a.id < b.id AND a.time_range && b.time_range AND a.status = 'CONFIRMED' AND b.status = 'CONFIRMED' WHERE a.starts_at > now()"
echo "database log: deadlocks $(docker logs "$PG_BOX" 2>&1 | grep -c 'deadlock detected'), statements out of time $(docker logs "$PG_BOX" 2>&1 | grep -c 'due to statement timeout'), cancelled by the server $(docker logs "$PG_BOX" 2>&1 | grep -c 'due to user request'), waits over 1 s $(docker logs "$PG_BOX" 2>&1 | grep -c 'still waiting for')"
docker logs "$PG_BOX" 2>&1 | grep 'ERROR:' | sed 's/^[0-9: .-]*UTC \[[0-9]*\] //' | sort | uniq -c | sort -rn | head -12 | cut -c1-300
head -c 700 /tmp/s1.log; echo
for f in /tmp/s0.log /tmp/s1.log /tmp/s2.log /tmp/g1.log /tmp/g2.log; do echo "-- $f: $(wc -l < $f) lines, $(grep -c '"WARN"' $f) WARN, $(grep -c '"ERROR"' $f) ERROR"; python3 - "$f" <<'P'
import sys, json, re, collections
c = collections.Counter()
for l in open(sys.argv[1], errors='replace'):
    l = l[l.find('{'):] if '{' in l else l
    try: j = json.loads(l)
    except ValueError: continue
    if str(j.get('level')).upper() in ('WARN', 'ERROR'):
        c[str(j['level']) + ' ' + j.get('logger', '').split('.')[-1] + ' ' + re.sub(r'[0-9a-f-]{36}|\d+', '#', str(j.get('message')))[:170]] += 1
for k, n in c.most_common(14): print(n, k)
P
done
q "SELECT round(total_exec_time::numeric / 1000) || ' s, ' || calls || ' times, mean ' || round(mean_exec_time::numeric, 1) || ' ms, most ' || round(max_exec_time::numeric) || ': ' || left(regexp_replace(query, '\s+', ' ', 'g'), 110) FROM pg_stat_statements ORDER BY total_exec_time DESC LIMIT 14"
