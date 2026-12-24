"""The customer's day: every service, every day, moving, cancelling, rating, saving, places, messages, settings, leaving."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); G = world['glow']; SID = G['id']
with sync_playwright() as p:
    b = browser(p); me = Api('customer').login('9100000002', 'Anil Kumar', 'anil@example.com'); c = Walker(b, 'customer', 'Anil', me); pg = c.page
    own = Api('partner').login('9000000011'); o = Walker(b, 'partner', 'Meena', own)
    def home():
        c.go('/')
        if pg.get_by_role('button', name='Allow location').count(): c.tap('Allow location'); c.settle(700)
    with step('home', c): home(); c.shot('home')
    for name in ['Glow Unisex Salon', 'Corner Cuts', 'Lata Beauty Parlour', 'Vikas Hair Studio']:
        with step('open ' + name, c):
            home(); pg.get_by_text(name).first.click(); c.settle(); c.shot('salon-' + name.split()[0], full=True)
            boxes = pg.get_by_role('checkbox'); n = boxes.count()
            for i in range(n):
                boxes.nth(i).check(); c.settle(100); bar = pg.get_by_role('button', name='Pick a time').locator('xpath=..').inner_text(); emit('BAR', salon=name, i=i, bar=bar.replace('\n', ' ')); boxes.nth(i).uncheck()
            for i in range(n): boxes.nth(i).check()
            c.settle(); c.shot('all-ticked-' + name.split()[0]); c.tap('Pick a time'); c.shot('all-times-' + name.split()[0], full=True)
    with step('photos', c):
        c.go(f'/salons/{SID}'); pg.get_by_role('button', name=re.compile('^Photo 1 of 5. See all')).click(); c.settle(); c.shot('photo-open')
        for i in range(4): c.tap(re.compile('next', re.I)); emit('NOTE', photo=re.findall(r'Photo \d of \d', c.text())[:1])
        c.shot('photo-last'); c.tap(re.compile('close', re.I)); c.settle(); pg.get_by_role('button', name='Photo 4 of 5', exact=True).click(); c.settle(600); emit('NOTE', strip=re.findall(r'\d / \d', c.text())[:1])
    with step('every day and staff member', c):
        c.go(f'/salons/{SID}'); pg.get_by_role('checkbox').first.check(); c.tap('Pick a time')
        for who in ['Anyone', 'Asha', 'Imran']:
            c.tap(re.compile(who))
            days = pg.get_by_role('button', name=re.compile(r'(free times|Filling fast|Full|Closed)', re.I))
            for i in range(days.count()):
                days.nth(i).click(); c.settle(250); t = c.text(); emit('DAY', who=who, day=days.nth(i).get_attribute('aria-label') or days.nth(i).inner_text(), slots=len(re.findall(r'\nto \d', t)))
        c.shot('last-day')
    with step('closed salon today', c): c.go(f"/salons/{world['closed']['id']}"); pg.get_by_role('checkbox').first.check(); c.tap('Pick a time'); c.shot('closed-today'); c.tap(re.compile('^Today')); c.shot('closed-today-tapped')
    with step('full salon today', c): c.go(f"/salons/{world['full']['id']}"); pg.get_by_role('checkbox').first.check(); c.tap('Pick a time'); c.shot('full-today'); c.tap(re.compile('^Today')); c.shot('full-today-tapped')
    no = None
    with step('book tomorrow with Imran', c):
        c.go(f'/salons/{SID}'); pg.get_by_label('Head massage').first.check(); c.tap('Pick a time'); c.tap(re.compile('Imran')); c.tap(re.compile('^Tomorrow')); pg.get_by_role('button', name=re.compile(r'^\d+:\d\d [AP]M to ')).nth(5).click(); c.settle(); c.shot('picked'); c.tap(re.compile('^Continue with')); c.shot('confirm-tomorrow', full=True); c.tap('Book now'); c.settle(800); c.shot('booked-tomorrow', full=True)
        no = re.search(r'Booking ([A-Z0-9]{6,10})', c.text())[1]; url = pg.url.replace(c.base, '').split('?')[0]
    with step('owner sees it on tomorrow', o): o.go('/salon/day'); o.tap('Next day'); o.see('Anil Kumar'); o.shot('tomorrow'); o.go('/salon/bookings'); o.shot('bookings-tab', full=True); o.see('Anil Kumar')
    with step('customer moves it', c): c.tap('Move to another time'); c.shot('move', full=True); c.tap(re.compile('^(Sat|Sun|Mon|Tue|Wed|Thu|Fri) ')); pg.get_by_role('button', name=re.compile(r'^\d+:\d\d [AP]M to ')).nth(9).click(); c.settle(); c.tap(re.compile('^Move to ')); c.settle(700); c.shot('moved', full=True)
    with step('owner sees the move', o): o.go('/notifications'); o.shot('owner-messages', full=True); o.go('/salon/bookings'); o.shot('bookings-after-move', full=True)
    with step('customer cancels', c): c.go(url); c.tap('Cancel booking'); c.shot('cancel-ask'); c.tap('Yes, cancel it'); c.settle(600); c.shot('cancelled', full=True)
    with step('owner sees the cancel', o): o.go('/notifications'); o.shot('owner-messages-cancel'); o.see(re.compile('cancel', re.I))
    # The owner changes, the customer looks
    with step('owner cancels, customer reads why', o):
        k = api_book(me, world, 'glow', ['Haircut'], 0, 6); o.go('/salon/day'); o.page.get_by_text('Anil Kumar').first.click(); o.settle(); o.tap('Cancel booking'); o.shot('salon-cancel'); o.page.get_by_label('Reason (sent to the customer)').fill('Asha is unwell today'); o.page.get_by_role('dialog').get_by_role('button', name='Cancel booking').click(); o.settle(600); o.shot('salon-cancelled')
        c.go('/bookings/' + k['id']); c.shot('cancelled-by-salon', full=True); c.see('Asha is unwell today'); c.go('/notifications'); c.shot('messages', full=True)
    with step('given to another person, customer sees who', o):
        k = api_book(me, world, 'glow', ['Haircut'], 0, 8, G['staff'][0]); o.go('/salon/day'); o.page.get_by_text('Anil Kumar').first.click(); o.settle(); o.tap('Give to someone else'); o.shot('give'); o.page.get_by_role('dialog').get_by_role('button', name=re.compile('Imran')).first.click(); o.settle(); o.tap(re.compile('^Give to Imran')); o.settle(500); o.shot('given')
        c.go('/'); c.settle(700); c.shot('home-barber-changed'); c.go('/bookings/' + k['id']); c.shot('barber-changed', full=True); c.tap(re.compile('^Keep it with')); c.shot('barber-kept'); me('POST', f"/bookings/{k['id']}/cancel", ok=False)
    visit = None
    with step('a visit from code to rating', o):
        k = api_book(me, world, 'glow', ['Haircut', 'Beard trim'], 0, 4); visit = k['id']; shift(k['bookingNo'], 5); c.go('/bookings/' + visit); c.shot('code-now'); code = db(f"SELECT start_code FROM appointments WHERE id='{visit}'")[0][0]
        o.go('/salon/day'); o.page.get_by_text('Anil Kumar').first.click(); o.settle(); o.shot('sheet-before-start'); o.page.get_by_role('dialog').get_by_role('button', name='Start').first.click(); o.settle(); o.shot('type-code')
        f = o.page.get_by_label("The customer's 4-digit code"); f.fill('0000' if code != '0000' else '1111'); o.page.get_by_role('dialog').get_by_role('button', name='Start', exact=True).last.click(); o.settle(500); o.shot('wrong-code')
        f.fill(code); o.settle(300)
        if o.page.get_by_role('dialog').get_by_role('button', name='Start', exact=True).count(): o.page.get_by_role('dialog').get_by_role('button', name='Start', exact=True).last.click()
        o.settle(500); o.shot('in-chair'); c.go('/bookings/' + visit); c.shot('in-progress', full=True)
        o.tap('Done early'); o.shot('done-ask'); o.page.get_by_role('dialog').get_by_role('button', name=re.compile('Done early')).last.click(); o.settle(600); o.shot('done')
    with step('customer rates', c):
        c.go('/bookings'); c.shot('bookings'); c.tap('Past'); c.shot('bookings-past', full=True); c.go(f'/bookings/{visit}?rate=1'); c.shot('rate', full=True); pg.get_by_role('radio', name='4 stars').click(); c.settle(); c.shot('rate-4', full=True); pg.get_by_label(re.compile('Anything to tell the salon')).fill('Neat fade, thanks'); c.tap('Send rating'); c.settle(500); c.shot('rated', full=True)
        o.go('/salon/ratings'); o.shot('owner-ratings', full=True); o.see('Neat fade, thanks'); c.go(f'/salons/{SID}'); c.shot('salon-after-rating', full=True)
    with step('save a salon', c): c.go(f'/salons/{SID}'); pg.get_by_role('button', name=re.compile('^Save')).first.click(); c.settle(); c.shot('saved'); home(); c.shot('home-saved', full=True); c.go('/saved'); c.shot('saved-list')
    with step('stop messages', c): c.go(f'/salons/{SID}'); c.tap('Stop messages from this salon'); c.shot('stopped'); c.go('/stopped-salons'); c.shot('stopped-list'); c.tap(re.compile('^Start again')); c.shot('started-again')
    for word in ['beard', 'facal', 'Corner', 'pedicure', 'x']:
        with step('search ' + word, c): home(); pg.get_by_role('searchbox').fill(word); c.settle(1500); emit('SEARCH', word=word, result=in_view(c, 'matching|named|No salon|Type at least'), scrolled=pg.evaluate('scrollY')); c.shot('search-' + word); c.shot('search-full-' + word, full=True)
    with step('find me again', c): home(); a = c.text(); c.tap(re.compile('Find me again')); c.settle(1500); emit('NOTE', find_again=[l for l in c.text().split('\n') if l not in a.split('\n')][:5]); c.shot('find-again')
    with step('filters', c):
        home(); pg.get_by_role('button', name=re.compile('filter', re.I)).first.click(); c.settle(); c.shot('filters', full=True); emit('CONTROLS', step='filters', controls=c.controls())
    with step('every chip', c):
        home()
        for w in ['Haircut', 'Beard', 'Facial', 'Hair colour', 'Head massage', 'Threading', 'Waxing']: c.tap(w, exact=True); c.settle(800); t = c.text(); emit('CHIP', chip=w, view=in_view(c, 'matching|named|No salon'), scrolled=pg.evaluate('scrollY'), head=re.findall(r'\n(\d+ salons? .*|No salon .*)', t)[:2]); c.shot('chip-' + w[:6]) if w in ('Threading', 'Haircut') else None; c.shot('chip-full-' + w[:6], full=True) if w == 'Threading' else None; c.tap(w, exact=True)
    with step('messages list and open one', c): c.go('/notifications'); c.shot('inbox', full=True); emit('CONTROLS', step='inbox', controls=c.controls())
    with step('profile', c): c.go('/profile'); c.shot('profile', full=True); emit('CONTROLS', step='profile', controls=c.controls())
    with step('birthday', c):
        c.go('/profile'); pg.get_by_role('group', name=re.compile('Birthday')).get_by_role('button', name='Add').click(); c.settle(); c.shot('birthday', full=True); emit('CONTROLS', step='birthday', controls=c.controls()); s = pg.locator('select'); s.nth(0).select_option(index=5); s.nth(1).select_option(index=3); c.settle(); c.tap('Save'); c.shot('birthday-saved', full=True)
    for t in ['Come-back reminders', "Offers from salons I've visited", 'Booking notifications']:
        with step('switch ' + t, c): x = pg.get_by_role('switch', name=re.compile(re.escape(t))).first; a = x.get_attribute('aria-checked'); x.click(); c.settle(700); emit('NOTE', switch=t, before=a, after=x.get_attribute('aria-checked')); c.shot('switch-' + re.sub(r'\W', '', t)[:12])
    with step('address by hand', c):
        c.go('/places/new'); c.shot('place-new', full=True); pg.get_by_label('House or flat number, building, street').fill('Flat 7C, Lake View Apartments'); c.fill('Area', 'Kondapur'); c.fill('City', 'Hyderabad'); c.fill('Pincode', '500084'); c.shot('place-filled', full=True); emit('CONTROLS', step='place', controls=c.controls()); c.tap('Use current location'); c.settle(700); c.shot('place-located', full=True); c.tap('Save address'); c.settle(600); c.shot('place-saved')
    with step('help', c): c.go('/help'); c.shot('help', full=True); c.go('/help/answers'); c.shot('answers', full=True); c.go('/help/chat'); c.shot('chat'); c.tap(re.compile('My booking')); c.shot('chat-booking')
    with step('chat a message', c): c.go('/help/chat'); pg.get_by_role('textbox').first.fill('How do I change my phone number?'); c.tap('Send', exact=True); c.settle(900); c.shot('chat-sent')
    for lang, script in [('हिन्दी', 'hi'), ('తెలుగు', 'te'), ('தமிழ்', 'ta'), ('ಕನ್ನಡ', 'kn'), ('मराठी', 'mr')]:
        with step('language ' + script, c):
            c.go('/profile'); pg.get_by_role('button', name=lang).first.click(); c.settle(900)
            home(); c.shot('home-' + script, full=True); c.go(f'/salons/{SID}'); c.shot('salon-' + script, full=True); pg.get_by_role('checkbox').nth(1).check(); pg.locator('button:visible').last.click(); c.settle(700); c.shot('times-' + script); c.go('/bookings/' + visit); c.shot('booking-' + script, full=True); c.go('/profile'); c.shot('profile-' + script, full=True)
            left = [x for x in c.text().split('\n') if re.fullmatch(r"[A-Za-z][A-Za-z ,.'-]{12,}", x)]; emit('ENGLISH', lang=script, left=left[:15])
    with step('back to English', c): c.go('/profile'); pg.get_by_role('button', name='English').first.click(); c.settle(700)
    with step('offline and back', c):
        home(); c.ctx.set_offline(True); c.shot('offline-home'); pg.get_by_text('Corner Cuts').first.click(); c.settle(1200); c.shot('offline-salon'); pg.wait_for_timeout(12000); c.shot('offline-salon-13s'); emit('NOTE', offline_after_13s=c.text()[:200]); c.go('/bookings') if False else pg.evaluate("history.back()"); c.settle(500); c.tap('Bookings', 'link'); c.settle(1200); c.shot('offline-bookings'); c.ctx.set_offline(False); c.settle(3500); c.shot('back-online')
    with step('book again from Home', c): home(); emit('NOTE', again=re.findall(r'Want to book\s+again\?\n(.*)', c.text())[:1], last_done='Haircut + Beard trim'); pg.get_by_text('Book now').first.click(); c.settle(600); c.shot('book-again')
    with step('missed: customer 12 minutes late', c):
        k = api_book(me, world, 'glow', ['Haircut'], 0, 20); shift(k['bookingNo'], -12); c.go('/bookings/' + k['id']); c.shot('late-customer', full=True); o.go('/salon/day'); o.page.get_by_text('Anil Kumar').first.click(); o.settle(); o.shot('late-owner'); emit('CONTROLS', step='late', controls=o.controls()[-9:]); o.tap('Mark no-show'); o.page.get_by_role('dialog').get_by_role('button', name='Mark no-show').last.click(); o.settle(600); c.go('/bookings/' + k['id']); c.shot('missed-customer', full=True); o.tap('Undo no-show'); o.settle(500); c.go('/bookings/' + k['id']); c.shot('undone-customer', full=True)
    with step('offline first, then back on a salon', c):
        home(); c.ctx.set_offline(True); pg.get_by_text('Vikas Hair Studio').first.click(); pg.wait_for_timeout(30000); emit('NOTE', offline_after_30s=c.text()[:200]); c.shot('offline-30s'); c.ctx.set_offline(False); c.settle(5000); c.shot('salon-after-online')
    with step('a third booking', c):
        for i in (5, 9):
            try: api_book(me, world, 'glow', ['Haircut'], 2, i)
            except Exception as e: emit('NOTE', limit=str(e)[:200])
        c.go(f'/salons/{SID}'); c.settle(900); c.shot('third-salon-page', full=True)
        if NEW_APP: c.see('You already have 2 upcoming bookings'); c.tap('See my bookings', 'link'); c.shot('third-my-bookings')
        else: pg.get_by_role('checkbox').first.check(); c.tap('Pick a time'); c.tap(re.compile('^Tomorrow')); pg.get_by_role('button', name=re.compile(r'^\d+:\d\d [AP]M to ')).nth(9).click(); c.settle(); c.tap(re.compile('^Continue with')); c.tap('Book now'); c.settle(700); c.shot('third-booking', full=True)
    with step('home with a booking and search', c): home(); c.shot('home-with-booking'); pg.get_by_role('searchbox').fill('facial'); c.settle(1500); emit('SEARCH', word='facial, with a booking', result=in_view(c, 'matching'), scrolled=pg.evaluate('scrollY')); c.shot('search-with-booking')
    with step('open a message', c): c.go('/notifications'); pg.locator('main').get_by_role('button').nth(1).click(); c.settle(600); emit('NOTE', message_opens=pg.url.replace(c.base, '')); c.shot('message-opened')
    with step('change email', c): c.go('/profile/email'); c.shot('email-change'); c.tap('Send SMS code'); pg.get_by_label('SMS code').fill(code_for('9100000002')); c.settle(400); c.shot('email-new', full=True)
    with step('sign out and in again', c): c.go('/profile'); c.tap('Sign out', exact=True); c.shot('signed-out'); emit('NOTE', url=pg.url)
    with step('delete the account', c):
        d = Walker(b, 'customer', 'Leaver', Api('customer').login('9100000009', 'Kiran Test', 'kiran@example.com')); d.go('/profile/delete'); d.shot('delete', full=True); d.tap(re.compile('^Send code to')); d.page.get_by_label('SMS code').fill(code_for('9100000009')); d.shot('delete-code'); d.tap('Delete my account'); d.settle(900); d.shot('deleted'); d.ctx.close()
    summary(); b.close()
