"""A customer comes late: one tap makes a walk-in of it. Before and after the server marks it missed, tapped twice, network lost at each step, without the right."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); C, G = world['corner'], world['glow']; PH = [9100000060]
SHEETBTN = 'Add as walk-in'; CAME = NEW_APP and NEW_SERVER
with sync_playwright() as p:
    b = browser(p); raju = Api('partner').login('9000000021'); o = Walker(b, 'partner', 'Raju', raju); meena = Api('partner').login('9000000011'); m = Walker(b, 'partner', 'Meena', meena)
    st = lambda k: db(f"SELECT status FROM appointments WHERE id='{k['id']}'")[0][0]
    def late(key, staff, minutes, marked, sv=('Haircut', 'Beard trim')):
        PH[0] += 1; ph = str(PH[0]); name = f'Late {ph[-2:]}'; db(f"UPDATE appointments SET status='COMPLETED' WHERE staff_id='{world[key]['staff'][staff]}' AND status IN ('CONFIRMED', 'IN_SERVICE')"); c = Api('customer').login(ph, name, ph + '@example.com'); k = api_book(c, world, key, list(sv), 0, 14, world[key]['staff'][staff]); t0 = time.time()
        for _ in range(3):
            shift(k['bookingNo'], -minutes)
            if not marked: break
            while st(k) != 'NO_SHOW' and time.time() - t0 < 100: time.sleep(1)
            break
        emit('NOTE', who=name, minutes=minutes, status=st(k), marked_after=round(time.time() - t0) if marked else None); assert not marked or st(k) == 'NO_SHOW'
        return c, k, name, key, staff
    def open_sheet(w, name):
        w.go('/salon/day'); w.settle(500); t = w.page.get_by_text(name, exact=True)
        if not t.count() or not t.first.is_visible(): w.page.get_by_text(re.compile('^Done, cancelled and no-shows')).first.click(); w.settle(400)
        w.page.get_by_text(name, exact=True).first.click(); w.settle(400)
    def start(w, tag, twice=False):
        x = w.page.get_by_role('button', name=re.compile('^(Start now|Keep).* with ')); w.settle(700); w.shot(tag + '-new', full=True)
        ticked = [e.evaluate("e => (e.closest('label') || e).innerText.split('\\n')[0]") for e in w.page.get_by_role('checkbox').all() if e.is_checked()]; label = x.first.inner_text() if x.count() else None; emit('NOTE', at=tag, ticked=ticked, button=label); assert label and label.startswith('Start now'), label
        (x.first.dblclick() if twice else x.first.click()); w.settle(1300); w.shot(tag + '-started', full=True); return ticked, label
    def check(tag, case, w):
        c, k, name, key, staff = case; sid = world[key]['staff'][staff]
        rows = db(f"SELECT id, kind, status, starts_at > now() - interval '2 minutes', (SELECT string_agg(service_id::text, ',' ORDER BY service_id::text) FROM appointment_services s WHERE s.appointment_id = a.id) FROM appointments a WHERE staff_id='{sid}' AND created_at > now() - interval '5 minutes' AND kind = 'WALK_IN'")
        want = db(f"SELECT string_agg(service_id::text, ',' ORDER BY service_id::text) FROM appointment_services WHERE appointment_id='{k['id']}'")[0][0]
        strikes = db(f"SELECT kind FROM customer_strikes WHERE appointment_id='{k['id']}'"); ev = db(f"SELECT count(*) FROM appointment_events WHERE appointment_id='{k['id']}' AND event='NO_SHOW'") if EV else None
        fresh = [r for r in rows if r[0] not in SEEN]; SEEN.update(r[0] for r in rows)
        emit('LATE', at=tag, booking=st(k), strikes=len(strikes), no_show_events=ev, walk_ins=len(fresh), walk_in=[r[1:4] for r in fresh], same_services=[r[4] == want for r in fresh])
        msgs = db(f"SELECT DISTINCT type, title FROM notification_jobs WHERE ref_id='{k['id']}' AND type LIKE 'BOOKING_NO_SHOW%'"); emit('NOTE', at=tag, messages=msgs, events=db(f"SELECT event, detail FROM appointment_events WHERE appointment_id='{k['id']}'"))
        assert (st(k), len(strikes)) == (('CANCELLED_BY_SALON', 0) if CAME else ('NO_SHOW', 1)) and len(fresh) == 1 and fresh[0][2] == 'IN_SERVICE' and fresh[0][3] == 't' and fresh[0][4] == want, tag
        for r in fresh: db(f"UPDATE appointments SET status='COMPLETED' WHERE id='{r[0]}'")   # the chair is free for the next scene
    SEEN = set(); EV = db("SELECT count(*) FROM information_schema.columns WHERE table_name='appointment_events' AND column_name='event'")[0][0] == '1'
    for minutes in (11, 25):
        for marked in (False, True):
            tag = f"{minutes}min-{'after' if marked else 'before'}"
            with step(tag, o):
                case = late('corner', 0, minutes, marked); open_sheet(o, case[2]); emit('NOTE', at=tag, status_when_tapped=st(case[1]), sheet=o.page.get_by_role('dialog').inner_text()[:420]); o.shot(tag + '-sheet'); o.tap(SHEETBTN); o.settle(600); start(o, tag); check(tag, case, o)
                if minutes == 11:
                    c = Walker(b, 'customer', case[2], case[0]); c.go('/bookings/' + case[1]['id']); c.shot(tag + '-customer', full=True); assert not CAME or ('Came late' in c.text() and 'Tell us' not in c.text() and 'ancelled by the salon' not in c.text() and "doesn't count as a missed booking" in c.text()); emit('NOTE', customer=c.text()[:700]); c.go('/notifications'); c.shot(tag + '-customer-messages', full=True); emit('NOTE', messages=c.text()[:900]); c.go('/bookings'); c.tap('Past'); c.shot(tag + '-customer-past', full=True); c.ctx.close()
                    open_sheet(o, case[2]); o.shot(tag + '-reopened'); emit('NOTE', at=tag, button_again=o.page.get_by_role('button', name=SHEETBTN).count(), sheet=o.page.get_by_role('dialog').inner_text()[:300]); assert not CAME or (o.page.get_by_role('button', name=SHEETBTN).count() == 0 and o.page.get_by_role('button', name='Undo no-show').count() == 0 and 'Came late' in o.page.get_by_role('dialog').inner_text())
    with step('marked while the sheet is open', o):
        case = late('corner', 0, 11, False); open_sheet(o, case[2]); n = 0
        while st(case[1]) != 'NO_SHOW' and n < 90: time.sleep(1); n += 1
        emit('NOTE', waited=n, still_offered=o.page.get_by_role('button', name=SHEETBTN).count()); o.tap(SHEETBTN); start(o, 'while-open'); check('while-open', case, o)
    with step('both buttons tapped twice', o):
        case = late('corner', 0, 11, False); open_sheet(o, case[2]); emit('NOTE', status_when_tapped=st(case[1])); o.page.get_by_role('button', name=SHEETBTN).dblclick(); o.settle(900); start(o, 'twice', twice=True); check('twice', case, o)
    with step('no internet at the first tap', o):
        case = late('corner', 0, 11, False); open_sheet(o, case[2]); o.ctx.set_offline(True); o.tap(SHEETBTN); o.settle(1500); o.shot('offline-first'); emit('NOTE', says=[l for l in o.text().split('\n') if 'offline' in l.lower() or 'reach' in l.lower()], url=o.page.url.replace(o.base, '')); o.ctx.set_offline(False); o.settle(900); o.tap(SHEETBTN); start(o, 'offline-first'); check('offline-first', case, o)
    with step('answer to the first step lost', o):
        case = late('corner', 0, 11, False); open_sheet(o, case[2]); hit = []
        def lose(r): hit.append(r.fetch().status); r.abort()
        o.page.route('**/no-show', lose, times=1); o.tap(SHEETBTN); o.settle(1500); o.shot('answer-lost'); emit('NOTE', server_answered=hit, status=st(case[1]), says=[l for l in o.text().split('\n') if 'offline' in l.lower() or 'reach' in l.lower()], button=o.page.get_by_role('button', name=SHEETBTN).count()); o.tap(SHEETBTN); start(o, 'answer-lost'); check('answer-lost', case, o)
    with step('network lost between the two steps', o):
        case = late('corner', 0, 11, False); open_sheet(o, case[2]); o.page.route('**/walk-ins/**', lambda r: r.abort()); o.tap(SHEETBTN); o.settle(9000); o.shot('between', full=True); emit('NOTE', status=st(case[1]), says=o.text()[:700]); o.page.unroute('**/walk-ins/**')
        t = o.page.get_by_role('button', name=re.compile('Try again|Check again')); emit('NOTE', try_again=t.count())
        for _ in range(3):
            if t.count(): t.first.click(); o.settle(1500)
        start(o, 'between'); check('between', case, o)
    with step('answer to the start lost', o):
        case = late('corner', 0, 11, False); open_sheet(o, case[2]); o.tap(SHEETBTN); o.settle(900); got = []
        def lose2(r):
            if r.request.method == 'POST' and not got: got.append(r.fetch().status); r.abort()
            else: r.continue_()
        o.page.route('**/salon/walk-ins', lose2); x = o.page.get_by_role('button', name=re.compile('^Start now.* with ')); x.first.click(); o.settle(1800); o.shot('start-lost', full=True); emit('NOTE', server_answered=got, says=[l for l in o.text().split('\n') if 'offline' in l.lower() or 'again' in l.lower()][:4], button=x.count()); x.first.click(); o.settle(1500); o.shot('start-lost-again', full=True); emit('NOTE', after=o.page.url.replace(o.base, '')); o.page.unroute('**/salon/walk-ins'); check('start-lost', case, o)
    with step('left on New walk-in, back to the missed booking', o):
        case = late('corner', 0, 11, False); open_sheet(o, case[2]); o.tap(SHEETBTN); o.settle(700); o.page.reload(); o.settle(900); o.shot('reloaded', full=True); open_sheet(o, case[2]); o.tap(SHEETBTN); start(o, 'left'); check('left', case, o)
    with step('staff without the right, helper with it', m):
        meena('PUT', f"/salon/staff/{G['staff'][0]}/login", {'phone': '9000000012', 'walkIns': False}); meena('POST', '/shops/me/helpers', {'phone': '9000000091', 'walkIns': True})
        ws = []
        for ph, nm in (('9000000012', 'Asha'), ('9000000091', 'Kiran')):
            w = Walker(b, 'partner', nm, Api('partner').login(ph, nm, ph + '@example.com')); w.go('/'); w.settle(700); w.page.get_by_role('button', name=re.compile('^Accept')).first.click(); w.settle(1200); ws.append(w)
        for marked in (False, True):
            case = late('glow', 0, 11, marked, ('Haircut',))
            for w, want in zip(ws, (0, 1)):
                open_sheet(w, case[2]); n = w.page.get_by_role('button', name=SHEETBTN).count(); w.shot(f"right-{w.who}-{'after' if marked else 'before'}"); emit('NOTE', who=w.who, status=st(case[1]), button=n, wanted=want); assert n == want
            if marked: ws[1].tap(SHEETBTN); start(ws[1], 'helper'); check('helper', case, ws[1])
    with step('the person is busy with someone else', m):
        case = late('glow', 1, 25, True, ('Haircut',)); meena('POST', '/salon/walk-ins', {'serviceIds': [G['services']['Haircut']], 'staffId': G['staff'][1], 'name': None, 'expectedPricePaise': 20000}, headers={'Idempotency-Key': str(uuid.uuid4())}); open_sheet(m, case[2]); m.tap(SHEETBTN); m.settle(1000); m.shot('busy', full=True); emit('NOTE', busy=[x.inner_text().replace('\n', ' ') for x in m.page.locator('main button[aria-pressed]').all()], button=[x for x in m.controls() if ' with ' in x])
    summary(); b.close()
