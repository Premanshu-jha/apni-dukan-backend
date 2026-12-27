"""The policy day: people who agreed to the old date have the new apps; then the server starts with 2026-12-28. Old date: 2026-12-25 (C8 never done) or
2026-12-27 (C8 done). The number's own date stays 2026-12-27 both ways."""
from lib import *
import lib
W = json.load(open(f'{OUT}/world.json')); G = W['glow']; NEWV = '2026-12-28'; WAS = os.environ['POLV'] == '2026-12-27'
with sync_playwright() as p:
    b = browser(p); own = Api('partner').login(G['phone']); cu = Api('customer').login('9100000061', 'Hema Rao', 'hema@example.com'); o = Walker(b, 'partner', 'Meena', own); c = Walker(b, 'customer', 'Hema', cu); num = lambda k: cu('GET', f"/salons/{W[k]['id']}").get('publicPhone')
    with step('before: nobody is asked; the number only where its date is in force', o): o.go('/salon/day'); assert 'gree' not in o.page.url; c.go('/'); assert 'gree' not in c.page.url; emit('NOTE', number=num('glow')); assert bool(num('glow')) == WAS
    w = Walker(b, 'partner', 'MeenaTyping', Api('partner').login(G['phone']))
    with step('she is typing a walk-in', w): w.go('/salon/walk-in'); w.page.get_by_label(re.compile('^Haircut')).first.check(); w.settle(900); w.page.get_by_role('button', name=re.compile('Asha.*Free now', re.S)).first.click(); w.page.get_by_label("Customer's name (optional)").fill('Sunil'); w.settle(700)
    subprocess.run("pkill -f 'SNAPSHOT.jar'; sleep 6", shell=True); r = subprocess.run(['bash', 'server.sh', 'backend'], env={**os.environ, 'POLV': NEWV, 'PUBV': '2026-12-27', 'NEEDV': '2027-01-04'}, capture_output=True, text=True); emit('NOTE', restart=r.stdout[-200:], code=r.returncode); assert r.returncode == 0
    lib.POLICY = NEWV; emit('NOTE', warnings=[l[:300] for l in open(LOG, errors='replace') if '"WARN"' in l and 'policy' in l.lower()][-4:])
    with step('what she typed outlives the question, and is added once', w):
        w.page.get_by_role('button', name=re.compile('^Start now with Asha')).click(); w.settle(2500); w.shot('typing-asked', full=True); expect(w.page.get_by_role('heading', name='Our privacy policy changed')).to_be_visible(); assert '28 December 2026' in w.text(), w.text()[:500]; [x.check() for x in w.page.get_by_role('checkbox').all() if x.is_visible()]; w.tap('Agree and continue'); w.settle(1800); w.shot('typing-after', full=True)
        expect(w.page.get_by_label("Customer's name (optional)")).to_have_value('Sunil'); w.page.get_by_role('button', name=re.compile('^Start now with Asha')).click(); w.settle(1500); n = db("SELECT count(*) FROM appointments WHERE guest_name='Sunil'"); emit('NOTE', added=n); assert n[0][0] == '1'
    with step('the same owner on another phone: not asked again', o): o.go('/salon/day'); o.settle(1500); assert 'Agree and continue' not in o.text(); emit('NOTE', number=own('GET', '/salon/public-number', ok=False));
    with step('customer: asked once, sees the number, books', c):
        c.go('/'); c.settle(1500); c.shot('customer-agree', full=True); assert 'Agree and continue' in c.text() and '28 December 2026' in c.text(), c.text()[:500]; [x.check() for x in c.page.get_by_role('checkbox').all()]; c.tap('Agree and continue'); c.settle(1500); c.go('/'); c.settle(900); assert 'Agree and continue' not in c.text(); emit('NOTE', shown=num('glow')); assert num('glow') == G['phone']; k = api_book(cu, W, 'glow', ['Haircut'], 1, 5); emit('NOTE', booked=k['status'])
    with step('an owner who has not agreed to the 28th: his number stays if he agreed to the 27th; he takes bookings', c): emit('NOTE', corner=num('corner')); assert bool(num('corner')) == WAS; k = api_book(cu, W, 'corner', ['Haircut'], 2, 5); emit('NOTE', booked=k['status'])
    with step('the day the number is needed: 4 January, 7 days after', o): r = own('GET', '/salon/public-number'); emit('NOTE', stops=r, log=[l[:200] for l in open(LOG, errors='replace') if 'number-needed-from' in l][-2:]); assert r['shown'] is True
    with step('a yes to an older date is refused with the new one'):
        z = Api('customer'); relax(); z('POST', '/auth/otp/send', {'phone': '9100000069', 'app': 'CUSTOMER'}); z.take(z('POST', '/auth/otp/verify', {'phone': '9100000069', 'code': code_for('9100000069'), 'device': 'walk'})); r = ask(z, 'POST', '/auth/me/consent', {'version': '2026-12-27', 'adult': True}); emit('NOTE', refused=r); assert r[0] == 409 and r[1]['code'] == 'POLICY_CHANGED' and r[1]['details']['version'] == NEWV
    summary(); b.close()
