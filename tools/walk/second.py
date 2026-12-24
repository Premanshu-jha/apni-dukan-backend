"""Second round: who may add walk-ins, a customer who comes late, the words when sharing, the same photo twice."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); G = world['glow']; ON = NEW_APP and NEW_SERVER
with sync_playwright() as p:
    b = browser(p); OA = Api('partner').login('9000000011'); o = Walker(b, 'partner', 'Meena', OA); pg = o.page; cu = Api('customer').login('9100000031', 'Pooja Nair', 'pooja@example.com')
    try: api_book(cu, world, 'glow', ['Haircut'], 0, 16, G['staff'][0])
    except Exception as e: emit('SEEDNOTE', book=str(e)[:200])
    def row(phone): return pg.locator('li').filter(has_text=f'{phone[:5]} {phone[5:]}')
    def invite(phone, on):
        o.go('/team'); o.fill("Helper's mobile number", phone)
        if NEW_APP:
            s = pg.get_by_role('switch', name='Can add walk-ins', exact=True); expect(s).to_have_attribute('aria-checked', 'false')
            if on: s.click(); expect(s).to_have_attribute('aria-checked', 'true')
        o.shot('invite-' + phone[-2:], full=True); o.tap('Send invitation'); o.settle(600); o.shot('invited-' + phone[-2:], full=True)
    def join(phone, name, mail):
        a = Api('partner').login(phone, name, mail); w = Walker(b, 'partner', name.split()[0], a); w.go('/'); w.settle(800); w.shot('asked-' + name.split()[0], full=True); emit('NOTE', who=name, invitation=[l for l in w.text().split('\n') if 'invited you' in l]); w.page.get_by_role('button', name=re.compile('^(Accept|Join)')).first.click(); w.settle(1500); w.go('/salon/day'); w.settle(700); w.shot('day-' + name.split()[0], full=True); return w
    def has(w): m = w.page.locator('main'); return m.get_by_role('button', name=re.compile('Walk-in')).count() + m.get_by_role('link', name=re.compile('Walk-in')).count()
    def judge(w, name, want, everyone):
        t = w.text(); sees = 'Pooja Nair' in t; emit('ACCESS', who=name, button=has(w), wanted=want, sees_ashas_booking=sees, everyone_wanted=everyone, may=None)
        if ON: assert bool(has(w)) == want, f'{name}: button {has(w)}'
        if ON and everyone is not None: assert sees == everyone, f"{name}: sees Asha's booking {sees}"
    hs = {}
    with step('helper, switch off', o): invite('9000000071', False); hs['off'] = w = join('9000000071', 'Suresh', 's71@example.com'); judge(w, 'Suresh', False, True); w.go('/salon/walk-in'); w.shot('walkin-by-address', full=True)
    with step('helper, switch on', o): invite('9000000072', True); hs['on'] = w = join('9000000072', 'Kavita', 's72@example.com'); judge(w, 'Kavita', True, True); w.go('/salon/walk-in'); w.shot('walkin-allowed', full=True); emit('NOTE', opens='Ask the owner' not in w.text())
    with step('helper, on then off before the answer', o):
        invite('9000000073', True)
        if ON: row('9000000073').get_by_role('switch').click(); o.settle(700); o.shot('changed-off', full=True)
        judge(join('9000000073', 'Mohan', 's73@example.com'), 'Mohan', False, True)
    with step('helper, off then on before the answer', o):
        invite('9000000074', False)
        if ON: row('9000000074').get_by_role('switch').click(); o.settle(700); o.shot('changed-on', full=True)
        judge(join('9000000074', 'Leela', 's74@example.com'), 'Leela', True, True)
    with step('invitation taken back, asked again without', o):
        invite('9000000075', True); row('9000000075').get_by_role('button', name='Cancel').click(); o.settle(700); o.shot('taken-back', full=True)
        w = Walker(b, 'partner', 'Gopal', Api('partner').login('9000000075', 'Gopal', 's75@example.com')); w.go('/'); w.settle(700); w.shot('nothing-waiting', full=True); assert 'invited you' not in w.text(); w.ctx.close()
        invite('9000000075', False); judge(join('9000000075', 'Gopal', 's75@example.com'), 'Gopal', False, True)
    with step('taken away and given again while Today is open', o):
        w = hs['on']; w.go('/salon/day'); w.settle(600); o.go('/team'); o.shot('team-all', full=True); s = pg.get_by_role('switch', name='Kavita can add walk-ins'); emit('NOTE', kavita_switch=s.get_attribute('aria-checked'))
        if s.get_attribute('aria-checked') == 'false': s.click(); o.settle(700)
        s.click(); o.settle(700); w.page.wait_for_timeout(36000); judge(w, 'Kavita after off', False, True); w.shot('day-after-off', full=True); s.click(); o.settle(700); w.page.wait_for_timeout(36000); judge(w, 'Kavita after on', True, True); w.shot('day-after-on', full=True)
    with step('removed while Today is open', o):
        w = hs['off']; w.go('/salon/day'); o.go('/team'); pg.locator('li').filter(has_text='Suresh').get_by_role('button', name='Remove').click(); o.settle(400); o.shot('remove-ask'); pg.get_by_role('dialog').get_by_role('button', name='Remove').click(); o.settle(700); w.page.wait_for_timeout(35000); w.shot('removed-day', full=True); emit('NOTE', removed_sees=w.text()[:300])
    with step('staff with the switch on', o):
        o.go(f"/setup/staff/{G['staff'][1]}"); pg.get_by_label('Mobile number').fill('9000000076'); o.shot('staff-invite-off', full=True)
        words = lambda: [l for l in o.text().split('\n') if 'see' in l and 'booking' in l]; emit('NOTE', hint_off=words())
        if NEW_APP: pg.get_by_role('switch', name=re.compile('can add walk-ins')).click(); o.settle(300); o.shot('staff-invite-on', full=True); emit('NOTE', hint_on=words())
        emit('CONTROLS', step='imran', controls=o.controls()); pg.get_by_role('button', name=re.compile('^(Invite|Send)')).last.click(); o.settle(700); o.shot('staff-invited', full=True); hs['imran'] = w = join('9000000076', 'Imran', 's76@example.com'); judge(w, 'Imran', True, True)
    with step('staff: taken away, sees only own', o):
        o.go('/team'); o.shot('team-staff', full=True); s = pg.get_by_role('switch', name=re.compile('Imran.* can add walk-ins')); emit('NOTE', switch=s.get_attribute('aria-checked')); s.click() if s.get_attribute('aria-checked') == 'true' else None; o.settle(700); w = hs['imran']; w.page.wait_for_timeout(36000); judge(w, 'Imran after off', False, False); w.shot('staff-after-off', full=True)
    with step('staff with the switch off', o): o.go(f"/setup/staff/{G['staff'][0]}"); o.shot('asha-waiting', full=True); hs['asha'] = w = join('9000000012', 'Asha', 'asha@example.com'); judge(w, 'Asha', False, True)   # the booking is her own
    with step('messages about joining', o): o.go('/notifications'); o.shot('owner-messages', full=True); emit('NOTE', joined=[l for l in o.text().split('\n') if 'joined' in l][:8]); w = hs['on']; w.go('/notifications'); w.shot('helper-messages', full=True); emit('NOTE', helper=[l for l in w.text().split('\n') if 'invited' in l][:4])
    with step('late customer: owner adds a walk-in', o):
        c1 = Api('customer').login('9100000033', 'Late Lakshman', 'late@example.com'); k = api_book(c1, world, 'glow', ['Haircut', 'Beard trim'], 0, 24, G['staff'][1]); shift(k['bookingNo'], -12)
        o.go('/salon/day'); o.settle(500); o.shot('late-day', full=True); pg.get_by_text('Late Lakshman').first.click(); o.settle(400); o.shot('late-sheet'); emit('NOTE', sheet=pg.get_by_role('dialog').inner_text()[:500])
        if NEW_APP:
            o.see('The 10 minutes are over'); o.tap('Add as walk-in'); o.settle(900); o.shot('late-walkin', full=True); emit('NOTE', ticked=sum(x.is_checked() for x in pg.get_by_role('checkbox').all()), who=[x.inner_text().replace('\n', ' ') + ' ' + x.get_attribute('aria-pressed') for x in pg.locator('main button[aria-pressed]').all()])
            x = pg.get_by_role('button', name=re.compile('^(Start|Keep).* (with|for) ')); emit('NOTE', main_button=x.first.inner_text() if x.count() else None, controls=o.controls()[-6:])
            if x.count(): x.first.click(); o.settle(1200); o.shot('late-walkin-done', full=True); emit('NOTE', after=pg.url.replace(o.base, ''), says=o.text()[:900])
        emit('NOTE', old_booking=c1('GET', '/bookings/' + k['id'], ok=False).get('status'), rows=db(f"SELECT status, kind, starts_at, ends_at FROM appointments WHERE staff_id='{G['staff'][1]}' AND starts_at BETWEEN now() - interval '1 hour' AND now() + interval '2 hours'"))
    with step('late customer: a helper and a staff member', o):
        cu2 = Api('customer').login('9100000032', 'Ritu Shah', 'ritu@example.com'); k = api_book(cu2, world, 'glow', ['Head massage'], 0, 22, G['staff'][0]); shift(k['bookingNo'], -12)
        for key, name, want in (('on', 'Kavita', True), ('asha', 'Asha', False)):
            w = hs[key]; w.go('/salon/day'); w.settle(700); r = w.page.get_by_text('Ritu Shah').first; (r.count() and r.is_visible()) or w.page.get_by_text(re.compile('^Done, cancelled and no-shows')).first.click(); w.settle(400); r.click(); w.settle(500); w.shot('late-sheet-' + name); n = w.page.get_by_role('button', name='Add as walk-in').count(); emit('NOTE', who=name, add_as_walk_in=n, wanted=want)
            if ON: assert bool(n) == want
    with step('words when sharing', o):
        o.go('/salon/share'); o.settle(1500); o.shot('share', full=True); t = o.text(); o.tap('Copy link'); emit('NOTE', booking_words=[l for l in t.split('\n') if re.search('book', l, re.I)], copied=pg.evaluate('navigator.clipboard.readText()'), links=pg.evaluate("[...document.querySelectorAll('main a[href]')].map(a => decodeURIComponent(a.href))")[:6])
        o.go('/salon/free-times'); o.settle(900); o.shot('free-times', full=True); emit('NOTE', free_times=o.text()[:1200], links=pg.evaluate("[...document.querySelectorAll('main a[href]')].map(a => decodeURIComponent(a.href))")[:6])
    o2 = Walker(b, 'partner', 'Raju', Api('partner').login('9000000021'))
    with step('a quiet day', o2): o2.go('/salon/day'); o2.settle(600); o2.shot('quiet-day', full=True); emit('NOTE', quiet=[l for l in o2.text().split('\n') if 'link' in l.lower() or 'book' in l.lower()][:6])
    with step('one person on the staff: a new service', o2):
        o2.go('/setup/services'); o2.tap('+ Add a service'); o2.fill('Name', 'Hair wash'); o2.fill('Minutes', '15'); o2.page.get_by_label('Price (₹)').fill('60'); o2.tap('Save'); o2.settle(1200); o2.shot('one-person-service', full=True); seen = 'Hair wash' in str(cu('GET', f"/salons/{world['corner']['id']}/services")); emit('NOTE', one=[l for l in o2.text().split('\n') if 'ticked' in l or 'Nobody' in l], customers_see=seen); assert seen or not NEW_APP
    for lang, code in [('తెలుగు', 'te'), ('हिन्दी', 'hi'), ('தமிழ்', 'ta'), ('ಕನ್ನಡ', 'kn'), ('मराठी', 'mr')]:
        with step('team in ' + code, o): o.go('/more'); pg.get_by_role('button', name=lang).first.click(); o.settle(800); o.go('/team'); o.settle(400); o.shot('team-' + code, full=True); o.go('/salon/share'); o.settle(700); o.shot('share-' + code, full=True)
    with step('the same photo twice', o):
        b2 = p.chromium.launch(args=['--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream', '--use-file-for-fake-video-capture=' + os.environ.get('STILL', '')])
        a = Api('partner').login('9000000052', 'Sita Devi', 'sita@example.com'); a('POST', '/shops', {'name': 'Sita Salon', 'ownerName': 'Sita Devi', 'addressLine': 'Shop 9, Sai Towers', 'area': 'Kondapur', 'city': 'Hyderabad', 'pincode': '500084', 'latitude': 17.4651, 'longitude': 78.3641, 'type': 'SALON', 'category': 'UNISEX_SALON', 'staffCount': 'FROM_1_TO_2', 'level': 'NEIGHBOURHOOD'}); a.again()
        n = Walker(b2, 'partner', 'Sita', a); n.go('/'); n.settle(700); n.shot('photos-start', full=True); emit('CONTROLS', step='photos', url=n.page.url, controls=n.controls())
        if n.page.get_by_role('button', name='Open the camera').count() == 0: n.go('/setup/photos'); n.settle(600); n.shot('photos-page', full=True); emit('CONTROLS', step='photos page', url=n.page.url, controls=n.controls())
        for name in ('Open the camera', 'Open the camera', 'Chairs and mirrors', 'Hair wash'):
            n.page.get_by_role('button', name=name).first.click(); cam = n.page.get_by_role('dialog').last; s = cam.get_by_role('button', name='Take the photo'); expect(s).to_be_enabled(timeout=15000); n.page.wait_for_timeout(900); s.click(); n.settle(400); cam.get_by_role('button', name=re.compile('^(Use this photo|Use it anyway)$')).click(); n.settle(1800); n.shot('photo-' + name[:6], full=True)
            emit('NOTE', photo=name, says=[l for l in n.text().split('\n') if 'already' in l or 'valid' in l])
            x = n.page.get_by_role('button', name='Save and continue')
            if name == 'Open the camera' and x.count(): x.first.click(); n.settle(900)
        b2.close()
    summary(); b.close()
