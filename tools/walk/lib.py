"""Shared helpers of the walk: database, codes from the local log, API client, browser with notes."""
import base64, io, json, os, re, subprocess, time, uuid
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import requests
from playwright.sync_api import sync_playwright, expect
API = os.environ.get('API', 'http://localhost:58080'); LOG = os.environ.get('BACKEND_LOG', 'backend.log'); OUT = os.environ.get('OUT', 'out')
URL = {'customer': 'http://localhost:5301', 'partner': 'http://localhost:5302', 'admin': 'http://localhost:5303'}
CLIENT = {'customer': 'customer-web', 'partner': 'partner-web', 'admin': 'admin-web'}
KEY = {'customer': 'ad.session', 'partner': 'adp.session', 'admin': 'ada.session'}
POLICY = os.environ.get('POLICY', '2026-12-25'); IST = timezone(timedelta(hours=5, minutes=30))
MODE = os.environ.get('MODE', 'new'); NEW_APP, NEW_SERVER = MODE != 'server-first', MODE != 'apps-first'   # which side is the new one
os.makedirs(OUT, exist_ok=True); expect.set_options(timeout=8000)

def emit(tag, **o): print(f'##{tag} ' + json.dumps(o, ensure_ascii=False), flush=True)
def db(sql):
    r = subprocess.run(['psql', os.environ['PSQL'], '-X', '-At', '-F', '|', '-v', 'ON_ERROR_STOP=1', '-c', sql], capture_output=True, text=True)
    if r.returncode: raise RuntimeError(r.stderr[:500])
    return [l.split('|') for l in r.stdout.strip().splitlines()]
def relax():
    """Local test limits only: forget the counters of sent codes and rates."""
    subprocess.run("redis-cli -p 6379 --scan | grep -vE 'edit-unlock|session' | grep -E 'otp-|rate|limit|ip-' | xargs -r redis-cli -p 6379 del >/dev/null", shell=True)
CODES = OUT + '/codes.json'
def code_for(who, kind='SMS'):
    used = json.load(open(CODES)) if os.path.exists(CODES) else {}
    for _ in range(40):
        hit = None
        for l in open(LOG, encoding='utf8', errors='replace'):
            if 'DEV ' + kind in l and who in l:
                m = re.findall(r'(?<!\d)(\d{6})(?!\d)', l.split(who, 1)[1])
                if m: hit = m[0]
        if hit and hit != used.get(who + kind):
            used[who + kind] = hit; json.dump(used, open(CODES, 'w')); return hit
        time.sleep(.25)
    raise RuntimeError('no code for ' + who)

class Api:
    def __init__(self, side='partner'): self.side = side; self.t = None; self.user = None; self.refresh = None
    def __call__(self, method, path, body=None, ok=True, **kw):
        h = {'X-Clozest-Client': CLIENT[self.side], 'Origin': URL[self.side]}
        if self.t: h['Authorization'] = 'Bearer ' + self.t
        h.update(kw.pop('headers', {}))
        for i in range(4):
            r = requests.request(method, API + '/api/v1' + path, json=body, headers=h, timeout=40, **kw)
            if r.status_code != 429: break
            relax(); time.sleep(1)
        if ok and r.status_code >= 300: raise RuntimeError(f'{method} {path} {r.status_code} {r.text[:400]}')
        try: return r.json()
        except ValueError: return r
    def login(self, phone, name=None, email=None):
        relax(); app = {'customer': 'CUSTOMER', 'partner': 'PARTNER'}.get(self.side)
        self('POST', '/auth/otp/send', {'phone': phone, 'app': app} if app else {'phone': phone})
        self.take(self('POST', '/auth/otp/verify', {'phone': phone, 'code': code_for(phone), 'device': 'walk'}))
        if self.side != 'admin' and self.user.get('consentNeeded', True): self('POST', '/auth/me/consent', {'version': POLICY, 'adult': True})
        if email and not self.user.get('emailVerified'):
            self('POST', '/auth/email/send-code', {'email': email}); self('POST', '/auth/email/verify', {'email': email, 'code': code_for(email, 'EMAIL')})
        if name and not self.user.get('name'): self('PATCH', '/auth/me', {'name': name})
        self.user = self('GET', '/auth/me'); self.again(); return self
    def take(self, r): self.t = r['accessToken']; self.refresh = r['refreshToken']; self.user = r['user']
    def again(self): self.take(self('POST', '/auth/refresh', {'refreshToken': self.refresh, 'device': 'walk'}))
    def admin_code(self):
        self('POST', '/auth/admin-code/send'); r = self('POST', '/auth/admin-code/verify', {'code': code_for(self.user['email'], 'EMAIL')})
        self.t = r['accessToken']; self.user = r['user']; return self
    def upload(self, purpose, data, name='photo.jpg'):
        return requests.post(f'{API}/api/v1/files?purpose={purpose}', files={'file': (name, data, 'image/jpeg')}, headers={'Authorization': 'Bearer ' + self.t, 'X-Clozest-Client': CLIENT[self.side]}, timeout=40).json()['id']

NOTE_JS = r'''() => {
  const vis = e => { const r = e.getBoundingClientRect(), s = getComputedStyle(e); return r.width > 1 && r.height > 1 && s.visibility !== 'hidden' && s.display !== 'none' && +s.opacity > .05 }
  const name = e => (e.getAttribute('aria-label') || e.innerText || e.getAttribute('placeholder') || e.title || e.tagName).trim().replace(/\s+/g, ' ').slice(0, 70)
  const cut = [], small = [], off = []
  for (const e of document.querySelectorAll('body *')) {
    if (!vis(e)) continue
    const s = getComputedStyle(e), own = [...e.childNodes].some(n => n.nodeType === 3 && n.textContent.trim())
    if (own && e.scrollWidth > e.clientWidth + 1 && s.overflowX !== 'visible' && s.overflowX !== 'auto' && s.overflowX !== 'scroll' && e.clientWidth > 4) cut.push(name(e))
    if (own && e.scrollHeight > e.clientHeight + 3 && s.overflowY === 'hidden' && e.clientHeight > 4) cut.push('(height) ' + name(e))
    if (e.matches('button,a,[role=button],input,select')) { const r = e.getBoundingClientRect(); if (r.height < 32 && r.width < 200 && !e.matches('input') && s.display !== 'inline') small.push(name(e) + ` ${r.width | 0}x${r.height | 0}`) }
  }
  const imgs = [...document.images].filter(i => vis(i) && i.complete && !i.naturalWidth).map(i => i.alt || i.src.slice(0, 80))
  return { wide: document.documentElement.scrollWidth - innerWidth, cut: [...new Set(cut)].slice(0, 12), small: [...new Set(small)].slice(0, 12), brokenImages: imgs }
}'''

class Walker:
    """One person on one phone in one app."""
    n = 0
    def __init__(self, browser, side, who, session=None, lang='en', width=360, height=740):
        self.side, self.who, self.base = side, who, URL[side]
        self.ctx = browser.new_context(viewport={'width': width, 'height': height}, is_mobile=True, has_touch=True, locale='en-IN', timezone_id='Asia/Kolkata', device_scale_factor=1,
                                       geolocation={'latitude': 17.4651, 'longitude': 78.3641, 'accuracy': 20}, permissions=['geolocation', 'camera', 'microphone', 'clipboard-read', 'clipboard-write'], service_workers='allow')
        if session:
            s = json.dumps({'refreshToken': session.refresh, 'user': session.user})
            self.ctx.add_init_script(f"if (!localStorage.getItem('walk.set')) {{ localStorage.setItem('walk.set', '1'); localStorage.setItem('{KEY[side]}', {json.dumps(s)}); localStorage.setItem('language', '{lang}') }}")
        self.net = []; self.page = self.ctx.new_page(); self.page.set_default_timeout(8000)
        self.ctx.on('response', self._resp); self.page.on('pageerror', lambda e: emit('JSERR', who=who, url=self.page.url, error=str(e)[:300]))
        self.page.on('console', lambda m: emit('CONSOLE', who=who, text=m.text[:300]) if m.type == 'error' and 'Failed to load resource' not in m.text else None)
    def _resp(self, r):
        if '/api/v1' not in r.url: return
        p = r.url.split('/api/v1')[1]; e = {'m': r.request.method, 'p': re.sub(r'[0-9a-f]{8}-[0-9a-f-]{27}', '{id}', p)[:140], 's': r.status}
        self.net.append(e)
        if r.status >= 400:
            try: e['body'] = r.text()[:300]
            except Exception: pass
            emit('HTTP', who=self.who, **e)
    def go(self, path): self.page.goto(self.base + path); self.settle()
    def settle(self, ms=350):
        try: self.page.wait_for_load_state('networkidle', timeout=4000)
        except Exception: pass
        self.page.wait_for_timeout(ms)
        if self.page.locator('[role=dialog]').count(): self.page.wait_for_timeout(650)   # a sheet takes no tap in its first half second, on purpose
    def tap(self, name, role='button', exact=False, scope=None, nth=0):
        loc = (scope or self.page).get_by_role(role, name=name, exact=exact).nth(nth); loc.scroll_into_view_if_needed(); loc.click(); self.settle(); return loc
    def fill(self, label, value, exact=False, scope=None): (scope or self.page).get_by_label(label, exact=exact).first.fill(value)
    def text(self): return re.sub(r'\n\s*\n+', '\n', self.page.inner_text('body'))
    def see(self, what): expect(self.page.get_by_text(what).first).to_be_visible()
    def shot(self, name, full=False):
        Walker.n += 1; f = f'{Walker.n:03d}-{self.side}-{name}'
        try: self.page.screenshot(path=f'{OUT}/{f}.jpg', type='jpeg', quality=38, full_page=full)
        except Exception as e: emit('SHOTFAIL', name=f, error=str(e)[:100])
        try: note = self.page.evaluate(NOTE_JS)
        except Exception as e: note = {'error': str(e)[:100]}
        emit('SCREEN', shot=f, url=self.page.url.replace(self.base, ''), note=note, text=self.text()[:3500])
    def controls(self):
        return self.page.evaluate(r'''() => [...document.querySelectorAll('button,a[href],input,select,textarea,[role=button],[role=switch],[role=radio],[role=checkbox],[role=tab]')].filter(e => e.getBoundingClientRect().height > 0).map(e => (e.getAttribute('role') || e.tagName.toLowerCase()) + ':' + (e.getAttribute('aria-label') || e.labels?.[0]?.innerText || e.innerText || e.placeholder || '').trim().replace(/\s+/g, ' ').slice(0, 60) + (e.disabled || e.ariaDisabled === 'true' ? ' [off]' : ''))''')

RESULTS = []
def ask(who, m, path, body=None, key=None):
    """The answer with its status, no exception."""
    for i in range(3):
        r = requests.request(m, API + '/api/v1' + path, json=body, headers={'X-Clozest-Client': CLIENT[who.side], 'Origin': URL[who.side], 'Authorization': 'Bearer ' + (who.t or ''), 'Idempotency-Key': key or str(uuid.uuid4())}, timeout=60)
        if r.status_code != 429: break
        relax(); time.sleep(1)
    try: return r.status_code, r.json()
    except ValueError: return r.status_code, None
def until(f, s=90, every=2, what='it'):
    """Waits for the server's jobs."""
    t = time.time()
    while time.time() - t < s:
        x = f()
        if x: return x
        time.sleep(every)
    raise RuntimeError(f'{what}: not after {s} s')
def in_view(w, pattern):
    return w.page.evaluate("p => { const r = new RegExp(p); for (const e of document.querySelectorAll('main *')) { if ([...e.childNodes].some(n => n.nodeType === 3 && r.test(n.textContent))) { const b = e.getBoundingClientRect(); if (b.height > 1) return { text: e.innerText.slice(0, 80), top: b.top | 0, visible: b.top < innerHeight - 60 && b.bottom > 56, screen: innerHeight } } } return null }", pattern)
@contextmanager
def step(name, w=None, stop=False):
    t = time.time()
    try:
        yield
        RESULTS.append((name, 'OK')); emit('STEP', name=name, ok=True, s=round(time.time() - t, 1))
    except Exception as e:
        RESULTS.append((name, 'FAIL')); emit('STEP', name=name, ok=False, error=str(e)[:900])
        if w:
            try: w.shot('FAIL-' + re.sub(r'\W+', '-', name)[:40]); emit('CONTROLS', step=name, controls=w.controls()[:90])
            except Exception: pass
        if stop: raise
def summary(): emit('SUMMARY', ok=sum(r == 'OK' for _, r in RESULTS), failed=[n for n, r in RESULTS if r != 'OK'])
def browser(p): return p.chromium.launch(args=['--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream'] + (['--use-file-for-fake-video-capture=' + os.environ['CAMERA']] if os.environ.get('CAMERA') else []))
def ist(): return datetime.now(IST)

def shift(no, minutes_from_now):
    """Sample data only: puts a booking's start this many minutes from now, so rules tied to the clock can be tried."""
    db(f"UPDATE appointments SET starts_at = date_trunc('minute', now()) + interval '{minutes_from_now} minutes', ends_at = date_trunc('minute', now()) + interval '{minutes_from_now} minutes' + (ends_at - starts_at) WHERE booking_no = '{no}'")
def api_book(who, world, key, names, day=0, pick=0, staff=None):
    s = world[key]; ids = [s['services'][n] for n in names]; d = (ist() + timedelta(days=day)).date().isoformat()
    q = '&'.join('services=' + i for i in ids); a = who('GET', f"/salons/{s['id']}/availability?date={d}&{q}" + (f'&staffId={staff}' if staff else ''), ok=False)
    slots = a.get('starts')
    if not slots: raise RuntimeError('no slots ' + str(a)[:300])
    at = slots[min(pick, len(slots) - 1)]['startAt']
    return who('POST', '/bookings', {'salonId': s['id'], 'serviceIds': ids, 'startAt': at, **({'staffId': staff} if staff else {})}, headers={'Idempotency-Key': str(uuid.uuid4())})

def tick(w, box, where):
    """One tick box: our own look (24 px), by tap and by keyboard; left as it was found."""
    box.scroll_into_view_if_needed(); a = box.is_checked(); look = box.evaluate("e => { const s = getComputedStyle(e), r = e.getBoundingClientRect(); return [e.className, s.appearance, r.width | 0, r.height | 0] }")
    box.click(); w.settle(150); b = box.is_checked(); box.click(); w.settle(150); box.focus(); w.page.keyboard.press('Shift+Tab'); w.page.keyboard.press('Tab'); on = box.evaluate("e => { const s = getComputedStyle(e); return [document.activeElement === e, s.outlineStyle, s.outlineWidth, s.boxShadow.slice(0, 60)] }")
    w.page.keyboard.press('Space'); w.settle(150); c = box.is_checked(); w.shot('tick-' + where); w.page.keyboard.press('Space'); w.settle(150); d = box.is_checked()
    emit('TICK', at=where, look=look, tap=[a, b], focus=on, keyboard=[c, d]); assert look[2:] == [24, 24] and look[1] == 'none' and b != a and c != a and d == a and on[0], where
OVER = r"""() => { const rects = e => { const r = document.createRange(); r.selectNodeContents(e); return [...r.getClientRects()].filter(x => x.width > 1 && x.height > 1) }, out = []
  for (const li of document.querySelectorAll('main li, main label')) { const leaves = [...li.querySelectorAll('*')].filter(e => !e.closest('svg') && [...e.childNodes].some(n => n.nodeType === 3 && n.textContent.trim()) && !e.closest('.sr-only') && e.getBoundingClientRect().width > 2)
    for (let i = 0; i < leaves.length; i++) for (let j = i + 1; j < leaves.length; j++) { if (leaves[i].contains(leaves[j]) || leaves[j].contains(leaves[i])) continue; for (const a of rects(leaves[i])) for (const b of rects(leaves[j])) if (Math.min(a.right, b.right) - Math.max(a.left, b.left) > 2 && Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top) > 5) out.push(leaves[i].textContent.slice(0, 30) + ' / ' + leaves[j].textContent.slice(0, 30)) } }
  return [...new Set(out)] }"""
