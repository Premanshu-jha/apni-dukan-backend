"""Today's apps on the new server, and the other way round: a customer who came late."""
from lib import *
import importlib
world = json.load(open(f'{OUT}/world.json')); C = world['corner']; BTN = 'Add as walk-in'
def st(k): return (db(f"SELECT status FROM appointments WHERE id='{k['id']}'")[0][0], int(db(f"SELECT count(*) FROM customer_strikes WHERE appointment_id='{k['id']}'")[0][0]))
with sync_playwright() as p:
    b = browser(p); raju = Api('partner').login('9000000021'); o = Walker(b, 'partner', 'Raju', raju)
    def late(ph, name): c = Api('customer').login(ph, name, ph + '@example.com'); db(f"UPDATE appointments SET status='COMPLETED' WHERE staff_id='{C['staff'][0]}' AND status IN ('CONFIRMED', 'IN_SERVICE')"); k = api_book(c, world, 'corner', ['Haircut'], 0, 8); shift(k['bookingNo'], -12); raju('POST', f"/salon/appointments/{k['id']}/no-show", ok=False); return c, k
    def sheet(name): o.go('/salon/day'); o.settle(500); o.page.get_by_text(re.compile('^Done, cancelled and no-shows')).first.click(); o.settle(400); o.page.get_by_text(name, exact=True).first.click(); o.settle(400)
    with step('the button in this app', o): c, k = late('9100000251', 'Mina Old'); sheet('Mina Old'); o.tap(BTN); o.settle(900); o.shot('new-walk-in', full=True); o.page.get_by_role('button', name=re.compile('^Start now with')).first.click(); o.settle(1300); o.shot('started', full=True); n = db(f"SELECT count(*) FROM appointments WHERE staff_id='{C['staff'][0]}' AND kind='WALK_IN' AND status='IN_SERVICE'")[0][0]; emit('NOTE', mode=MODE, booking=st(k), walk_ins=n); assert st(k) == ('NO_SHOW', 1) and n == '1'
    if NEW_SERVER:
        with step('came late, seen in this app', o):
            c, k = late('9100000252', 'Tina Late'); r = raju('POST', '/salon/walk-ins', {'serviceIds': [C['services']['Haircut']], 'staffId': C['staff'][0], 'name': None, 'expectedPricePaise': None, 'lateBookingId': k['id']}, headers={'Idempotency-Key': str(uuid.uuid4())}); emit('NOTE', booking=st(k)); w = Walker(b, 'customer', 'Tina', c); w.go('/bookings/' + k['id']); w.shot('customer', full=True); emit('NOTE', customer=w.text()[:600]); w.go('/notifications'); w.shot('messages', full=True); w.go('/bookings'); w.tap('Past'); w.shot('list', full=True); sheet('Tina Late'); o.shot('owner-sheet'); emit('NOTE', owner=o.page.get_by_role('dialog').inner_text()[:400])
    summary(); b.close()
