"""A customer who came late writes about that visit: what our team sees in the ticket."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); C = world['corner']
with sync_playwright() as p:
    b = browser(p); raju = Api('partner').login('9000000021'); me = Api('customer').login('9100000291', 'Vina Writes', 'vina@example.com'); w = Walker(b, 'customer', 'Vina', me)
    db(f"UPDATE appointments SET status='COMPLETED' WHERE staff_id='{C['staff'][0]}' AND status IN ('CONFIRMED', 'IN_SERVICE')"); k = api_book(me, world, 'corner', ['Haircut'], 0, 8); shift(k['bookingNo'], -12); raju('POST', f"/salon/appointments/{k['id']}/no-show", ok=False)
    raju('POST', '/salon/walk-ins', {'serviceIds': [C['services']['Haircut']], 'staffId': C['staff'][0], 'name': None, 'expectedPricePaise': None, 'lateBookingId': k['id']}, headers={'Idempotency-Key': str(uuid.uuid4())})
    with step('she writes from the booking', w):
        w.go('/bookings/' + k['id']); w.page.get_by_text('Need help with this booking?').click(); w.settle(900); w.shot('help', full=True); emit('CONTROLS', step='help', url=w.page.url, controls=w.controls()); w.page.get_by_role('textbox').last.fill('I came late, was I charged for a missed booking?'); w.tap(re.compile('^Send')); w.settle(1200); w.shot('help-sent', full=True); emit('NOTE', chat=w.text()[-900:])
    with step('she picks a visit in the chat', w): w.go('/help/chat'); w.settle(600); x = w.page.get_by_role('button', name=re.compile('visit|booking', re.I)); emit('CONTROLS', step='chat', controls=w.controls()); x.first.click() if x.count() else None; w.settle(700); w.shot('visit-picker', full=True); emit('NOTE', picker=[l for l in w.text().split('\n') if 'late' in l.lower() or 'ancelled' in l])
    a = Walker(b, 'admin', 'Boss', Api('admin').login('9000000001').admin_code(), width=1280, height=800)
    with step('our team sees it', a):
        t = db("SELECT id FROM tickets ORDER BY created_at DESC LIMIT 1"); emit('NOTE', tickets=len(t)); a.go('/tickets/' + t[0][0]); a.settle(1200); a.shot('ticket', full=True); s = a.text(); emit('NOTE', stands=[l for l in s.split('\n') if 'late' in l.lower() or 'Where it stands' in l or 'ancelled' in l][:8]); assert 'Came late, added as a walk-in' in s
    summary(); b.close()
