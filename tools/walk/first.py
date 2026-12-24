"""One full visit across the two apps: a new customer books, the owner sees it and starts it with the code."""
from lib import *
world = json.load(open(f'{OUT}/world.json'))
with sync_playwright() as p:
    b = browser(p); c = Walker(b, 'customer', 'Riya'); pg = c.page
    with step('customer: first open and language', c, stop=True): c.go('/'); c.shot('first-open'); c.tap('English'); c.shot('about')
    with step('customer: sign in', c, stop=True):
        c.tap('Sign in or sign up', 'link'); c.fill('Mobile number', '9100000001'); c.shot('phone'); c.tap('Send code'); pg.get_by_label('Code').fill(code_for('9100000001')); c.settle(900); c.shot('agree')
        pg.get_by_role('checkbox', name='I am 18 or older').check(); c.tap('Agree and continue'); c.fill('Your name', 'Riya Sharma'); c.tap('Done'); c.shot('home-before-location')
    with step('customer: location and list', c, stop=True): c.tap('Allow location'); c.settle(900); c.shot('home', full=True)
    with step('customer: salon page', c, stop=True): pg.get_by_text('Glow Unisex Salon').first.click(); c.settle(); c.shot('salon', full=True)
    with step('customer: pick two services', c, stop=True):
        pg.get_by_label('Haircut').first.check(); pg.get_by_label('Beard trim').first.check(); c.settle(); c.shot('two-picked'); c.tap('Pick a time'); c.shot('email-needed')
    with step('customer: email step', c, stop=True):
        pg.get_by_label('Email', exact=True).fill('riya@example.com'); c.tap('Send code'); pg.get_by_label('Code').fill(code_for('riya@example.com', 'EMAIL')); c.settle(1200); c.shot('pick-time', full=True)
    with step('customer: first free time', c, stop=True):
        emit('CONTROLS', step='pick time', controls=c.controls()); slot = pg.get_by_role('button', name=re.compile(r'^\d+:\d\d [AP]M to ')).first; emit('NOTE', slot=slot.get_attribute('aria-label') or slot.inner_text()); slot.click(); c.settle()
        c.tap(re.compile('^Continue with')); c.shot('confirm', full=True)
    with step('customer: book', c, stop=True): c.tap('Book now'); c.settle(900); c.shot('booked', full=True)
    code = re.search(r'Start code ([\d ]+)', ' '.join(x or '' for x in pg.evaluate("[...document.querySelectorAll('[aria-label]')].map(e => e.getAttribute('aria-label'))")))
    emit('NOTE', code=bool(code))
    o = Walker(b, 'partner', 'Meena', Api('partner').login('9000000011'))
    with step('owner: Today shows the booking', o, stop=True): o.go('/'); o.settle(900); o.shot('today', full=True); o.page.get_by_text('Riya Sharma').first.click(); o.settle(); o.shot('booking-sheet')
    shift(re.search(r'Booking ([A-Z0-9]{6,10})', c.text())[1], 5)
    with step('owner: start with the code', o):
        o.go('/salon/day'); o.page.get_by_text('Riya Sharma').first.click(); o.settle()
        s = o.page.get_by_role('dialog'); emit('CONTROLS', step='sheet', controls=o.controls()); s.get_by_role('button', name='Start').first.click(timeout=3000); s.get_by_label("The customer's 4-digit code").fill(code[1].replace(' ', '')); o.settle(300); x = s.get_by_role('button', name='Start', exact=True); x.last.click() if x.count() else None; o.settle(600); o.shot('started')
    with step('customer: sees it started', c): c.page.reload(); c.settle(900); c.shot('in-progress', full=True); c.see('In progress')
    summary(); b.close()
