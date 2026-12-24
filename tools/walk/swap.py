"""The server changes while people have the apps open; then the apps change too; then the server goes back."""
from lib import *
world = json.load(open(f'{OUT}/world.json')); G = world['glow']
def run(cmd): r = subprocess.run(['bash', 'swap.sh', cmd], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True); emit('NOTE', did=cmd, code=r.returncode, said=r.stdout[-300:]); assert r.returncode == 0
with sync_playwright() as p:
    b = browser(p); oa = Api('partner').login('9000000011'); o = Walker(b, 'partner', 'Meena', oa); me = Api('customer').login('9100000041', 'Tara Bose', 'tara@example.com'); c = Walker(b, 'customer', 'Tara', me)
    own = Api('partner').login('9000000011'); k = api_book(me, world, 'glow', ['Haircut'], 0, 10); btn = lambda w: w.page.locator('main').get_by_role('button', name=re.compile('Walk-in')).count()
    def helper(phone, name):
        h = Walker(b, 'partner', name, Api('partner').login(phone, name, phone + '@example.com')); h.go('/'); h.settle(700); h.page.get_by_role('button', name=re.compile('^Accept')).first.click(); h.settle(1200); h.go('/salon/day'); h.settle(600); return h
    with step('before: old apps, old server', o): o.go('/salon/day'); o.see('Tara Bose'); o.shot('before', full=True); c.go('/bookings/' + k['id']); c.shot('before-booking', full=True); own('POST', '/shops/me/helpers', {'phone': '9000000081'})
    with step('the server changes with both apps open', o): t = time.time(); run('server'); emit('NOTE', away_seconds=round(time.time() - t)); o.shot('during'); o.page.wait_for_timeout(33000); o.shot('after-poll', full=True); o.see('Tara Bose')
    with step('old apps go on', o):
        api_book(me, world, 'glow', ['Beard trim'], 0, 14); o.page.wait_for_timeout(32000); emit('NOTE', cards=o.page.get_by_text('Tara Bose').count()); o.shot('second-booking', full=True); c.go('/bookings'); c.shot('old-app-bookings', full=True)
        h = helper('9000000081', 'Hari'); h.shot('helper-old-app', full=True); emit('NOTE', walk_in=btn(h))
    with step('the apps change', o):
        run('apps'); o.page.reload(); o.settle(2500); o.shot('new-app', full=True); o.see('Tara Bose'); c.go('/bookings/' + k['id']); c.settle(900); c.shot('new-app-booking', full=True); c.see('Glow Unisex Salon'); h.go('/salon/day'); h.page.reload(); h.settle(2500); h.shot('helper-new-app', full=True); emit('NOTE', helper_button=btn(h)); o.go('/team'); o.settle(900); o.shot('team-new-app', full=True); assert btn(h) == 0
    with step('the server goes back, new apps stay', o):
        run('back'); o.go('/salon/day'); o.settle(1500); o.shot('rolled-back', full=True); o.see('Tara Bose'); c.go('/bookings/' + k['id']); c.settle(900); c.see('Glow Unisex Salon'); c.shot('rolled-back-booking'); own('POST', '/shops/me/helpers', {'phone': '9000000082'}); h2 = helper('9000000082', 'Nina'); h2.shot('joined-after-back', full=True)
    summary(); b.close()
