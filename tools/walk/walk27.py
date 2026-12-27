"""27 Dec 2026. The new apps, the admin and the new server together: a salon signs up, is approved, sets up staff and prices; a customer
books somebody by name, moves, cancels; "I can't find the salon"; "Somebody else"; loyalty. MODE night: today's customer app, number rule not on yet."""
from lib import *
NEW = MODE in ('new', 'today'); QUICK = bool(os.environ.get('QUICK')); TIME = re.compile(r'^\d+:\d\d [AP]M to '); NAME = 'Sunita Family Salon'; OWN, HER, CUS = '9000000051', '9000000052', '9100000041'
def photo(w, name):
    w.page.get_by_role('button', name=name).first.click(); cam = w.page.get_by_role('dialog').last; s = cam.get_by_role('button', name='Take the photo'); expect(s).to_be_enabled(timeout=15000); photo.n += 1; w.page.wait_for_timeout(700 + 900 * photo.n); s.click(); w.settle(300); cam.get_by_role('button', name=re.compile('^(Use this photo|Use it anyway)$')).click(); w.settle(1200)
photo.n = 0
if QUICK: NAME, OWN = 'Glow Unisex Salon', '9000000011'
def ask(who, m, path, body=None):
    """The answer with its status, no exception."""
    r = requests.request(m, API + '/api/v1' + path, json=body, headers={'X-Clozest-Client': CLIENT[who.side], 'Origin': URL[who.side], 'Authorization': 'Bearer ' + (who.t or ''), 'Idempotency-Key': str(uuid.uuid4())}, timeout=40)
    try: return r.status_code, r.json()
    except ValueError: return r.status_code, None
with sync_playwright() as p:
    b = browser(p); n = Walker(b, 'partner', 'NewOwner'); pg = n.page
    if not QUICK:
        with step('01 owner: first open, code, agree, email, name', n, stop=True):
            n.go('/'); n.tap(re.compile('^English')); n.tap('Sign in or sign up', 'link'); n.fill('Mobile number', OWN); n.tap('Send code'); pg.get_by_label('Code').fill(code_for(OWN)); n.settle(900); n.shot('agree', full=True)
            pg.get_by_role('checkbox').first.check(); n.tap('Agree and continue'); n.fill('Email', 'new@example.com'); n.tap('Send code'); pg.get_by_label('Code').fill(code_for('new@example.com', 'EMAIL')); n.settle(700); n.fill('Your name', 'Sunita Reddy'); n.tap('Done')
        with step('02 owner: salon details, pin, number for customers, kind', n, stop=True):
            n.tap('Register my salon'); n.tap(re.compile("I'm at my salon"))
            for l, v in [('Salon name', NAME), ('Owner’s name', 'Sunita Reddy'), ('Shop number, building, street', 'Shop 4, Sai Towers'), ('Area', 'Kondapur'), ('City', 'Hyderabad'), ('Pincode', '500084')]: n.fill(l, v)
            n.tap('Use my location'); n.settle(900); n.shot('details', full=True); emit('CONTROLS', step='details', controls=n.controls())
            n.tap(re.compile("^Yes, (I'm at|this is) my door"))
            if pg.get_by_text('The one you sign in with', exact=True).count(): pg.get_by_text('The one you sign in with', exact=True).click()
            n.tap('Save and continue'); n.settle(600); n.shot('kind', full=True)
            pg.get_by_role('radio', name='Unisex Salon').click(); pg.get_by_role('radio', name='1–2').click()
            if pg.get_by_role('radio', name='No', exact=True).count(): pg.get_by_role('radio', name='No', exact=True).first.click()
            n.tap('Save and continue')
        with step('03 owner: photos and video with the camera', n, stop=True):
            photo(n, 'Open the camera'); n.tap('Save and continue'); photo(n, 'Open the camera'); n.tap('Save and continue'); photo(n, 'Chairs and mirrors'); n.settle(600); n.shot('inside', full=True); n.tap('Save and continue')
            n.tap('Start recording'); r = pg.get_by_role('dialog').last; r.get_by_role('button', name='Start recording').click(); pg.wait_for_timeout(23000); r.get_by_role('button', name='Stop').click(); n.settle(900); r.get_by_role('button', name=re.compile('Keep')).click(); n.settle(5000); n.shot('video', full=True); n.tap('Continue')
        with step('04 owner: services with prices, hours, "add me", send', n, stop=True):
            for s, v in [('Haircut', '250'), ('Beard trim', '120')]: pg.get_by_label(s, exact=True).check(); n.settle(200); pg.get_by_label(f'{s} price (₹)').fill(v)
            n.shot('services', full=True); n.tap(re.compile('^Save 2 services')); n.settle(700); n.shot('hours', full=True); n.tap('Save and continue'); n.settle(600); n.shot('review', full=True); n.tap('Yes, add me'); n.tap('Send to Clozest'); n.settle(1200); n.shot('waiting', full=True)
    me = Api('partner').login(OWN); shop = me('GET', '/shops/me'); SID = shop['id']; emit('NOTE', status=shop['status'], number=ask(me, 'GET', '/salon/public-number')[1])
    if QUICK: n.ctx.close(); n = Walker(b, 'partner', 'NewOwner', me); pg = n.page
    a = None
    if not QUICK:
        a = Walker(b, 'admin', 'Boss', Api('admin').login('9000000001').admin_code(), width=1280, height=800)
        with step('05 admin: approves, with the prices looked at', a, stop=True):
            a.go(f'/shops/{SID}'); a.settle(900); a.shot('detail', full=True); a.tap('Approve', exact=True); s = a.page.get_by_role('dialog'); emit('NOTE', approve_sheet=s.inner_text()[:900])
            s.get_by_label('The same person as on our call or video').check(); s.get_by_label('I looked at the prices').check(); s.get_by_role('button', name='Approve').click(); a.settle(1200); a.shot('approved'); a.see(re.compile('live now'))
            for q in ('/salon-checks', '/salon-cards', '/price-groups'): a.go(q); a.shot('admin' + q.replace('/', '-'), full=True)
    me = Api('partner').login(OWN)
    with step('06 owner: adds Lakshmi, her services and hours', n, stop=True):
        n.go('/setup/staff'); n.tap(re.compile('Add staff')); n.fill('Name', 'Lakshmi'); n.tap('Add', exact=True); n.settle(900); n.shot('staff-added', full=True); emit('CONTROLS', step='lakshmi', controls=n.controls())
        L = next(x for x in me('GET', '/salon/staff') if x['name'] == 'Lakshmi'); LID = L['id']; emit('NOTE', lakshmi={k: L[k] for k in L if k not in ('hours',)})
        sv = me('GET', '/salon/services'); SV = {x['name']: x['id'] for x in sv}
        if len(L.get('serviceIds') or []) < 2: L = me('PUT', f'/salon/staff/{LID}/services', {'version': L['version'], 'serviceIds': list(SV.values())})
        if not L.get('hours'): h = me('GET', '/salon/hours'); me('PUT', f'/salon/staff/{LID}/hours', {'version': L['version'], 'hours': [{'weekday': d['weekday'], 'start': d['open'], 'end': d['close']} for d in h['days']]})
    with step('07 owner: a price changed, a typing mistake asked about', n):
        n.go('/setup/services'); pg.get_by_role('button', name=re.compile('Haircut')).first.click(); n.settle(); pg.get_by_label('Price (₹)').fill('20'); n.tap('Save'); n.settle(500); n.shot('price-asked'); n.tap('Change the price'); pg.get_by_label('Price (₹)').fill('260'); n.tap('Save'); n.settle(800); n.shot('price-saved', full=True)
        got = me('GET', '/salon/services'); assert next(x for x in got if x['name'] == 'Haircut')['pricePaise'] == 26000, got; emit('NOTE', price_group=ask(me, 'GET', '/salon/price-group'))
    with step('08 Lakshmi: invited, accepts, sees her day', n):
        n.go(f'/setup/staff/{LID}'); pg.get_by_label('Mobile number').fill(HER); pg.get_by_role('button', name=re.compile('^(Invite|Send)')).last.click(); n.settle(800); n.shot('invited', full=True)
        la = Api('partner').login(HER, 'Lakshmi Devi', 'lakshmi@example.com'); l = Walker(b, 'partner', 'Lakshmi', la); l.go('/'); l.settle(800); l.page.get_by_role('button', name=re.compile('^(Accept|Join)')).first.click(); l.settle(1500); l.go('/salon/day'); l.settle(700); l.shot('her-day', full=True); emit('NOTE', her_shop=ask(Api('partner').login(HER), 'GET', '/shops/me')[0])
    c = Walker(b, 'customer', 'Riya'); q = c.page
    with step('09 customer: signs up, finds the salon in the list, sees its number', c, stop=True):
        c.go('/'); c.tap('English'); c.tap('Sign in or sign up', 'link'); c.fill('Mobile number', CUS); c.tap('Send code'); q.get_by_label('Code').fill(code_for(CUS)); c.settle(900); q.get_by_role('checkbox', name=re.compile('I am 18')).check(); c.tap('Agree and continue'); c.fill('Your name', 'Riya Sharma'); c.tap('Done'); c.tap('Allow location'); c.settle(1200); c.shot('list', full=True)
        q.get_by_text(NAME).first.click(); c.settle(900); c.shot('salon', full=True); t = c.text(); emit('NOTE', number_shown=f'{OWN[:5]} {OWN[5:]}' in t or OWN in t); assert not NEW or f'{OWN[:5]} {OWN[5:]}' in t or OWN in t, 'the number is not on the page'
    def pick(who, day='^Tomorrow', nth=6):
        c.go(f'/salons/{SID}'); q.get_by_label(re.compile('^Haircut')).first.check(); c.tap('Pick a time'); c.settle(500)
        if q.get_by_label('Email', exact=True).count(): q.get_by_label('Email', exact=True).fill('riya@example.com'); c.tap('Send code'); q.get_by_label('Code').fill(code_for('riya@example.com', 'EMAIL')); c.settle(1200)
        q.get_by_role('group', name='Who would you like?').get_by_role('button', name=re.compile(who)).click(); c.settle(400); c.tap(re.compile(day)); q.get_by_role('button', name=TIME).nth(nth).click(); c.settle(); c.shot('times-' + who, full=True); c.tap(re.compile('^Continue with')); c.shot('confirm', full=True); c.tap('Book now'); c.settle(1000); c.shot('booked', full=True); c.see(re.compile("You're booked"))
        return re.search(r'/bookings/([0-9a-f-]{36})', c.page.url)[1]
    ri = None
    with step('10 customer: books Lakshmi by name', c, stop=True):
        bid = pick('Lakshmi'); ri = Api('customer').login(CUS); v = ri('GET', '/bookings/' + bid); emit('NOTE', booking={k: v.get(k) for k in ('status', 'barber', 'requestedBarber', 'totalPricePaise', 'canMove', 'barberChanged')}); assert v['barber']['name'] == 'Lakshmi' and v['barber']['person'] == 1 and v['requestedBarber']['id'] == LID, v
        n.go('/salon/bookings'); n.see('Riya Sharma'); n.shot('owner-sees', full=True)
    def move(nth=9):
        c.go('/bookings/' + bid); c.tap('Move to another time'); c.settle(500); c.shot('move', full=True); q.get_by_role('button', name=TIME).nth(nth).click(); c.settle(); c.tap(re.compile('^Move to ')); c.settle(1000); c.shot('moved', full=True)
    with step('11 customer: moves it, Lakshmi stays', c): old = v['startsAt']; move(); v = ri('GET', '/bookings/' + bid); assert v['startsAt'] != old and v['barber']['id'] == LID and not v.get('barberChanged'), v
    with step('12 customer: cancels it, the owner reads it', c): c.go('/bookings/' + bid); c.tap('Cancel booking'); q.wait_for_timeout(700); c.shot('cancel-ask'); c.tap('Yes, cancel it'); c.settle(800); c.shot('cancelled', full=True); assert ri('GET', '/bookings/' + bid)['status'].startswith('CANCELLED'); n.go('/notifications'); n.see(re.compile('cancel', re.I)); n.shot('owner-told', full=True)
    # ---------- I can't find the salon
    def soon(mins, pick_=10):
        k = api_book(ri, {'x': {'id': SID, 'services': SV}}, 'x', ['Haircut'], 0, pick_, LID); shift(k['bookingNo'], mins); return k['id']
    if NEW:
        with step("13 can't find: the button, the owner's card, \"I'm coming out\", the customer reads it", c):
            f = soon(10); c.go('/bookings/' + f); c.shot('lost-button', full=True); c.tap("I can't find the salon"); c.see('Sent. Waiting for the salon.'); n.go('/salon/day'); n.settle(1500); n.shot('lost-card', full=True); card = pg.get_by_role('region', name=re.compile("can't find your salon")); expect(card).to_be_visible(); pg.wait_for_timeout(2500)
            card.get_by_role('button', name="I'm coming out").click(); n.settle(800); n.shot('lost-answered', full=True); expect(q.get_by_text('The salon is coming out.')).to_be_visible(timeout=20000); c.shot('lost-coming', full=True); emit('NOTE', cant_find=ri('GET', '/bookings/' + f)['cantFind']); emit('NOTE', cancel=ask(ri, 'POST', f'/bookings/{f}/cancel')[0])
        with step("14 can't find: nobody answers for 3 minutes, a cancel doesn't count", c):
            db("DELETE FROM customer_strikes"); g = soon(12, 14); n.go('/more'); l.go('/more'); c.go('/bookings/' + g); c.tap("I can't find the salon"); q.wait_for_timeout(190000); expect(q.get_by_text(re.compile("hasn't answered yet"))).to_be_visible(timeout=30000); c.shot('lost-silent', full=True); x = ri('GET', '/bookings/' + g); emit('NOTE', cant_find=x['cantFind'], lateCancelFrom=x.get('lateCancelFrom')); assert x['cantFind']['state'] == 'NO_ANSWER' and x['cantFind']['wontCount']
            c.tap('Cancel booking'); q.wait_for_timeout(700); c.shot('lost-cancel-ask'); c.tap('Yes, cancel it'); c.settle(900); c.shot('lost-cancelled', full=True); r = ri('GET', '/bookings/' + g); emit('NOTE', status=r['status'], late=r.get('countedAsLate'), strikes=db('SELECT count(*) FROM customer_strikes')); assert db('SELECT count(*) FROM customer_strikes')[0][0] == '0'
    if NEW:
        with step("14b both answers to \"I can't find\" are in her Messages, with notifications off", c): c.go('/notifications'); c.settle(900); c.shot('messages-cant-find', full=True); c.see('The salon is coming out'); c.see("The salon hasn't answered yet"); emit('NOTE', types=db("SELECT type, status FROM notification_jobs WHERE type LIKE 'CANT%'"))
    # ---------- Somebody else
    with step('15 the customer books Lakshmi again', c, stop=True): bid = pick('Lakshmi', nth=8)
    her = Api('partner').login(HER)
    with step('16 a new name without an answer (an older app): refused, nothing saved', n): L = next(x for x in me('GET', '/salon/staff') if x['id'] == LID); r = ask(me, 'PATCH', f'/salon/staff/{LID}', {'version': L['version'], 'name': 'Raju'}); emit('NOTE', answer=r, asks=L.get('askSamePerson')); assert r[0] == 409 and r[1]['code'] == 'SAME_PERSON_NEEDED' and next(x for x in me('GET', '/salon/staff') if x['id'] == LID)['name'] == 'Lakshmi'
    with step('17 owner: Lakshmi becomes Raju, "Somebody else"', n):
        n.go(f'/setup/staff/{LID}'); pg.get_by_label('Name', exact=True).fill('Raju'); n.tap('Save name'); d = pg.get_by_role('dialog', name='Is this still the same person?'); expect(d).to_be_visible(); pg.wait_for_timeout(800); n.shot('same-person'); emit('NOTE', sheet=d.inner_text()[:900]); d.get_by_role('button', name=re.compile('^Somebody else')).click(); n.settle(1200); n.shot('now-raju', full=True)
        L = next(x for x in me('GET', '/salon/staff') if x['id'] == LID); emit('NOTE', raju={k: L.get(k) for k in ('name', 'loginPhone', 'invitedPhone', 'photoFileId', 'bestAt')}); assert L['name'] == 'Raju' and not L['loginPhone'] and not L['invitedPhone']
    with step('18 the old person: signed out of the salon at once', n):
        r = [ask(her, 'GET', '/salon/day?date=' + ist().date().isoformat())[0], ask(her, 'GET', '/salon/upcoming')[0]]; l.go('/salon/day'); l.settle(2000); l.shot('after-somebody-else', full=True); emit('NOTE', old_token=r, screen=l.text()[:300], url=l.page.url); assert all(x in (401, 403, 404) for x in r) and 'Riya Sharma' not in l.text()
        r2 = Api('partner').login(HER); s = [ask(r2, 'GET', '/shops/me')[0], ask(r2, 'GET', '/salon/day?date=' + ist().date().isoformat())[0]]; emit('NOTE', signed_in_again=s); assert all(x in (403, 404) for x in s)
    with step('19 the customer: told, sees who, the old name is gone, cancels free', c):
        v = ri('GET', '/bookings/' + bid); emit('NOTE', booking={k: v.get(k) for k in ('barber', 'requestedBarber', 'barberChanged', 'womanNotTold', 'lateCancelFrom', 'startsAt')}); assert v['barberChanged'] and v['barber']['name'] == 'Raju' and v['barber']['person'] == 2 and v['requestedBarber']['name'] == 'Lakshmi' and v['requestedBarber']['person'] == 1
        c.go('/bookings/' + bid); c.shot('changed', full=True); c.see('Raju'); c.go('/notifications'); c.shot('told', full=True); c.see(re.compile('Lakshmi'))
        st = v['startsAt']; r = ask(ri, 'POST', '/bookings', {'salonId': SID, 'serviceIds': [SV['Haircut']], 'startAt': (datetime.fromisoformat(st.replace('Z', '+00:00')) + timedelta(hours=2)).isoformat(), 'staffId': LID, 'person': 1}); emit('NOTE', old_person=r); assert r[0] == 409 and r[1]['code'] == 'PERSON_CHANGED', r
        shift(v['bookingNo'], 25); x = ask(ri, 'POST', f'/bookings/{bid}/cancel'); emit('NOTE', cancel=[x[0], (x[1] or {}).get('countedAsLate')]); assert x[0] == 200 and x[1]['countedAsLate'] is False
    # ---------- loyalty
    with step('20 owner: loyalty every 4th visit', n): n.go('/salon/loyalty'); n.shot('loyalty', full=True); n.fill('Which visit gets the reward', '4'); n.tap('Save', exact=True); n.settle(700); n.shot('loyalty-saved', full=True); r = ask(me, 'GET', '/salon/loyalty'); emit('NOTE', rule=r); assert r[1].get('every', (r[1].get('rule') or {}).get('every')) == 4
    with step('21 three finished visits on three days, the 4th is half price', c):
        for i in range(3):
            k = api_book(ri, {'x': {'id': SID, 'services': SV}}, 'x', ['Haircut'], 0, 12 + i, None); shift(k['bookingNo'], 4); code = db(f"SELECT start_code FROM appointments WHERE id='{k['id']}'")[0][0]
            for w in ('start', 'finish'): r = ask(me, 'POST', f"/salon/appointments/{k['id']}/{w}", {'code': code} if w == 'start' else None); assert r[0] < 300, r
            for _ in range(80):   # counted by a job once a minute
                if db(f"SELECT 1 FROM loyalty_visits WHERE appointment_id='{k['id']}'"): break
                time.sleep(2)
            else: raise RuntimeError('visit not counted after 160 s')
            db(f"UPDATE loyalty_visits SET day = day - {3 - i}, counted_at = counted_at - interval '{3 - i} days' WHERE appointment_id='{k['id']}'"); db(f"UPDATE appointments SET starts_at = starts_at - interval '{3 - i} days', ends_at = ends_at - interval '{3 - i} days' WHERE id='{k['id']}'")
        emit('NOTE', visits=db('SELECT day, reward FROM loyalty_visits'), rewards=db('SELECT percent, status FROM loyalty_rewards')); bid = pick('Anyone', nth=5); v = ri('GET', '/bookings/' + bid); emit('NOTE', reward_booking={k: v.get(k) for k in ('totalPricePaise', 'totalListPricePaise', 'loyaltyKept', 'services')}, screen=[x for x in c.text().split('\n') if 'reward' in x.lower() or '₹' in x][:6]); assert v['totalPricePaise'] == 13000, v['totalPricePaise']
        assert ask(ri, 'POST', f'/bookings/{bid}/cancel')[0] == 200; emit('NOTE', reward_back=db('SELECT status FROM loyalty_rewards'))
    emit('NOTE', bad=[x for w in (n, c, a, l) if w for x in w.net if x['s'] >= 500]); summary(); b.close()
