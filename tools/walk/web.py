"""The salon's web page in a phone's and a laptop's browser, against the real server. web.py STATE PORT"""
import difflib, sys, threading
from lib import *
STATE, PORT = sys.argv[1], sys.argv[2]; W = json.load(open(f'{OUT}/world.json')); HOST = 'https://clozest.in'; SALONS = ['glow', 'corner', 'closed', 'full', 'live']
day = lambda n: (ist() + timedelta(days=n)).date().isoformat()
PHONE = 'Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36'
CODES = {k: db(f"SELECT link_code FROM shops WHERE id='{W[k]['id']}'")[0][0] for k in SALONS}
def launch(p): return p.chromium.launch(args=[f'--host-resolver-rules=MAP clozest.in:443 127.0.0.1:{PORT}, MAP photos.clozest.in:443 127.0.0.1:{PORT}, MAP * ~NOTFOUND, EXCLUDE localhost, EXCLUDE 127.0.0.1'])
class Web:
    n = 0
    def __init__(self, b, width=360, height=740, js=True, ua=PHONE):
        self.w = width; self.ctx = b.new_context(viewport={'width': width, 'height': height}, is_mobile=width < 700, has_touch=width < 700, ignore_https_errors=True, java_script_enabled=js, locale='en-IN', timezone_id='Asia/Kolkata', user_agent=ua)
        self.page = self.ctx.new_page(); self.page.set_default_timeout(8000); self.status = None; self.js = js
        self.page.on('pageerror', lambda e: emit('JSERR', error=str(e)[:300])); self.page.on('console', lambda m: emit('CONSOLE', text=m.text[:300], url=self.page.url) if m.type == 'error' else None)
        self.page.on('response', lambda r: emit('HTTP', url=r.url[:160], s=r.status) if r.status >= 400 else None)
    def go(self, path):
        r = self.page.goto(HOST + path); self.status = r.status; self.page.wait_for_load_state('load')
        if self.status >= 500: raise RuntimeError(f'{path}: {self.status}')
        return self
    def text(self, sel='body'): return re.sub(r'\n\s*\n+', '\n', self.page.inner_text(sel))
    def shot(self, name, full=True):
        Web.n += 1; f = f'{STATE}-{Web.n:03d}-{self.w}-{name}'; self.page.screenshot(path=f'{OUT}/{f}.jpg', type='jpeg', quality=40, full_page=full)
        emit('SCREEN', shot=f, url=self.page.url.replace(HOST, ''), status=self.status, note=self.page.evaluate(NOTE_JS) if self.js else None, text=self.text()[:2600])
    def tap(self, sel):
        l = self.page.locator(sel).first; l.scroll_into_view_if_needed(); before = self.page.url; l.click()
        try: self.page.wait_for_url(lambda u: u != before, timeout=4000)
        except Exception: pass
        self.page.wait_for_load_state('load')
        try: self.page.wait_for_load_state('networkidle', timeout=4000)
        except Exception: pass
        self.page.wait_for_timeout(450)
    def times(self):
        o = self.page.locator('li.open')
        if not o.count(): return None
        return [clock24(x) for x in o.locator('ul.times li').all_inner_texts()]
def clock24(s):
    m = re.search(r'(\d+):(\d\d)\s*(AM|PM)', s.replace('\u00a0', ' ').upper()); return f"{int(m[1]) % 12 + (12 if m[3] == 'PM' else 0):02d}:{m[2]}" if m else s
c = Api('customer').login('9100000130', 'Quiet Reader', 'quiet@example.com')
def app(k, sid, d):
    r = c('GET', f"/salons/{W[k]['id']}/availability?date={d}&services={sid}", ok=False); s = r.get('starts')
    return [x['time'] for x in s] if s is not None else ['ERR ' + str(r)[:80]]
def raw(ref, q=''): return requests.get(f'http://localhost:58090/api/v1/web/salons/{ref}{q}', headers={'X-Clozest-Web-Page': 'local-sample-local-sample-local-sample', 'X-Clozest-Edge': 'local-edge'}, timeout=20)
tally = {'compared': 0, 'same': 0, 'times': 0}; BAD = []
def compare(w, k, sname, sid, d, again=False):
    a, t = app(k, sid, d), w.times() or []; line = ' / '.join(w.page.locator('li.open .when p').all_inner_texts())[:200]; shown = w.page.locator('li.open a.day.cur').count() and w.page.locator('li.open a.day.cur').first.get_attribute('href') or ''
    m = re.search(r'day=(\d{4}-\d\d-\d\d)', shown); on = m[1] if m else None
    if on and on != d: a = app(k, sid, on)
    ok = (t == a) if STATE == 'b' else (set(t) <= set(a) and (1 if a else 0) <= len(t) <= 3)
    if not a and not t: ok = True
    if not again: tally['compared'] += 1; tally['times'] += len(t)
    if ok: tally['same'] += 1; return True
    info = dict(salon=k, service=sname, asked=d, shown_day=on, page=t[:60], app=a[:60], line=line, width=w.w)
    BAD.append((k, sname, sid, d)); emit('DIFF', again=again, **info); return False
if STATE.startswith('look'):   # only what a page says, to compare servers
    with sync_playwright() as p:
        b = launch(p); out = {}
        for width, height in ((360, 740), (1280, 800)):
            w = Web(b, width, height)
            for k in SALONS:
                sid = list(W[k]['services'].values())[0]
                for name, path in (('plain', f"/salons/{W[k]['id']}"), ('code', f'/s/{CODES[k]}'), ('day', f"/salons/{W[k]['id']}?day={day(1)}"), ('row', f"/salons/{W[k]['id']}?day={day(1)}&service={sid}")):
                    w.go(path); out[f'{width} {k} {name}'] = {'status': w.status, 'text': w.text(), 'imgs': len(w.page.evaluate("[...document.images].filter(i => i.naturalWidth).map(i => i.src)")), 'links': sorted(set(re.sub(r'Next|\s', '', x) for x in w.page.evaluate("[...document.links].map(a => a.getAttribute('href'))")))}
                    if name in ('plain', 'row'): w.shot(f'{k}-{name}')
        json.dump(out, open(f'{OUT}/{STATE}.json', 'w'), ensure_ascii=False); emit('NOTE', looked=len(out)); b.close()
    sys.exit()
with sync_playwright() as p:
    b = launch(p); w = Web(b); pg = w.page
    for k in SALONS:
        r = raw(W[k]['id']).json(); emit('ANSWER', salon=k, **{x: r.get(x) for x in ('address', 'level', 'brand', 'praise', 'holidays', 'category', 'week', 'today', 'bookableUntil', 'rating', 'takingBookings', 'keepSeconds')}, photos=[bool(r.get('frontPhotoUrl')), len(r.get('insidePhotoUrls') or [])])
        with step(f'{k}: plain page'):
            w.go(f"/salons/{W[k]['id']}"); w.shot(f'{k}-plain'); html = pg.content()
            broken = pg.evaluate("[...document.querySelectorAll('.hero img,.inside img')].filter(i => i.loading !== 'lazy' && !i.naturalWidth).length"); emit('NOTE', salon=k, broken_photos=broken)
            leak = [x for x in ('Shop 12', '500084', 'Main Road', 'Premium', 'Neighbourhood', 'Corner Cuts Group', 'What customers praise', 'Find the salon', 'branches') if x in html]; emit('NOTE', salon=k, state=STATE, shows=leak)
            if STATE != 'b' and leak: raise RuntimeError('held-back facts on the page: ' + str(leak))
    for k in SALONS:   # every service, several days, by tapping
        with step(f'{k}: every service on several days', None):
            for sname, sid in W[k]['services'].items():
                w.go(f"/salons/{W[k]['id']}"); w.tap(f'#s-{sid} a.row')
                if w.times() is None: raise RuntimeError(f'{sname}: the row did not open')
                compare(w, k, sname, sid, day(0))
                if sname == list(W[k]['services'])[0]: w.shot(f'{k}-row')
                for n in (1, 2, 3, 4, 5, 6, 8, 13):
                    link = w.page.locator(f'li.open a.day[href*="day={day(n)}"]')
                    if not link.count(): emit('DAYOFF', salon=k, service=sname, day=day(n), app=len(app(k, sid, day(n)))); continue
                    w.tap(f'li.open a.day[href*="day={day(n)}"]'); compare(w, k, sname, sid, day(n))
    emit('TALLY', **tally, first_try_differences=len(BAD))
    if BAD:   # kept answers may be a minute and a half old: once more after that
        time.sleep(95); left = BAD[:]; BAD.clear()
        for k, sname, sid, d in left: w.go(f"/salons/{W[k]['id']}?day={d}&service={sid}"); compare(w, k, sname, sid, d, True)
        emit('TALLY', after_waiting=len(BAD), of=len(left))
    G = W['glow']; gid = G['id']; hair = G['services']['Haircut']; P = f'/salons/{gid}'
    with step('the app itself shows the same times'):
        a = Walker(b, 'customer', 'Quiet', Api('customer').login('9100000130'))
        for sname, n in (('Haircut', 1), ('Facial', 1), ('Head massage', 2)):
            a.go(P); [x.uncheck() for x in a.page.get_by_role('checkbox').all() if x.is_checked()]; a.page.get_by_label(sname).first.check(); a.tap('Pick a time')
            label = '^Tomorrow' if n == 1 else '^' + (ist() + timedelta(days=n)).strftime('%a %-d %b'); a.tap(re.compile(label)); ui = [clock24(x.split('\n')[0]) for x in a.page.get_by_role('button', name=re.compile(r'^\d+:\d\d [AP]M to ')).all_inner_texts()]
            w.go(f"{P}?day={day(n)}&service={G['services'][sname]}"); t = w.times(); emit('NOTE', app_screen=sname, app=len(ui), page=len(t), page_in_app=set(t) <= set(ui), equal=t == ui)
        a.shot('app-times', full=True)
    with step('photos and Back'):
        w.go(P); n = pg.locator('.view').count(); pg.locator('.topphoto').first.click(); w.page.wait_for_timeout(400); w.shot('photo-open', full=False); emit('NOTE', photos=n, viewer=pg.locator('.view:target').count())
        for i in range(max(0, n - 1)): pg.locator('.view:target .nxt').click(); pg.wait_for_timeout(150)
        emit('NOTE', last=pg.locator('.view:target p').inner_text(), more=pg.locator('.view:target .nxt').count()); pg.go_back(); pg.wait_for_timeout(400); emit('NOTE', after_back=pg.url.replace(HOST, ''), viewer=pg.locator('.view:target').count())
        pg.locator('.inside a').first.click(); pg.wait_for_timeout(300); pg.locator('.view:target .shutview').click(); pg.wait_for_timeout(400); emit('NOTE', after_close=pg.url.replace(HOST, ''), viewer=pg.locator('.view:target').count())
    with step('Back leaves the page after many taps'):
        w.go('/'); w.go(P); w.tap(f'#s-{hair} a.row'); w.tap(f'li.open a.day[href*="day={day(1)}"]'); w.tap(f'li.open a.day[href*="day={day(2)}"]'); pg.go_back(); pg.wait_for_timeout(500); emit('NOTE', back_to=pg.url.replace(HOST, ''))
    with step('a row closes again'): w.go(P); w.tap(f'#s-{hair} a.row'); w.tap(f'#s-{hair} a.row'); emit('NOTE', open_rows=pg.locator('li.open').count())
    with step('All hours'): w.go(P); pg.get_by_text('All hours').click(); pg.wait_for_timeout(500); box = pg.locator('#hours').bounding_box(); emit('NOTE', hours_top=box['y'], screen=740); w.shot('all-hours', full=False)
    with step('directions'): emit('NOTE', directions=pg.evaluate("[...document.querySelectorAll('a[href*=\"google.com/maps\"]')].map(a => [a.innerText.trim(), a.href, a.getBoundingClientRect().height > 0])"), bar=pg.locator('.bar').inner_text())
    for l in ('te', 'hi', 'ta', 'kn', 'mr'):
        with step('language ' + l): w.go(f'{P}?day={day(1)}&service={hair}'); pg.locator('.lang summary').click(); pg.locator(f'[data-setlang={l}]').click(); pg.wait_for_load_state('load'); emit('NOTE', lang=pg.locator('html').get_attribute('lang'), still_open=pg.locator('li.open').count(), url=pg.url.replace(HOST, '')); w.shot('lang-' + l)
    LV = W['live']; tue = next(n for n in range(1, 8) if (ist() + timedelta(days=n)).isoweekday() == 2)
    LINKS = {'tomorrow': f'{P}?day={day(1)}', 'a past day': f'{P}?day=2026-01-05', 'too far': f'{P}?day=2027-12-01', 'holiday': f'{P}?day={day(3)}', 'holiday, row open': f'{P}?day={day(3)}&service={hair}', 'weekly off': f"/salons/{LV['id']}?day={day(tue)}", 'weekly off, row open': f"/salons/{LV['id']}?day={day(tue)}&service={LV['services']['Haircut']}", 'full Monday': f"/salons/{LV['id']}?day={W['monday']['date']}", 'full Monday, row open': f"/salons/{LV['id']}?day={W['monday']['date']}&service={LV['services']['Haircut']}",
             'short code': f"/s/{CODES['glow']}", 'short code with a day': f"/s/{CODES['glow']}?day={day(1)}", 'old: walk-in number': f'{P}?from=1001', 'old: capitals': f'/salons/{gid.upper()}', 'old: slash at the end': P + '/', 'not a day': f'{P}?day=tomorrow', 'a service that is not theirs': f"{P}?service={LV['services']['Haircut']}", 'unknown code': '/s/zzzzzz2', 'unknown id': '/salons/00000000-0000-4000-8000-000000000000', 'nonsense': '/salons/abc'}
    for name, path in LINKS.items():
        with step('link: ' + name): w.go(path); w.shot('link-' + re.sub(r'\W+', '-', name)); emit('NOTE', link=name, status=w.status, h1=pg.locator('h1').first.inner_text(), day_line=pg.locator('.dayline').all_inner_texts(), open=pg.locator('li.open').count(), says=pg.locator('li.open .when p').all_inner_texts()[:4])
    with step('without JavaScript'):
        for motion in ('no-preference', 'reduce'):
            j = Web(b, js=False); j.page.emulate_media(reduced_motion=motion); q = j.page; j.go(P); q.locator(f'#s-{hair} a.row').click(); q.wait_for_load_state('load'); q.wait_for_timeout(1500); t0 = j.times(); d2 = q.locator(f'li.open a.day[href*="day={day(2)}"]'); d2.scroll_into_view_if_needed(); bb = d2.bounding_box(); u0 = q.url; q.mouse.click(bb['x'] + bb['width'] / 2, bb['y'] + bb['height'] / 2); q.wait_for_timeout(2500); emit('NOTE', nojs=motion, today=len(t0), moved=q.url != u0, day2=len(j.times() or [])); j.shot('nojs-' + motion)
            q.goto(HOST + P); q.locator('.lang summary').click(timeout=5000); q.locator('[data-setlang=hi]').click(timeout=5000); q.wait_for_load_state('load'); emit('NOTE', nojs_lang=q.locator('html').get_attribute('lang')); q.goto(HOST + P); q.locator('.topphoto').click(timeout=5000); q.wait_for_timeout(500); emit('NOTE', nojs_photo=q.locator('.view:target').count())
    with step('laptop, 1280'):
        d = Web(b, 1280, 800, ua='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36')
        for k in SALONS:
            d.go(f"/salons/{W[k]['id']}"); d.shot(k + '-plain')
            for i, (sname, sid) in enumerate(W[k]['services'].items()):
                d.go(f"/salons/{W[k]['id']}"); d.tap(f'#s-{sid} a.row'); compare(d, k, sname, sid, day(0)); l = d.page.locator(f'li.open a.day[href*="day={day(2)}"]')
                if l.count(): d.tap(f'li.open a.day[href*="day={day(2)}"]'); compare(d, k, sname, sid, day(2))
                if i == 0: d.shot(k + '-row')
        d.go(P); emit('NOTE', slide_show=d.page.locator('.gal').count())
        emit('TALLY', with_laptop=True, **tally, differences=len(BAD))
    with step('iPhone'): i = Web(b, 390, 844, ua='Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 Version/17.0 Mobile/15E148 Safari/604.1'); i.go(P); emit('NOTE', iphone_bar=i.text('.bar')); i.shot('iphone', full=False)
    with step('booked in the app, gone from the page'):
        K = W['corner']; sid = K['services']['Haircut']; path = f"/salons/{K['id']}?day={day(1)}&service={sid}"; w.go(path); t = w.times(); pick = t[1]
        r = Api('customer').login('9100000140', 'Booker', 'booker@example.com'); a = Walker(b, 'customer', 'Booker', r); a.go(f"/salons/{K['id']}"); a.page.get_by_label('Haircut').first.check(); a.tap('Pick a time'); a.tap(re.compile('^Tomorrow')); h = int(pick[:2]); lab = f"{h % 12 or 12}:{pick[3:]} {'PM' if h >= 12 else 'AM'}"
        a.page.get_by_role('button', name=re.compile(f'^{lab} to ')).first.click(); a.settle(); a.tap(re.compile('^Continue with')); a.tap('Book now'); a.settle(600); emit('NOTE', booked=pick, app_says="You're booked" in a.text()); t0 = time.time()
        while time.time() - t0 < 180:
            w.go(path)
            if pick not in w.times(): break
            time.sleep(4)
        emit('NOTE', time_booked=pick, gone_after_seconds=round(time.time() - t0), still_there=pick in w.times(), page=w.times()[:6]); w.shot('after-booking')
    with step('paused'):
        own = Api('partner').login(W['corner']['phone']); own('POST', '/salon/pause', {'until': (ist() + timedelta(hours=5)).isoformat()}); w.go(f"/salons/{W['corner']['id']}"); first = 'Not taking online bookings now' in w.text(); t0 = time.time(); time.sleep(32); w.go(f"/s/{CODES['corner']}"); emit('NOTE', paused_on_kept_page_at_once=first, on_fresh_page='Not taking online bookings now' in w.text(), rows_tap=pg.locator('a.row').count()); w.shot('paused'); own('POST', '/salon/resume')
    with step('taken off by our team'):
        boss = Api('admin').login('9000000001').admin_code(); sid = W['full']['id']; w.go(f'/salons/{sid}'); v = int(db(f"SELECT version FROM shops WHERE id='{sid}'")[0][0]); boss('POST', f'/admin/shops/{sid}/suspend', {'version': v, 'reason': 'Business was shut.', 'checklist': ['SHOP_SHUT']}); t0 = time.time()
        while time.time() - t0 < 400:
            w.go(f'/salons/{sid}')
            if w.status == 404: break
            time.sleep(10)
        emit('NOTE', suspended_page=w.status, seconds=round(time.time() - t0), h1=pg.locator('h1').first.inner_text()); w.shot('suspended'); w.go(f"/s/{CODES['full']}"); emit('NOTE', suspended_code=w.status, h1=pg.locator('h1').first.inner_text())
        v = int(db(f"SELECT version FROM shops WHERE id='{sid}'")[0][0]); boss('POST', f'/admin/shops/{sid}/reinstate', {'version': v}, ok=False); v = int(db(f"SELECT version FROM shops WHERE id='{sid}'")[0][0]); emit('NOTE', back=str(boss('POST', f'/admin/shops/{sid}/approve', {'version': v, 'sameOwner': True}, ok=False))[:80])
    summary(); b.close()
