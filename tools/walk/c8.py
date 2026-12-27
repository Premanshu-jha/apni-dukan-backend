"""The policy day (C8): people who agreed to 2026-12-25 with the new apps already on the phone; then the server starts with the new date."""
from lib import *
import lib
world = json.load(open(f'{OUT}/world.json')); G = world['glow']; NEWV = '2026-12-27'
with sync_playwright() as p:
    b = browser(p); own = Api('partner').login('9000000011'); cu = Api('customer').login('9100000061', 'Hema Rao', 'hema@example.com')
    o = Walker(b, 'partner', 'Meena', own); c = Walker(b, 'customer', 'Hema', cu)
    with step('before: nobody is asked, the number is not shown', o): o.go('/salon/day'); assert 'gree' not in o.page.url; c.go('/'); assert 'gree' not in c.page.url; r = cu('GET', f"/salons/{G['id']}"); emit('NOTE', before=r.get('publicPhone')); assert not r.get('publicPhone')
    subprocess.run("pkill -f 'SNAPSHOT.jar'; sleep 6", shell=True)
    env = {**os.environ, 'POLV': NEWV, 'PUBV': NEWV, 'NEEDV': '2027-01-04'}; r = subprocess.run(['bash', 'server.sh', 'backend'], env=env, capture_output=True, text=True); emit('NOTE', restart=r.stdout[-200:], code=r.returncode); assert r.returncode == 0
    lib.POLICY = NEWV; log = open(LOG, errors='replace').read(); emit('NOTE', warnings=[l[:300] for l in log.splitlines() if '"WARN"' in l and 'POLICY' in l][-4:])
    with step('owner: asked once, then straight back, not asked again', o):
        o.go('/salon/day'); o.settle(1500); o.shot('owner-agree', full=True); emit('NOTE', owner_agree=o.text()[:1500], url=o.page.url)
        assert 'gree' in o.page.url or 'Agree and continue' in o.text(); [x.check() for x in o.page.get_by_role('checkbox').all()]; o.tap('Agree and continue'); o.settle(1500); o.shot('owner-after', full=True); emit('NOTE', owner_after=o.text()[:700], url=o.page.url); o.go('/salon/day'); o.settle(800); assert 'Agree and continue' not in o.text(); emit('NOTE', number=own('GET', '/salon/public-number', ok=False))
    with step('customer: asked once, sees the number, books', c):
        c.go('/'); c.settle(1500); c.shot('customer-agree', full=True); emit('NOTE', customer_agree=c.text()[:1200], url=c.page.url); assert 'Agree and continue' in c.text(); [x.check() for x in c.page.get_by_role('checkbox').all()]; c.tap('Agree and continue'); c.settle(1500); c.shot('customer-after', full=True); c.go('/'); c.settle(900); assert 'Agree and continue' not in c.text()
        r = cu('GET', f"/salons/{G['id']}"); emit('NOTE', shown=r.get('publicPhone')); assert r.get('publicPhone') == '9000000011'; k = api_book(cu, world, 'glow', ['Haircut'], 1, 5); emit('NOTE', booked=k['status'])
    with step('an owner who has not agreed yet: his number is not shown, his salon still takes bookings', c):
        r = cu('GET', f"/salons/{world['corner']['id']}"); emit('NOTE', corner=r.get('publicPhone')); assert not r.get('publicPhone'); k = api_book(cu, world, 'corner', ['Haircut'], 2, 5); emit('NOTE', booked=k['status'])
    summary(); b.close()
