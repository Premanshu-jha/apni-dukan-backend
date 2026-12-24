"""One person on the staff, one customer who comes 12 minutes late: every way out the owner has."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); S = world['corner']
with sync_playwright() as p:
    b = browser(p); o = Walker(b, 'partner', 'Raju', Api('partner').login('9000000021')); pg = o.page; dlg = lambda: pg.get_by_role('dialog')
    def options(tag):
        o.shot(tag, full=True); x = pg.get_by_role('button', name=re.compile('^(Start|Keep).* with ')); emit('NOTE', way=tag, who=[y.inner_text().replace('\n', ' ') for y in pg.locator('main button[aria-pressed]').all()], main=x.first.inner_text() if x.count() else None, banner=[l for l in o.text().split('\n') if 'free' in l.lower()][:4])
    def sheet(name): o.go('/salon/day'); o.settle(500); pg.get_by_text(name).first.click(); o.settle(400)
    def late(phone, name): c = Api('customer').login(phone, name, phone + '@example.com'); k = api_book(c, world, 'corner', ['Haircut', 'Beard trim'], 0, 12); shift(k['bookingNo'], -12); return c, k
    def status(c, k): r = c('GET', '/bookings/' + k['id'], ok=False); emit('NOTE', booking=r.get('status'), reason=r.get('cancelReason'), strikes=db(f"SELECT count(*) FROM appointments WHERE id='{k['id']}' AND status='NO_SHOW'"))
    def walkin(): o.go('/salon/walk-in'); [pg.get_by_label(re.compile('^' + n)).first.check() for n in ('Haircut', 'Beard trim')]; o.settle(900)
    with step('straight to a walk-in', o): c, k = late('9100000051', 'Gita One'); sheet('Gita One'); o.shot('sheet'); o.tap('Add as walk-in'); o.settle(900); options('straight')
    with step('no-show first, then a walk-in', o): sheet('Gita One'); o.tap('Mark no-show'); dlg().get_by_role('button', name='Mark no-show').last.click(); o.settle(900); o.shot('after-no-show', full=True); emit('NOTE', sheet=dlg().inner_text()[:400] if dlg().count() else None); walkin(); options('after-no-show-walkin'); status(c, k)
    with step('cancel first, then a walk-in', o): c, k = late('9100000052', 'Gita Two') if False else (c, k); emit('NOTE', skip='needs a free chair'); db(f"UPDATE appointments SET starts_at = starts_at - interval '6 hours', ends_at = ends_at - interval '6 hours' WHERE id='{k['id']}'"); c, k = late('9100000052', 'Gita Two'); sheet('Gita Two'); o.tap('Cancel booking'); o.shot('cancel-ask'); pg.get_by_label('Reason (sent to the customer)').fill('Came late, taken as a walk-in'); dlg().get_by_role('button', name='Cancel booking').click(); o.settle(900); walkin(); options('after-cancel-walkin'); status(c, k)
    summary(); b.close()
