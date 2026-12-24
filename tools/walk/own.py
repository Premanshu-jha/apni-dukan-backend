"""The owner's days: signing a salon up, approval, then running and changing a live salon."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); G = world['glow']; day = lambda n: (ist() + timedelta(days=n)).date().isoformat()
def photo(w, name, nth=0):
    w.page.get_by_role('button', name=name).nth(nth).click(); cam = w.page.get_by_role('dialog').last; s = cam.get_by_role('button', name='Take the photo'); expect(s).to_be_enabled(timeout=15000); photo.n += 1; w.page.wait_for_timeout(700 + 900 * photo.n); s.click(); w.settle(300); cam.get_by_role('button', name=re.compile('^(Use this photo|Use it anyway)$')).click(); w.settle(1200)
photo.n = 0
with sync_playwright() as p:
    b = browser(p)
    if True:
        n = Walker(b, 'partner', 'NewOwner'); pg = n.page
        with step('new owner: first open to sign in', n): n.go('/'); n.shot('first'); n.tap(re.compile('^English')); n.shot('about', full=True); n.tap('Sign in or sign up', 'link'); n.fill('Mobile number', '9000000051'); n.tap('Send code'); pg.get_by_label('Code').fill(code_for('9000000051')); n.settle(900); n.shot('agree', full=True); pg.get_by_role('checkbox').first.check(); n.tap('Agree and continue')
        with step('new owner: email and name', n): n.shot('email'); n.fill('Email', 'new@example.com'); n.tap('Send code'); pg.get_by_label('Code').fill(code_for('new@example.com', 'EMAIL')); n.settle(700); n.fill('Your name', 'Sunita Reddy'); n.tap('Done'); n.shot('start', full=True)
        with step('new owner: details', n):
            n.tap('Register my salon'); n.shot('ready', full=True); n.tap(re.compile("I'm at my salon")); n.shot('details', full=True); n.tap('Save and continue'); n.shot('details-empty', full=True)
            for l, v in [('Salon name', 'Sunita Family Salon'), ('Owner’s name', 'Sunita Reddy'), ('Shop number, building, street', 'Shop 4, Sai Towers'), ('Area', 'Kondapur'), ('City', 'Hyderabad'), ('Pincode', '500084')]: n.fill(l, v)
            n.tap('Use my location'); n.settle(900); n.shot('details-full', full=True); n.tap('Save and continue')
        with step('new owner: kind and level', n): n.shot('kind', full=True); pg.get_by_role('radio', name='Unisex Salon').click(); pg.get_by_role('radio', name='1–2').click(); n.tap('Save and continue'); n.shot('level', full=True); pg.get_by_role('radio', name=re.compile('Premium')).click(); n.tap('Save and continue')
        with step('new owner: photos', n):
            n.shot('photo-owner', full=True); photo(n, 'Open the camera'); n.shot('photo-owner-done'); n.tap('Save and continue'); photo(n, 'Open the camera'); n.tap('Save and continue'); n.shot('photo-inside', full=True); photo(n, 'Chairs and mirrors'); photo(n, 'Hair wash'); n.shot('photo-inside-done', full=True); n.tap('Save and continue'); n.shot('video', full=True)
        with step('new owner: video', n):
            n.tap('Start recording'); r = pg.get_by_role('dialog').last; r.get_by_role('button', name='Start recording').click(); n.settle(); n.shot('recording'); pg.wait_for_timeout(23000); r.get_by_role('button', name='Stop').click(); n.settle(900); n.shot('recorded'); r.get_by_role('button', name=re.compile('Keep')).click(); n.settle(4000); n.shot('video-kept', full=True); n.tap('Continue')
        with step('new owner: services', n): n.shot('services', full=True); True and MODE == 'new' and tick(n, pg.get_by_label('Beard trim', exact=True), 'registration'); pg.get_by_label('Haircut', exact=True).check(); n.settle(); pg.get_by_label('Haircut price (₹)').fill('150'); n.tap('+ Add your own service'); n.fill('Service name', 'Head massage'); pg.locator('[id^="own-"][id$="-price"]').fill('100'); n.shot('services-two', full=True); n.tap(re.compile('^Save 2 services')); 
        with step('new owner: hours', n): n.shot('hours', full=True); pg.get_by_role('switch', name='Sun open').click(); n.tap('Save and continue'); n.shot('review', full=True)
        with step('new owner: send', n): n.tap('Yes, add me'); n.shot('added-me'); n.tap('Send to Clozest'); n.settle(900); n.shot('waiting', full=True); n.go('/salon/share'); n.shot('share-waiting', full=True); n.go('/setup'); n.shot('salon-tab-waiting', full=True)
        a = Walker(b, 'admin', 'Boss', Api('admin').login('9000000001').admin_code(), width=1280, height=800)
        with step('admin: approve', a):
            a.go('/'); a.shot('dashboard'); a.page.get_by_role('link', name=re.compile('Waiting for (first visit|our check|a visit)')).first.click(); a.settle(); a.shot('list'); a.page.get_by_role('link', name=re.compile('Sunita Family Salon')).first.click(); a.settle(900); a.shot('detail', full=True); a.tap('Approve', exact=True); a.shot('approve-sheet'); s = a.page.get_by_role('dialog'); [s.get_by_role('checkbox').nth(i).check() for i in range(s.get_by_role('checkbox').count())]; s.get_by_role('button', name='Approve').click(); a.settle(900); a.shot('approved')
        with step('new owner: live', n): n.go('/'); n.settle(700); n.shot('live-today', full=True); n.go('/notifications'); n.shot('live-messages', full=True)
        with step('a customer finds the new salon', n):
            c = Walker(b, 'customer', 'Finder', Api('customer').login('9100000003', 'Divya', 'divya@example.com')); c.go('/'); c.tap('Allow location'); c.settle(800); c.see('Sunita Family Salon'); c.page.get_by_text('Sunita Family Salon').first.click(); c.settle(); c.shot('new-salon', full=True)
    o = Walker(b, 'partner', 'Meena', Api('partner').login('9000000011')); pg = o.page; cu = Api('customer').login('9100000004', 'Farah Khan', 'farah@example.com')
    with step('today', o): o.go('/salon/day'); o.shot('today', full=True)
    with step('walk-in', o):
        o.tap(re.compile(r'Walk-in')); o.shot('walkin', full=True); pg.get_by_label(re.compile('^Haircut')).first.check(); pg.get_by_label(re.compile('^Beard trim')).first.check(); o.settle(500); o.shot('walkin-ticked', full=True); emit('CONTROLS', step='walkin', controls=o.controls()); pg.get_by_role('button', name=re.compile('Imran.*Free now', re.S)).first.click(); o.fill("Customer's name (optional)", 'Sunil'); o.fill("Customer's mobile number (optional)", '9200000001'); o.settle(700); o.shot('walkin-filled', full=True); o.tap(re.compile('^Start now with Imran')); o.settle(800); o.shot('walkin-started', full=True)
    with step('walk-in finished', o): o.go('/salon/day'); pg.get_by_text('Sunil').first.click(); o.settle(); o.shot('walkin-sheet'); o.tap('Done early'); pg.get_by_role('dialog').get_by_role('button', name=re.compile('Done early')).last.click(); o.settle(600); o.shot('walkin-done')
    with step('break', o): o.go('/salon/day'); o.tap('Add break'); o.shot('break', full=True); emit('CONTROLS', step='break', controls=o.controls()); t = (ist() + timedelta(minutes=60)); t = t.replace(minute=t.minute // 15 * 15); o.fill('From', t.strftime('%H:%M')); o.fill('To', (t + timedelta(minutes=30)).strftime('%H:%M')); o.shot('break-filled', full=True); True and (o.tap('Save break'), o.see('Who is the break for?'), o.shot('break-asked')); pg.get_by_role('button', name='Imran', exact=True).first.click(); o.settle(); o.tap('Save break'); o.settle(600); o.shot('break-saved', full=True)
    with step('no-show and undo', o):
        k = api_book(cu, world, 'glow', ['Head massage'], 0, 12, G['staff'][1]); shift(k['bookingNo'], -12); o.go('/salon/day'); o.shot('late'); pg.get_by_text('Farah Khan').first.click(); o.settle(); o.shot('late-sheet'); o.tap('Mark no-show'); o.shot('noshow-ask'); pg.get_by_role('dialog').get_by_role('button', name='Mark no-show').last.click(); o.settle(600); o.shot('noshow'); o.tap('Undo no-show'); o.settle(600); o.shot('noshow-undone')
    with step('pause bookings and resume', o): o.go('/salon/day'); o.tap(re.compile('^Too busy')); o.shot('pause'); o.tap('Rest of today'); o.tap('Pause', exact=True); o.settle(600); o.shot('paused', full=True); r = cu('GET', f"/salons/{G['id']}", ok=False); emit('NOTE', paused=str(r)[:200]); c9 = Walker(b, 'customer', 'Paused', Api('customer').login('9100000004')); c9.go(f"/salons/{G['id']}"); c9.shot('salon-paused', full=True); c9.ctx.close(); emit('CONTROLS', step='paused', controls=o.controls()); pg.get_by_role('button', name=re.compile('Start (taking|again|book)|Resume|again|Take bookings', re.I)).first.click(); o.settle(600); o.shot('resumed')
    with step('dashboard', o): o.go('/salon/dashboard'); o.settle(700); o.shot('dashboard', full=True); emit('CONTROLS', step='dashboard', controls=o.controls())
    with step('registration question', o): o.go('/setup/registration'); o.shot('registration', full=True); pg.get_by_role('radio', name=re.compile('GST')).check(); o.settle(); o.tap('Save'); o.shot('gst-empty'); o.fill('GST number', '36abcps1234f1z5'); o.tap('Save'); o.settle(600); o.shot('gst-saved', full=True)
    with step('salon tab', o): o.go('/setup'); o.shot('salon-tab', full=True)
    with step('add a service and edit its price', o):
        o.go('/setup/services'); o.shot('services', full=True); o.tap('+ Add a service'); o.shot('service-new', full=True); o.fill('Name', 'Hair wash'); o.fill('Minutes', '20'); pg.get_by_label('Price (₹)').fill('120'); o.tap('Save'); o.settle(900); o.shot('service-added', full=True)
        if True:
            o.see('Who does this?'); o.tap('Do it later'); o.see('Nobody does this yet'); o.shot('service-nobody', full=True)
            o.tap(re.compile('^Nobody does this yet')); d = pg.get_by_role('dialog'); d.get_by_label('Asha').check(); o.shot('service-who'); d.get_by_role('button', name='Save').click(); o.settle(900); o.shot('service-saved', full=True)
        pg.get_by_role('button', name=re.compile('^Haircut|Haircut')).first.click(); o.settle(); pg.get_by_label('Price (₹)').fill('20'); o.tap('Save'); o.settle(500); o.shot('price-drop'); o.tap('Change the price'); pg.get_by_label('Price (₹)').fill('220'); o.tap('Save'); o.settle(600); o.shot('price-up')
        r = cu('GET', f"/salons/{G['id']}/services"); emit('NOTE', services=str(r)[:500])
    with step('switch a service off', o): pg.get_by_role('switch', name=re.compile('Hair colour')).click(); o.settle(600); o.shot('service-off')
    with step('hours', o): o.go('/setup/hours'); o.shot('hours', full=True); pg.get_by_role('switch', name='Sun open').click(); o.tap('Save hours'); o.settle(700); o.shot('hours-saved', full=True); emit('CONTROLS', step='hours', controls=o.controls()); o.tap('Same times every open day'); o.shot('hours-same')
    with step('a holiday', o): o.go('/salon/closures'); o.shot('closures', full=True); pg.get_by_label('Close the salon on').fill(day(4)); o.settle(); o.tap(re.compile('^Close ')); o.settle(700); o.shot('closed-day', full=True)
    with step('staff list and page', o): o.go('/setup/staff'); o.shot('staff', full=True); pg.get_by_text('Imran').first.click(); o.settle(); o.shot('staff-page', full=True); [(o.tap(n), emit('NOTE', button=n, said='The times are the same already' in o.text()), o.shot('same-' + n[:4])) for n in ('Copy Monday', "Use the salon's hours") if pg.get_by_role('button', name=n).count()]; emit('CONTROLS', step='staff', controls=o.controls())
    with step('add staff', o): o.go('/setup/staff'); o.tap(re.compile('Add staff')); o.shot('staff-new'); o.fill('Name', 'Ravi'); emit('CONTROLS', step='newstaff', controls=o.controls()); o.tap('Add', exact=True); o.settle(700); o.shot('staff-added', full=True)
    with step('week', o): o.go('/salon/week'); o.shot('week', full=True)
    with step('rules', o): o.go('/setup/rules'); o.shot('rules', full=True); pg.get_by_label('Book up to (days ahead)').fill('14'); o.tap('Save'); o.settle(); o.shot('rules-saved')
    with step('offer', o):
        o.go('/salon/offers'); o.shot('offers', full=True); o.go('/salon/offers/new'); o.shot('offer-new', full=True); emit('CONTROLS', step='offer', controls=o.controls()); o.fill('First day', day(1)); o.fill('Last day', day(3)); o.tap('See preview'); o.settle(700); o.shot('offer-preview', full=True); emit('CONTROLS', step='preview', controls=o.controls()); pg.get_by_role('button', name=re.compile('^Publish')).first.click(); o.settle(900); o.shot('offer-live', full=True)
        c = Walker(b, 'customer', 'Farah', Api('customer').login('9100000004')); c.go('/'); c.tap('Allow location'); c.settle(800); c.shot('home-offer', full=True); c.go(f"/salons/{G['id']}"); c.shot('salon-offer', full=True); c.page.get_by_role('checkbox').first.check(); c.settle(); c.tap('Pick a time'); c.tap(re.compile('^Tomorrow')); c.shot('times-offer', full=True); c.page.get_by_role('button', name=re.compile(r'^\d+:\d\d [AP]M to ')).nth(3).click(); c.settle(); c.shot('time-offer'); c.tap(re.compile('^Continue with')); c.shot('confirm-offer', full=True); c.tap('Book now'); c.settle(800); c.shot('booked-offer', full=True)
    with step('end the offer', o): o.go('/salon/offers'); o.tap('End offer now'); o.shot('offer-end-ask'); o.tap(re.compile('^Yes, end')); o.settle(600); o.shot('offer-ended', full=True)
    with step('cards', o): o.go('/salon/cards'); o.settle(600); o.shot('cards', full=True); emit('CONTROLS', step='cards', controls=o.controls())
    for kind in ['next-visit', 'birthday', 'new-people']:
        with step('card ' + kind, o): o.go(f'/salon/cards/{kind}/choose'); o.settle(800); o.shot('card-' + kind, full=True); emit('CONTROLS', step='card ' + kind, url=pg.url, controls=o.controls()); o.tap('Use this'); o.settle(1200); o.shot('card-on-' + kind, full=True); o.go(f'/salon/cards/{kind}'); o.shot('card-page-' + kind, full=True); o.go(f'/salon/cards/{kind}/look'); o.shot('card-look-' + kind, full=True)
    with step('the ad reaches a customer', o):
        x = Walker(b, 'customer', 'Neha', Api('customer').login('9100000005', 'Neha', 'neha@example.com')); x.go('/'); x.tap('Allow location'); x.settle(900); x.go('/'); x.settle(1200); x.shot('home-ad', full=True); emit('NOTE', ad='Ad' in x.text().split('\n') or 'See all ads' in x.text()); x.go('/featured'); x.shot('featured', full=True); emit('CONTROLS', step='featured', controls=x.controls())
        q = x.page.get_by_role('button', name=re.compile('Ad', re.S)); q = q if q.count() else x.page.locator('main').get_by_role('button'); q.first.click(); x.settle(700); x.shot('ad-open', full=True); emit('CONTROLS', step='ad', controls=x.controls()); x.tap('Book', exact=True); x.shot('ad-book')
    with step('a new service, seen by a customer', o):
        x = Walker(b, 'customer', 'Seeker', Api('customer').login('9100000004')); x.go(f"/salons/{G['id']}"); emit('NOTE', hair_wash_on_customer_page='Hair wash' in x.text()); o.go('/setup/services'); emit('NOTE', owner_list=[l for l in o.text().split('\n') if 'wash' in l.lower() or 'nobody' in l.lower()]); o.shot('services-after', full=True); x.ctx.close()
    with step('free times and new customers', o): o.go('/salon/free-times'); o.shot('free-times', full=True); o.go('/salon/new-customers'); o.shot('new-customers', full=True)
    with step('customers', o): o.go('/salon/customers'); o.shot('customers', full=True); pg.get_by_text('Sunil').first.click(); o.settle(); o.shot('customer', full=True)
    with step('loyalty', o): o.go('/salon/loyalty'); o.shot('loyalty', full=True)
    with step('share', o): o.go('/salon/share'); o.settle(1200); o.shot('share', full=True); emit('CONTROLS', step='share', controls=o.controls()); o.tap('Copy link'); emit('NOTE', copied=pg.evaluate('navigator.clipboard.readText()')); o.shot('copied')
    with step('plans', o): o.go('/subscription'); o.shot('subscription', full=True); emit('CONTROLS', step='subscription', controls=o.controls()); o.go('/subscription/plan'); o.shot('change-plan', full=True)
    with step('team', o): o.go('/team'); o.shot('team', full=True); o.fill("Helper's mobile number", '9000000013'); o.tap('Send invitation'); o.settle(600); o.shot('invited', full=True)
    with step('you', o): o.go('/more'); o.shot('more', full=True); emit('CONTROLS', step='more', controls=o.controls())
    with step('edit details with a code', o): o.go('/setup/details'); o.shot('details-gate', full=True); o.tap('Start editing'); o.shot('edit-sheet'); s = pg.get_by_role('dialog'); s.get_by_role('button', name='Send code').click(); s.get_by_label('SMS code').fill(code_for('9000000011')); o.settle(300); s.get_by_role('button', name='Start editing').click(timeout=3000); o.settle(700); o.shot('editing', full=True)
    with step('bookings history', o): o.go('/salon/bookings'); o.shot('bookings', full=True); o.tap('History'); o.settle(600); o.shot('history', full=True)
    with step('help', o): o.go('/help'); o.shot('help', full=True)
    # Staff
    with step('invite Asha to sign in', o): o.go(f"/setup/staff/{G['staff'][0]}"); emit('CONTROLS', step='asha', controls=o.controls()); o.shot('asha', full=True)
    st = Api('partner').login('9000000012', 'Asha', 'asha@example.com'); w = Walker(b, 'partner', 'Asha', st); sp = w.page
    with step('staff: accepts the invitation', w):
        w.go('/'); w.settle(600); w.shot('staff-first', full=True)
        if w.page.get_by_role('button', name=re.compile('Accept|Join')).count(): w.page.get_by_role('button', name=re.compile('Accept|Join')).first.click(); w.settle(1200)
        w.shot('staff-day', full=True)
    with step('staff: own day', w): cu = Api('customer').login('9100000004'); k = api_book(cu, world, 'glow', ['Facial'], 0, 14, G['staff'][0]); w.go('/salon/day'); w.see('Farah Khan'); w.shot('staff-booking', full=True); sp.get_by_text('Farah Khan').first.click(); w.settle(); w.shot('staff-sheet'); emit('CONTROLS', step='staff sheet', controls=w.controls())
    with step('staff: walk-in without the owner\'s OK', w): w.go('/salon/day'); w.settle(600); m = sp.locator('main'); n = m.get_by_role('button', name=re.compile('Walk-in')).count() + m.get_by_role('link', name=re.compile('Walk-in')).count(); emit('NOTE', staff_walk_in_buttons=n); w.go('/salon/walk-in'); w.shot('staff-walkin', full=True); assert n == 0 or False
    with step('staff: leave request', w): w.go('/salon/leave'); w.shot('leave', full=True); w.fill('First day', day(5)); w.fill('Last day', day(6)); w.tap('Send to the owner'); w.settle(600); w.shot('leave-sent', full=True); o.go('/salon/week'); o.shot('week-request', full=True); o.tap('Approve'); o.settle(700); o.shot('week-approved', full=True)
    for path in ['/salon/bookings', '/more', '/salon/info', '/salon/dashboard']:
        with step('staff: ' + path, w): w.go(path); w.shot('staff' + path.replace('/', '-'), full=True)
    with step('leave shows on the week', o): o.go('/salon/week'); o.tap('Next week'); o.shot('week-with-leave', full=True)
    with step('helper: joins and works', o):
        h = Walker(b, 'partner', 'Helper', Api('partner').login('9000000013', 'Suresh', 'suresh@example.com')); h.go('/'); h.settle(600); h.shot('helper-first', full=True); h.page.get_by_role('button', name=re.compile('Accept')).first.click(); h.settle(1200); h.shot('helper-day', full=True); h.go('/setup'); h.shot('helper-setup', full=True); h.go('/more'); h.shot('helper-more', full=True); h.go('/salon/walk-in'); h.shot('helper-walkin', full=True)
    with step('every row of the Salon tab', o):
        o.go('/setup'); rows = o.page.evaluate("[...document.querySelectorAll('main a[href]')].map(a => [a.innerText.split('\\n')[0], a.getAttribute('href')])"); emit('NOTE', rows=rows)
        for name, href in rows:
            if not href.startswith('/'): continue
            o.go('/setup'); o.page.locator(f'main a[href="{href}"]').first.click(); o.settle(500); emit('ROW', row=name, href=href, to=o.page.url.replace(o.base, ''), title=o.text().split('\n')[1:3])
    with step('kind and level', o): o.go('/setup/kind'); o.shot('kind-edit', full=True)
    for lang, code in [('తెలుగు', 'te'), ('हिन्दी', 'hi'), ('தமிழ்', 'ta')]:
        with step('owner language ' + code, o):
            o.go('/more'); o.page.get_by_role('button', name=lang).first.click(); o.settle(900)
            for q in ['/salon/day', '/salon/dashboard', '/setup/services', '/salon/cards', '/salon/offers/new', '/more']: o.go(q); o.shot(code + q.replace('/', '-'), full=True)
    with step('owner offline', o):
        o.go('/more'); o.page.get_by_role('button', name='English').first.click(); o.settle(900); o.go('/salon/day'); o.ctx.set_offline(True); o.page.get_by_role('link', name='Dashboard').click(); o.settle(1500); o.shot('offline-dashboard'); o.page.get_by_role('link', name='Bookings').click(); o.settle(1500); o.shot('offline-bookings'); o.page.wait_for_timeout(9000); o.shot('offline-bookings-10s'); o.ctx.set_offline(False); o.settle(4000); o.shot('online-again')
    summary(); b.close()
