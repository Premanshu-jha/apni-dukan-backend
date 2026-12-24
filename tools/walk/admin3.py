"""The admin's words about our own team, on every screen where a salon waits."""
from lib import *
from seed import salon, A
boss = Api('admin').login('9000000001').admin_code(); world = json.load(open(f'{OUT}/world.json'))
S = salon('9000000095', 'Nila Sen', 'Nila Salon', 'UNISEX_SALON', 'NEIGHBOURHOOD', 'Kondapur', 17.4655, 78.3655, A[:2], [('Nila', None, None)])
with sync_playwright() as p:
    b = browser(p); a = Walker(b, 'admin', 'Boss', boss, width=1280, height=800); pg = a.page
    def words(tag):
        a.settle(500); a.shot(tag, full=True); t = a.text(); names = pg.evaluate("[...document.querySelectorAll('[aria-label]')].map(e => e.getAttribute('aria-label'))"); emit('WORDS', at=tag, url=pg.url.replace(a.base, ''), visit=sorted({l for l in t.split('\n') + names if re.search(r'visit', l, re.I)}), waiting=sorted({l for l in t.split('\n') if re.search(r'waiting|our check|field agent|nobody on our team', l, re.I)})[:12])
    with step('list and salon', a): a.go('/'); words('home'); a.go('/shops'); words('shops'); a.go('/shops/' + S['id']); words('waiting-salon'); a.tap(re.compile('^Assign')); words('assign-sheet')
    with step('team', a):
        a.go('/team'); words('team'); a.go('/team/new'); words('team-new')
        r = boss('POST', '/admin/team', {'phone': '9000000096', 'email': 'agent@example.com', 'name': 'Arun Field', 'role': 'ADMIN', 'designation': 'FIELD_AGENT', 'pincodes': ['500084']}, ok=False); emit('NOTE', member=str(r)[:300]); a.go('/team'); words('team-agent')
        i = r.get('userId') if isinstance(r, dict) else None
        if i: emit('NOTE', assign=str(boss('POST', f"/admin/shops/{S['id']}/assign", {'adminId': i}, ok=False))[:200]); a.go('/shops'); words('shops-assigned'); a.go('/shops/' + S['id']); words('salon-assigned'); a.go('/team'); words('team-with-work'); a.go('/team/' + i); words('member'); a.go('/team'); x = pg.get_by_role('button', name=re.compile('waiting checks')); x.first.click() if x.count() else None; words('move-sheet')
        emit('NOTE', notices=db("SELECT title, body FROM notification_jobs WHERE user_id IN (SELECT id FROM users WHERE phone='9000000096')"))
    with step('suspend and bring back', a):
        i = world['full']['id']; v = db(f"SELECT version FROM shops WHERE id='{i}'")[0][0]; emit('NOTE', suspend=str(boss('POST', f'/admin/shops/{i}/suspend', {'version': int(v), 'note': 'Sample check', 'reason': 'Sample check'}, ok=False))[:160]); a.go('/shops/' + i); words('suspended'); a.tap(re.compile('^Reinstate')); words('reinstate-sheet')
    for path in ('/analytics', '/leads', '/more', '/support', '/tickets', '/salon-cards'):
        with step(path, a): a.go(path); words(path[1:])
    summary(); b.close()
