"""New privacy words: who is asked, once; and what the salon's web page shows before and after the owner's yes."""
from lib import *
import sys
sys.argv = ['web.py', 'policy', '8443']
W = json.load(open(f'{OUT}/world.json')); G, C, F = W['glow'], W['corner'], W['full']; HOST = 'https://clozest.in'; day = lambda n: (ist() + timedelta(days=n)).date().isoformat()
H = {'X-Clozest-Web-Page': 'local-sample-local-sample-local-sample', 'X-Clozest-Edge': 'local-edge'}
def raw(k): r = requests.get(f"http://localhost:58090/api/v1/web/salons/{W[k]['id']}?day={day(1)}&service={list(W[k]['services'].values())[0]}", headers=H, timeout=20); return r.json()
def said(phone, side='PARTNER'): return db(f"SELECT version FROM policy_consents WHERE side ILIKE '{side}' AND user_id = (SELECT id FROM users WHERE phone='{phone}') ORDER BY 1")
def restart(pol, page):
    r = subprocess.run(['bash', 'swap.sh', 'policy'], env={**os.environ, 'POLV': pol, 'PAGEV': page}, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True); emit('NOTE', restarted=[pol, page], code=r.returncode, said=r.stdout[-160:]); assert r.returncode == 0
with sync_playwright() as p:
    b = browser(p); wb = p.chromium.launch(args=['--host-resolver-rules=MAP clozest.in:443 127.0.0.1:8443, MAP photos.clozest.in:443 127.0.0.1:8443, MAP * ~NOTFOUND, EXCLUDE localhost, EXCLUDE 127.0.0.1'])
    wc = wb.new_context(viewport={'width': 360, 'height': 740}, is_mobile=True, has_touch=True, ignore_https_errors=True, locale='en-IN', timezone_id='Asia/Kolkata'); wp = wc.new_page()
    def page(k, name=None):
        sid = list(W[k]['services'].values())[0]; r = wp.goto(f"{HOST}/salons/{W[k]['id']}?day={day(1)}&service={sid}"); wp.wait_for_load_state('load'); wp.wait_for_timeout(300); t = wp.inner_text('body')
        if name: wp.screenshot(path=f'{OUT}/web-{name}.jpg', type='jpeg', quality=40, full_page=True)
        d = dict(status=r.status, times=wp.locator('li.open ul.times li').count(), address='Shop 12' in t, some='Some of the free times' in t, praise='What customers praise' in t); emit('PAGE', salon=k, at=name, **d); return d
    meena = Api('partner').login('9000000011'); meena('POST', '/shops/me/helpers', {'phone': '9000000231'}); hh = Api('partner').login('9000000231', 'Hetal', 'h231@example.com'); i = hh('GET', '/me/invites'); i = i if isinstance(i, list) else i.get('items', []); hh('POST', f"/me/invites/{i[0]['id']}/accept"); hh.again()
    te = [(l, Walker(b, 'partner', 'Agree-' + l, Api('partner').login(ph), lang=l)) for l, ph in (('te', '9000000031'), ('ta', '9000000021'))] + [('ta', Walker(b, 'customer', 'Agree-customer-ta', Api('customer').login('9100000299', 'Tamil Reader', 'tamil@example.com'), lang='ta'))]
    o = Walker(b, 'partner', 'Meena', meena); me = Api('customer').login('9100000281', 'Asked Person', 'asked@example.com'); c = Walker(b, 'customer', 'Asked', me); h = Walker(b, 'partner', 'Hetal', hh); o.go('/salon/day'); c.go('/bookings'); h.go('/salon/day'); o.shot('before', full=True)
    with step('today\'s setting: three times, no address', None): d = page('glow', 'today'); a = raw('glow'); emit('ANSWER', **{x: a.get(x) for x in ('address', 'level', 'praise', 'holidays')}); assert d['times'] == 3 and not d['address']
    restart('2026-12-25', '2026-12-25')
    with step('new words: before the owner\'s yes', None): time.sleep(62); d = page('glow', 'before-yes'); a = raw('glow'); emit('ANSWER', **{x: a.get(x) for x in ('address', 'level', 'praise', 'holidays')}, times=len((a.get('free') or {}).get('times') or [])); assert d['times'] == 3 and not d['address'] and a.get('address') is None
    def asked(w): return '/welcome/agree' in w.page.url
    def ask_flow(w, phone, home, side, name):
        w.go(home); w.settle(1200); assert asked(w), w.page.url; w.shot(f'{name}-asked', full=True); emit('NOTE', who=name, title=w.page.get_by_role('heading').first.inner_text(), text=w.text()[:1500])
        box = w.page.get_by_role('checkbox').first; btn = w.page.get_by_role('button', name='Agree and continue'); tick(w, box, 'agree-' + name); box.check(); w.ctx.set_offline(True); btn.click(); w.settle(1200); w.shot(f'{name}-no-network'); emit('NOTE', who=name, offline_says=[l for l in w.text().split('\n') if 'offline' in l.lower()], tick=box.is_checked(), consents=said(phone, side)); assert asked(w) and box.is_checked() and ['2026-12-25'] not in said(phone, side); w.ctx.set_offline(False)
        w.tap('Not now: sign out'); w.settle(900); w.shot(f'{name}-not-now'); emit('NOTE', who=name, after_not_now=w.page.url.replace(w.base, ''), consents=said(phone, side)); assert '/signin' in w.page.url and ['2026-12-25'] not in said(phone, side)
        relax(); w.fill('Mobile number', phone); w.tap('Send code'); w.page.get_by_label('Code').fill(code_for(phone)); w.settle(1500); assert asked(w), 'not asked again: ' + w.page.url
    with step('owner: asked, no network, not now, asked again', o): ask_flow(o, '9000000011', '/salon/day', 'PARTNER', 'owner'); o.page.get_by_role('link', name=re.compile('rivacy')).first.click(); o.settle(700); t = o.text(); emit('NOTE', policy_names=[x for x in ('full address', 'what customers praise', 'closed days and free times') if x in t]); o.page.go_back(); o.settle(500)
    with step('the owner\'s first points name the page and the address', o): t = o.text(); assert "Your salon's page on clozest.in is open to anyone. It shows your salon's full address, photos, prices, rating and all free times." in t; [(w.go('/bookings' if w.side == 'customer' else '/salon/day'), w.settle(1200), w.shot('agree-' + l + '-' + w.side, full=True), emit('OVER', at=l, wide=w.page.evaluate('document.documentElement.scrollWidth - innerWidth'), cut=w.page.evaluate(NOTE_JS)['cut']), emit('NOTE', lang=l, points=w.text()[:500])) for l, w in te]; assert all(asked(w) and re.search('[\u0b80-\u0bff]' if l == 'ta' else '[\u0c00-\u0c7f]', w.text()) for l, w in te)
    with step('a helper\'s yes changes nothing on the page', h): h.go('/salon/day'); h.settle(1000); emit('NOTE', helper_asked=asked(h)); h.shot('helper-asked', full=True); assert asked(h); h.page.get_by_role('checkbox').first.check(); h.tap('Agree and continue'); h.settle(900); assert ['2026-12-25'] in said('9000000231'); time.sleep(31); a = raw('glow'); emit('ANSWER', after_helper=a.get('address')); assert a.get('address') is None; d = page('glow'); assert d['times'] == 3 and not d['address']
    with step('the owner says yes: everything, asked once', o):
        o.page.get_by_role('checkbox').first.check(); o.tap('Agree and continue'); o.settle(1200); o.shot('owner-after-yes', full=True); assert not asked(o); o.go('/salon/dashboard'); o.settle(900); o.page.reload(); o.settle(900); assert not asked(o); emit('NOTE', consents=said('9000000011')); t0 = time.time()
        while raw('glow').get('address') is None and time.time() - t0 < 100: time.sleep(2)
        emit('NOTE', server_shows_after=round(time.time() - t0)); d = page('glow')
        while not d['address'] and time.time() - t0 < 420: time.sleep(10); d = page('glow')
        d = page('glow', 'after-yes'); emit('NOTE', page_shows_after=round(time.time() - t0)); assert d['address'] and d['times'] > 3 and d['praise'] and not d['some']; e = page('full', 'other-salon'); assert not e['address']
    with step('customer: asked, no network, not now, asked again, once', c): ask_flow(c, '9100000281', '/bookings', 'CUSTOMER', 'customer'); c.page.get_by_role('checkbox').first.check(); c.tap('Agree and continue'); c.settle(1000); c.shot('customer-after-yes'); assert not asked(c); c.go('/'); c.page.reload(); c.settle(900); assert not asked(c)
    raju = None
    with step('praise only from five ratings, app and page', c):
        import lib; lib.POLICY = '2026-12-25'; raju = Api('partner').login('9000000021'); lv = db(f"SELECT count(*) FROM salon_ratings WHERE shop_id='{C['id']}'") if db("SELECT count(*) FROM information_schema.tables WHERE table_name='salon_ratings'")[0][0] == '1' else None; emit('NOTE', ratings_before=lv)
        for n in range(5):
            r = Api('customer').login(f'91000003{n:02d}', f'Rater {n}', f'rater{n}@example.com'); db(f"UPDATE appointments SET status='COMPLETED' WHERE staff_id='{C['staff'][0]}' AND status IN ('CONFIRMED', 'IN_SERVICE')"); k = api_book(r, W, 'corner', ['Beard trim'], 0, 1); shift(k['bookingNo'], 2); code = db(f"SELECT start_code FROM appointments WHERE id='{k['id']}'")[0][0]; raju('POST', f"/salon/appointments/{k['id']}/start", {'code': code}); raju('POST', f"/salon/appointments/{k['id']}/finish"); r('POST', f"/bookings/{k['id']}/rating", {'stars': 5, 'tags': ['CLEAN', 'SKILLED']})
            if n < 3: continue
            time.sleep(33); a = raw('corner'); c.go(f"/salons/{C['id']}"); c.settle(900); t = c.text(); q = c('GET') if False else me; s = Api.__call__(q, 'GET', f"/salons/{C['id']}", ok=False).get('rating'); emit('PRAISE', ratings=n + 1, app_rating=s, on_app=[l for l in t.split('\n') if re.search(r'Clean|Skilled', l) and 'shave' not in l][:3], page=a.get('praise')); c.shot(f'praise-{n + 1}', full=True)
            if n == 3: assert not (s or {}).get('tags') and not a.get('praise')
            else: assert (s or {}).get('tags') and a.get('praise')
        ow = Walker(b, 'partner', 'Raju', raju); ow.go('/salon/ratings'); ow.shot('owner-ratings', full=True)
    with step('the website\'s own words', None):
        for path, words in (('/privacy', ("salon's page on clozest.in",)),): wp.goto(HOST + path); t = wp.inner_text('body'); emit('NOTE', path=path, has={w: w in t.replace('’', "'") for w in words})
    with step('the website with the link\'s code', None):
        lc = db(f"SELECT link_code, shop_code FROM shops WHERE id='{G['id']}'")[0]
        for q in (lc[0], lc[0].upper(), lc[1], 'zzzzzz2', '2345678', "%3Cscript%3E", '../privacy', lc[0] + '&lang=te', lc[0] + '&day=' + day(1)): wp.goto(f'{HOST}/?from={q}'); wp.wait_for_load_state('load'); wp.wait_for_timeout(700); emit('FROMWEB', q=q, at=wp.url.replace(HOST, ''), h1=wp.locator('h1').first.inner_text()[:60], play=wp.evaluate("document.querySelector('.dl')?.dataset.play || null"))
        wp.goto(f'{HOST}/?from={lc[0]}'); wp.wait_for_timeout(600); assert f'/s/{lc[0]}' in wp.url
    summary(); b.close(); wb.close()
